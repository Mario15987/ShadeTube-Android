package app.shadetube.android.youtube

import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.Artist
import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Track
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.util.Locale

/**
 * Pure, JVM-testable parser and URI codec for regular YouTube (`www.youtube.com`) entities,
 * kept completely distinct from YouTube Music (`yt:` / `ytm:`) using the `ytv:` prefix.
 */
object YouTubeWebParser {
    const val TRACK_PREFIX = "ytv:track:"
    const val ARTIST_PREFIX = "ytv:artist:"
    const val PLAYLIST_PREFIX = "ytv:playlist:"
    const val SOURCE_TAG = "youtube"

    private val json = Json { ignoreUnknownKeys = true }

    fun trackId(videoId: String): String = "$TRACK_PREFIX$videoId"
    fun artistId(channelId: String): String = "$ARTIST_PREFIX$channelId"
    fun playlistId(playlistId: String): String = "$PLAYLIST_PREFIX$playlistId"

    fun isYouTubeId(id: String): Boolean =
        id.startsWith(TRACK_PREFIX) ||
            id.startsWith(ARTIST_PREFIX) ||
            id.startsWith(PLAYLIST_PREFIX)

    fun isTrackId(id: String): Boolean = id.startsWith(TRACK_PREFIX)
    fun isArtistId(id: String): Boolean = id.startsWith(ARTIST_PREFIX)
    fun isPlaylistId(id: String): Boolean = id.startsWith(PLAYLIST_PREFIX)

    fun extractVideoId(id: String): String =
        if (id.startsWith(TRACK_PREFIX)) id.removePrefix(TRACK_PREFIX) else ""

    fun extractChannelId(id: String): String =
        if (id.startsWith(ARTIST_PREFIX)) id.removePrefix(ARTIST_PREFIX) else id

    fun extractPlaylistId(id: String): String =
        if (id.startsWith(PLAYLIST_PREFIX)) id.removePrefix(PLAYLIST_PREFIX) else id

    fun toTrack(item: VideoSearchItem): Track {
        val images = buildList {
            if (item.thumbnailUrl.isNotEmpty()) {
                add(ImageRef(normalizeUrl(item.thumbnailUrl), width = 480, height = 360))
            }
            add(ImageRef("https://i.ytimg.com/vi/${item.videoId}/hqdefault.jpg", width = 480, height = 360))
        }.distinctBy { it.url }
        return Track(
            id = trackId(item.videoId),
            name = item.title.ifBlank { "YouTube Video" },
            artists = listOf(
                ArtistRef(
                    id = if (item.channelId.isNotEmpty()) artistId(item.channelId) else "",
                    name = item.channelTitle.ifBlank { "YouTube" },
                ),
            ),
            album = AlbumRef(id = "", name = "YouTube", images = images),
            durationMs = (item.durationSec ?: 0) * 1000,
            playable = true,
            videoId = item.videoId,
            source = SOURCE_TAG,
        )
    }

    fun parseVideoRenderers(rawJson: String, maxResults: Int = 25): List<Track> {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
        val renderers = mutableListOf<JsonObject>()
        collectDescendants(root, "videoRenderer", renderers)
        collectDescendants(root, "compactVideoRenderer", renderers)
        collectDescendants(root, "playlistVideoRenderer", renderers)
        collectDescendants(root, "gridVideoRenderer", renderers)

        val out = mutableListOf<Track>()
        val seen = HashSet<String>()
        for (v in renderers) {
            if (out.size >= maxResults) break
            val vid = v.str("videoId")
            if (vid.length != 11 || !seen.add(vid)) continue
            val title = extractText(v["title"]).trim()
            if (title.isEmpty()) continue
            val bylineRun = v.obj("longBylineText")?.arr("runs")?.firstOrNull()?.obj()
                ?: v.obj("shortBylineText")?.arr("runs")?.firstOrNull()?.obj()
                ?: v.obj("ownerText")?.arr("runs")?.firstOrNull()?.obj()
            val channelName = bylineRun?.str("text")?.trim().orEmpty().ifEmpty { "YouTube" }
            val channelId = bylineRun?.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId").orEmpty()
            val durSec = parseClockSeconds(extractText(v["lengthText"]))
                ?: v.str("lengthSeconds").toIntOrNull()
                ?: 0
            val thumbs = extractThumbnails(v.obj("thumbnail"), vid)
            out.add(
                Track(
                    id = trackId(vid),
                    name = title,
                    artists = listOf(ArtistRef(id = if (channelId.isNotEmpty()) artistId(channelId) else "", name = channelName)),
                    album = AlbumRef(name = "YouTube", images = thumbs),
                    durationMs = durSec * 1000,
                    playable = true,
                    videoId = vid,
                    source = SOURCE_TAG,
                ),
            )
        }
        return out
    }

    fun parseChannelRenderers(rawJson: String, maxResults: Int = 15): List<Artist> {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
        val renderers = mutableListOf<JsonObject>()
        collectDescendants(root, "channelRenderer", renderers)

        val out = mutableListOf<Artist>()
        val seen = HashSet<String>()
        for (ch in renderers) {
            if (out.size >= maxResults) break
            val channelId = ch.str("channelId")
                .ifEmpty { ch.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId").orEmpty() }
            if (channelId.isEmpty() || !seen.add(channelId)) continue
            val name = extractText(ch["title"]).trim()
            if (name.isEmpty()) continue
            val thumbs = extractThumbnails(ch.obj("thumbnail"))
            val subsText = extractText(ch["subscriberCountText"]).ifEmpty { extractText(ch["videoCountText"]) }
            out.add(
                Artist(
                    id = artistId(channelId),
                    name = name,
                    images = thumbs,
                    listenCount = parseAbbreviatedCount(subsText),
                ),
            )
        }
        return out
    }

    fun parsePlaylistRenderers(rawJson: String, maxResults: Int = 15): List<Playlist> {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return emptyList()
        val renderers = mutableListOf<JsonObject>()
        collectDescendants(root, "playlistRenderer", renderers)
        collectDescendants(root, "gridPlaylistRenderer", renderers)

        val out = mutableListOf<Playlist>()
        val seen = HashSet<String>()
        for (pl in renderers) {
            if (out.size >= maxResults) break
            val pid = pl.str("playlistId")
            if (pid.isEmpty() || !seen.add(pid)) continue
            val title = extractText(pl["title"]).trim()
            if (title.isEmpty()) continue
            val ownerRun = pl.obj("longBylineText")?.arr("runs")?.firstOrNull()?.obj()
                ?: pl.obj("shortBylineText")?.arr("runs")?.firstOrNull()?.obj()
            val ownerName = ownerRun?.str("text")?.trim().orEmpty().ifEmpty { "YouTube" }
            val ownerId = ownerRun?.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId").orEmpty()
            val count = pl.str("videoCount").filter { it in '0'..'9' }.toIntOrNull()
                ?: extractText(pl["videoCountText"]).filter { it in '0'..'9' }.toIntOrNull()
                ?: 0
            val thumbObj = pl.arr("thumbnails")?.firstOrNull()?.obj() ?: pl.obj("thumbnail")
            val images = extractThumbnails(thumbObj)
            out.add(
                Playlist(
                    id = playlistId(pid),
                    name = title,
                    images = images,
                    ownerId = if (ownerId.isNotEmpty()) artistId(ownerId) else "",
                    ownerName = ownerName,
                    totalTracks = count,
                    countKnown = count > 0,
                ),
            )
        }

        // Also support newer YouTube lockupViewModel playlist cards
        val lockups = mutableListOf<JsonObject>()
        collectDescendants(root, "lockupViewModel", lockups)
        for (lk in lockups) {
            if (out.size >= maxResults) break
            val contentType = lk.str("contentType").uppercase(Locale.ROOT)
            if (contentType != "LOCKUP_CONTENT_TYPE_PLAYLIST" && contentType != "LOCKUP_CONTENT_TYPE_PODCAST") continue
            val pid = lk.str("contentId")
            if (pid.isEmpty() || !seen.add(pid)) continue
            val meta = lk.obj("metadata")?.obj("lockupMetadataViewModel")
            val title = meta?.obj("title")?.str("content")?.trim().orEmpty()
            if (title.isEmpty()) continue
            val rows = meta?.obj("metadata")?.obj("contentMetadataViewModel")?.arr("metadataRows")
            val ownerName = rows?.firstOrNull()?.obj()?.arr("metadataParts")?.firstOrNull()?.obj()
                ?.obj("text")?.str("content")?.trim().orEmpty().ifEmpty { "YouTube" }
            val thumbSources = lk.obj("contentImage")?.obj("collectionThumbnailViewModel")
                ?.obj("primaryThumbnail")?.obj("thumbnailViewModel")?.obj("image")?.arr("sources")
            val images = thumbSources?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val u = o.str("url")
                if (u.isEmpty()) null else ImageRef(normalizeUrl(u), width = o.int("width"), height = o.int("height"))
            }.orEmpty()
            out.add(
                Playlist(
                    id = playlistId(pid),
                    name = title,
                    images = images,
                    ownerName = ownerName,
                    totalTracks = 0,
                    countKnown = false,
                ),
            )
        }
        return out
    }

    fun parsePlaylistBrowse(rawJson: String, rawPlaylistId: String): Pair<Playlist, List<Track>> {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return Playlist(playlistId(rawPlaylistId), "YouTube Playlist") to emptyList()
        val header = root.obj("header")?.obj("playlistHeaderRenderer")
            ?: root.obj("header")?.obj("pageHeaderRenderer")
        val micro = root.obj("microformat")?.obj("microformatDataRenderer")
        val title = header?.let { extractText(it["title"]).ifEmpty { it.obj("content")?.obj("pageHeaderViewModel")?.obj("title")?.obj("dynamicTextViewModel")?.obj("text")?.str("content").orEmpty() } }
            .orEmpty()
            .ifEmpty { micro?.str("title").orEmpty() }
            .ifEmpty { "YouTube Playlist" }
        val owner = header?.let { extractText(it["ownerText"]) }.orEmpty().ifEmpty { "YouTube" }
        val desc = header?.let { extractText(it["descriptionText"]) }.orEmpty().ifEmpty { micro?.str("description").orEmpty() }
        val tracks = parseVideoRenderers(rawJson, maxResults = 100)
        val headerImages = extractThumbnails(micro?.obj("thumbnail"))
            .ifEmpty { tracks.firstOrNull()?.album?.images.orEmpty() }
        val totalDurationMs = tracks.sumOf { it.durationMs.toLong() }
        val playlist = Playlist(
            id = playlistId(rawPlaylistId),
            name = title,
            description = desc,
            images = headerImages,
            ownerName = owner,
            totalTracks = tracks.size,
            countKnown = true,
            durationMs = totalDurationMs,
        )
        return playlist to tracks
    }

    fun parseChannelBrowse(rawJson: String, rawChannelId: String): ArtistPageData {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
        val meta = root?.obj("metadata")?.obj("channelMetadataRenderer")
        val c4Header = root?.obj("header")?.obj("c4TabbedHeaderRenderer")
        val name = meta?.str("title").orEmpty()
            .ifEmpty { c4Header?.str("title").orEmpty() }
            .ifEmpty { "YouTube Channel" }
        val bio = meta?.str("description").orEmpty()
        val avatar = extractThumbnails(meta?.obj("avatar")).ifEmpty { extractThumbnails(c4Header?.obj("avatar")) }
        val banner = extractThumbnails(c4Header?.obj("banner"))
        val subsText = c4Header?.let { extractText(it["subscriberCountText"]) }.orEmpty()
        val verified = c4Header?.arr("badges")?.any {
            it.obj()?.obj("metadataBadgeRenderer")?.str("style")?.contains("VERIFIED", ignoreCase = true) == true
        } == true

        val videos = if (root != null) parseVideoRenderers(rawJson, maxResults = 30) else emptyList()
        val playlists = if (root != null) parsePlaylistRenderers(rawJson, maxResults = 15) else emptyList()
        val artist = Artist(
            id = artistId(rawChannelId),
            name = name,
            images = avatar,
            listenCount = parseAbbreviatedCount(subsText),
        )
        return ArtistPageData(
            artist = artist,
            banner = banner,
            followers = artist.listenCount,
            verified = verified,
            bio = bio,
            topTracks = videos,
            playlists = playlists,
        )
    }

    fun buildSearchResults(
        tracks: List<Track>,
        artists: List<Artist>,
        playlists: List<Playlist>,
    ): SearchResults {
        val top = when {
            tracks.isNotEmpty() -> "track"
            artists.isNotEmpty() -> "artist"
            playlists.isNotEmpty() -> "playlist"
            else -> ""
        }
        return SearchResults(
            topResult = top,
            tracks = tracks,
            artists = artists,
            playlists = playlists,
        )
    }

    fun parseAbbreviatedCount(text: String): Long {
        val m = Regex("""([\d.,]+)\s*([KMBkmb])?""").find(text) ?: return 0L
        val num = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return 0L
        val mult = when (m.groupValues[2].uppercase(Locale.ROOT)) {
            "K" -> 1_000.0
            "M" -> 1_000_000.0
            "B" -> 1_000_000_000.0
            else -> 1.0
        }
        return (num * mult).toLong().coerceAtLeast(0L)
    }

    private fun extractThumbnails(thumbObj: JsonObject?, fallbackVideoId: String = ""): List<ImageRef> {
        val list = thumbObj?.arr("thumbnails")?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val u = o.str("url")
            if (u.isEmpty()) null else ImageRef(normalizeUrl(u), width = o.int("width"), height = o.int("height"))
        }.orEmpty()
        if (list.isNotEmpty()) return list
        return if (fallbackVideoId.length == 11) {
            listOf(ImageRef("https://i.ytimg.com/vi/$fallbackVideoId/hqdefault.jpg", width = 480, height = 360))
        } else {
            emptyList()
        }
    }

    private fun normalizeUrl(url: String): String =
        if (url.startsWith("//")) "https:$url" else url

    private fun collectDescendants(node: JsonElement, targetKey: String, out: MutableList<JsonObject>, depth: Int = 0) {
        if (depth > 80) return
        when (node) {
            is JsonObject -> {
                for ((k, v) in node) {
                    if (k == targetKey && v is JsonObject) {
                        out.add(v)
                    } else if (v is JsonObject || v is JsonArray) {
                        collectDescendants(v, targetKey, out, depth + 1)
                    }
                }
            }
            is JsonArray -> {
                for (el in node) {
                    if (el is JsonObject || el is JsonArray) {
                        collectDescendants(el, targetKey, out, depth + 1)
                    }
                }
            }
            else -> {}
        }
    }

    private fun extractText(el: JsonElement?): String {
        val obj = el as? JsonObject ?: return (el as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        obj.arr("runs")?.let { runs ->
            return runs.joinToString("") { it.obj()?.str("text").orEmpty() }
        }
        return obj.str("simpleText").ifEmpty { obj.str("content") }
    }

    private fun parseClockSeconds(text: String): Int? {
        val parts = text.trim().split(':').mapNotNull { it.toIntOrNull() }
        if (parts.isEmpty() || parts.size > 3) return null
        var sec = 0
        for (p in parts) sec = sec * 60 + p
        return sec
    }

    private fun JsonElement.obj(): JsonObject? = this as? JsonObject
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
    private fun JsonObject.int(key: String): Int =
        (this[key] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
}
