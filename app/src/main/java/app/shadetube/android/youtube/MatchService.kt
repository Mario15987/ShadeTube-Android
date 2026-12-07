package app.shadetube.android.youtube

import android.content.Context
import app.shadetube.android.core.AltSourceMode
import app.shadetube.android.core.HttpClient
import app.shadetube.android.core.SettingsRepository
import app.shadetube.android.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class YouTubeMatch(
    val videoId: String,
    val title: String,
    val channel: String,
    val durationSec: Int = 0,
    val score: Double = 0.0,
    val manual: Boolean = false,
    val thumbnailUrl: String = "",
)

data class AudioStreamInfo(
    val url: String,
    val contentLength: Long = 0L,
    val mimeType: String = "audio/mp4",
    val codec: String = "mp4a.40.2",
    val bitrateKbps: Int = 0,
    val itag: Int = 0,
    val loudnessDb: Double? = null,
    val expiresAtMs: Long = 0L,
    val source: String = "youtube",
    val fetchedAtMs: Long = 0L,
)

data class ResolvedTrack(
    val match: YouTubeMatch,
    val stream: AudioStreamInfo,
)

class NoMatchError(message: String) : Exception(message)
class StreamRefusedError(message: String) : Exception(message)

class MatchService(
    private val context: Context,
    private val http: HttpClient,
    val innerTube: InnerTubeClient,
    private val settingsRepo: SettingsRepository,
) {
    private val matcher = TrackMatcher(innerTube)
    val altSource = AltSourceClient(context, http)
    private val soundCloud = SoundCloudClient(http, altSource)
    private val cacheFile = File(context.filesDir, "matches.json")
    private val json = Json { ignoreUnknownKeys = true }

    private val lock = Any()
    private val sessionMutex = Mutex()
    private var sessionStartedMs = 0L
    @Volatile
    private var youtubeLimitedUntilMs = 0L

    private val matches = mutableMapOf<String, YouTubeMatch>()
    private val sessionPins = mutableMapOf<String, YouTubeMatch>()
    private val streams = mutableMapOf<String, AudioStreamInfo>()

    init {
        loadMatches()
    }

    fun cachedMatch(trackId: String): YouTubeMatch? = synchronized(lock) {
        sessionPins[trackId] ?: matches[trackId]
    }

    fun pinForSession(trackId: String, match: YouTubeMatch) = synchronized(lock) {
        sessionPins[trackId] = match.copy(manual = false)
    }

    fun clearSessionPins() = synchronized(lock) {
        sessionPins.clear()
    }

    fun pin(trackId: String, match: YouTubeMatch) {
        val pinned = match.copy(manual = true, score = 100.0)
        synchronized(lock) {
            matches[trackId] = pinned
        }
        saveMatches()
    }

    fun forgetStream(videoId: String) = synchronized(lock) {
        streams.keys.removeAll { it.startsWith("$videoId|") }
    }

    fun clearAllCaches() {
        synchronized(lock) {
            matches.clear()
            streams.clear()
        }
        runCatching { cacheFile.delete() }
    }

    suspend fun resolveForPlayback(
        track: Track,
        lowQuality: Boolean,
        refresh: Boolean = false,
    ): ResolvedTrack {
        val settings = settingsRepo.settings.value
        return try {
            val cached = cachedMatch(track.id)
            if (refresh && cached != null) {
                ResolvedTrack(cached, stream(cached.videoId, lowQuality, bypassCache = true))
            } else {
                resolve(track, lowQuality)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (settings.altSourceMode != AltSourceMode.OFF && settings.altSoundCloudEnabled) {
                soundCloud.resolve(track, matcher)?.let { return it }
            }
            throw e
        }
    }

    suspend fun resolve(track: Track, lowQuality: Boolean): ResolvedTrack {
        // Tracks from YouTube Music carry an explicit videoId
        if (track.videoId.isNotEmpty()) {
            val match = YouTubeMatch(
                videoId = track.videoId,
                title = track.name,
                channel = track.artistLine,
                durationSec = track.durationMs / 1000,
                score = 100.0,
                manual = false,
                thumbnailUrl = track.album.images.firstOrNull()?.url
                    ?: "https://i.ytimg.com/vi/${track.videoId}/hqdefault.jpg",
            )
            return ResolvedTrack(match, stream(track.videoId, lowQuality, bypassCache = false))
        }

        val cached = cachedMatch(track.id)
        if (cached != null) {
            return try {
                ResolvedTrack(cached, stream(cached.videoId, lowQuality, bypassCache = false))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (cached.manual) throw e
                // Auto-cached video became unplayable; re-match
                resolveBySearch(track, lowQuality, skipId = cached.videoId)
            }
        }

        return resolveBySearch(track, lowQuality, skipId = "")
    }

    private suspend fun resolveBySearch(track: Track, lowQuality: Boolean, skipId: String): ResolvedTrack {
        val settings = settingsRepo.settings.value
        val query = toQuery(track)
        val found = try {
            if (System.currentTimeMillis() < youtubeLimitedUntilMs && settings.altSourceMode != AltSourceMode.OFF) {
                null
            } else {
                matcher.find(query)
            }
        } catch (e: RateLimitException) {
            youtubeLimitedUntilMs = System.currentTimeMillis() + RATE_LIMIT_WINDOW_MS
            if (settings.altSourceMode != AltSourceMode.OFF) null else throw e
        }

        val ordered = if (found != null) {
            buildList {
                if (found.best.video.videoId != skipId) add(found.best)
                for (alt in found.alternatives) {
                    if (size >= 4) break
                    if (alt.score < 40.0) break
                    if (alt.video.videoId != skipId) add(alt)
                }
            }
        } else if (settings.altSourceMode != AltSourceMode.OFF) {
            val searchText = "${track.artists.firstOrNull()?.name.orEmpty()} ${track.name}".trim()
            val altItems = altSource.search(searchText, settings.altSourceMode, settings.altSourceCustomUrl, 15)
            matcher.rank(query, altItems).filter { it.video.videoId != skipId && it.score >= 40.0 }.take(4)
        } else {
            emptyList()
        }
        if (ordered.isEmpty()) throw NoMatchError("No YouTube match for '${track.name}'")

        var lastErr: Exception? = null
        for ((idx, candidate) in ordered.withIndex()) {
            try {
                val s = stream(candidate.video.videoId, lowQuality, bypassCache = false)
                val match = toMatch(candidate)
                val isFallback = idx > 0
                if ((!isFallback || candidate.score >= CONFIDENT_SCORE) && s.source == "youtube") {
                    synchronized(lock) { matches[track.id] = match }
                    saveMatches()
                }
                return ResolvedTrack(match, s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RateLimitException) {
                youtubeLimitedUntilMs = System.currentTimeMillis() + RATE_LIMIT_WINDOW_MS
                lastErr = e
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw lastErr ?: NoMatchError("No playable stream for '${track.name}'")
    }

    suspend fun stream(videoId: String, lowQuality: Boolean, bypassCache: Boolean): AudioStreamInfo {
        val key = "$videoId|${if (lowQuality) "l" else "h"}"
        val now = System.currentTimeMillis()
        val settings = settingsRepo.settings.value
        var failedFresh = false
        var failedFetched = 0L

        synchronized(lock) {
            val existing = streams[key]
            if (existing != null) {
                if (!bypassCache && existing.expiresAtMs > now) return existing
                failedFresh = bypassCache && (now - existing.fetchedAtMs < FRESH_STREAM_MS)
                failedFetched = existing.fetchedAtMs
            }
        }

        // If YouTube recently 429'd and AltSource is enabled, route directly to Piped/Invidious
        if (now < youtubeLimitedUntilMs && settings.altSourceMode != AltSourceMode.OFF) {
            altSource.stream(videoId, settings.altSourceMode, settings.altSourceCustomUrl, lowQuality)?.let { info ->
                synchronized(lock) {
                    if (streams.size > 256) streams.clear()
                    streams[key] = info
                }
                return info
            }
        }

        if (failedFresh) {
            renewYoutubeSession(failedFetched)
        }

        var ytFailure: Exception? = null
        try {
            for (attempt in 0..1) {
                val info = pickYoutubeStream(videoId, lowQuality)
                val status = probeYoutubeUrl(info.url, info.contentLength)
                if (status !in setOf(403, 404, 410)) {
                    synchronized(lock) {
                        if (streams.size > 256) streams.clear()
                        streams[key] = info
                    }
                    return info
                }
                if (attempt == 0 && renewYoutubeSession(info.fetchedAtMs)) continue
                ytFailure = StreamRefusedError("YouTube refused stream for $videoId (HTTP $status)")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitException) {
            youtubeLimitedUntilMs = System.currentTimeMillis() + RATE_LIMIT_WINDOW_MS
            ytFailure = e
        } catch (e: Exception) {
            ytFailure = e
        }

        // Fallback to Piped / Invidious if configured
        if (settings.altSourceMode != AltSourceMode.OFF) {
            altSource.stream(videoId, settings.altSourceMode, settings.altSourceCustomUrl, lowQuality)?.let { info ->
                synchronized(lock) {
                    if (streams.size > 256) streams.clear()
                    streams[key] = info
                }
                return info
            }
        }

        throw ytFailure ?: StreamRefusedError("YouTube refused stream for $videoId")
    }

    private suspend fun pickYoutubeStream(videoId: String, lowQuality: Boolean): AudioStreamInfo {
        val started = System.currentTimeMillis()
        val allStreams = innerTube.getPlayerStreams(videoId)

        var audioOnly = allStreams.filter { it.isAudioOnly }
            .filter { it.isAudioLanguageDefault ?: true }
        if (audioOnly.any { !it.isDrc }) {
            audioOnly = audioOnly.filter { !it.isDrc }
        }

        var best: InnerTubeStream? = null
        for (s in audioOnly) {
            if (lowQuality && s.bitrateBps / 1000 > 140) continue
            if (best == null || s.bitrateBps > best.bitrateBps) best = s
        }
        if (best == null && lowQuality) {
            best = audioOnly.filter { it.container == "mp4" }.minByOrNull { it.bitrateBps }
                ?: audioOnly.minByOrNull { it.bitrateBps }
        }
        if (best == null) {
            best = allStreams.filter { it.isMuxed && it.container == "mp4" }.minByOrNull { it.bitrateBps }
        }
        if (best == null) throw NoMatchError("No playable audio stream for $videoId")

        return AudioStreamInfo(
            url = best.url,
            contentLength = best.contentLength,
            mimeType = best.mimeType,
            codec = best.audioCodec,
            bitrateKbps = (best.bitrateBps / 1000L).toInt(),
            itag = best.itag,
            loudnessDb = best.loudnessDb,
            expiresAtMs = urlExpiryMs(best.url),
            source = "youtube",
            fetchedAtMs = started,
        )
    }

    suspend fun candidates(track: Track): List<YouTubeMatch> {
        val q = toQuery(track)
        val found = matcher.find(q, maxSearchResults = 15, minimumScore = -1000.0) ?: return emptyList()
        val all = listOf(found.best) + found.alternatives
        return all.map(::toMatch)
    }

    suspend fun searchCandidates(track: Track, text: String, max: Int = 20): List<YouTubeMatch> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return candidates(track)
        val vid = extractVideoId(trimmed)
        if (vid != null) {
            val details = innerTube.getVideoDetails(vid) ?: return emptyList()
            val scored = matcher.rank(toQuery(track), listOf(details)).firstOrNull()
            return listOf(
                YouTubeMatch(
                    videoId = details.videoId,
                    title = details.title,
                    channel = details.channelTitle,
                    durationSec = details.durationSec ?: 0,
                    score = scored?.score ?: 0.0,
                    thumbnailUrl = details.thumbnailUrl,
                ),
            )
        }
        val items = innerTube.searchVideos(trimmed, max)
        val rankedByTrack = matcher.rank(toQuery(track), items).associateBy { it.video.videoId }
        return items.map { item ->
            val c = rankedByTrack[item.videoId]
            YouTubeMatch(
                videoId = item.videoId,
                title = item.title,
                channel = item.channelTitle,
                durationSec = item.durationSec ?: 0,
                score = c?.score ?: 0.0,
                thumbnailUrl = item.thumbnailUrl,
            )
        }
    }

    private suspend fun renewYoutubeSession(failedAtMs: Long): Boolean = sessionMutex.withLock {
        val now = System.currentTimeMillis()
        if (sessionStartedMs > failedAtMs) return@withLock true
        if (now - sessionStartedMs < SESSION_MIN_AGE_MS) return@withLock false
        innerTube.resetSession()
        sessionStartedMs = now
        true
    }

    private suspend fun probeYoutubeUrl(url: String, length: Long): Int {
        val at = if (length > 8192L) length / 2L else 0L
        val sep = if ('?' in url) '&' else '?'
        val probeUrl = "$url${sep}range=$at-${at + 1023L}"
        return try {
            http.getLimited(
                probeUrl,
                headers = mapOf("User-Agent" to InnerTubeClient.VISIONOS_USER_AGENT),
                maxBytes = 64 * 1024,
                timeoutMs = 6_000L,
            ).statusCode
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            0
        }
    }

    private fun toQuery(t: Track): TrackQuery = TrackQuery(
        title = t.name,
        artists = t.artists.map { it.name },
        durationMs = t.durationMs.takeIf { it > 0 },
        album = t.album.name,
    )

    private fun toMatch(c: TrackCandidate): YouTubeMatch = YouTubeMatch(
        videoId = c.video.videoId,
        title = c.video.title,
        channel = c.video.channelTitle,
        durationSec = c.video.durationSec ?: 0,
        score = c.score,
        manual = false,
        thumbnailUrl = c.video.thumbnailUrl,
    )

    private fun urlExpiryMs(url: String): Long {
        val now = System.currentTimeMillis()
        val expSec = Regex("""[?&]expire=(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
        return if (expSec != null && expSec > 0L) {
            expSec * 1000L - 10 * 60 * 1000L
        } else {
            now + 5 * 3600 * 1000L
        }
    }

    private fun loadMatches() {
        if (!cacheFile.exists()) return
        runCatching {
            val loaded = json.decodeFromString<Map<String, YouTubeMatch>>(cacheFile.readText())
            synchronized(lock) { matches.putAll(loaded) }
        }
    }

    private fun saveMatches() {
        val snapshot = synchronized(lock) { matches.toMap() }
        runCatching {
            val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            tmp.writeText(json.encodeToString(snapshot))
            if (!tmp.renameTo(cacheFile)) {
                cacheFile.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    companion object {
        private const val CONFIDENT_SCORE = 60.0
        private const val FRESH_STREAM_MS = 15 * 60 * 1000L
        private const val SESSION_MIN_AGE_MS = 20_000L
        private const val RATE_LIMIT_WINDOW_MS = 3 * 60 * 1000L
        private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
        private val VIDEO_URL_REGEX = Regex("""(?:v=|youtu\.be/|shorts/|embed/)([A-Za-z0-9_-]{11})""")

        fun extractVideoId(input: String): String? {
            if (VIDEO_ID_REGEX.matches(input)) return input
            return VIDEO_URL_REGEX.find(input)?.groupValues?.getOrNull(1)
        }
    }
}
