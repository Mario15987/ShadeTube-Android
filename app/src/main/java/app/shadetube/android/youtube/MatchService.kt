package app.shadetube.android.youtube

import android.content.Context
import app.shadetube.android.core.AltSourceMode
import app.shadetube.android.core.HttpClient
import app.shadetube.android.core.SecureStore
import app.shadetube.android.core.SettingsRepository
import app.shadetube.android.core.SoundCloudUnavailableMode
import app.shadetube.android.model.PlaybackVariant
import app.shadetube.android.model.Track
import app.shadetube.android.soundcloud.SoundCloudParser
import app.shadetube.android.soundcloud.SoundCloudService
import app.shadetube.android.soundcloud.SoundCloudStreamResult
import app.shadetube.android.soundcloud.SoundCloudUnavailableReason
import app.shadetube.android.sources.MusicSourceId
import app.shadetube.android.sources.MusicSourceRegistry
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
    val sourceId: String = "youtube",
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
class TrackUnavailableException(
    val reason: SoundCloudUnavailableReason,
    message: String,
) : Exception(message)

class MatchService(
    private val context: Context,
    private val http: HttpClient,
    val innerTube: InnerTubeClient,
    private val settingsRepo: SettingsRepository,
    secureStore: SecureStore,
) {
    val matcher = TrackMatcher(innerTube)
    val altSource = AltSourceClient(context, http)
    val soundCloud = SoundCloudService(http, secureStore, altSource)
    @Volatile
    private var sourceRegistry: MusicSourceRegistry? = null
    private val cacheFile = File(context.filesDir, "matches.json")

    fun bindSourceRegistry(registry: MusicSourceRegistry) {
        sourceRegistry = registry
    }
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

    fun pinVariant(trackId: String, variant: PlaybackVariant) {
        pin(
            trackId,
            YouTubeMatch(
                videoId = variant.mediaId,
                title = variant.title,
                channel = variant.subtitle,
                durationSec = variant.durationSec,
                score = variant.score,
                manual = true,
                thumbnailUrl = variant.thumbnailUrl,
                sourceId = variant.sourceId,
            ),
        )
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

        // 1. Honor explicit user-pinned variant across ANY source (YouTube, YT Music, SoundCloud, Local)
        val pinned = cachedMatch(track.id)?.takeIf { it.manual }
        if (pinned != null) {
            return when (pinned.sourceId) {
                MusicSourceId.LOCAL.code -> ResolvedTrack(
                    match = pinned,
                    stream = AudioStreamInfo(
                        url = pinned.videoId,
                        mimeType = "audio/*",
                        codec = "local",
                        source = "local",
                        fetchedAtMs = System.currentTimeMillis(),
                    ),
                )
                MusicSourceId.SOUNDCLOUD.code -> resolveSoundCloudTrack(
                    track = track.copy(id = pinned.videoId, source = "soundcloud"),
                    lowQuality = lowQuality,
                    refresh = refresh,
                )
                else -> ResolvedTrack(
                    match = pinned,
                    stream = stream(pinned.videoId, lowQuality, bypassCache = refresh),
                )
            }
        }

        // 2. Direct SoundCloud catalog track: resolve natively from SoundCloud first
        if (SoundCloudParser.isTrackId(track.id)) {
            return resolveSoundCloudTrack(track, lowQuality, refresh)
        }

        // 3. Direct YouTube / YouTube Music track carrying an explicit 11-char videoId
        if (track.videoId.isNotEmpty()) {
            return try {
                val m = YouTubeMatch(
                    videoId = track.videoId,
                    title = track.name,
                    channel = track.artistLine,
                    durationSec = track.durationMs / 1000,
                    score = 100.0,
                    manual = false,
                    thumbnailUrl = track.album.images.firstOrNull()?.url
                        ?: "https://i.ytimg.com/vi/${track.videoId}/hqdefault.jpg",
                    sourceId = if (track.isRegularYouTube) MusicSourceId.YOUTUBE.code else MusicSourceId.YTMUSIC.code,
                )
                ResolvedTrack(m, stream(track.videoId, lowQuality, bypassCache = refresh))
            } catch (e: CancellationException) {
                throw e
            } catch (primaryErr: Exception) {
                // Direct videoId failed (e.g. age-gated/geo-blocked Topic track or HTTP 403).
                // Automatically try an alternative upload on YouTube (skipping broken videoId)
                // and other enabled fallback sources (Local / SoundCloud) before failing.
                if (primaryErr !is RateLimitException) {
                    runCatching { resolveBySearch(track, lowQuality, skipId = track.videoId) }
                        .onSuccess { return it }
                }
                val enabled = settings.enabledSources
                if (MusicSourceId.LOCAL in enabled) {
                    val localBest = runCatching {
                        sourceRegistry?.get(MusicSourceId.LOCAL)
                            ?.findVariants(track, limit = 1)
                            ?.firstOrNull { it.score >= 85.0 }
                    }.getOrNull()
                    if (localBest != null) {
                        return ResolvedTrack(
                            match = YouTubeMatch(
                                videoId = localBest.mediaId,
                                title = localBest.title,
                                channel = localBest.subtitle,
                                durationSec = localBest.durationSec,
                                score = localBest.score,
                                manual = false,
                                thumbnailUrl = localBest.thumbnailUrl,
                                sourceId = MusicSourceId.LOCAL.code,
                            ),
                            stream = AudioStreamInfo(
                                url = localBest.mediaId,
                                mimeType = "audio/*",
                                codec = "local",
                                source = "local",
                                fetchedAtMs = System.currentTimeMillis(),
                            ),
                        )
                    }
                }
                if (settings.altSoundCloudEnabled || MusicSourceId.SOUNDCLOUD in enabled) {
                    runCatching {
                        soundCloud.resolveFallbackForTrack(
                            track = track,
                            matcher = matcher,
                            allowPreviews = settings.soundCloudAllowPreviews,
                        )
                    }.getOrNull()?.let { return it }
                }
                throw primaryErr
            }
        }

        // 4. Priority-ordered cross-source resolution for metadata-only tracks (e.g. Spotify)
        val priorityOrder = sourceRegistry?.orderedEnabledSources()
            ?.map { it.id }
            ?.filter { it.supportsStreamFallback }
            ?: listOf(MusicSourceId.YTMUSIC, MusicSourceId.YOUTUBE, MusicSourceId.SOUNDCLOUD)

        var triedYouTube = false
        var lastError: Exception? = null
        for (srcId in priorityOrder) {
            try {
                when (srcId) {
                    MusicSourceId.LOCAL -> {
                        val localBest = sourceRegistry?.get(MusicSourceId.LOCAL)
                            ?.findVariants(track, limit = 1)
                            ?.firstOrNull { it.score >= 85.0 }
                        if (localBest != null) {
                            return ResolvedTrack(
                                match = YouTubeMatch(
                                    videoId = localBest.mediaId,
                                    title = localBest.title,
                                    channel = localBest.subtitle,
                                    durationSec = localBest.durationSec,
                                    score = localBest.score,
                                    manual = false,
                                    thumbnailUrl = localBest.thumbnailUrl,
                                    sourceId = MusicSourceId.LOCAL.code,
                                ),
                                stream = AudioStreamInfo(
                                    url = localBest.mediaId,
                                    mimeType = "audio/*",
                                    codec = "local",
                                    source = "local",
                                    fetchedAtMs = System.currentTimeMillis(),
                                ),
                            )
                        }
                    }
                    MusicSourceId.SOUNDCLOUD -> {
                        if (settings.altSoundCloudEnabled || MusicSourceId.SOUNDCLOUD in settings.enabledSources) {
                            soundCloud.resolveFallbackForTrack(
                                track = track,
                                matcher = matcher,
                                allowPreviews = settings.soundCloudAllowPreviews,
                            )?.let { return it }
                        }
                    }
                    MusicSourceId.YTMUSIC, MusicSourceId.YOUTUBE -> {
                        if (!triedYouTube) {
                            triedYouTube = true
                            val cached = cachedMatch(track.id)
                            return if (refresh && cached != null && cached.sourceId != MusicSourceId.SOUNDCLOUD.code && cached.sourceId != MusicSourceId.LOCAL.code) {
                                ResolvedTrack(cached, stream(cached.videoId, lowQuality, bypassCache = true))
                            } else {
                                resolve(track, lowQuality)
                            }
                        }
                    }
                    else -> {}
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }

        // Last-resort SoundCloud fallback if enabled even when SoundCloud standalone catalog is toggled off
        if (settings.altSoundCloudEnabled && MusicSourceId.SOUNDCLOUD !in priorityOrder) {
            soundCloud.resolveFallbackForTrack(
                track = track,
                matcher = matcher,
                allowPreviews = settings.soundCloudAllowPreviews,
            )?.let { return it }
        }
        throw lastError ?: NoMatchError("No playable stream found for '${track.name}'")
    }

    private suspend fun resolveSoundCloudTrack(
        track: Track,
        lowQuality: Boolean,
        refresh: Boolean,
    ): ResolvedTrack {
        val settings = settingsRepo.settings.value
        val cacheKey = "${track.id}|sc|${if (settings.soundCloudAllowPreviews) "p" else "f"}"
        val now = System.currentTimeMillis()
        if (!refresh) {
            synchronized(lock) {
                val cachedStream = streams[cacheKey]
                if (cachedStream != null && cachedStream.expiresAtMs > now) {
                    val m = YouTubeMatch(
                        videoId = track.id,
                        title = track.name,
                        channel = track.artistLine,
                        durationSec = track.durationMs / 1000,
                        score = 100.0,
                        manual = false,
                        thumbnailUrl = track.album.images.firstOrNull()?.url.orEmpty(),
                    )
                    return ResolvedTrack(m, cachedStream)
                }
            }
        }

        when (val result = soundCloud.resolveDirectStream(track, allowPreviews = settings.soundCloudAllowPreviews)) {
            is SoundCloudStreamResult.Playable -> {
                synchronized(lock) {
                    if (streams.size > 256) streams.clear()
                    streams[cacheKey] = result.resolved.stream
                }
                return result.resolved
            }
            is SoundCloudStreamResult.Unavailable -> {
                if (settings.soundCloudUnavailableMode == SoundCloudUnavailableMode.FALLBACK_YOUTUBE) {
                    runCatching { resolveBySearch(track, lowQuality, skipId = "") }
                        .onSuccess { return it }
                }
                throw TrackUnavailableException(result.reason, result.message)
            }
        }
    }

    suspend fun resolve(track: Track, lowQuality: Boolean): ResolvedTrack {
        if (SoundCloudParser.isTrackId(track.id)) {
            return resolveSoundCloudTrack(track, lowQuality, refresh = false)
        }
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
                    if (alt.score < 35.0) break
                    if (alt.video.videoId != skipId) add(alt)
                }
            }
        } else if (settings.altSourceMode != AltSourceMode.OFF) {
            val searchText = "${track.artists.firstOrNull()?.name.orEmpty()} ${track.name}".trim()
            val altItems = altSource.search(searchText, settings.altSourceMode, settings.altSourceCustomUrl, 15)
            matcher.rank(query, altItems).filter { it.video.videoId != skipId && it.score >= 35.0 }.take(4)
        } else {
            emptyList()
        }
        val finalOrdered = if (ordered.isNotEmpty()) {
            ordered
        } else if (System.currentTimeMillis() >= youtubeLimitedUntilMs) {
            // Relaxed fallback query for transliterated / Cyrillic / album-reupload titles
            val relaxed = runCatching { matcher.find(query, maxSearchResults = 15, minimumScore = 25.0) }.getOrNull()
            if (relaxed != null) {
                (listOf(relaxed.best) + relaxed.alternatives)
                    .filter { it.video.videoId != skipId && it.score >= 25.0 }
                    .take(3)
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
        if (finalOrdered.isEmpty()) throw NoMatchError("No YouTube match for '${track.name}'")

        var lastErr: Exception? = null
        for ((idx, candidate) in finalOrdered.withIndex()) {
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

    suspend fun variantCandidates(
        track: Track,
        manualQuery: String = "",
        filterSource: MusicSourceId? = null,
        includeAllPickable: Boolean = true,
    ): List<PlaybackVariant> {
        val reg = sourceRegistry
        if (reg != null) {
            return reg.searchVariants(
                track = track,
                manualQuery = manualQuery,
                filterSource = filterSource,
                perSourceLimit = 10,
                includeAllPickable = includeAllPickable,
            )
        }
        val fallbackList = if (manualQuery.isBlank()) candidates(track) else searchCandidates(track, manualQuery)
        return fallbackList.map { m ->
            PlaybackVariant(
                sourceId = m.sourceId,
                mediaId = m.videoId,
                title = m.title,
                subtitle = m.channel,
                durationSec = m.durationSec,
                score = m.score,
                thumbnailUrl = m.thumbnailUrl,
            )
        }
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
