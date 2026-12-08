package app.shadetube.android.soundcloud

import app.shadetube.android.model.Album
import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.Artist
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Track
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale

enum class SoundCloudAvailability {
    FULL,
    PREVIEW_ONLY,
    GEO_BLOCKED,
    UNAVAILABLE,
}

enum class SoundCloudUnavailableReason {
    GEO_BLOCKED,
    PREVIEW_ONLY,
    DELETED_OR_PRIVATE,
    NO_STREAM,
    NETWORK_ERROR,
}

data class SoundCloudTranscoding(
    val url: String,
    val protocol: String,
    val mimeType: String,
    val codec: String,
    val snipped: Boolean,
    val quality: String,
)

data class SoundCloudUserMeta(
    val artist: Artist,
    val followers: Long = 0L,
    val verified: Boolean = false,
    val bio: String = "",
    val banner: List<ImageRef> = emptyList(),
    val permalinkUrl: String = "",
)

data class SoundCloudCollection(
    val id: String,
    val numericId: Long,
    val isAlbum: Boolean,
    val playlist: Playlist,
    val album: Album,
    val tracks: List<Track>,
    val missingTrackIds: List<Long>,
    val orderedTrackIds: List<Long>,
)

/**
 * Pure, JVM-testable parser and URI codec for SoundCloud v2 API entities,
 * artwork variants, stream transcodings, and track availability policies.
 */
object SoundCloudParser {
    const val TRACK_PREFIX = "sc:track:"
    const val ARTIST_PREFIX = "sc:artist:"
    const val PLAYLIST_PREFIX = "sc:playlist:"
    const val ALBUM_PREFIX = "sc:album:"
    const val SOURCE_TAG = "soundcloud"

    private val json = Json { ignoreUnknownKeys = true }

    fun trackId(numericId: Long): String = "$TRACK_PREFIX$numericId"
    fun artistId(numericId: Long): String = "$ARTIST_PREFIX$numericId"
    fun playlistId(numericId: Long): String = "$PLAYLIST_PREFIX$numericId"
    fun albumId(numericId: Long): String = "$ALBUM_PREFIX$numericId"

    fun isSoundCloudId(id: String): Boolean =
        id.startsWith(TRACK_PREFIX) ||
            id.startsWith(ARTIST_PREFIX) ||
            id.startsWith(PLAYLIST_PREFIX) ||
            id.startsWith(ALBUM_PREFIX)

    fun isTrackId(id: String): Boolean = id.startsWith(TRACK_PREFIX)
    fun isArtistId(id: String): Boolean = id.startsWith(ARTIST_PREFIX)
    fun isPlaylistId(id: String): Boolean = id.startsWith(PLAYLIST_PREFIX)
    fun isAlbumId(id: String): Boolean = id.startsWith(ALBUM_PREFIX)

    fun extractNumericId(uriOrRaw: String): Long? {
        val raw = uriOrRaw.trim()
        val stripped = when {
            raw.startsWith(TRACK_PREFIX) -> raw.removePrefix(TRACK_PREFIX)
            raw.startsWith(ARTIST_PREFIX) -> raw.removePrefix(ARTIST_PREFIX)
            raw.startsWith(PLAYLIST_PREFIX) -> raw.removePrefix(PLAYLIST_PREFIX)
            raw.startsWith(ALBUM_PREFIX) -> raw.removePrefix(ALBUM_PREFIX)
            else -> raw
        }
        return stripped.toLongOrNull()?.takeIf { it > 0L }
    }

    /**
     * Expands SoundCloud `-large.jpg` artwork/avatar URLs into responsive sizes
     * (`500x500`, `300x300`, `100x100`) for crisp display on QHD+ screens.
     */
    fun artworkImages(primaryUrl: String?, fallbackUrl: String? = null): List<ImageRef> {
        val raw = primaryUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: return emptyList()
        val normalized = if (raw.startsWith("http://")) "https://${raw.removePrefix("http://")}" else raw
        if ("-large." in normalized) {
            return listOf(
                ImageRef(normalized.replace("-large.", "-t500x500."), width = 500, height = 500),
                ImageRef(normalized.replace("-large.", "-t300x300."), width = 300, height = 300),
                ImageRef(normalized, width = 100, height = 100),
            )
        }
        return listOf(ImageRef(normalized, width = 500, height = 500))
    }

    fun parseTranscodings(obj: JsonObject): List<SoundCloudTranscoding> {
        val arr = (obj["media"] as? JsonObject)?.get("transcodings") as? JsonArray ?: return emptyList()
        val out = mutableListOf<SoundCloudTranscoding>()
        for (el in arr) {
            val t = el as? JsonObject ?: continue
            val url = t.str("url")
            if (url.isEmpty()) continue
            val format = t["format"] as? JsonObject ?: continue
            val protocol = format.str("protocol").lowercase(Locale.ROOT)
            val mime = format.str("mime_type").lowercase(Locale.ROOT)
            val snipped = t.bool("snipped") == true
            val quality = t.str("quality").lowercase(Locale.ROOT)
            val codec = when {
                "mpeg" in mime || "mp3" in mime -> "mp3"
                "opus" in mime || "ogg" in mime -> "opus"
                "mp4" in mime || "aac" in mime -> "aac"
                else -> "mp3"
            }
            out.add(SoundCloudTranscoding(url, protocol, mime, codec, snipped, quality))
        }
        return out
    }

    /**
     * Picks the best progressive audio transcoding (playable natively by Media3 ExoPlayer & cache).
     * Prefers full non-snipped streams; falls back to snipped (30s Go+ preview) only when [allowSnipped] is true.
     */
    fun pickBestProgressiveTranscoding(obj: JsonObject, allowSnipped: Boolean): SoundCloudTranscoding? {
        val all = parseTranscodings(obj).filter { it.protocol == "progressive" }
        if (all.isEmpty()) return null
        val full = all.filter { !it.snipped }
        val pool = if (full.isNotEmpty()) full else if (allowSnipped) all else emptyList()
        if (pool.isEmpty()) return null
        return pool.firstOrNull { it.quality == "hq" && it.codec == "aac" }
            ?: pool.firstOrNull { it.codec == "mp3" }
            ?: pool.firstOrNull { it.codec == "aac" }
            ?: pool.firstOrNull()
    }

    /**
     * Classifies track availability from SoundCloud v2 `policy`, `state`, `streamable`, and transcodings.
     */
    fun evaluateAvailability(obj: JsonObject): SoundCloudAvailability {
        val policy = obj.str("policy").uppercase(Locale.ROOT)
        val state = obj.str("state").lowercase(Locale.ROOT)
        val streamable = obj.bool("streamable")
        val transcodings = parseTranscodings(obj)
        val progressive = transcodings.filter { it.protocol == "progressive" }

        if (policy == "BLOCK" || state == "blocked") {
            return SoundCloudAvailability.GEO_BLOCKED
        }
        if (state.isNotEmpty() && state != "finished") {
            return SoundCloudAvailability.UNAVAILABLE
        }
        if (streamable == false && progressive.isEmpty()) {
            return SoundCloudAvailability.GEO_BLOCKED
        }
        val hasFullProgressive = progressive.any { !it.snipped }
        val hasSnippedProgressive = progressive.any { it.snipped }
        return when {
            hasFullProgressive && policy != "BLOCK" -> SoundCloudAvailability.FULL
            policy == "SNIP" || hasSnippedProgressive -> SoundCloudAvailability.PREVIEW_ONLY
            policy == "MONETIZE" -> SoundCloudAvailability.PREVIEW_ONLY
            transcodings.isEmpty() -> SoundCloudAvailability.UNAVAILABLE
            else -> SoundCloudAvailability.UNAVAILABLE
        }
    }

    fun parseTrack(obj: JsonObject, albumContext: AlbumRef? = null): Track? {
        val idNum = obj.long("id")
        val title = obj.str("title").trim()
        if (idNum <= 0L || title.isEmpty()) return null

        val user = obj["user"] as? JsonObject
        val userId = user?.long("id") ?: 0L
        val username = user?.str("username")?.trim().orEmpty()
            .ifEmpty { user?.str("full_name")?.trim().orEmpty() }
            .ifEmpty { "SoundCloud Artist" }
        val artistRef = ArtistRef(
            id = if (userId > 0L) artistId(userId) else "",
            name = username,
        )

        val images = artworkImages(
            primaryUrl = obj.str("artwork_url"),
            fallbackUrl = user?.str("avatar_url"),
        )
        val pubMeta = obj["publisher_metadata"] as? JsonObject
        val explicit = pubMeta?.bool("explicit") == true
        val albumTitle = pubMeta?.str("album_title")?.trim().orEmpty()
        val albumRef = albumContext ?: AlbumRef(
            id = "",
            name = albumTitle.ifEmpty { obj.str("genre").trim() },
            images = images,
        )

        val availability = evaluateAvailability(obj)
        val fullDuration = obj.int("full_duration")
        val streamDuration = obj.int("duration")
        val durationMs = when {
            availability == SoundCloudAvailability.PREVIEW_ONLY && streamDuration > 0 -> streamDuration
            fullDuration > 0 -> fullDuration
            else -> streamDuration
        }
        val isPreview = availability == SoundCloudAvailability.PREVIEW_ONLY
        val playable = availability == SoundCloudAvailability.FULL || availability == SoundCloudAvailability.PREVIEW_ONLY
        val note = when (availability) {
            SoundCloudAvailability.FULL -> ""
            SoundCloudAvailability.PREVIEW_ONLY -> "preview_only"
            SoundCloudAvailability.GEO_BLOCKED -> "geo_blocked"
            SoundCloudAvailability.UNAVAILABLE -> "unavailable"
        }

        val genre = buildList {
            obj.str("genre").trim().takeIf { it.isNotEmpty() }?.let(::add)
            obj.str("tag_list").trim().takeIf { it.isNotEmpty() }?.let { tags ->
                tags.split(' ').filter { it.length in 2..24 }.take(3).forEach(::add)
            }
        }.distinct().joinToString(", ")

        return Track(
            id = trackId(idNum),
            name = title,
            artists = listOf(artistRef),
            album = if (albumRef.images.isEmpty()) albumRef.copy(images = images) else albumRef,
            durationMs = durationMs,
            explicit = explicit,
            playable = playable,
            source = SOURCE_TAG,
            genre = genre,
            isPreview = isPreview,
            availabilityNote = note,
        )
    }

    fun parseUser(obj: JsonObject): SoundCloudUserMeta? {
        val idNum = obj.long("id")
        if (idNum <= 0L) return null
        val name = obj.str("username").trim()
            .ifEmpty { obj.str("full_name").trim() }
            .ifEmpty { obj.str("permalink").trim() }
        if (name.isEmpty()) return null

        val images = artworkImages(obj.str("avatar_url"))
        val visuals = (obj["visuals"] as? JsonObject)?.get("visuals") as? JsonArray
        val bannerUrl = visuals?.firstOrNull()?.let { (it as? JsonObject)?.str("visual_url") }.orEmpty()
        val banner = if (bannerUrl.isNotEmpty()) listOf(ImageRef(bannerUrl, width = 1240, height = 260)) else emptyList()

        return SoundCloudUserMeta(
            artist = Artist(
                id = artistId(idNum),
                name = name,
                images = images,
                listenCount = obj.long("followers_count"),
            ),
            followers = obj.long("followers_count"),
            verified = obj.bool("verified") == true,
            bio = obj.str("description").trim(),
            banner = banner,
            permalinkUrl = obj.str("permalink_url"),
        )
    }

    fun parseCollection(obj: JsonObject): SoundCloudCollection? {
        val idNum = obj.long("id")
        val title = obj.str("title").trim()
        if (idNum <= 0L || title.isEmpty()) return null

        val isAlbum = obj.bool("is_album") == true ||
            obj.str("set_type").lowercase(Locale.ROOT) in setOf("album", "ep", "single")
        val uri = if (isAlbum) albumId(idNum) else playlistId(idNum)

        val user = obj["user"] as? JsonObject
        val userId = user?.long("id") ?: 0L
        val ownerName = user?.str("username")?.trim().orEmpty().ifEmpty { "SoundCloud" }
        val ownerRef = ArtistRef(id = if (userId > 0L) artistId(userId) else "", name = ownerName)

        val rawTracks = obj["tracks"] as? JsonArray
        var fallbackTrackArt: String? = null
        val hydrated = mutableListOf<Track>()
        val missingIds = mutableListOf<Long>()
        val orderedIds = mutableListOf<Long>()

        val albumCtx = AlbumRef(
            id = if (isAlbum) uri else "",
            name = title,
            images = artworkImages(obj.str("artwork_url"), user?.str("avatar_url")),
        )

        if (rawTracks != null) {
            for (el in rawTracks) {
                val tObj = el as? JsonObject ?: continue
                val tid = tObj.long("id")
                if (tid <= 0L) continue
                orderedIds.add(tid)
                val parsed = parseTrack(tObj, albumContext = if (isAlbum) albumCtx else null)
                if (parsed != null) {
                    if (fallbackTrackArt == null) {
                        fallbackTrackArt = tObj.str("artwork_url").takeIf { it.isNotEmpty() }
                    }
                    hydrated.add(parsed)
                } else {
                    missingIds.add(tid)
                }
            }
        }

        val images = artworkImages(
            primaryUrl = obj.str("artwork_url").takeIf { it.isNotEmpty() } ?: fallbackTrackArt,
            fallbackUrl = user?.str("avatar_url"),
        )
        val totalTracks = obj.int("track_count").takeIf { it > 0 } ?: maxOf(orderedIds.size, hydrated.size)
        val durationMs = obj.long("duration").takeIf { it > 0L }
            ?: hydrated.sumOf { it.durationMs.toLong() }
        val releaseDate = obj.str("release_date").ifEmpty { obj.str("display_date") }.take(10)
        val setTypeLabel = when (obj.str("set_type").lowercase(Locale.ROOT)) {
            "ep" -> "EP"
            "single" -> "Single"
            "compilation" -> "Compilation"
            else -> if (isAlbum) "Album" else "Playlist"
        }

        val playlist = Playlist(
            id = uri,
            name = title,
            description = obj.str("description").trim(),
            images = images,
            ownerId = ownerRef.id,
            ownerName = ownerName,
            totalTracks = totalTracks,
            countKnown = totalTracks > 0,
            owned = false,
            editable = false,
            durationMs = durationMs,
        )
        val album = Album(
            id = uri,
            name = title,
            artists = listOf(ownerRef),
            images = images,
            primaryType = setTypeLabel,
            releaseDate = releaseDate,
            label = obj.str("label_name").ifEmpty { "SoundCloud" },
            totalTracks = totalTracks,
            tracks = hydrated,
        )
        return SoundCloudCollection(
            id = uri,
            numericId = idNum,
            isAlbum = isAlbum,
            playlist = playlist,
            album = album,
            tracks = hydrated,
            missingTrackIds = missingIds,
            orderedTrackIds = orderedIds,
        )
    }

    fun parseTracksCollectionJson(body: String): List<Track> {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val arr = when (root) {
            is JsonArray -> root
            is JsonObject -> root["collection"] as? JsonArray
            else -> null
        } ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            // Charts wrap tracks in { "track": { ... }, "score": ... }
            val inner = (obj["track"] as? JsonObject) ?: obj
            parseTrack(inner)
        }
    }

    fun parseUsersCollectionJson(body: String): List<Artist> {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
        val arr = root["collection"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { (it as? JsonObject)?.let(::parseUser)?.artist }
    }

    fun parseCollectionsJson(body: String): List<SoundCloudCollection> {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
        val arr = root["collection"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { (it as? JsonObject)?.let(::parseCollection) }
    }

    fun buildSearchResults(
        tracks: List<Track>,
        artists: List<Artist>,
        playlists: List<Playlist>,
        albums: List<Album>,
    ): SearchResults {
        val top = when {
            tracks.isNotEmpty() -> "track"
            artists.isNotEmpty() -> "artist"
            playlists.isNotEmpty() -> "playlist"
            albums.isNotEmpty() -> "album"
            else -> ""
        }
        return SearchResults(
            topResult = top,
            tracks = tracks,
            albums = albums,
            artists = artists,
            playlists = playlists,
        )
    }

    internal fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    internal fun JsonObject.int(key: String): Int =
        (this[key] as? JsonPrimitive)?.intOrNull ?: 0

    internal fun JsonObject.long(key: String): Long =
        (this[key] as? JsonPrimitive)?.longOrNull ?: 0L

    internal fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
