package app.shadetube.android.catalog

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
import app.shadetube.android.soundcloud.SoundCloudResolvedEntity
import app.shadetube.android.soundcloud.SoundCloudService
import app.shadetube.android.sources.MusicSourceId
import app.shadetube.android.sources.MusicSourceRegistry
import app.shadetube.android.spotify.SpotifySession
import app.shadetube.android.youtube.InnerTubeClient
import app.shadetube.android.youtube.YouTubeWebClient
import app.shadetube.android.youtube.YouTubeWebParser
import app.shadetube.android.ytmusic.YtMusicClient
import app.shadetube.android.ytmusic.YtMusicParser

enum class ActiveCatalogSource {
    SPOTIFY,
    YTMUSIC,
    YOUTUBE,
    SOUNDCLOUD,
    LOCAL;

    fun toSourceId(): MusicSourceId = when (this) {
        SPOTIFY -> MusicSourceId.SPOTIFY
        YTMUSIC -> MusicSourceId.YTMUSIC
        YOUTUBE -> MusicSourceId.YOUTUBE
        SOUNDCLOUD -> MusicSourceId.SOUNDCLOUD
        LOCAL -> MusicSourceId.LOCAL
    }

    companion object {
        fun fromSourceId(id: MusicSourceId): ActiveCatalogSource = when (id) {
            MusicSourceId.SPOTIFY -> SPOTIFY
            MusicSourceId.YTMUSIC -> YTMUSIC
            MusicSourceId.YOUTUBE -> YOUTUBE
            MusicSourceId.SOUNDCLOUD -> SOUNDCLOUD
            MusicSourceId.LOCAL -> LOCAL
        }
    }
}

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
    val youtubeWeb: YouTubeWebClient,
    val musicBrainz: MusicBrainzClient,
    val soundCloud: SoundCloudService,
    val registry: MusicSourceRegistry,
) {
    fun isSoundCloudEnabled(): Boolean = registry.isEnabled(MusicSourceId.SOUNDCLOUD)

    fun isSourceEnabled(id: MusicSourceId): Boolean = registry.isEnabled(id)

    fun activeSource(): ActiveCatalogSource =
        ActiveCatalogSource.fromSourceId(registry.activeCatalogSource())

    suspend fun home(): Pair<ActiveCatalogSource, List<Shelf>> {
        val sourceId = registry.activeCatalogSource()
        val provider = registry.get(sourceId)
            ?: registry.orderedEnabledSources().firstOrNull()
            ?: return ActiveCatalogSource.YTMUSIC to emptyList()
        return ActiveCatalogSource.fromSourceId(provider.id) to provider.home()
    }

    suspend fun search(
        query: String,
        sourceOverride: ActiveCatalogSource? = null,
    ): Pair<ActiveCatalogSource, SearchResults> {
        val requestedId = sourceOverride?.toSourceId()
        val provider = if (requestedId != null) {
            registry.get(requestedId)?.takeIf { registry.isEnabled(it.id) && it.isAvailable() }
                ?: registry.get(registry.activeCatalogSource())
        } else {
            registry.get(registry.activeCatalogSource())
        } ?: registry.orderedEnabledSources().firstOrNull()
            ?: return ActiveCatalogSource.YTMUSIC to SearchResults()
        return ActiveCatalogSource.fromSourceId(provider.id) to provider.search(query)
    }

    suspend fun moodsAndGenres(): List<MoodSection> = ytMusic.moodsAndGenres()

    suspend fun moodShelves(browseId: String, params: String): List<Shelf> =
        ytMusic.moodShelves(browseId, params)

    suspend fun charts(countryCode: String): List<Shelf> = ytMusic.charts(countryCode)

    suspend fun playlistTracks(uri: String, offset: Int = 0, limit: Int = 100): Pair<Page<Track>, Playlist> {
        val owner = registry.ownerForEntity(uri)
            ?: registry.get(MusicSourceId.SPOTIFY)
            ?: throw IllegalStateException("No provider registered for playlist $uri")
        return owner.playlistTracks(uri, offset, limit)
    }

    suspend fun album(uri: String): Album {
        val owner = registry.ownerForEntity(uri)
            ?: registry.get(MusicSourceId.SPOTIFY)
            ?: throw IllegalStateException("No provider registered for album $uri")
        return owner.album(uri)
    }

    suspend fun artistPage(uri: String): ArtistPageData {
        val owner = registry.ownerForEntity(uri)
            ?: registry.get(MusicSourceId.SPOTIFY)
            ?: throw IllegalStateException("No provider registered for artist $uri")
        return owner.artistPage(uri)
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
                val channelArtistId = details?.channelId?.takeIf { it.isNotEmpty() }?.let { cid ->
                    if (parsed.isMusic) YtMusicParser.artistId(cid) else YouTubeWebParser.artistId(cid)
                }.orEmpty()
                val track = Track(
                    id = if (parsed.isMusic) YtMusicParser.trackId(parsed.videoId) else YouTubeWebParser.trackId(parsed.videoId),
                    name = details?.title?.ifEmpty { "YouTube Video" } ?: "YouTube Video",
                    artists = details?.channelTitle?.takeIf { it.isNotEmpty() }?.let { listOf(ArtistRef(channelArtistId, it)) }
                        ?: emptyList(),
                    album = AlbumRef(
                        name = if (parsed.isMusic) "YouTube Music" else "YouTube",
                        images = listOf(
                            ImageRef(details?.thumbnailUrl?.ifEmpty { "https://i.ytimg.com/vi/${parsed.videoId}/hqdefault.jpg" }
                                ?: "https://i.ytimg.com/vi/${parsed.videoId}/hqdefault.jpg"),
                        ),
                    ),
                    durationMs = (details?.durationSec ?: 0) * 1000,
                    videoId = parsed.videoId,
                    source = if (parsed.isMusic) "ytmusic" else "youtube",
                )
                ResolvedLinkTarget.PlayTrack(track)
            }
            is ParsedLink.YouTubePlaylist -> ResolvedLinkTarget.OpenPlaylist(
                if (parsed.isMusic) YtMusicParser.playlistId(parsed.playlistId)
                else YouTubeWebParser.playlistId(parsed.playlistId),
            )
            is ParsedLink.YouTubeAlbum -> ResolvedLinkTarget.OpenAlbum(YtMusicParser.albumId(parsed.browseId))
            is ParsedLink.YouTubeArtist -> ResolvedLinkTarget.OpenArtist(
                if (parsed.isMusic) YtMusicParser.artistId(parsed.channelId)
                else YouTubeWebParser.artistId(parsed.channelId),
            )
            is ParsedLink.YouTubeHandle -> {
                val chId = runCatching { youtubeWeb.resolveHandleChannelId(parsed.handleUrl) }.getOrNull()
                if (chId != null) ResolvedLinkTarget.OpenArtist(YouTubeWebParser.artistId(chId)) else null
            }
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
            is ParsedLink.SoundCloudTrack -> {
                val t = runCatching { soundCloud.trackById(parsed.uri) }.getOrNull()
                if (t != null) ResolvedLinkTarget.PlayTrack(t) else null
            }
            is ParsedLink.SoundCloudPlaylist -> ResolvedLinkTarget.OpenPlaylist(parsed.uri)
            is ParsedLink.SoundCloudAlbum -> ResolvedLinkTarget.OpenAlbum(parsed.uri)
            is ParsedLink.SoundCloudArtist -> ResolvedLinkTarget.OpenArtist(parsed.uri)
            is ParsedLink.SoundCloudUrl -> {
                when (val resolved = runCatching { soundCloud.resolveUrl(parsed.url) }.getOrNull()) {
                    is SoundCloudResolvedEntity.TrackEntity -> ResolvedLinkTarget.PlayTrack(resolved.track)
                    is SoundCloudResolvedEntity.PlaylistEntity -> ResolvedLinkTarget.OpenPlaylist(resolved.uri)
                    is SoundCloudResolvedEntity.AlbumEntity -> ResolvedLinkTarget.OpenAlbum(resolved.uri)
                    is SoundCloudResolvedEntity.ArtistEntity -> ResolvedLinkTarget.OpenArtist(resolved.uri)
                    null -> null
                }
            }
        }
    }
}
