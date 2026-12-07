package app.shadetube.android.youtube

import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.util.Locale
import kotlin.math.abs

/**
 * Port of upstream src/youtube/SoundCloud.cpp: anonymous SoundCloud last-resort audio
 * fallback with 12h client_id scraping, strict duration (±3s) & TrackMatcher (>=70)
 * verification, and 16-byte MP3 Range probing.
 */
class SoundCloudClient(
    private val http: HttpClient,
    private val altSource: AltSourceClient,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val clientIdMutex = Mutex()
    private var cachedClientId: String = ""
    private var clientIdFetchedAtMs: Long = 0L

    suspend fun resolve(track: Track, matcher: TrackMatcher): ResolvedTrack? {
        val cid = getClientId(forceRefresh = false).ifEmpty { return null }
        val result = searchAndPick(track, matcher, cid)
        if (result != null) return result
        return null
    }

    private suspend fun searchAndPick(track: Track, matcher: TrackMatcher, initialCid: String): ResolvedTrack? {
        var cid = initialCid
        val query = "${track.artists.firstOrNull()?.name.orEmpty()} ${track.name}".trim()
        val enc = HttpClient.urlEncode(query)
        var resp = http.getLimited(
            "https://api-v2.soundcloud.com/search/tracks?q=$enc&limit=20&client_id=$cid",
            headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json"),
            maxBytes = 2 * 1024 * 1024,
            timeoutMs = 8_000L,
        )
        if (resp.statusCode == 401 || resp.statusCode == 403) {
            cid = getClientId(forceRefresh = true).ifEmpty { return null }
            resp = http.getLimited(
                "https://api-v2.soundcloud.com/search/tracks?q=$enc&limit=20&client_id=$cid",
                headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json"),
                maxBytes = 2 * 1024 * 1024,
                timeoutMs = 8_000L,
            )
        }
        if (!resp.isSuccess) return null

        val root = runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull() ?: return null
        val collection = root["collection"] as? JsonArray ?: return null

        val candidates = mutableListOf<Pair<JsonObject, VideoSearchItem>>()
        for (el in collection) {
            val o = el as? JsonObject ?: continue
            if (o.str("policy").uppercase(Locale.ROOT) != "ALLOW") continue
            val durMs = o.int("duration")
            if (track.durationMs > 0 && abs(durMs - track.durationMs) > 3_000) continue
            val progressive = findProgressiveMp3Transcoding(o) ?: continue
            val title = o.str("title")
            val user = (o["user"] as? JsonObject)?.str("username").orEmpty()
            val id = o.str("id").ifEmpty { o.int("id").toString() }
            candidates.add(
                o to VideoSearchItem(
                    videoId = "sc:$id",
                    title = title,
                    channelTitle = user,
                    durationSec = durMs / 1000,
                    thumbnailUrl = o.str("artwork_url"),
                ),
            )
            // Keep progressive URL attached in object
            progressive.hashCode()
        }
        if (candidates.isEmpty()) return null

        val trackQuery = TrackQuery(
            title = track.name,
            artists = track.artists.map { it.name },
            durationMs = track.durationMs.takeIf { it > 0 },
            album = track.album.name,
        )
        val ranked = matcher.rank(trackQuery, candidates.map { it.second })
        val byVid = candidates.associate { it.second.videoId to it.first }

        for (cand in ranked) {
            if (cand.score < 70.0) break
            val obj = byVid[cand.video.videoId] ?: continue
            val transcodingUrl = findProgressiveMp3Transcoding(obj) ?: continue
            val auth = obj.str("track_authorization")
            val sep = if ('?' in transcodingUrl) '&' else '?'
            val resolveUrl = buildString {
                append(transcodingUrl).append(sep).append("client_id=").append(cid)
                if (auth.isNotEmpty()) append("&track_authorization=").append(HttpClient.urlEncode(auth))
            }
            val r = try {
                http.getLimited(resolveUrl, mapOf("User-Agent" to USER_AGENT), maxBytes = 64 * 1024, timeoutMs = 8_000L)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                continue
            }
            if (!r.isSuccess) continue
            val streamUrl = runCatching { json.parseToJsonElement(r.body).jsonObject.str("url") }.getOrDefault("")
            if (streamUrl.isEmpty()) continue
            val len = altSource.probeStream(streamUrl, "mp3")
            if (len < 0L) continue

            val now = System.currentTimeMillis()
            return ResolvedTrack(
                match = YouTubeMatch(
                    videoId = "",
                    title = cand.video.title,
                    channel = cand.video.channelTitle,
                    durationSec = cand.video.durationSec ?: 0,
                    score = cand.score,
                    manual = false,
                    thumbnailUrl = cand.video.thumbnailUrl,
                ),
                stream = AudioStreamInfo(
                    url = streamUrl,
                    contentLength = len,
                    mimeType = "audio/mpeg",
                    codec = "mp3",
                    bitrateKbps = 128,
                    itag = 0,
                    expiresAtMs = now + 30 * 60_000L,
                    source = "soundcloud",
                    fetchedAtMs = now,
                ),
            )
        }
        return null
    }

    private fun findProgressiveMp3Transcoding(obj: JsonObject): String? {
        val arr = (obj["media"] as? JsonObject)?.get("transcodings") as? JsonArray ?: return null
        for (el in arr) {
            val t = el as? JsonObject ?: continue
            val format = t["format"] as? JsonObject ?: continue
            val protocol = format.str("protocol")
            val mime = format.str("mime_type")
            val snipped = (t["snipped"] as? JsonPrimitive)?.content == "true"
            if (!snipped && protocol == "progressive" && "mpeg" in mime) {
                return t.str("url").takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private suspend fun getClientId(forceRefresh: Boolean): String = clientIdMutex.withLock {
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedClientId.isNotEmpty() && now - clientIdFetchedAtMs < CLIENT_ID_TTL_MS) {
            return@withLock cachedClientId
        }
        try {
            val page = http.getLimited("https://soundcloud.com/", mapOf("User-Agent" to USER_AGENT), maxBytes = 1 shl 20, timeoutMs = 8_000L)
            if (!page.isSuccess) return@withLock cachedClientId
            val scripts = SCRIPT_REGEX.findAll(page.body).map { it.value }.toList().asReversed()
            for (scriptUrl in scripts.take(10)) {
                val js = runCatching {
                    http.getLimited(scriptUrl, mapOf("User-Agent" to USER_AGENT), maxBytes = 2 shl 20, timeoutMs = 8_000L)
                }.getOrNull() ?: continue
                if (!js.isSuccess) continue
                val m = CLIENT_ID_REGEX.find(js.body)
                if (m != null) {
                    cachedClientId = m.groupValues[1]
                    clientIdFetchedAtMs = now
                    return@withLock cachedClientId
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        cachedClientId
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    private fun JsonObject.int(key: String): Int =
        (this[key] as? JsonPrimitive)?.intOrNull ?: 0

    companion object {
        private const val CLIENT_ID_TTL_MS = 12L * 3600L * 1000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        private val SCRIPT_REGEX = Regex("""https://a-v2\.sndcdn\.com/assets/[^"'\s]+\.js""")
        private val CLIENT_ID_REGEX = Regex("""client_id\s*[:=]\s*["']([A-Za-z0-9]{32})["']""")
    }
}
