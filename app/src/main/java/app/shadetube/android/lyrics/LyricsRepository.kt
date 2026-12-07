package app.shadetube.android.lyrics

import android.content.Context
import android.util.Base64
import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.Track
import app.shadetube.android.offline.TagWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.util.Locale
import kotlin.math.abs

enum class LyricsProvider(val id: String, val displayName: String) {
    BETTERLYRICS("betterlyrics", "BetterLyrics (TTML)"),
    APPLE_PAXSENIX("apple", "Apple Music (TTML)"),
    LRCLIB("lrclib", "LRCLIB"),
    SPOTIFY("spotify", "Spotify Lyrics"),
    KUGOU("kugou", "KuGou (KRC)"),
    NETEASE("netease", "NetEase (YRC)"),
}

data class GeniusLyricHit(
    val id: String,
    val title: String,
    val artist: String,
    val imageUrl: String,
    val snippet: String,
    val url: String,
)

/**
 * Multi-provider word/syllable Lyrics Repository:
 * - Priority chain across 6 online providers (BetterLyrics TTML, Apple/Paxsenix TTML, LRCLIB, Spotify, KuGou KRC, NetEase YRC)
 * - Local sidecar .lrc & embedded tags lookup
 * - Variant picker (returns all matching candidates across providers)
 * - Per-track timing offset (±30s), disabled set, and custom Tap-Synchronized lyrics storage
 * - Genius lyric snippet search + Google Translate fallback
 */
class LyricsRepository(
    context: Context,
    private val http: HttpClient,
) {
    private val cacheDir = File(context.cacheDir, "lyrics").apply { mkdirs() }
    private val prefsFile = File(context.filesDir, "lyrics_user_prefs.json")
    private val json = Json { ignoreUnknownKeys = true }
    val translator = LyricsTranslator(http)
    val publisher = LrclibPublisher(http)

    @Volatile
    var spotifyTokenProvider: (suspend () -> String?)? = null

    @Volatile
    var localFilePathProvider: (suspend (String) -> File?)? = null

    @Serializable
    private data class CacheRecord(
        val v: Int = 3,
        val found: Boolean,
        val atSec: Long,
        val lyrics: LyricsData? = null,
    )

    @Serializable
    private data class UserLyricsPrefs(
        val providerOrder: List<String> = LyricsProvider.entries.map { it.id },
        val offsetsMs: Map<String, Int> = emptyMap(),
        val disabledTracks: Set<String> = emptySet(),
        val customLyrics: Map<String, LyricsData> = emptyMap(),
    )

    private val prefsLock = Any()
    private var userPrefs: UserLyricsPrefs = loadPrefs()

    fun getProviderOrder(): List<LyricsProvider> = synchronized(prefsLock) {
        val mapped = userPrefs.providerOrder.mapNotNull { id -> LyricsProvider.entries.firstOrNull { it.id == id } }
        val missing = LyricsProvider.entries.filter { it !in mapped }
        mapped + missing
    }

    fun setProviderOrder(order: List<LyricsProvider>) = synchronized(prefsLock) {
        userPrefs = userPrefs.copy(providerOrder = order.map { it.id })
        savePrefs(userPrefs)
    }

    fun getOffsetMs(trackId: String): Int = synchronized(prefsLock) { userPrefs.offsetsMs[trackId] ?: 0 }

    fun setOffsetMs(trackId: String, offsetMs: Int) = synchronized(prefsLock) {
        val clamped = offsetMs.coerceIn(-30_000, 30_000)
        val next = userPrefs.offsetsMs.toMutableMap()
        if (clamped == 0) next.remove(trackId) else next[trackId] = clamped
        userPrefs = userPrefs.copy(offsetsMs = next)
        savePrefs(userPrefs)
    }

    fun isDisabled(trackId: String): Boolean = synchronized(prefsLock) { trackId in userPrefs.disabledTracks }

    fun setDisabled(trackId: String, disabled: Boolean) = synchronized(prefsLock) {
        val next = userPrefs.disabledTracks.toMutableSet()
        if (disabled) next.add(trackId) else next.remove(trackId)
        userPrefs = userPrefs.copy(disabledTracks = next)
        savePrefs(userPrefs)
    }

    fun saveCustomLyrics(trackId: String, data: LyricsData) = synchronized(prefsLock) {
        val next = userPrefs.customLyrics.toMutableMap()
        next[trackId] = data
        userPrefs = userPrefs.copy(customLyrics = next)
        savePrefs(userPrefs)
        writeCache(cacheFile(trackId), CacheRecord(found = true, atSec = System.currentTimeMillis() / 1000L, lyrics = data))
    }

    suspend fun getLyrics(track: Track, forceRefresh: Boolean = false): LyricsData? = withContext(Dispatchers.IO) {
        val key = track.id.ifEmpty { "${track.artistLine}_${track.name}" }
        if (isDisabled(key)) return@withContext null

        synchronized(prefsLock) { userPrefs.customLyrics[key] }?.let { return@withContext it }

        // Check local .lrc sidecar or embedded lyrics tag if local/downloaded file exists
        localFilePathProvider?.invoke(track.id)?.let { file ->
            readLocalLyrics(file)?.let { return@withContext it }
        }

        val file = cacheFile(key)
        if (!forceRefresh) {
            readCache(file)?.let { rec ->
                if (rec.found) return@withContext rec.lyrics
                if (System.currentTimeMillis() / 1000L - rec.atSec <= NEGATIVE_TTL_SEC) return@withContext null
            }
        }

        var bestUnsynced: LyricsData? = null
        var bestLineSynced: LyricsData? = null

        for (provider in getProviderOrder()) {
            val found = fetchFromProvider(provider, track) ?: continue
            if (found.instrumental || found.wordSynced) {
                writeCache(file, CacheRecord(found = true, atSec = System.currentTimeMillis() / 1000L, lyrics = found))
                return@withContext found
            }
            if (found.synced && bestLineSynced == null) bestLineSynced = found
            if (!found.synced && bestUnsynced == null) bestUnsynced = found
        }

        val winner = bestLineSynced ?: bestUnsynced
        writeCache(file, CacheRecord(found = winner != null, atSec = System.currentTimeMillis() / 1000L, lyrics = winner))
        winner
    }

    /**
     * Fetches candidate lyrics from all enabled providers so the user can pick any variant.
     */
    suspend fun fetchAllVariants(track: Track): List<LyricsData> = withContext(Dispatchers.IO) {
        val out = mutableListOf<LyricsData>()
        for (provider in getProviderOrder()) {
            runCatching { fetchFromProvider(provider, track) }.getOrNull()?.let { data ->
                out.add(
                    data.copy(
                        variantLabel = buildString {
                            append(provider.displayName)
                            if (data.wordSynced) append(" • Karaoke")
                            else if (data.synced) append(" • Synced")
                            else append(" • Plain")
                        },
                    ),
                )
            }
        }
        out
    }

    suspend fun searchByLyricSnippet(query: String): List<GeniusLyricHit> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.length < 3) return@withContext emptyList()
        val url = "https://genius.com/api/search/lyric?per_page=10&q=${HttpClient.urlEncode(q)}"
        val resp = runCatching { http.get(url, headers()) }.getOrNull() ?: return@withContext emptyList()
        if (!resp.isSuccess) return@withContext emptyList()
        parseGeniusLyricSearch(resp.body)
    }

    private fun readLocalLyrics(audioFile: File): LyricsData? {
        val lrcSidecar = File(audioFile.parentFile, "${audioFile.nameWithoutExtension}.lrc")
        if (lrcSidecar.exists() && lrcSidecar.length() in 10L..512_000L) {
            val parsed = runCatching { LrcParser.parseLrc(lrcSidecar.readText()).copy(source = "local") }.getOrNull()
            if (parsed != null && LrcParser.plausible(parsed)) return parsed
        }
        val embedded = TagWriter.readTags(audioFile).lyrics
        if (!embedded.isNullOrBlank()) {
            val parsed = LrcParser.parseLrc(embedded).copy(source = "embedded")
            if (LrcParser.plausible(parsed)) return parsed
        }
        return null
    }

    private suspend fun fetchFromProvider(provider: LyricsProvider, track: Track): LyricsData? {
        return try {
            when (provider) {
                LyricsProvider.BETTERLYRICS -> fetchBetterLyrics(track)
                LyricsProvider.APPLE_PAXSENIX -> fetchApplePaxsenix(track)
                LyricsProvider.LRCLIB -> fetchLrclib(track)
                LyricsProvider.SPOTIFY -> fetchSpotifyColorLyrics(track)
                LyricsProvider.KUGOU -> fetchKuGou(track)
                LyricsProvider.NETEASE -> fetchNetEase(track)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchBetterLyrics(track: Track): LyricsData? {
        val title = track.name
        val artist = track.artists.firstOrNull()?.name.orEmpty()
        val durSec = track.durationMs / 1000
        val url = buildString {
            append("https://lyrics-api.boidu.dev/getLyrics?s=").append(HttpClient.urlEncode(title))
            append("&a=").append(HttpClient.urlEncode(artist))
            if (track.album.name.isNotEmpty()) append("&al=").append(HttpClient.urlEncode(track.album.name))
            if (durSec > 0) append("&d=").append(durSec)
        }
        val resp = http.getLimited(url, headers(), maxBytes = 1024 * 1024, timeoutMs = 8_000L)
        if (!resp.isSuccess) return null
        val obj = runCatching { json.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: return null
        val ttml = (obj["ttml"] as? JsonPrimitive)?.content.orEmpty()
        return if (ttml.isNotEmpty()) LyricsFormatParsers.parseTtml(ttml, "betterlyrics") else null
    }

    private suspend fun fetchApplePaxsenix(track: Track): LyricsData? {
        val q = "${track.artists.firstOrNull()?.name.orEmpty()} ${track.name}".trim()
        val searchUrl = "https://lyrics.paxsenix.org/apple-music/search?q=${HttpClient.urlEncode(q)}"
        val sResp = http.getLimited(searchUrl, headers(), maxBytes = 512 * 1024, timeoutMs = 8_000L)
        if (!sResp.isSuccess) return null
        val arr = runCatching { json.parseToJsonElement(sResp.body) as? JsonArray }.getOrNull() ?: return null
        val best = arr.firstOrNull() as? JsonObject ?: return null
        val id = (best["id"] as? JsonPrimitive)?.content.orEmpty()
        if (id.isEmpty()) return null
        val lResp = http.getLimited("https://lyrics.paxsenix.org/apple-music/lyrics?id=${HttpClient.urlEncode(id)}", headers(), maxBytes = 1024 * 1024, timeoutMs = 8_000L)
        if (!lResp.isSuccess) return null
        val lObj = runCatching { json.parseToJsonElement(lResp.body) as? JsonObject }.getOrNull() ?: return null
        val ttml = (lObj["ttml"] as? JsonPrimitive)?.content
            ?: (lObj["ttmlContent"] as? JsonPrimitive)?.content.orEmpty()
        return if (ttml.isNotEmpty()) LyricsFormatParsers.parseTtml(ttml, "apple") else null
    }

    private suspend fun fetchLrclib(track: Track): LyricsData? {
        val title = track.name
        val artist = track.artists.firstOrNull()?.name.orEmpty()
        val album = track.album.name
        val durationSec = track.durationMs / 1000

        val getUrl = buildString {
            append("https://lrclib.net/api/get?track_name=").append(HttpClient.urlEncode(title))
            append("&artist_name=").append(HttpClient.urlEncode(artist))
            if (album.isNotEmpty()) append("&album_name=").append(HttpClient.urlEncode(album))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        val resp = http.getLimited(getUrl, headers(), maxBytes = 512 * 1024, timeoutMs = 8_000L)
        if (resp.statusCode == 200) {
            val obj = runCatching { json.parseToJsonElement(resp.body) as? JsonObject }.getOrNull()
            obj?.let(::fromLrclibRecord)?.let { return it }
        }

        val searchUrl = buildString {
            append("https://lrclib.net/api/search?track_name=").append(HttpClient.urlEncode(title))
            if (artist.isNotEmpty()) append("&artist_name=").append(HttpClient.urlEncode(artist))
        }
        val sResp = http.getLimited(searchUrl, headers(), maxBytes = 512 * 1024, timeoutMs = 8_000L)
        if (sResp.statusCode == 200) {
            val arr = runCatching { json.parseToJsonElement(sResp.body) as? JsonArray }.getOrNull()
            if (arr != null) return pickFromLrclibSearch(arr, durationSec)
        }
        return null
    }

    private suspend fun fetchSpotifyColorLyrics(track: Track): LyricsData? {
        if (!track.id.startsWith("spotify:track:")) return null
        val token = spotifyTokenProvider?.invoke() ?: return null
        val base62 = track.id.removePrefix("spotify:track:")
        val url = "https://spclient.wg.spotify.com/color-lyrics/v2/track/$base62?format=json&vocalRemoval=false&market=from_token"
        val resp = http.getLimited(
            url,
            headers = mapOf(
                "Authorization" to "Bearer $token",
                "app-platform" to "WebPlayer",
                "Accept" to "application/json",
            ),
            maxBytes = 512 * 1024,
            timeoutMs = 8_000L,
        )
        if (!resp.isSuccess) return null
        return LyricsFormatParsers.parseSpotifyColorLyricsJson(resp.body)
    }

    private suspend fun fetchKuGou(track: Track): LyricsData? {
        val kw = "${track.artists.firstOrNull()?.name.orEmpty()} - ${track.name}".trim()
        val durMs = track.durationMs.coerceAtLeast(1000)
        val searchUrl = "https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=${HttpClient.urlEncode(kw)}&duration=$durMs"
        val sResp = http.getLimited(searchUrl, headers(), maxBytes = 256 * 1024, timeoutMs = 7_000L)
        if (!sResp.isSuccess) return null
        val root = runCatching { json.parseToJsonElement(sResp.body) as? JsonObject }.getOrNull() ?: return null
        val cands = root["candidates"] as? JsonArray ?: return null
        val best = cands.firstOrNull() as? JsonObject ?: return null
        val id = (best["id"] as? JsonPrimitive)?.content.orEmpty()
        val accesskey = (best["accesskey"] as? JsonPrimitive)?.content.orEmpty()
        if (id.isEmpty() || accesskey.isEmpty()) return null

        val dlUrl = "https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$accesskey&fmt=krc&charset=utf8"
        val dlResp = http.getLimited(dlUrl, headers(), maxBytes = 512 * 1024, timeoutMs = 7_000L)
        if (!dlResp.isSuccess) return null
        val dlObj = runCatching { json.parseToJsonElement(dlResp.body) as? JsonObject }.getOrNull() ?: return null
        val contentB64 = (dlObj["content"] as? JsonPrimitive)?.content.orEmpty()
        if (contentB64.isEmpty()) return null
        val rawBytes = runCatching { Base64.decode(contentB64, Base64.DEFAULT) }.getOrNull() ?: return null
        val decoded = LyricsFormatParsers.decryptKrcBytes(rawBytes) ?: return null
        return LyricsFormatParsers.parseKrcText(decoded)
    }

    private suspend fun fetchNetEase(track: Track): LyricsData? {
        val kw = "${track.name} ${track.artists.firstOrNull()?.name.orEmpty()}".trim()
        val sResp = http.postForm(
            url = "https://music.163.com/api/search/get/web",
            formBody = "s=${HttpClient.urlEncode(kw)}&type=1&limit=5",
            headers = mapOf("Referer" to "https://music.163.com/"),
        )
        if (!sResp.isSuccess) return null
        val sObj = runCatching { json.parseToJsonElement(sResp.body) as? JsonObject }.getOrNull() ?: return null
        val songs = (sObj["result"] as? JsonObject)?.get("songs") as? JsonArray ?: return null
        val song = songs.firstOrNull() as? JsonObject ?: return null
        val songId = (song["id"] as? JsonPrimitive)?.content.orEmpty()
        if (songId.isEmpty()) return null

        val lUrl = "https://music.163.com/api/song/lyric/v1?id=$songId&lv=1&yv=1&tv=1"
        val lResp = http.getLimited(lUrl, mapOf("Referer" to "https://music.163.com/"), maxBytes = 512 * 1024, timeoutMs = 7_000L)
        if (!lResp.isSuccess) return null
        val lObj = runCatching { json.parseToJsonElement(lResp.body) as? JsonObject }.getOrNull() ?: return null
        val yrc = ((lObj["yrc"] as? JsonObject)?.get("lyric") as? JsonPrimitive)?.content.orEmpty()
        if (yrc.isNotEmpty()) {
            LyricsFormatParsers.parseYrcText(yrc)?.let { return it }
        }
        val lrc = ((lObj["lrc"] as? JsonObject)?.get("lyric") as? JsonPrimitive)?.content.orEmpty()
        if (lrc.isNotEmpty()) {
            val parsed = LrcParser.parseLrc(lrc).copy(source = "netease")
            if (LrcParser.plausible(parsed)) return parsed
        }
        return null
    }

    private fun fromLrclibRecord(obj: JsonObject): LyricsData? {
        if ((obj["instrumental"] as? JsonPrimitive)?.booleanOrNull == true) {
            return LyricsData(synced = false, instrumental = true, source = "lrclib")
        }
        val synced = (obj["syncedLyrics"] as? JsonPrimitive)?.content.orEmpty().trim()
        if (synced.isNotEmpty()) {
            val l = LrcParser.parseLrc(synced).copy(source = "lrclib")
            if (l.lines.isNotEmpty() && LrcParser.plausible(l)) return l
        }
        val plain = (obj["plainLyrics"] as? JsonPrimitive)?.content.orEmpty().trim()
        if (plain.isNotEmpty()) {
            val l = LrcParser.plainToLyrics(plain).copy(source = "lrclib")
            if (l.lines.isNotEmpty() && LrcParser.plausible(l)) return l
        }
        return null
    }

    private fun pickFromLrclibSearch(results: JsonArray, durationSec: Int): LyricsData? {
        var bestSynced: LyricsData? = null
        var bestOther: LyricsData? = null
        var bestSyncedDiff = Double.MAX_VALUE
        var bestOtherDiff = Double.MAX_VALUE

        for (el in results) {
            val obj = el as? JsonObject ?: continue
            var diff = 0.0
            if (durationSec > 0) {
                val d = (obj["duration"] as? JsonPrimitive)?.doubleOrNull ?: -1.0
                if (d < 0.0) continue
                diff = abs(d - durationSec)
                if (diff > DURATION_TOLERANCE_SEC) continue
            }
            val parsed = fromLrclibRecord(obj) ?: continue
            val hasSynced = (obj["syncedLyrics"] as? JsonPrimitive)?.content.orEmpty().trim().isNotEmpty()
            if (hasSynced && diff < bestSyncedDiff) {
                bestSynced = parsed
                bestSyncedDiff = diff
            } else if (!hasSynced && diff < bestOtherDiff) {
                bestOther = parsed
                bestOtherDiff = diff
            }
        }
        return bestSynced ?: bestOther
    }

    private fun headers() = mapOf(
        "User-Agent" to "ShadeTube/0.16.0 (https://github.com/shadesofdeath)",
        "Accept" to "application/json",
    )

    private fun cacheFile(key: String): File {
        val safe = key.map { c ->
            if (c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' || c == '-' || c == '_') c else '_'
        }.joinToString("")
        return File(cacheDir, "$safe.json")
    }

    private fun readCache(file: File): CacheRecord? {
        if (!file.exists()) return null
        return runCatching {
            val rec = json.decodeFromString<CacheRecord>(file.readText())
            if (rec.v == 3) rec else null
        }.getOrNull()
    }

    private fun writeCache(file: File, rec: CacheRecord) {
        runCatching {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(json.encodeToString(rec))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    private fun loadPrefs(): UserLyricsPrefs {
        if (!prefsFile.exists()) return UserLyricsPrefs()
        return runCatching { json.decodeFromString<UserLyricsPrefs>(prefsFile.readText()) }.getOrDefault(UserLyricsPrefs())
    }

    private fun savePrefs(prefs: UserLyricsPrefs) {
        runCatching {
            val tmp = File(prefsFile.parentFile, "${prefsFile.name}.tmp")
            tmp.writeText(json.encodeToString(prefs))
            if (!tmp.renameTo(prefsFile)) {
                prefsFile.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    companion object {
        private const val NEGATIVE_TTL_SEC = 7 * 24 * 3600L
        private const val DURATION_TOLERANCE_SEC = 5.0

        fun parseGeniusLyricSearch(body: String): List<GeniusLyricHit> {
            val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
            val sections = (root["response"] as? JsonObject)?.get("sections") as? JsonArray ?: return emptyList()
            val out = mutableListOf<GeniusLyricHit>()
            for (sec in sections) {
                val hits = (sec as? JsonObject)?.get("hits") as? JsonArray ?: continue
                for (h in hits) {
                    val hObj = h as? JsonObject ?: continue
                    val res = hObj["result"] as? JsonObject ?: continue
                    val id = (res["id"] as? JsonPrimitive)?.intOrNull?.toString().orEmpty()
                    val title = (res["title"] as? JsonPrimitive)?.content.orEmpty()
                    val artist = (res["artist_names"] as? JsonPrimitive)?.content
                        ?: ((res["primary_artist"] as? JsonObject)?.get("name") as? JsonPrimitive)?.content.orEmpty()
                    val img = (res["song_art_image_thumbnail_url"] as? JsonPrimitive)?.content.orEmpty()
                    val url = (res["url"] as? JsonPrimitive)?.content.orEmpty()
                    val highlights = hObj["highlights"] as? JsonArray
                    val snippet = ((highlights?.firstOrNull() as? JsonObject)?.get("value") as? JsonPrimitive)?.content.orEmpty()
                    if (title.isNotEmpty()) {
                        out.add(GeniusLyricHit(id, title, artist, img, snippet, url))
                    }
                }
            }
            return out
        }
    }
}
