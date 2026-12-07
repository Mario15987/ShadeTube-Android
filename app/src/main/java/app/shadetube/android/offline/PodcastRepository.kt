package app.shadetube.android.offline

import android.content.Context
import app.shadetube.android.core.HttpClient
import app.shadetube.android.db.PodcastDao
import app.shadetube.android.db.PodcastEpisodeEntity
import app.shadetube.android.db.PodcastShowEntity
import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

data class PodcastSearchItem(
    val appleId: String,
    val title: String,
    val author: String,
    val feedUrl: String,
    val imageUrl: String,
    val genre: String = "",
)

/**
 * Full Podcast subsystem:
 * - Apple Podcasts search, lookup, and top charts
 * - Custom RSS 2.0 feed parser & subscriber
 * - Spotify Show -> public RSS bridge (matchScore >= 70)
 * - Resumable episode downloads with HTTP Range
 * - Resume position & played threshold (>=95% or last 30s)
 * - Chapters (Podcasting 2.0 JSON + embedded ID3 CHAP / MP4 chpl)
 * - Synced Transcripts (WebVTT, SRT, Pod2.0 JSON, HTML, plain)
 * - Global & per-show VoiceBoost / TrimSilence overrides + saved-time tracking
 */
class PodcastRepository(
    private val context: Context,
    private val http: HttpClient,
    private val podcastDao: PodcastDao,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val downloadsDir = File(context.filesDir, "podcasts").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("podcast_speech_prefs", Context.MODE_PRIVATE)

    val subscribedPodcasts: Flow<List<PodcastShowEntity>> = podcastDao.observeSubscribed(isAudiobook = false)

    private val _episodeDownloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val episodeDownloadProgress: StateFlow<Map<String, Float>> = _episodeDownloadProgress.asStateFlow()

    private val _globalTrimSilence = MutableStateFlow(prefs.getBoolean(KEY_GLOBAL_TRIM, false))
    val globalTrimSilence: StateFlow<Boolean> = _globalTrimSilence.asStateFlow()

    private val _globalVoiceBoost = MutableStateFlow(prefs.getBoolean(KEY_GLOBAL_VOICE, false))
    val globalVoiceBoost: StateFlow<Boolean> = _globalVoiceBoost.asStateFlow()

    fun setGlobalTrimSilence(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GLOBAL_TRIM, enabled).apply()
        _globalTrimSilence.value = enabled
    }

    fun setGlobalVoiceBoost(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GLOBAL_VOICE, enabled).apply()
        _globalVoiceBoost.value = enabled
    }

    suspend fun effectiveSpeechSettings(feedUrl: String): Pair<Boolean, Boolean> = withContext(Dispatchers.IO) {
        val show = podcastDao.getShow(feedUrl)
        val trim = when (show?.trimSilence) {
            1 -> true
            0 -> false
            else -> _globalTrimSilence.value
        }
        val voice = when (show?.voiceBoost) {
            1 -> true
            0 -> false
            else -> _globalVoiceBoost.value
        }
        trim to voice
    }

    suspend fun setShowSpeechOverrides(feedUrl: String, trimSilence: Int, voiceBoost: Int) = withContext(Dispatchers.IO) {
        val show = podcastDao.getShow(feedUrl) ?: return@withContext
        podcastDao.upsertShow(show.copy(trimSilence = trimSilence, voiceBoost = voiceBoost))
    }

    suspend fun addSavedSilenceMs(feedUrl: String, deltaMs: Long) = withContext(Dispatchers.IO) {
        if (deltaMs <= 0L) return@withContext
        val show = podcastDao.getShow(feedUrl) ?: return@withContext
        podcastDao.upsertShow(show.copy(savedSilenceMs = show.savedSilenceMs + deltaMs))
    }

    fun observeEpisodes(feedUrl: String): Flow<List<PodcastEpisodeEntity>> = podcastDao.observeEpisodes(feedUrl)
    suspend fun getShow(feedUrl: String): PodcastShowEntity? = podcastDao.getShow(feedUrl)
    suspend fun getEpisode(episodeId: String): PodcastEpisodeEntity? = podcastDao.getEpisode(episodeId)

    suspend fun searchApplePodcasts(query: String, limit: Int = 25): List<PodcastSearchItem> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext emptyList()
        val url = "https://itunes.apple.com/search?media=podcast&limit=$limit&term=${HttpClient.urlEncode(q)}"
        val resp = runCatching { http.get(url) }.getOrNull() ?: return@withContext emptyList()
        if (!resp.isSuccess) return@withContext emptyList()
        parseAppleSearchResults(resp.body)
    }

    suspend fun topCharts(country: String = "us", limit: Int = 25): List<PodcastSearchItem> = withContext(Dispatchers.IO) {
        val cc = country.lowercase(Locale.ROOT).take(2).ifEmpty { "us" }
        val url = "https://rss.applemarketingtools.com/api/v2/$cc/podcasts/top/$limit/podcasts.json"
        val resp = runCatching { http.get(url) }.getOrNull() ?: return@withContext emptyList()
        if (!resp.isSuccess) return@withContext emptyList()
        val root = runCatching { json.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: return@withContext emptyList()
        val feed = root["feed"] as? JsonObject ?: return@withContext emptyList()
        val results = feed["results"] as? JsonArray ?: return@withContext emptyList()
        results.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.content.orEmpty()
            val name = (obj["name"] as? JsonPrimitive)?.content.orEmpty()
            val artist = (obj["artistName"] as? JsonPrimitive)?.content.orEmpty()
            val art = (obj["artworkUrl100"] as? JsonPrimitive)?.content.orEmpty()
                .replace("100x100", "600x600")
            if (id.isEmpty() || name.isEmpty()) null
            else PodcastSearchItem(appleId = id, title = name, author = artist, feedUrl = "", imageUrl = art)
        }
    }

    suspend fun lookupFeedByAppleId(appleId: String): PodcastSearchItem? = withContext(Dispatchers.IO) {
        val url = "https://itunes.apple.com/lookup?id=${HttpClient.urlEncode(appleId)}"
        val resp = runCatching { http.get(url) }.getOrNull() ?: return@withContext null
        if (!resp.isSuccess) return@withContext null
        parseAppleSearchResults(resp.body).firstOrNull()
    }

    /**
     * Bridges a Spotify Podcast Show name + publisher to its public RSS feed via Apple Podcasts directory.
     */
    suspend fun importSpotifyShowToRss(showName: String, publisher: String = ""): Result<PodcastShowEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val candidates = searchApplePodcasts(if (publisher.isNotBlank()) "$showName $publisher" else showName, limit = 15)
            val best = candidates.map { it to scoreSpotifyShowMatch(showName, publisher, it.title, it.author) }
                .filter { it.first.feedUrl.isNotEmpty() }
                .maxByOrNull { it.second }
            if (best == null || best.second < 70) {
                error("No public RSS feed matched \"$showName\" (Spotify exclusive or unlisted)")
            }
            subscribeFeed(best.first.feedUrl, appleId = best.first.appleId).getOrThrow()
        }
    }

    suspend fun fetchAndCacheFeed(
        feedUrl: String,
        appleId: String = "",
        subscribe: Boolean = false,
        isAudiobook: Boolean = false,
    ): Result<PodcastShowEntity> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanUrl = feedUrl.trim()
            require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) { "Invalid RSS URL" }
            val resp = http.getLimited(cleanUrl, maxBytes = 8 * 1024 * 1024, timeoutMs = 20_000L)
            if (!resp.isSuccess) error("RSS HTTP ${resp.statusCode}")
            val parsed = PodcastParsers.parseRssFeed(resp.body, cleanUrl)
            val prevShow = podcastDao.getShow(cleanUrl)
            val showEntity = PodcastShowEntity(
                feedUrl = cleanUrl,
                title = parsed.title,
                author = parsed.author,
                description = parsed.description,
                imageUrl = parsed.imageUrl.ifEmpty { prevShow?.imageUrl.orEmpty() },
                appleId = appleId.ifEmpty { prevShow?.appleId.orEmpty() },
                isAudiobook = isAudiobook || (prevShow?.isAudiobook == true),
                subscribed = subscribe || (prevShow?.subscribed == true),
                trimSilence = prevShow?.trimSilence ?: -1,
                voiceBoost = prevShow?.voiceBoost ?: -1,
                savedSilenceMs = prevShow?.savedSilenceMs ?: 0L,
                updatedAtSec = System.currentTimeMillis() / 1000L,
            )
            podcastDao.upsertShow(showEntity)

            val entities = parsed.episodes.map { ep ->
                val epId = episodeIdFor(cleanUrl, ep.guid)
                val prevEp = podcastDao.getEpisode(epId)
                PodcastEpisodeEntity(
                    episodeId = epId,
                    feedUrl = cleanUrl,
                    guid = ep.guid,
                    title = ep.title,
                    description = ep.description,
                    audioUrl = ep.audioUrl,
                    imageUrl = ep.imageUrl.ifEmpty { showEntity.imageUrl },
                    publishedAtSec = ep.publishedAtSec,
                    durationMs = if (ep.durationMs > 0) ep.durationMs else (prevEp?.durationMs ?: 0),
                    positionMs = prevEp?.positionMs ?: 0L,
                    played = prevEp?.played ?: false,
                    localFilePath = prevEp?.localFilePath.orEmpty(),
                    chaptersUrl = ep.chaptersUrl,
                    transcriptUrl = ep.transcriptUrl,
                    transcriptType = ep.transcriptType,
                    readerName = prevEp?.readerName.orEmpty(),
                )
            }
            if (entities.isNotEmpty()) {
                podcastDao.upsertEpisodes(entities)
            }
            showEntity
        }
    }

    suspend fun subscribeFeed(feedUrl: String, appleId: String = "", isAudiobook: Boolean = false): Result<PodcastShowEntity> =
        fetchAndCacheFeed(feedUrl, appleId = appleId, subscribe = true, isAudiobook = isAudiobook)

    suspend fun setSubscribed(feedUrl: String, subscribed: Boolean) = withContext(Dispatchers.IO) {
        val show = podcastDao.getShow(feedUrl) ?: return@withContext
        podcastDao.upsertShow(show.copy(subscribed = subscribed))
    }

    suspend fun updatePlaybackPosition(episodeId: String, positionMs: Long, durationMs: Long) = withContext(Dispatchers.IO) {
        val ep = podcastDao.getEpisode(episodeId) ?: return@withContext
        val effectiveDur = if (durationMs > 0L) durationMs else ep.durationMs.toLong()
        val isPlayed = effectiveDur > 0L && (
            positionMs >= (effectiveDur * 95L) / 100L ||
                (effectiveDur > 60_000L && effectiveDur - positionMs <= 30_000L)
            )
        podcastDao.upsertEpisode(
            ep.copy(
                positionMs = if (isPlayed) 0L else positionMs.coerceAtLeast(0L),
                durationMs = if (durationMs > 0L) durationMs.toInt() else ep.durationMs,
                played = ep.played || isPlayed,
            ),
        )
    }

    suspend fun markPlayed(episodeId: String, played: Boolean) = withContext(Dispatchers.IO) {
        val ep = podcastDao.getEpisode(episodeId) ?: return@withContext
        podcastDao.upsertEpisode(ep.copy(played = played, positionMs = if (played) 0L else ep.positionMs))
    }

    /**
     * Resumable HTTP Range episode download.
     */
    suspend fun downloadEpisode(episode: PodcastEpisodeEntity): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val ext = episode.audioUrl.substringBefore('?').substringAfterLast('.', "mp3")
                .lowercase(Locale.ROOT).takeIf { it in setOf("mp3", "m4a", "mp4", "ogg", "opus") } ?: "mp3"
            val dest = File(downloadsDir, "${episode.episodeId}.$ext")
            val part = File(downloadsDir, "${episode.episodeId}.$ext.part")
            val existingLen = if (part.exists()) part.length() else 0L

            _episodeDownloadProgress.update { it + (episode.episodeId to 0.02f) }
            val reqBuilder = Request.Builder().url(episode.audioUrl)
            if (existingLen > 0L) {
                reqBuilder.header("Range", "bytes=$existingLen-")
            }
            http.callFactory.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) error("HTTP ${resp.code}")
                val append = resp.code == 206 && existingLen > 0L
                val body = resp.body
                val contentLen = body.contentLength()
                val totalLen = if (contentLen > 0L) contentLen + (if (append) existingLen else 0L) else -1L

                FileOutputStream(part, append).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(32_768)
                        var downloaded = if (append) existingLen else 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            downloaded += n
                            if (totalLen > 0L) {
                                _episodeDownloadProgress.update {
                                    it + (episode.episodeId to (downloaded.toFloat() / totalLen.toFloat()).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                }
            }
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
            val latest = podcastDao.getEpisode(episode.episodeId) ?: episode
            podcastDao.upsertEpisode(latest.copy(localFilePath = dest.absolutePath))
            _episodeDownloadProgress.update { it - episode.episodeId }
            dest
        }.onFailure {
            _episodeDownloadProgress.update { it - episode.episodeId }
        }
    }

    suspend fun deleteEpisodeDownload(episodeId: String) = withContext(Dispatchers.IO) {
        val ep = podcastDao.getEpisode(episodeId) ?: return@withContext
        if (ep.localFilePath.isNotEmpty()) {
            runCatching { File(ep.localFilePath).delete() }
        }
        podcastDao.upsertEpisode(ep.copy(localFilePath = ""))
    }

    suspend fun loadChapters(episode: PodcastEpisodeEntity): List<ChapterMarker> = withContext(Dispatchers.IO) {
        if (episode.chaptersUrl.isNotEmpty()) {
            val remote = runCatching {
                val r = http.getLimited(episode.chaptersUrl, maxBytes = 1024 * 1024)
                if (r.isSuccess) PodcastParsers.parsePodcast2ChaptersJson(r.body) else emptyList()
            }.getOrDefault(emptyList())
            if (remote.isNotEmpty()) return@withContext remote
        }
        if (episode.localFilePath.isNotEmpty()) {
            val f = File(episode.localFilePath)
            if (f.exists()) {
                val head = runCatching {
                    java.io.RandomAccessFile(f, "r").use { raf ->
                        val len = minOf(f.length(), 512L * 1024L).toInt()
                        ByteArray(len).also { raf.readFully(it) }
                    }
                }.getOrNull()
                if (head != null) return@withContext PodcastParsers.parseEmbeddedChapters(head)
            }
        }
        emptyList()
    }

    suspend fun loadTranscript(episode: PodcastEpisodeEntity): List<TranscriptCue> = withContext(Dispatchers.IO) {
        if (episode.transcriptUrl.isEmpty()) return@withContext emptyList()
        runCatching {
            val resp = http.getLimited(episode.transcriptUrl, maxBytes = 4 * 1024 * 1024)
            if (resp.isSuccess) {
                PodcastParsers.parseTranscript(resp.body, episode.transcriptType.ifEmpty { episode.transcriptUrl })
            } else {
                emptyList()
            }
        }.getOrDefault(emptyList())
    }

    private fun parseAppleSearchResults(body: String): List<PodcastSearchItem> {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
        val arr = root["results"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val feedUrl = (obj["feedUrl"] as? JsonPrimitive)?.content.orEmpty()
            val title = (obj["collectionName"] as? JsonPrimitive)?.content.orEmpty()
            if (title.isEmpty()) return@mapNotNull null
            PodcastSearchItem(
                appleId = (obj["collectionId"] as? JsonPrimitive)?.content.orEmpty(),
                title = title,
                author = (obj["artistName"] as? JsonPrimitive)?.content.orEmpty(),
                feedUrl = feedUrl,
                imageUrl = (obj["artworkUrl600"] as? JsonPrimitive)?.content
                    ?: (obj["artworkUrl100"] as? JsonPrimitive)?.content.orEmpty(),
                genre = (obj["primaryGenreName"] as? JsonPrimitive)?.content.orEmpty(),
            )
        }
    }

    companion object {
        const val PODCAST_TRACK_PREFIX = "podcast:"
        private const val KEY_GLOBAL_TRIM = "global_trim_silence"
        private const val KEY_GLOBAL_VOICE = "global_voice_boost"

        fun episodeIdFor(feedUrl: String, guid: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest("$feedUrl|$guid".toByteArray(Charsets.UTF_8))
            return d.take(10).joinToString("") { "%02x".format(it) }
        }

        fun toTrack(episode: PodcastEpisodeEntity, showTitle: String): Track {
            val imgs = if (episode.imageUrl.isNotEmpty()) listOf(ImageRef(url = episode.imageUrl)) else emptyList()
            val artistLabel = if (episode.readerName.isNotEmpty()) "$showTitle • ${episode.readerName}" else showTitle
            return Track(
                id = "$PODCAST_TRACK_PREFIX${episode.episodeId}",
                name = episode.title,
                artists = listOf(ArtistRef(id = episode.feedUrl, name = artistLabel)),
                album = AlbumRef(id = episode.feedUrl, name = showTitle, images = imgs),
                durationMs = episode.durationMs,
                playable = true,
            )
        }

        fun scoreSpotifyShowMatch(
            spotifyTitle: String,
            spotifyPublisher: String,
            candidateTitle: String,
            candidateAuthor: String,
        ): Int {
            fun tokens(s: String): Set<String> = s.lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
                .split(Regex("\\s+"))
                .filter { it.length >= 2 }
                .toSet()

            val tA = tokens(spotifyTitle)
            val tB = tokens(candidateTitle)
            if (tA.isEmpty() || tB.isEmpty()) return 0
            val titleOverlap = tA.intersect(tB).size.toDouble() / maxOf(tA.size, tB.size).toDouble()
            var score = (titleOverlap * 80.0).toInt()
            if (spotifyTitle.trim().equals(candidateTitle.trim(), ignoreCase = true)) score += 15
            val pA = tokens(spotifyPublisher)
            val pB = tokens(candidateAuthor)
            if (pA.isNotEmpty() && pB.isNotEmpty()) {
                val pubOverlap = pA.intersect(pB).size.toDouble() / maxOf(pA.size, pB.size).toDouble()
                score += (pubOverlap * 20.0).toInt()
            } else if (spotifyPublisher.isBlank()) {
                score += 10
            }
            return score.coerceIn(0, 100)
        }
    }
}
