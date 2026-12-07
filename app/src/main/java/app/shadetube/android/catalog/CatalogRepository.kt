package app.shadetube.android.catalog

import app.shadetube.android.core.CatalogPreference
import app.shadetube.android.core.LinkParser
import app.shadetube.android.core.ParsedLink
import app.shadetube.android.core.SettingsRepository
import app.shadetube.android.model.Album
import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.MoodSection
import app.shadetube.android.model.Page
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.PublicUserProfile
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import app.shadetube.android.musicbrainz.MusicBrainzClient
import app.shadetube.android.spotify.SpotifySession
import app.shadetube.android.youtube.InnerTubeClient
import app.shadetube.android.ytmusic.YtMusicClient
import app.shadetube.android.ytmusic.YtMusicParser
import app.shadetube.android.ytmusic.YtmPlaylistPage

enum class ActiveCatalogSource { SPOTIFY, YTMUSIC }

sealed interface ResolvedLinkTarget {
    data class OpenPlaylist(val uri: String) : ResolvedLinkTarget
    data class OpenAlbum(val uri: String) : ResolvedLinkTarget
    data class OpenArtist(val uri: String) : ResolvedLinkTarget
    data class OpenUserProfile(val username: String) : ResolvedLinkTarget
    data class PlayTrack(val track: Track) : ResolvedLinkTarget
    data class OpenSearch(val query: String) : ResolvedLinkTarget
    data class HandleShadeTubeLink(val rawUri: String) : ResolvedLinkTarget
}

class CatalogRepository(
    private val settingsRepository: SettingsRepository,
    private val spotifySession: SpotifySession,
    val ytMusic: YtMusicClient,
    private val innerTube: InnerTubeClient,
    val musicBrainz: MusicBrainzClient,
) {
    private val ytmPlaylistPages = HashMap<String, YtmPlaylistPage>()

    fun activeSource(): ActiveCatalogSource {
        val pref = settingsRepository.settings.value.catalogPreference
        return if (pref == CatalogPreference.AUTO && spotifySession.isSignedIn) {
            ActiveCatalogSource.SPOTIFY
        } else {
            ActiveCatalogSource.YTMUSIC
        }
    }

    suspend fun home(): Pair<ActiveCatalogSource, List<Shelf>> {
        val source = activeSource()
        val shelves = if (source == ActiveCatalogSource.SPOTIFY) {
            spotifySession.api.home()
        } else {
            ytMusic.home()
        }
        return source to shelves
    }

    suspend fun search(query: String): Pair<ActiveCatalogSource, SearchResults> {
        val source = activeSource()
        val res = if (source == ActiveCatalogSource.SPOTIFY) {
            spotifySession.api.search(query)
        } else {
            ytMusic.search(query)
        }
        return source to res
    }

    suspend fun moodsAndGenres(): List<MoodSection> = ytMusic.moodsAndGenres()

    suspend fun moodShelves(browseId: String, params: String): List<Shelf> =
        ytMusic.moodShelves(browseId, params)

    suspend fun charts(countryCode: String): List<Shelf> = ytMusic.charts(countryCode)

    suspend fun playlistTracks(uri: String, offset: Int = 0, limit: Int = 100): Pair<Page<Track>, Playlist> {
        return if (uri.startsWith(YtMusicParser.PLAYLIST_PREFIX)) {
            if (offset == 0) {
                val page = ytMusic.playlist(uri)
                synchronized(ytmPlaylistPages) { ytmPlaylistPages[uri] = page }
                Page(
                    items = page.tracks,
                    offset = 0,
                    total = if (page.playlist.countKnown) page.playlist.totalTracks else page.tracks.size,
                    nextOffset = page.tracks.size,
                    hasMore = page.continuation.isNotEmpty(),
                ) to page.playlist
            } else {
                val prev = synchronized(ytmPlaylistPages) { ytmPlaylistPages[uri] }
                if (prev == null || prev.continuation.isEmpty()) {
                    Page<Track>(emptyList(), offset, offset, offset, false) to Playlist(uri, "")
                } else {
                    val more = ytMusic.playlistMore(prev)
                    synchronized(ytmPlaylistPages) { ytmPlaylistPages[uri] = more }
                    Page(
                        items = more.tracks,
                        offset = offset,
                        total = maxOf(offset + more.tracks.size, more.playlist.totalTracks),
                        nextOffset = offset + more.tracks.size,
                        hasMore = more.continuation.isNotEmpty() && more.tracks.isNotEmpty(),
                    ) to more.playlist
                }
            }
        } else {
            spotifySession.api.playlistTracks(uri, offset, limit)
        }
    }

    suspend fun album(uri: String): Album {
        return if (uri.startsWith(YtMusicParser.ALBUM_PREFIX)) {
            ytMusic.album(uri)
        } else {
            spotifySession.api.album(uri)
        }
    }

    suspend fun artistPage(uri: String): ArtistPageData {
        return if (uri.startsWith(YtMusicParser.ARTIST_PREFIX)) {
            ytMusic.artistPage(uri)
        } else {
            spotifySession.api.artistPage(uri)
        }
    }

    suspend fun publicUserProfile(username: String): PublicUserProfile =
        spotifySession.api.publicUserProfile(username)

    /**
     * Resolves any Spotify, YouTube, YouTube Music, MusicBrainz, or ShadeTube link
     * into a direct navigation or playback action.
     */
    suspend fun resolveLink(parsed: ParsedLink): ResolvedLinkTarget? {
        return when (parsed) {
            is ParsedLink.ShadeTubeJam -> ResolvedLinkTarget.HandleShadeTubeLink(parsed.rawUri)
            is ParsedLink.ShadeTubeBlend -> ResolvedLinkTarget.HandleShadeTubeLink(parsed.rawUri)
            is ParsedLink.SpotifyPlaylist -> ResolvedLinkTarget.OpenPlaylist(parsed.uri)
            is ParsedLink.SpotifyAlbum -> ResolvedLinkTarget.OpenAlbum(parsed.uri)
            is ParsedLink.SpotifyArtist -> ResolvedLinkTarget.OpenArtist(parsed.uri)
            is ParsedLink.SpotifyUser -> ResolvedLinkTarget.OpenUserProfile(parsed.username)
            is ParsedLink.SpotifyShow -> ResolvedLinkTarget.OpenSearch(parsed.uri)
            is ParsedLink.SpotifyTrack -> {
                val t = if (spotifySession.isSignedIn) {
                    runCatching { spotifySession.api.trackById(parsed.uri) }.getOrNull()
                } else null
                if (t != null) ResolvedLinkTarget.PlayTrack(t) else ResolvedLinkTarget.OpenSearch(parsed.uri)
            }
            is ParsedLink.YouTubeVideo -> {
                val details = runCatching { innerTube.getVideoDetails(parsed.videoId) }.getOrNull()
                val track = Track(
                    id = YtMusicParser.trackId(parsed.videoId),
                    name = details?.title?.ifEmpty { "YouTube Video" } ?: "YouTube Video",
                    artists = details?.channelTitle?.takeIf { it.isNotEmpty() }?.let { listOf(ArtistRef("", it)) }
                        ?: emptyList(),
                    album = AlbumRef(
                        images = listOf(
                            ImageRef(details?.thumbnailUrl?.ifEmpty { "https://i.ytimg.com/vi/${parsed.videoId}/hqdefault.jpg" }
                                ?: "https://i.ytimg.com/vi/${parsed.videoId}/hqdefault.jpg"),
                        ),
                    ),
                    durationMs = (details?.durationSec ?: 0) * 1000,
                    videoId = parsed.videoId,
                )
                ResolvedLinkTarget.PlayTrack(track)
            }
            is ParsedLink.YouTubePlaylist -> ResolvedLinkTarget.OpenPlaylist(YtMusicParser.playlistId(parsed.playlistId))
            is ParsedLink.YouTubeAlbum -> ResolvedLinkTarget.OpenAlbum(YtMusicParser.albumId(parsed.browseId))
            is ParsedLink.YouTubeArtist -> ResolvedLinkTarget.OpenArtist(YtMusicParser.artistId(parsed.channelId))
            is ParsedLink.MusicBrainzRecording -> {
                val entity = runCatching { musicBrainz.lookupRecording(parsed.mbid) }.getOrNull() ?: return null
                val spLink = LinkParser.parse(entity.spotifyUri)
                if (spLink is ParsedLink.SpotifyTrack && spotifySession.isSignedIn) {
                    resolveLink(spLink)?.let { return it }
                }
                ResolvedLinkTarget.PlayTrack(musicBrainz.toTrack(entity))
            }
            is ParsedLink.MusicBrainzReleaseGroup -> {
                val entity = runCatching { musicBrainz.lookupReleaseGroup(parsed.mbid) }.getOrNull() ?: return null
                val spLink = LinkParser.parse(entity.spotifyUri)
                if (spLink is ParsedLink.SpotifyAlbum && spotifySession.isSignedIn) {
                    return ResolvedLinkTarget.OpenAlbum(spLink.uri)
                }
                val q = "${entity.artist} ${entity.title}".trim()
                val album = runCatching { search(q).second.albums.firstOrNull() }.getOrNull()
                if (album != null) ResolvedLinkTarget.OpenAlbum(album.id) else ResolvedLinkTarget.OpenSearch(q)
            }
            is ParsedLink.MusicBrainzRelease -> {
                val entity = runCatching { musicBrainz.lookupRelease(parsed.mbid) }.getOrNull() ?: return null
                val spLink = LinkParser.parse(entity.spotifyUri)
                if (spLink is ParsedLink.SpotifyAlbum && spotifySession.isSignedIn) {
                    return ResolvedLinkTarget.OpenAlbum(spLink.uri)
                }
                val q = "${entity.artist} ${entity.title}".trim()
                val album = runCatching { search(q).second.albums.firstOrNull() }.getOrNull()
                if (album != null) ResolvedLinkTarget.OpenAlbum(album.id) else ResolvedLinkTarget.OpenSearch(q)
            }
            is ParsedLink.MusicBrainzArtist -> {
                val entity = runCatching { musicBrainz.lookupArtist(parsed.mbid) }.getOrNull() ?: return null
                val spLink = LinkParser.parse(entity.spotifyUri)
                if (spLink is ParsedLink.SpotifyArtist && spotifySession.isSignedIn) {
                    return ResolvedLinkTarget.OpenArtist(spLink.uri)
                }
                val artist = runCatching { search(entity.title).second.artists.firstOrNull() }.getOrNull()
                if (artist != null) ResolvedLinkTarget.OpenArtist(artist.id) else ResolvedLinkTarget.OpenSearch(entity.title)
            }
        }
    }
}
