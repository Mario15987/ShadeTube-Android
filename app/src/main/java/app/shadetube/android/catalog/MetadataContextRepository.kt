package app.shadetube.android.catalog

import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.Track
import app.shadetube.android.musicbrainz.MusicBrainzClient
import app.shadetube.android.spotify.SpotifySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

data class CreditRoleGroup(
    val roleTitle: String,
    val names: List<String>,
)

data class TrackCreditsInfo(
    val groups: List<CreditRoleGroup> = emptyList(),
    val labels: List<String> = emptyList(),
    val source: String = "",
)

data class RelatedSongRef(
    val relation: String, // Sample, Interpolation, Cover, Remix, Live
    val title: String,
    val artist: String,
)

data class SongFactsInfo(
    val description: String = "",
    val releaseDate: String = "",
    val geniusUrl: String = "",
    val relations: List<RelatedSongRef> = emptyList(),
)

data class ArtistConcert(
    val id: String,
    val title: String,
    val venue: String,
    val city: String,
    val dateIso: String,
    val ticketUrl: String = "",
)

data class UpcomingPreRelease(
    val id: String,
    val title: String,
    val artistName: String,
    val imageUrl: String = "",
    val releaseEpochSec: Long,
    val releaseDateLabel: String,
)

/**
 * Track & Artist Context Repository:
 * - Credits (Performers, Writers, Producers, Engineers, Labels) via Spotify + MusicBrainz
 * - About Song / Song Facts (Genius description + MusicBrainz samples/interpolations/covers/remixes)
 * - Artist Concerts & Ticket Links + Announced Upcoming Pre-Releases with live countdowns
 */
class MetadataContextRepository(
    private val http: HttpClient,
    private val spotifySession: SpotifySession,
    private val musicBrainz: MusicBrainzClient,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchTrackCredits(track: Track): TrackCreditsInfo = withContext(Dispatchers.IO) {
        // 1. Try Spotify track credits endpoint if signed in and Spotify URI
        if (spotifySession.isSignedIn && track.id.startsWith("spotify:track:")) {
            val base62 = track.id.removePrefix("spotify:track:")
            val token = spotifySession.api.currentAccessToken()
            if (token.isNotEmpty()) {
                val resp = runCatching {
                    http.getLimited(
                        "https://spclient.wg.spotify.com/track-credits-view/v0/experimental/$base62/credits",
                        headers = mapOf(
                            "Authorization" to "Bearer $token",
                            "app-platform" to "WebPlayer",
                            "Accept" to "application/json",
                        ),
                        maxBytes = 256 * 1024,
                        timeoutMs = 8_000L,
                    )
                }.getOrNull()
                if (resp != null && resp.isSuccess) {
                    val parsed = parseSpotifyCreditsJson(resp.body)
                    if (parsed.groups.isNotEmpty() || parsed.labels.isNotEmpty()) return@withContext parsed
                }
            }
        }

        // 2. Fallback: MusicBrainz recording relations
        fetchMusicBrainzCredits(track)
    }

    private suspend fun fetchMusicBrainzCredits(track: Track): TrackCreditsInfo {
        val artist = track.artists.firstOrNull()?.name.orEmpty()
        val query = "recording:\"${track.name}\" AND artist:\"$artist\""
        val url = "https://musicbrainz.org/ws/2/recording/?query=${HttpClient.urlEncode(query)}&limit=1&fmt=json"
        val resp = runCatching {
            http.getLimited(url, mapOf("User-Agent" to MB_USER_AGENT), maxBytes = 256 * 1024, timeoutMs = 8_000L)
        }.getOrNull() ?: return TrackCreditsInfo()
        if (!resp.isSuccess) return TrackCreditsInfo()
        val root = runCatching { json.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: return TrackCreditsInfo()
        val recId = ((root["recordings"] as? JsonArray)?.firstOrNull() as? JsonObject)
            ?.get("id")?.let { (it as? JsonPrimitive)?.content }.orEmpty()
        if (recId.isEmpty()) return TrackCreditsInfo()

        val relUrl = "https://musicbrainz.org/ws/2/recording/$recId?inc=artist-rels+work-rels+label-rels+recording-rels&fmt=json"
        val relResp = runCatching {
            http.getLimited(relUrl, mapOf("User-Agent" to MB_USER_AGENT), maxBytes = 512 * 1024, timeoutMs = 8_000L)
        }.getOrNull() ?: return TrackCreditsInfo()
        if (!relResp.isSuccess) return TrackCreditsInfo()
        return parseMusicBrainzCreditsJson(relResp.body)
    }

    suspend fun fetchSongFacts(track: Track): SongFactsInfo = withContext(Dispatchers.IO) {
        val artist = track.artists.firstOrNull()?.name.orEmpty()
        var description = ""
        var releaseDate = ""
        var geniusUrl = ""
        val relations = mutableListOf<RelatedSongRef>()

        // 1. Genius multi-search for song story & metadata
        val q = "$artist ${track.name}".trim()
        val gResp = runCatching {
            http.getLimited(
                "https://genius.com/api/search/multi?per_page=3&q=${HttpClient.urlEncode(q)}",
                mapOf("User-Agent" to "ShadeTube/0.16.0"),
                maxBytes = 512 * 1024,
                timeoutMs = 8_000L,
            )
        }.getOrNull()
        if (gResp != null && gResp.isSuccess) {
            val gObj = runCatching { json.parseToJsonElement(gResp.body) as? JsonObject }.getOrNull()
            val sections = (gObj?.get("response") as? JsonObject)?.get("sections") as? JsonArray
            val songHit = sections?.firstOrNull { ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.content == "song" }
                ?.let { ((it as? JsonObject)?.get("hits") as? JsonArray)?.firstOrNull() as? JsonObject }
                ?.get("result") as? JsonObject
            if (songHit != null) {
                geniusUrl = (songHit["url"] as? JsonPrimitive)?.content.orEmpty()
                releaseDate = (songHit["release_date_for_display"] as? JsonPrimitive)?.content.orEmpty()
                val songId = (songHit["id"] as? JsonPrimitive)?.content.orEmpty()
                if (songId.isNotEmpty()) {
                    val dResp = runCatching {
                        http.getLimited(
                            "https://genius.com/api/songs/$songId?text_format=plain",
                            mapOf("User-Agent" to "ShadeTube/0.16.0"),
                            maxBytes = 512 * 1024,
                            timeoutMs = 8_000L,
                        )
                    }.getOrNull()
                    if (dResp != null && dResp.isSuccess) {
                        val songObj = ((runCatching { json.parseToJsonElement(dResp.body) as? JsonObject }.getOrNull()
                            ?.get("response") as? JsonObject)?.get("song") as? JsonObject)
                        val desc = ((songObj?.get("description") as? JsonObject)?.get("plain") as? JsonPrimitive)?.content.orEmpty()
                        if (desc.isNotBlank() && desc != "?") description = desc.trim()
                        val rels = songObj?.get("song_relationships") as? JsonArray
                        rels?.forEach { rEl ->
                            val rObj = rEl as? JsonObject ?: return@forEach
                            val relType = (rObj["type"] as? JsonPrimitive)?.content.orEmpty()
                            val label = when (relType) {
                                "samples" -> "Samples"
                                "sampled_in" -> "Sampled in"
                                "interpolates" -> "Interpolates"
                                "interpolated_by" -> "Interpolated by"
                                "cover_of" -> "Cover of"
                                "covered_by" -> "Covered by"
                                "remix_of" -> "Remix of"
                                "remixed_by" -> "Remixed by"
                                "live_version_of" -> "Live version of"
                                else -> return@forEach
                            }
                            val songsArr = rObj["songs"] as? JsonArray ?: return@forEach
                            songsArr.take(5).forEach { sEl ->
                                val sObj = sEl as? JsonObject ?: return@forEach
                                val t = (sObj["title"] as? JsonPrimitive)?.content.orEmpty()
                                val a = (sObj["artist_names"] as? JsonPrimitive)?.content.orEmpty()
                                if (t.isNotEmpty()) relations.add(RelatedSongRef(label, t, a))
                            }
                        }
                    }
                }
            }
        }

        SongFactsInfo(
            description = description,
            releaseDate = releaseDate,
            geniusUrl = geniusUrl,
            relations = relations,
        )
    }

    suspend fun fetchArtistEventsAndReleases(artistName: String): Pair<List<ArtistConcert>, List<UpcomingPreRelease>> =
        withContext(Dispatchers.IO) {
            val cleanName = artistName.trim()
            if (cleanName.isEmpty()) return@withContext emptyList<ArtistConcert>() to emptyList()
            val concerts = fetchMusicBrainzConcerts(cleanName)
            val preReleases = fetchMusicBrainzUpcomingReleases(cleanName)
            concerts to preReleases
        }

    private suspend fun fetchMusicBrainzConcerts(artistName: String): List<ArtistConcert> {
        val today = LocalDate.now(ZoneOffset.UTC).toString()
        val q = "artist:\"$artistName\" AND begin:[$today TO 2030-01-01]"
        val url = "https://musicbrainz.org/ws/2/event/?query=${HttpClient.urlEncode(q)}&limit=10&fmt=json"
        val resp = runCatching {
            http.getLimited(url, mapOf("User-Agent" to MB_USER_AGENT), maxBytes = 256 * 1024, timeoutMs = 8_000L)
        }.getOrNull() ?: return emptyList()
        if (!resp.isSuccess) return emptyList()
        val root = runCatching { json.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: return emptyList()
        val events = root["events"] as? JsonArray ?: return emptyList()
        return events.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.content.orEmpty()
            val name = (obj["name"] as? JsonPrimitive)?.content.orEmpty()
            val span = obj["life-span"] as? JsonObject
            val date = (span?.get("begin") as? JsonPrimitive)?.content.orEmpty()
            val rels = obj["relations"] as? JsonArray
            val place = rels?.firstOrNull { ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.content == "held at" }
                ?.let { (it as? JsonObject)?.get("place") as? JsonObject }
            val venue = (place?.get("name") as? JsonPrimitive)?.content.orEmpty()
            val city = ((place?.get("area") as? JsonObject)?.get("name") as? JsonPrimitive)?.content.orEmpty()
            if (id.isEmpty() || name.isEmpty()) null
            else ArtistConcert(
                id = id,
                title = name,
                venue = venue.ifEmpty { "Live Venue" },
                city = city,
                dateIso = date,
                ticketUrl = "https://musicbrainz.org/event/$id",
            )
        }
    }

    private suspend fun fetchMusicBrainzUpcomingReleases(artistName: String): List<UpcomingPreRelease> {
        val today = LocalDate.now(ZoneOffset.UTC).toString()
        val q = "artist:\"$artistName\" AND firstreleasedate:[$today TO 2030-01-01]"
        val url = "https://musicbrainz.org/ws/2/release-group/?query=${HttpClient.urlEncode(q)}&limit=6&fmt=json"
        val resp = runCatching {
            http.getLimited(url, mapOf("User-Agent" to MB_USER_AGENT), maxBytes = 256 * 1024, timeoutMs = 8_000L)
        }.getOrNull() ?: return emptyList()
        if (!resp.isSuccess) return emptyList()
        val root = runCatching { json.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: return emptyList()
        val groups = root["release-groups"] as? JsonArray ?: return emptyList()
        return groups.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.content.orEmpty()
            val title = (obj["title"] as? JsonPrimitive)?.content.orEmpty()
            val dateStr = (obj["first-release-date"] as? JsonPrimitive)?.content.orEmpty()
            val epoch = parseIsoDateToEpochSec(dateStr) ?: return@mapNotNull null
            if (epoch <= Instant.now().epochSecond) return@mapNotNull null
            UpcomingPreRelease(
                id = id,
                title = title,
                artistName = artistName,
                imageUrl = "https://coverartarchive.org/release-group/$id/front-250",
                releaseEpochSec = epoch,
                releaseDateLabel = dateStr,
            )
        }.sortedBy { it.releaseEpochSec }
    }

    companion object {
        private const val MB_USER_AGENT = "ShadeTube/0.16.0 (https://github.com/shadesofdeath)"

        fun parseIsoDateToEpochSec(iso: String): Long? {
            return runCatching {
                when (iso.length) {
                    10 -> LocalDate.parse(iso).atStartOfDay(ZoneOffset.UTC).toEpochSecond()
                    7 -> LocalDate.parse("$iso-01").atStartOfDay(ZoneOffset.UTC).toEpochSecond()
                    else -> null
                }
            }.getOrNull()
        }

        fun formatCountdown(releaseEpochSec: Long, nowEpochSec: Long = System.currentTimeMillis() / 1000L): String {
            val rem = (releaseEpochSec - nowEpochSec).coerceAtLeast(0L)
            val days = rem / 86_400L
            val hours = (rem % 86_400L) / 3_600L
            val mins = (rem % 3_600L) / 60L
            return when {
                days > 0 -> "${days}d ${hours}h"
                hours > 0 -> "${hours}h ${mins}m"
                else -> "${mins}m"
            }
        }

        fun parseSpotifyCreditsJson(body: String): TrackCreditsInfo {
            val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return TrackCreditsInfo()
            val groups = mutableListOf<CreditRoleGroup>()
            (root["roleCredits"] as? JsonArray)?.forEach { el ->
                val obj = el as? JsonObject ?: return@forEach
                val title = (obj["roleTitle"] as? JsonPrimitive)?.content.orEmpty()
                val names = (obj["artists"] as? JsonArray)?.mapNotNull { a ->
                    ((a as? JsonObject)?.get("name") as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }
                }.orEmpty()
                if (title.isNotEmpty() && names.isNotEmpty()) groups.add(CreditRoleGroup(title, names))
            }
            val labels = (root["sourceNames"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
            return TrackCreditsInfo(groups = groups, labels = labels, source = "Spotify")
        }

        fun parseMusicBrainzCreditsJson(body: String): TrackCreditsInfo {
            val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return TrackCreditsInfo()
            val rels = root["relations"] as? JsonArray ?: return TrackCreditsInfo()
            val grouped = linkedMapOf<String, MutableSet<String>>()
            val labels = mutableSetOf<String>()
            for (el in rels) {
                val obj = el as? JsonObject ?: continue
                val type = (obj["type"] as? JsonPrimitive)?.content.orEmpty().replaceFirstChar { it.uppercase() }
                val artistName = ((obj["artist"] as? JsonObject)?.get("name") as? JsonPrimitive)?.content.orEmpty()
                val labelName = ((obj["label"] as? JsonObject)?.get("name") as? JsonPrimitive)?.content.orEmpty()
                if (artistName.isNotEmpty() && type.isNotEmpty()) {
                    grouped.getOrPut(type) { linkedSetOf() }.add(artistName)
                }
                if (labelName.isNotEmpty()) labels.add(labelName)
            }
            return TrackCreditsInfo(
                groups = grouped.map { (k, v) -> CreditRoleGroup(k, v.toList()) },
                labels = labels.toList(),
                source = "MusicBrainz",
            )
        }
    }
}
