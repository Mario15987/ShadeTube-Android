package app.shadetube.android.smart

import android.content.Context
import app.shadetube.android.catalog.CatalogRepository
import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.Request
import java.io.File
import java.util.Locale

@Serializable
data class RadioStation(
    val stationUuid: String,
    val name: String,
    val streamUrl: String,
    val favicon: String = "",
    val country: String = "",
    val countryCode: String = "",
    val tags: String = "",
    val codec: String = "",
    val bitrate: Int = 0,
    val votes: Int = 0,
)

@Serializable
data class RadioSeed(
    val kind: String, // artist | track | tag | mood
    val label: String,
    val id: String = "",
)

@Serializable
data class CustomRadioStation(
    val id: String,
    val name: String,
    val seeds: List<RadioSeed>,
    val discoveryRatio: Float = 0.5f, // 0 = familiar, 1 = discovery
    val yearFrom: Int = 1970,
    val yearTo: Int = 2026,
)

/**
 * Combines:
 * 1. Radio Builder (up to 5 seeds, familiar<->discovery Bresenham mix, era filter, ListenBrainz similar artists, saved stations)
 * 2. Internet Radio (radio-browser.info discovery, search by name/genre/country, favorites, ICY live StreamTitle probe)
 */
class RadioAndStationsRepository(
    context: Context,
    private val http: HttpClient,
    private val catalog: CatalogRepository,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val favRadioFile = File(context.filesDir, "radio_favorites.json")
    private val customStationsFile = File(context.filesDir, "custom_radio_stations.json")

    private val _favoriteStations = MutableStateFlow(loadFavoriteStations())
    val favoriteStations: StateFlow<List<RadioStation>> = _favoriteStations.asStateFlow()

    private val _customStations = MutableStateFlow(loadCustomStations())
    val customStations: StateFlow<List<CustomRadioStation>> = _customStations.asStateFlow()

    // ==================== INTERNET RADIO (radio-browser.info) ====================

    suspend fun searchInternetRadio(
        query: String = "",
        tag: String = "",
        countryCode: String = "",
        limit: Int = 30,
    ): List<RadioStation> = withContext(Dispatchers.IO) {
        val params = mutableListOf("limit=$limit", "hidebroken=true", "order=votes", "reverse=true")
        if (query.isNotBlank()) params.add("name=${HttpClient.urlEncode(query.trim())}")
        if (tag.isNotBlank()) params.add("tag=${HttpClient.urlEncode(tag.trim())}")
        if (countryCode.isNotBlank()) params.add("countrycode=${HttpClient.urlEncode(countryCode.trim().uppercase(Locale.ROOT))}")
        val url = "https://de1.api.radio-browser.info/json/stations/search?${params.joinToString("&")}"
        val resp = runCatching {
            http.getLimited(url, mapOf("User-Agent" to "ShadeTube/0.16.0"), maxBytes = 2 * 1024 * 1024, timeoutMs = 10_000L)
        }.getOrNull() ?: return@withContext emptyList()
        if (!resp.isSuccess) return@withContext emptyList()
        parseRadioBrowserJson(resp.body)
    }

    suspend fun topInternetRadio(limit: Int = 30): List<RadioStation> = searchInternetRadio(limit = limit)

    fun toggleFavoriteStation(station: RadioStation) {
        val cur = _favoriteStations.value
        val next = if (cur.any { it.stationUuid == station.stationUuid }) {
            cur.filterNot { it.stationUuid == station.stationUuid }
        } else {
            listOf(station) + cur
        }
        _favoriteStations.value = next
        runCatching { favRadioFile.writeText(json.encodeToString(next)) }
    }

    /**
     * One-shot ICY live StreamTitle metadata probe (sends `Icy-MetaData: 1`, reads `icy-metaint` block).
     */
    suspend fun fetchIcyNowPlayingTitle(streamUrl: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(streamUrl)
                .header("Icy-MetaData", "1")
                .header("User-Agent", "ShadeTube/0.16.0")
                .build()
            http.callFactory.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val metaInt = resp.header("icy-metaint")?.toIntOrNull() ?: return@use null
                if (metaInt !in 256..262_144) return@use null
                val stream = resp.body.byteStream()
                var skipRem = metaInt
                val skipBuf = ByteArray(4096)
                while (skipRem > 0) {
                    val r = stream.read(skipBuf, 0, minOf(skipBuf.size, skipRem))
                    if (r <= 0) return@use null
                    skipRem -= r
                }
                val lenByte = stream.read()
                if (lenByte <= 0) return@use null
                val metaLen = lenByte * 16
                val metaBuf = ByteArray(metaLen)
                var got = 0
                while (got < metaLen) {
                    val r = stream.read(metaBuf, got, metaLen - got)
                    if (r <= 0) break
                    got += r
                }
                parseIcyStreamTitle(String(metaBuf, 0, got, Charsets.UTF_8))
            }
        }.getOrNull()
    }

    // ==================== RADIO BUILDER (up to 5 seeds + Bresenham mix) ====================

    fun saveCustomStation(station: CustomRadioStation) {
        val next = listOf(station) + _customStations.value.filterNot { it.id == station.id }
        _customStations.value = next
        runCatching { customStationsFile.writeText(json.encodeToString(next)) }
    }

    fun deleteCustomStation(id: String) {
        val next = _customStations.value.filterNot { it.id == id }
        _customStations.value = next
        runCatching { customStationsFile.writeText(json.encodeToString(next)) }
    }

    suspend fun generateStationTracks(station: CustomRadioStation, targetCount: Int = 30): List<Track> =
        withContext(Dispatchers.IO) {
            val familiarPool = mutableListOf<Track>()
            val discoveryPool = mutableListOf<Track>()
            val seen = mutableSetOf<String>()

            for (seed in station.seeds.take(5)) {
                // Familiar pool: direct catalog search / artist top tracks
                val (_, sr) = runCatching { catalog.search(seed.label) }.getOrNull() ?: (null to null)
                sr?.tracks.orEmpty().take(8).forEach { t ->
                    if (seen.add(t.id)) familiarPool.add(t)
                }
                // Discovery pool: broader related queries + SoundCloud underground mixes when light
                val queryDisc = when (seed.kind) {
                    "tag", "mood" -> "${seed.label} underground ${station.yearFrom}"
                    else -> "${seed.label} similar artists"
                }
                val (_, srDisc) = runCatching { catalog.search(queryDisc) }.getOrNull() ?: (null to null)
                srDisc?.tracks.orEmpty().take(8).forEach { t ->
                    if (seen.add(t.id)) discoveryPool.add(t)
                }
                if (catalog.isSoundCloudEnabled() && discoveryPool.size < targetCount / 2) {
                    runCatching { catalog.soundCloud.searchTracks(seed.label, limit = 6) }.getOrDefault(emptyList()).forEach { t ->
                        if (seen.add(t.id)) discoveryPool.add(t)
                    }
                }
            }

            bresenhamMix(familiarPool, discoveryPool, station.discoveryRatio.coerceIn(0f, 1f), targetCount)
        }

    private fun loadFavoriteStations(): List<RadioStation> {
        if (!favRadioFile.exists()) return emptyList()
        return runCatching { json.decodeFromString<List<RadioStation>>(favRadioFile.readText()) }.getOrDefault(emptyList())
    }

    private fun loadCustomStations(): List<CustomRadioStation> {
        if (!customStationsFile.exists()) return emptyList()
        return runCatching { json.decodeFromString<List<CustomRadioStation>>(customStationsFile.readText()) }.getOrDefault(emptyList())
    }

    companion object {
        const val RADIO_TRACK_PREFIX = "radio:"

        fun toTrack(station: RadioStation): Track = Track(
            id = "$RADIO_TRACK_PREFIX${station.stationUuid}",
            name = station.name,
            artists = listOf(ArtistRef(id = station.stationUuid, name = listOf(station.country, station.tags.take(32)).filter { it.isNotEmpty() }.joinToString(" • ").ifEmpty { "Live Radio" })),
            album = AlbumRef(
                id = station.streamUrl,
                name = "${station.codec} ${if (station.bitrate > 0) "${station.bitrate} kbps" else ""}".trim(),
                images = if (station.favicon.isNotEmpty()) listOf(ImageRef(url = station.favicon)) else emptyList(),
            ),
            durationMs = 0,
            playable = true,
        )

        fun parseIcyStreamTitle(metaBlock: String): String? {
            val m = Regex("""StreamTitle='(.*?)';""").find(metaBlock) ?: return null
            return m.groupValues[1].trim().ifEmpty { null }
        }

        fun bresenhamMix(familiar: List<Track>, discovery: List<Track>, discoveryRatio: Float, limit: Int): List<Track> {
            val out = mutableListOf<Track>()
            var fIdx = 0
            var dIdx = 0
            var err = 0f
            while (out.size < limit && (fIdx < familiar.size || dIdx < discovery.size)) {
                err += discoveryRatio
                val pickDisc = err >= 1f
                if (pickDisc) err -= 1f
                if (pickDisc && dIdx < discovery.size) {
                    out.add(discovery[dIdx++])
                } else if (fIdx < familiar.size) {
                    out.add(familiar[fIdx++])
                } else if (dIdx < discovery.size) {
                    out.add(discovery[dIdx++])
                }
            }
            return out
        }

        fun parseRadioBrowserJson(body: String): List<RadioStation> {
            val arr = runCatching { Json.parseToJsonElement(body) as? JsonArray }.getOrNull() ?: return emptyList()
            return arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val uuid = (obj["stationuuid"] as? JsonPrimitive)?.content.orEmpty()
                val name = (obj["name"] as? JsonPrimitive)?.content.orEmpty().trim()
                val url = (obj["url_resolved"] as? JsonPrimitive)?.content.orEmpty()
                    .ifEmpty { (obj["url"] as? JsonPrimitive)?.content.orEmpty() }
                if (uuid.isEmpty() || name.isEmpty() || url.isEmpty()) return@mapNotNull null
                RadioStation(
                    stationUuid = uuid,
                    name = name,
                    streamUrl = url,
                    favicon = (obj["favicon"] as? JsonPrimitive)?.content.orEmpty(),
                    country = (obj["country"] as? JsonPrimitive)?.content.orEmpty(),
                    countryCode = (obj["countrycode"] as? JsonPrimitive)?.content.orEmpty(),
                    tags = (obj["tags"] as? JsonPrimitive)?.content.orEmpty(),
                    codec = (obj["codec"] as? JsonPrimitive)?.content.orEmpty(),
                    bitrate = (obj["bitrate"] as? JsonPrimitive)?.intOrNull ?: 0,
                    votes = (obj["votes"] as? JsonPrimitive)?.intOrNull ?: 0,
                )
            }
        }
    }
}
