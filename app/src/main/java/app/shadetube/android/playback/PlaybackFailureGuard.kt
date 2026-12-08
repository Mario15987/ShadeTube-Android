package app.shadetube.android.playback

import android.content.Context
import android.util.Log
import app.shadetube.android.model.Track
import app.shadetube.android.sources.MusicSourceId
import app.shadetube.android.youtube.NoMatchError
import app.shadetube.android.youtube.RateLimitException
import app.shadetube.android.youtube.StreamRefusedError
import app.shadetube.android.youtube.TrackUnavailableException
import app.shadetube.android.youtube.VideoUnplayableException
import app.shadetube.android.youtube.YouTubeException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.net.ssl.SSLException

enum class PlaybackFailureKind {
    STREAM_UNAVAILABLE,
    SOURCE_ERROR,
    NETWORK_ERROR,
    DECODER_ERROR,
    EMPTY_STREAM,
    CONTENT_FILTERED,
    UNKNOWN,
}

data class PlaybackFailureInfo(
    val id: Long,
    val track: Track,
    val kind: PlaybackFailureKind,
    val sourceLabel: String,
    val technicalDetail: String,
    val mediaId: String = "",
    val errorCode: Int = 0,
    val timestampMs: Long = System.currentTimeMillis(),
    val consecutiveFailures: Int = 1,
    val autoSkippedToNext: Boolean = false,
    val circuitBreakerTripped: Boolean = false,
    val filterReason: String = "",
)

data class PlaybackDiagnosticEntry(
    val timestampMs: Long,
    val trackId: String,
    val trackTitle: String,
    val artist: String,
    val album: String,
    val sourceLabel: String,
    val mediaId: String,
    val kind: PlaybackFailureKind,
    val errorCode: Int,
    val detail: String,
    val actionTaken: String,
    val consecutiveCount: Int,
)

sealed interface CircuitBreakerDecision {
    data class AutoSkip(
        val consecutiveCount: Int,
        val delayMs: Long,
    ) : CircuitBreakerDecision

    data class StopAndNotify(
        val consecutiveCount: Int,
        val tripped: Boolean,
    ) : CircuitBreakerDecision
}

/**
 * Pure stateful circuit breaker protecting against instant/infinite album-wide track skipping
 * when streams fail to resolve, fail to decode, end silently in < 1.5s, or are blocked by filters.
 */
class PlaybackCircuitBreaker(
    private val maxAutoSkipsBeforeTrip: Int = DEFAULT_MAX_AUTO_SKIPS,
    private val rapidWindowMs: Long = DEFAULT_RAPID_WINDOW_MS,
    private val autoSkipDelayMs: Long = DEFAULT_AUTO_SKIP_DELAY_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private var consecutiveFailures: Int = 0
    private var consecutiveFilterSkips: Int = 0
    private var lastFailureAtMs: Long = 0L
    private var failedTrackIdsInStreak = LinkedHashSet<String>()

    val currentFailureStreak: Int
        get() = consecutiveFailures

    fun reset() {
        consecutiveFailures = 0
        consecutiveFilterSkips = 0
        lastFailureAtMs = 0L
        failedTrackIdsInStreak.clear()
    }

    /**
     * Call ONLY after a track has genuinely played audio for >= [SUSTAINED_PLAYBACK_MS]
     * (never on transient STATE_READY alone, which can fire on broken/0-byte streams).
     */
    fun recordSustainedPlaybackConfirmed() {
        reset()
    }

    fun recordError(
        trackId: String,
        kind: PlaybackFailureKind,
        hasNextTrack: Boolean,
        stopOnErrorSetting: Boolean = false,
    ): CircuitBreakerDecision {
        val now = nowMs()
        if (lastFailureAtMs > 0L && now - lastFailureAtMs > rapidWindowMs) {
            consecutiveFailures = 0
            failedTrackIdsInStreak.clear()
        }
        lastFailureAtMs = now
        consecutiveFailures++
        if (trackId.isNotEmpty()) failedTrackIdsInStreak.add(trackId)

        // Never auto-skip when there is no next track, user explicitly wants stop-on-error,
        // or the network itself is down (skipping tracks offline is pointless).
        if (!hasNextTrack || stopOnErrorSetting || kind == PlaybackFailureKind.NETWORK_ERROR) {
            return CircuitBreakerDecision.StopAndNotify(
                consecutiveCount = consecutiveFailures,
                tripped = consecutiveFailures > maxAutoSkipsBeforeTrip,
            )
        }

        // Trip immediately once we exceed allowed consecutive auto-skips (default: 1 skip allowed,
        // 2nd consecutive failure stops immediately so an entire album never cascades silently).
        if (consecutiveFailures > maxAutoSkipsBeforeTrip) {
            return CircuitBreakerDecision.StopAndNotify(
                consecutiveCount = consecutiveFailures,
                tripped = true,
            )
        }

        return CircuitBreakerDecision.AutoSkip(
            consecutiveCount = consecutiveFailures,
            delayMs = autoSkipDelayMs,
        )
    }

    /**
     * Guard for ContentFilterManager skips (Skip Explicit / Blacklist / Snooze / Genre / AI filter).
     * Never silently skips an explicitly tapped track or cascades through an entire explicit album.
     */
    fun recordFilterSkip(
        hasNextTrack: Boolean,
        wasExplicitUserSelection: Boolean,
    ): CircuitBreakerDecision {
        consecutiveFilterSkips++
        if (wasExplicitUserSelection || !hasNextTrack || consecutiveFilterSkips > maxAutoSkipsBeforeTrip) {
            return CircuitBreakerDecision.StopAndNotify(
                consecutiveCount = consecutiveFilterSkips,
                tripped = consecutiveFilterSkips > maxAutoSkipsBeforeTrip,
            )
        }
        return CircuitBreakerDecision.AutoSkip(
            consecutiveCount = consecutiveFilterSkips,
            delayMs = FILTER_SKIP_DELAY_MS,
        )
    }

    /**
     * Detects silent instant-end transitions where ExoPlayer advances automatically without throwing
     * onPlayerError (e.g. truncated/empty stream or immediate EOF on a multi-minute track).
     */
    fun isSilentInstantEnd(
        expectedDurationMs: Long,
        actuallyPlayedAudioMs: Long,
        lastObservedPositionMs: Long,
    ): Boolean {
        if (expectedDurationMs < MIN_TRACK_DURATION_FOR_SILENT_END_MS) return false
        return actuallyPlayedAudioMs < SILENT_END_PLAYED_THRESHOLD_MS &&
            lastObservedPositionMs < SILENT_END_POSITION_THRESHOLD_MS
    }

    companion object {
        const val DEFAULT_MAX_AUTO_SKIPS = 1
        const val DEFAULT_RAPID_WINDOW_MS = 25_000L
        const val DEFAULT_AUTO_SKIP_DELAY_MS = 850L
        const val FILTER_SKIP_DELAY_MS = 450L
        const val SUSTAINED_PLAYBACK_MS = 3_000L
        const val MIN_TRACK_DURATION_FOR_SILENT_END_MS = 10_000L
        const val SILENT_END_PLAYED_THRESHOLD_MS = 1_500L
        const val SILENT_END_POSITION_THRESHOLD_MS = 3_000L
    }
}

object PlaybackFailureClassifier {
    // Media3 PlaybackException error code constants (mirrored numerically so pure JVM tests need no Android runtime)
    private const val ERROR_CODE_IO_NETWORK_CONNECTION_FAILED = 2001
    private const val ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT = 2002
    private const val ERROR_CODE_IO_BAD_HTTP_STATUS = 2004
    private const val ERROR_CODE_IO_FILE_NOT_FOUND = 2005
    private const val ERROR_CODE_IO_NO_PERMISSION = 2006
    private const val ERROR_CODE_PARSING_START = 3001
    private const val ERROR_CODE_PARSING_END = 3004
    private const val ERROR_CODE_DECODING_START = 4001
    private const val ERROR_CODE_DECODING_END = 4006
    private const val ERROR_CODE_AUDIO_TRACK_START = 5001
    private const val ERROR_CODE_AUDIO_TRACK_END = 5003

    fun classify(
        throwable: Throwable?,
        errorCode: Int = 0,
        signal: ServiceFailureSignal? = null,
    ): Pair<PlaybackFailureKind, String> {
        val rawDetail = buildDetail(throwable, errorCode, signal)
        val lower = rawDetail.lowercase(Locale.ROOT)
        val causeChain = collectCauses(throwable)
        val signalClass = signal?.exceptionClass.orEmpty()

        // 1. Network connectivity / DNS / timeout errors
        if (errorCode == ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            errorCode == ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            causeChain.any {
                it is UnknownHostException ||
                    it is SocketTimeoutException ||
                    it is ConnectException ||
                    it is NoRouteToHostException ||
                    it is SSLException ||
                    it is SocketException
            } ||
            signalClass.contains("UnknownHost") ||
            signalClass.contains("SocketTimeout") ||
            signalClass.contains("ConnectException") ||
            "unable to resolve host" in lower ||
            "failed to connect" in lower ||
            "network is unreachable" in lower ||
            "timeout" in lower ||
            "timed out" in lower
        ) {
            return PlaybackFailureKind.NETWORK_ERROR to rawDetail
        }

        // 2. Decoder / extractor / AudioTrack errors
        if (errorCode in ERROR_CODE_DECODING_START..ERROR_CODE_DECODING_END ||
            errorCode in ERROR_CODE_AUDIO_TRACK_START..ERROR_CODE_AUDIO_TRACK_END ||
            errorCode in ERROR_CODE_PARSING_START..ERROR_CODE_PARSING_END ||
            "decoder" in lower ||
            "unrecognizedinputformat" in lower ||
            "mediacodec" in lower ||
            "audiotrack" in lower
        ) {
            return PlaybackFailureKind.DECODER_ERROR to rawDetail
        }

        // 3. Explicit stream unavailability / age-gate / geo-block / missing match / HTTP 403/404/410
        if (causeChain.any {
                it is VideoUnplayableException ||
                    it is StreamRefusedError ||
                    it is NoMatchError ||
                    it is TrackUnavailableException
            } ||
            errorCode == ERROR_CODE_IO_FILE_NOT_FOUND ||
            errorCode == ERROR_CODE_IO_NO_PERMISSION ||
            signalClass.contains("VideoUnplayable") ||
            signalClass.contains("StreamRefused") ||
            signalClass.contains("NoMatchError") ||
            signalClass.contains("TrackUnavailable") ||
            "login_required" in lower ||
            "unplayable" in lower ||
            "unavailable" in lower ||
            "geo" in lower ||
            "age" in lower ||
            "go+" in lower ||
            "no playable" in lower ||
            "no youtube match" in lower ||
            "refused stream" in lower ||
            "http 403" in lower ||
            "http 404" in lower ||
            "http 410" in lower ||
            "response code: 403" in lower ||
            "response code: 404" in lower ||
            "response code: 410" in lower
        ) {
            return PlaybackFailureKind.STREAM_UNAVAILABLE to rawDetail
        }

        // 4. Upstream provider / rate-limit / HTTP 5xx source errors
        if (causeChain.any { it is RateLimitException || it is YouTubeException } ||
            errorCode == ERROR_CODE_IO_BAD_HTTP_STATUS ||
            signalClass.contains("RateLimit") ||
            signalClass.contains("YouTubeException") ||
            "429" in lower ||
            "rate limit" in lower ||
            "http 5" in lower ||
            "soundcloud" in lower ||
            "source error" in lower
        ) {
            return PlaybackFailureKind.SOURCE_ERROR to rawDetail
        }

        return PlaybackFailureKind.UNKNOWN to rawDetail
    }

    fun sourceDisplayName(track: Track, sourceCode: String?): String {
        val id = sourceCode?.takeIf { it.isNotBlank() }?.let { MusicSourceId.fromCode(it) }
        return when {
            id != null -> id.displayName
            track.isSoundCloud -> MusicSourceId.SOUNDCLOUD.displayName
            track.isRegularYouTube -> MusicSourceId.YOUTUBE.displayName
            track.isLocal -> MusicSourceId.LOCAL.displayName
            track.id.startsWith("yt:") -> MusicSourceId.YTMUSIC.displayName
            track.id.startsWith("spotify:") -> MusicSourceId.SPOTIFY.displayName
            else -> "Audio Source"
        }
    }

    private fun buildDetail(
        throwable: Throwable?,
        errorCode: Int,
        signal: ServiceFailureSignal?,
    ): String {
        val signalDetail = signal?.detail?.trim().orEmpty()
        if (signalDetail.isNotEmpty() && !signalDetail.equals("Source error", ignoreCase = true)) {
            return signalDetail.take(220)
        }
        val causes = collectCauses(throwable)
        val bestMsg = causes.asReversed()
            .mapNotNull { it.message?.trim()?.takeIf { m -> m.isNotEmpty() } }
            .firstOrNull { !it.equals("Source error", ignoreCase = true) }
            ?: causes.firstOrNull()?.message?.trim().orEmpty()
        if (bestMsg.isNotEmpty()) return bestMsg.take(220)
        if (signal != null && signal.errorName.isNotEmpty()) return signal.errorName
        return if (errorCode != 0) "Media3 error #$errorCode" else "Playback error"
    }

    private fun collectCauses(root: Throwable?): List<Throwable> {
        if (root == null) return emptyList()
        val out = mutableListOf<Throwable>()
        var cur: Throwable? = root
        var depth = 0
        while (cur != null && depth < 8) {
            out.add(cur)
            cur = cur.cause
            depth++
        }
        return out
    }
}

/**
 * Structured diagnostic logger for playback failures.
 * Keeps a ring buffer in memory for in-app viewing/copying and persists capped entries
 * to `playback_diagnostics.log` + Android Logcat (`ShadeTubePlayback`).
 */
class PlaybackDiagnosticLog(
    context: Context? = null,
) {
    private val lock = Any()
    private val logFile: File? = context?.let { File(it.filesDir, LOG_FILE_NAME) }
    private val _entries = MutableStateFlow<List<PlaybackDiagnosticEntry>>(emptyList())
    val entries: StateFlow<List<PlaybackDiagnosticEntry>> = _entries.asStateFlow()

    fun record(
        track: Track,
        sourceLabel: String,
        mediaId: String,
        kind: PlaybackFailureKind,
        errorCode: Int,
        detail: String,
        actionTaken: String,
        consecutiveCount: Int,
        throwable: Throwable? = null,
    ) {
        val entry = PlaybackDiagnosticEntry(
            timestampMs = System.currentTimeMillis(),
            trackId = track.id,
            trackTitle = track.name,
            artist = track.artistLine,
            album = track.album.name,
            sourceLabel = sourceLabel,
            mediaId = mediaId,
            kind = kind,
            errorCode = errorCode,
            detail = detail,
            actionTaken = actionTaken,
            consecutiveCount = consecutiveCount,
        )
        val line = formatEntryLine(entry)
        runCatching {
            if (throwable != null) {
                Log.w(TAG, line, throwable)
            } else {
                Log.w(TAG, line)
            }
        }
        synchronized(lock) {
            val updated = (listOf(entry) + _entries.value).take(MAX_MEMORY_ENTRIES)
            _entries.value = updated
            appendToDiskLocked(line)
        }
    }

    fun clear() {
        synchronized(lock) {
            _entries.value = emptyList()
            runCatching { logFile?.delete() }
        }
    }

    fun formatReport(maxEntries: Int = 30): String {
        val snapshot = _entries.value.take(maxEntries)
        if (snapshot.isEmpty()) return "ShadeTube Playback Diagnostics: no failures recorded."
        return buildString {
            appendLine("=== ShadeTube Playback Diagnostics (${snapshot.size} events) ===")
            for (e in snapshot) {
                appendLine(formatEntryLine(e))
            }
        }
    }

    private fun formatEntryLine(e: PlaybackDiagnosticEntry): String {
        val ts = runCatching {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(e.timestampMs))
        }.getOrDefault(e.timestampMs.toString())
        val codePart = if (e.errorCode != 0) " code=${e.errorCode}" else ""
        val mediaPart = if (e.mediaId.isNotEmpty()) " media=${e.mediaId}" else ""
        val albumPart = if (e.album.isNotEmpty()) " album=\"${e.album}\"" else ""
        return "[$ts] ${e.kind.name}$codePart streak=${e.consecutiveCount} action=${e.actionTaken} " +
            "src=${e.sourceLabel}$mediaPart track=\"${e.trackTitle}\" artist=\"${e.artist}\"$albumPart " +
            "id=${e.trackId} | ${e.detail}"
    }

    private fun appendToDiskLocked(line: String) {
        val file = logFile ?: return
        runCatching {
            if (file.exists() && file.length() > MAX_FILE_BYTES) {
                val tail = file.readLines().takeLast(200)
                file.writeText(tail.joinToString("\n") + "\n")
            }
            file.appendText(line + "\n")
        }
    }

    companion object {
        private const val TAG = "ShadeTubePlayback"
        private const val LOG_FILE_NAME = "playback_diagnostics.log"
        private const val MAX_MEMORY_ENTRIES = 80
        private const val MAX_FILE_BYTES = 256 * 1024L
    }
}
