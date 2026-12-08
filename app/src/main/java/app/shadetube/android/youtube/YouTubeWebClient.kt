package app.shadetube.android.youtube

import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * Standalone regular YouTube (`www.youtube.com`) catalog client using InnerTube WEB API.
 * Kept distinct from YouTube Music (`YtMusicClient`) so users can explicitly browse and search
 * regular YouTube videos, live sets, covers, channels, and playlists.
 */
class YouTubeWebClient(
    private val innerTube: InnerTubeClient,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun home(): List<Shelf> = withContext(Dispatchers.IO) {
        coroutineScope {
            val liveSetsDef = async { searchRaw("live dj set concert full", PARAMS_VIDEOS, 14) }
            val musicVideosDef = async { searchRaw("official music video 2026", PARAMS_VIDEOS, 14) }
            val lofiDef = async { searchRaw("lofi beats study mix", PARAMS_VIDEOS, 14) }
            val playlistsDef = async { searchPlaylistsRaw("best music playlist mix", 12) }

            buildList {
                val musicVideos = musicVideosDef.await()
                if (musicVideos.isNotEmpty()) add(tracksShelf("yt_music_videos", "YouTube Music Videos", "YOUTUBE", musicVideos))
                val liveSets = liveSetsDef.await()
                if (liveSets.isNotEmpty()) add(tracksShelf("yt_live_sets", "Live Sets & Concerts", "YOUTUBE", liveSets))
                val playlists = playlistsDef.await()
                if (playlists.isNotEmpty()) {
                    add(
                        Shelf(
                            id = "yt_playlists",
                            title = "YouTube Playlists",
                            label = "YOUTUBE",
                            items = playlists.map { pl ->
                                CardItem(
                                    kind = CardKind.PLAYLIST,
                                    id = pl.id,
                                    title = pl.name,
                                    subtitle = pl.ownerName,
                                    images = pl.images,
                                )
                            },
                        ),
                    )
                }
                val lofi = lofiDef.await()
                if (lofi.isNotEmpty()) add(tracksShelf("yt_lofi", "Mixes & Study Sessions", "YOUTUBE", lofi))
            }
        }
    }

    suspend fun search(query: String, limit: Int = 20): SearchResults = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext SearchResults()
        coroutineScope {
            val videosDef = async { searchRaw(clean, PARAMS_VIDEOS, limit) }
            val channelsDef = async { searchChannelsRaw(clean, limit.coerceAtMost(12)) }
            val playlistsDef = async { searchPlaylistsRaw(clean, limit.coerceAtMost(12)) }
            YouTubeWebParser.buildSearchResults(
                tracks = videosDef.await(),
                artists = channelsDef.await(),
                playlists = playlistsDef.await(),
            )
        }
    }

    suspend fun searchVideosAsTracks(query: String, limit: Int = 15): List<Track> = withContext(Dispatchers.IO) {
        searchRaw(query.trim(), PARAMS_VIDEOS, limit)
    }

    suspend fun playlist(uri: String): Pair<Playlist, List<Track>> = withContext(Dispatchers.IO) {
        val rawId = YouTubeWebParser.extractPlaylistId(uri)
        val browseId = if (rawId.startsWith("VL")) rawId else "VL$rawId"
        val body = buildJsonObject {
            put("browseId", browseId)
            put("context", webContext())
        }
        val raw = innerTube.postYoutube(BROWSE_ENDPOINT, body.toString())
        YouTubeWebParser.parsePlaylistBrowse(raw, rawId.removePrefix("VL"))
    }

    suspend fun channelPage(uri: String): ArtistPageData = withContext(Dispatchers.IO) {
        val channelId = YouTubeWebParser.extractChannelId(uri)
        coroutineScope {
            val homeDef = async {
                val body = buildJsonObject {
                    put("browseId", channelId)
                    put("context", webContext())
                }
                runCatching { innerTube.postYoutube(BROWSE_ENDPOINT, body.toString()) }.getOrNull()
            }
            val videosDef = async {
                val body = buildJsonObject {
                    put("browseId", channelId)
                    put("params", PARAMS_CHANNEL_VIDEOS)
                    put("context", webContext())
                }
                runCatching { innerTube.postYoutube(BROWSE_ENDPOINT, body.toString()) }.getOrNull()
            }
            val homeRaw = homeDef.await() ?: throw IllegalStateException("YouTube channel unavailable")
            val parsedHome = YouTubeWebParser.parseChannelBrowse(homeRaw, channelId)
            val videosRaw = videosDef.await()
            val channelVideos = if (videosRaw != null) {
                YouTubeWebParser.parseVideoRenderers(videosRaw, maxResults = 30)
            } else {
                emptyList()
            }
            val mergedTracks = (channelVideos + parsedHome.topTracks).distinctBy { it.id }.take(30)
            parsedHome.copy(topTracks = mergedTracks)
        }
    }

    suspend fun relatedVideos(videoIdOrUri: String, limit: Int = 25): List<Track> = withContext(Dispatchers.IO) {
        val vid = YouTubeWebParser.extractVideoId(videoIdOrUri).ifEmpty { videoIdOrUri }
        if (vid.length != 11) return@withContext emptyList()
        val body = buildJsonObject {
            put("videoId", vid)
            put("context", webContext())
        }
        val raw = runCatching { innerTube.postYoutube(NEXT_ENDPOINT, body.toString()) }.getOrNull()
            ?: return@withContext emptyList()
        YouTubeWebParser.parseVideoRenderers(raw, maxResults = limit + 5)
            .filter { it.videoId != vid }
            .take(limit)
    }

    suspend fun resolveHandleChannelId(handleUrl: String): String? = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("url", handleUrl)
            put("context", webContext())
        }
        val raw = runCatching { innerTube.postYoutube(RESOLVE_URL_ENDPOINT, body.toString()) }.getOrNull()
            ?: return@withContext null
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return@withContext null
        val endpoint = root["endpoint"] as? JsonObject ?: return@withContext null
        val browse = endpoint["browseEndpoint"] as? JsonObject ?: return@withContext null
        (browse["browseId"] as? JsonPrimitive)?.content?.takeIf { it.startsWith("UC") }
    }

    private suspend fun searchRaw(query: String, params: String, limit: Int): List<Track> {
        if (query.isEmpty()) return emptyList()
        val body = buildJsonObject {
            put("query", query)
            put("params", params)
            put("context", webContext())
        }
        val raw = runCatching { innerTube.postYoutube(SEARCH_ENDPOINT, body.toString()) }.getOrNull()
            ?: return emptyList()
        return YouTubeWebParser.parseVideoRenderers(raw, maxResults = limit)
    }

    private suspend fun searchChannelsRaw(query: String, limit: Int): List<app.shadetube.android.model.Artist> {
        if (query.isEmpty()) return emptyList()
        val body = buildJsonObject {
            put("query", query)
            put("params", PARAMS_CHANNELS)
            put("context", webContext())
        }
        val raw = runCatching { innerTube.postYoutube(SEARCH_ENDPOINT, body.toString()) }.getOrNull()
            ?: return emptyList()
        return YouTubeWebParser.parseChannelRenderers(raw, maxResults = limit)
    }

    private suspend fun searchPlaylistsRaw(query: String, limit: Int): List<Playlist> {
        if (query.isEmpty()) return emptyList()
        val body = buildJsonObject {
            put("query", query)
            put("params", PARAMS_PLAYLISTS)
            put("context", webContext())
        }
        val raw = runCatching { innerTube.postYoutube(SEARCH_ENDPOINT, body.toString()) }.getOrNull()
            ?: return emptyList()
        return YouTubeWebParser.parsePlaylistRenderers(raw, maxResults = limit)
    }

    private fun webContext(): JsonObject {
        val loc = Locale.getDefault()
        return buildJsonObject {
            put(
                "client",
                buildJsonObject {
                    put("clientName", "WEB")
                    put("clientVersion", "2.20250115.01.00")
                    put("hl", loc.language.ifEmpty { "en" })
                    put("gl", loc.country.ifEmpty { "US" })
                    put("utcOffsetMinutes", 0)
                },
            )
        }
    }

    private fun tracksShelf(id: String, title: String, label: String, tracks: List<Track>): Shelf =
        Shelf(
            id = id,
            title = title,
            label = label,
            items = tracks.map { t ->
                CardItem(
                    kind = CardKind.TRACK,
                    id = t.id,
                    title = t.name,
                    subtitle = t.artistLine,
                    images = t.album.images,
                    track = t,
                    artists = t.artists,
                )
            },
        )

    companion object {
        private const val SEARCH_ENDPOINT = "https://www.youtube.com/youtubei/v1/search"
        private const val BROWSE_ENDPOINT = "https://www.youtube.com/youtubei/v1/browse"
        private const val NEXT_ENDPOINT = "https://www.youtube.com/youtubei/v1/next"
        private const val RESOLVE_URL_ENDPOINT = "https://www.youtube.com/youtubei/v1/navigation/resolve_url"
        private const val PARAMS_VIDEOS = "EgIQAQ%3D%3D"
        private const val PARAMS_CHANNELS = "EgIQAg%3D%3D"
        private const val PARAMS_PLAYLISTS = "EgIQAw%3D%3D"
        private const val PARAMS_CHANNEL_VIDEOS = "EgZ2aWRlb3PyBgQKAjoA"
    }
}
