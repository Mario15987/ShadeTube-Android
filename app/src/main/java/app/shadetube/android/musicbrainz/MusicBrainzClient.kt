package app.shadetube.android.musicbrainz

import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.Track
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

data class MbResolvedEntity(
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationMs: Int = 0,
    val spotifyUri: String = "",
    val mbid: String = "",
)

/**
 * Rate-limited MusicBrainz WS/2 client (1 req/sec polite gap) used for link resolution,
 * credits, song relations, artist genres, countries, and upcoming releases.
 */
class MusicBrainzClient(private val http: HttpClient) {
    private val json = Json { ignoreUnknownKeys = true }
    private val paceMutex = Mutex()
    private var lastRequestMs = 0L

    private suspend fun getJson(pathAndQuery: String): JsonObject? {
        paceMutex.withLock {
            val now = System.currentTimeMillis()
            val wait = 1_050L - (now - lastRequestMs)
            if (wait > 0L) delay(wait)
            lastRequestMs = System.currentTimeMillis()
        }
        val sep = if ('?' in pathAndQuery) '&' else '?'
        val url = "$BASE_URL$pathAndQuery${sep}fmt=json"
        val resp = http.get(
            url,
            mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json",
            ),
        )
        if (!resp.isSuccess) return null
        return runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
    }

    suspend fun lookupRecording(mbid: String): MbResolvedEntity? {
        val obj = getJson("recording/$mbid?inc=artists+releases+url-rels") ?: return null
        val title = obj.str("title")
        if (title.isEmpty()) return null
        val artist = artistCreditText(obj["artist-credit"] as? JsonArray)
        val album = (obj["releases"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonObject)?.str("title") }.orEmpty()
        val length = (obj["length"] as? JsonPrimitive)?.intOrNull ?: 0
        return MbResolvedEntity(
            title = title,
            artist = artist,
            album = album,
            durationMs = length,
            spotifyUri = extractSpotifyUrl(obj["relations"] as? JsonArray),
            mbid = mbid,
        )
    }

    suspend fun lookupReleaseGroup(mbid: String): MbResolvedEntity? {
        val obj = getJson("release-group/$mbid?inc=artists+url-rels") ?: return null
        val title = obj.str("title")
        if (title.isEmpty()) return null
        return MbResolvedEntity(
            title = title,
            artist = artistCreditText(obj["artist-credit"] as? JsonArray),
            spotifyUri = extractSpotifyUrl(obj["relations"] as? JsonArray),
            mbid = mbid,
        )
    }

    suspend fun lookupRelease(mbid: String): MbResolvedEntity? {
        val obj = getJson("release/$mbid?inc=artists+release-groups+url-rels") ?: return null
        val title = obj.str("title")
        if (title.isEmpty()) return null
        return MbResolvedEntity(
            title = title,
            artist = artistCreditText(obj["artist-credit"] as? JsonArray),
            spotifyUri = extractSpotifyUrl(obj["relations"] as? JsonArray),
            mbid = mbid,
        )
    }

    suspend fun lookupArtist(mbid: String): MbResolvedEntity? {
        val obj = getJson("artist/$mbid?inc=url-rels") ?: return null
        val name = obj.str("name")
        if (name.isEmpty()) return null
        return MbResolvedEntity(
            title = name,
            artist = name,
            spotifyUri = extractSpotifyUrl(obj["relations"] as? JsonArray),
            mbid = mbid,
        )
    }

    fun toTrack(entity: MbResolvedEntity): Track = Track(
        id = "mb:recording:${entity.mbid}",
        name = entity.title,
        artists = if (entity.artist.isNotEmpty()) listOf(ArtistRef("", entity.artist)) else emptyList(),
        album = app.shadetube.android.model.AlbumRef(name = entity.album),
        durationMs = entity.durationMs,
    )

    private fun artistCreditText(arr: JsonArray?): String {
        if (arr == null) return ""
        return buildString {
            for (el in arr) {
                val o = el as? JsonObject ?: continue
                append(o.str("name").ifEmpty { (o["artist"] as? JsonObject)?.str("name").orEmpty() })
                append(o.str("joinphrase"))
            }
        }.trim()
    }

    private fun extractSpotifyUrl(rels: JsonArray?): String {
        if (rels == null) return ""
        for (el in rels) {
            val o = el as? JsonObject ?: continue
            val res = (o["url"] as? JsonObject)?.str("resource").orEmpty()
            if (res.contains("open.spotify.com/")) return res
        }
        return ""
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    companion object {
        private const val BASE_URL = "https://musicbrainz.org/ws/2/"
        const val USER_AGENT = "ShadeTube/0.16.0 (https://github.com/shadesofdeath/ShadeTube)"
    }
}
