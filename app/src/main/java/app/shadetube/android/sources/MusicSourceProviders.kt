package app.shadetube.android.sources

import app.shadetube.android.db.LocalTrackDao
import app.shadetube.android.model.Album
import app.shadetube.android.model.Artist
import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.LIKED_SONGS_URI
import app.shadetube.android.model.Page
import app.shadetube.android.model.PlaybackVariant
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import app.shadetube.android.offline.LocalLibraryScanner
import app.shadetube.android.smart.PlaybackRadioSeed
import app.shadetube.android.smart.PlaybackRadioSeedKind
import app.shadetube.android.soundcloud.SoundCloudParser
import app.shadetube.android.soundcloud.SoundCloudService
import app.shadetube.android.spotify.SpotifySession
import app.shadetube.android.youtube.InnerTubeClient
import app.shadetube.android.youtube.MatchService
import app.shadetube.android.youtube.TrackMatcher
import app.shadetube.android.youtube.TrackQuery
import app.shadetube.android.youtube.VideoSearchItem
import app.shadetube.android.youtube.YouTubeWebClient
import app.shadetube.android.youtube.YouTubeWebParser
import app.shadetube.android.ytmusic.YtMusicClient
import app.shadetube.android.ytmusic.YtMusicParser
import app.shadetube.android.ytmusic.YtmPlaylistPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

class SpotifyMusicSource(
    private val spotifySession: SpotifySession,
) : MusicSource {
    override val id: MusicSourceId = MusicSourceId.SPOTIFY

    override fun ownsEntityId(uri: String): Boolean =
        uri == LIKED_SONGS_URI || uri.startsWith("spotify:")

    override fun isAvailable(): Boolean = spotifySession.isSignedIn

    override suspend fun home(): List<Shelf> = spotifySession.api.home()

    override suspend fun search(query: String, limit: Int): SearchResults =
        spotifySession.api.search(query)

    override suspend fun playlistTracks(uri: String, offset: Int, limit: Int): Pair<Page<Track>, Playlist> =
        spotifySession.api.playlistTracks(uri, offset, limit)

    override suspend fun album(uri: String): Album = spotifySession.api.album(uri)

    override suspend fun artistPage(uri: String): ArtistPageData = spotifySession.api.artistPage(uri)

    override suspend fun radio(seed: PlaybackRadioSeed, limit: Int): List<Track> {
        if (!spotifySession.isSignedIn || !seed.id.startsWith("spotify:")) return emptyList()
        val radioPlaylistUri = runCatching { spotifySession.api.radioPlaylist(seed.id) }.getOrNull()
        if (radioPlaylistUri.isNullOrEmpty()) return emptyList()
        return runCatching {
            spotifySession.api.playlistTracks(radioPlaylistUri, offset = 0, limit = limit).first.items
        }.getOrDefault(emptyList())
    }
}

class YtMusicSource(
    private val ytMusic: YtMusicClient,
    private val matcher: TrackMatcher,
) : MusicSource {
    private val playlistPages = HashMap<String, YtmPlaylistPage>()

    override val id: MusicSourceId = MusicSourceId.YTMUSIC

    override fun ownsEntityId(uri: String): Boolean =
        uri.startsWith(YtMusicParser.TRACK_PREFIX) ||
            uri.startsWith(YtMusicParser.ALBUM_PREFIX) ||
            uri.startsWith(YtMusicParser.ARTIST_PREFIX) ||
            uri.startsWith(YtMusicParser.PLAYLIST_PREFIX)

    override suspend fun home(): List<Shelf> = ytMusic.home()

    override suspend fun search(query: String, limit: Int): SearchResults = ytMusic.search(query)

    override suspend fun playlistTracks(uri: String, offset: Int, limit: Int): Pair<Page<Track>, Playlist> {
        return if (offset == 0) {
            val page = ytMusic.playlist(uri)
            synchronized(playlistPages) { playlistPages[uri] = page }
            Page(
                items = page.tracks,
                offset = 0,
                total = if (page.playlist.countKnown) page.playlist.totalTracks else page.tracks.size,
                nextOffset = page.tracks.size,
                hasMore = page.continuation.isNotEmpty(),
            ) to page.playlist
        } else {
            val prev = synchronized(playlistPages) { playlistPages[uri] }
            if (prev == null || prev.continuation.isEmpty()) {
                Page<Track>(emptyList(), offset, offset, offset, false) to Playlist(uri, "")
            } else {
                val more = ytMusic.playlistMore(prev)
                synchronized(playlistPages) { playlistPages[uri] = more }
                Page(
                    items = more.tracks,
                    offset = offset,
                    total = maxOf(offset + more.tracks.size, more.playlist.totalTracks),
                    nextOffset = offset + more.tracks.size,
                    hasMore = more.continuation.isNotEmpty() && more.tracks.isNotEmpty(),
                ) to more.playlist
            }
        }
    }

    override suspend fun album(uri: String): Album = ytMusic.album(uri)

    override suspend fun artistPage(uri: String): ArtistPageData = ytMusic.artistPage(uri)

    override suspend fun radio(seed: PlaybackRadioSeed, limit: Int): List<Track> {
        val ytmSeed = when {
            ownsEntityId(seed.id) -> seed.id
            seed.seedTrack != null && seed.seedTrack.videoId.isNotEmpty() ->
                "${YtMusicParser.TRACK_PREFIX}${seed.seedTrack.videoId}"
            else -> ""
        }
        if (ytmSeed.isEmpty()) return emptyList()
        return runCatching { ytMusic.radio(ytmSeed, maxTracks = limit) }.getOrDefault(emptyList())
    }

    override suspend fun findVariants(track: Track, manualQuery: String, limit: Int): List<PlaybackVariant> {
        val q = manualQuery.trim().ifEmpty { "${track.artists.firstOrNull()?.name.orEmpty()} ${track.name}".trim() }
        if (q.isEmpty()) return emptyList()
        val sr = runCatching { ytMusic.search(q) }.getOrNull() ?: return emptyList()
        val songs = sr.tracks.filter { it.videoId.isNotEmpty() }.take(limit)
        if (songs.isEmpty()) return emptyList()
        val items = songs.map { s ->
            VideoSearchItem(
                videoId = s.videoId,
                title = s.name,
                channelTitle = s.artistLine,
                durationSec = s.durationMs / 1000,
                thumbnailUrl = s.album.images.firstOrNull()?.url.orEmpty(),
            )
        }
        val ranked = matcher.rank(toTrackQuery(track), items).associateBy { it.video.videoId }
        return songs.map { s ->
            val score = ranked[s.videoId]?.score ?: 0.0
            PlaybackVariant(
                sourceId = MusicSourceId.YTMUSIC.code,
                mediaId = s.videoId,
                title = s.name,
                subtitle = s.artistLine,
                durationSec = s.durationMs / 1000,
                score = score,
                thumbnailUrl = s.album.images.firstOrNull()?.url.orEmpty(),
            )
        }.sortedByDescending { it.score }
    }
}

class RegularYouTubeSource(
    private val youtubeWeb: YouTubeWebClient,
    private val innerTube: InnerTubeClient,
    private val matcher: TrackMatcher,
) : MusicSource {
    override val id: MusicSourceId = MusicSourceId.YOUTUBE

    override fun ownsEntityId(uri: String): Boolean = YouTubeWebParser.isYouTubeId(uri)

    override suspend fun home(): List<Shelf> = youtubeWeb.home()

    override suspend fun search(query: String, limit: Int): SearchResults =
        youtubeWeb.search(query, limit)

    override suspend fun playlistTracks(uri: String, offset: Int, limit: Int): Pair<Page<Track>, Playlist> {
        if (offset > 0) return Page<Track>(emptyList(), offset, offset, offset, false) to Playlist(uri, "")
        val (pl, tracks) = youtubeWeb.playlist(uri)
        return Page(
            items = tracks,
            offset = 0,
            total = maxOf(pl.totalTracks, tracks.size),
            nextOffset = tracks.size,
            hasMore = false,
        ) to pl
    }

    override suspend fun album(uri: String): Album {
        val (pl, tracks) = youtubeWeb.playlist(uri)
        return Album(
            id = uri,
            name = pl.name,
            artists = listOf(ArtistRef(pl.ownerId, pl.ownerName.ifEmpty { "YouTube" })),
            images = pl.images,
            primaryType = "YouTube",
            totalTracks = tracks.size,
            tracks = tracks,
        )
    }

    override suspend fun artistPage(uri: String): ArtistPageData = youtubeWeb.channelPage(uri)

    override suspend fun radio(seed: PlaybackRadioSeed, limit: Int): List<Track> {
        return when (seed.kind) {
            PlaybackRadioSeedKind.TRACK -> {
                val vid = YouTubeWebParser.extractVideoId(seed.id)
                    .ifEmpty { seed.seedTrack?.videoId.orEmpty() }
                if (vid.length == 11) youtubeWeb.relatedVideos(vid, limit) else emptyList()
            }
            PlaybackRadioSeedKind.ARTIST -> {
                val page = runCatching { youtubeWeb.channelPage(seed.id) }.getOrNull() ?: return emptyList()
                val related = page.topTracks.firstOrNull()?.videoId
                    ?.takeIf { it.length == 11 }
                    ?.let { runCatching { youtubeWeb.relatedVideos(it, limit) }.getOrDefault(emptyList()) }
                    .orEmpty()
                (page.topTracks.take(10) + related).distinctBy { it.id }.take(limit)
            }
            PlaybackRadioSeedKind.PLAYLIST, PlaybackRadioSeedKind.ALBUM -> {
                val baseTracks = seed.seedTracks.ifEmpty {
                    runCatching { youtubeWeb.playlist(seed.id).second }.getOrDefault(emptyList())
                }
                val firstVid = baseTracks.firstOrNull()?.videoId.orEmpty()
                if (firstVid.length == 11) youtubeWeb.relatedVideos(firstVid, limit) else emptyList()
            }
        }
    }

    override suspend fun findVariants(track: Track, manualQuery: String, limit: Int): List<PlaybackVariant> {
        val trimmed = manualQuery.trim()
        val directVid = if (trimmed.isNotEmpty()) MatchService.extractVideoId(trimmed) else null
        if (directVid != null) {
            val details = runCatching { innerTube.getVideoDetails(directVid) }.getOrNull() ?: return emptyList()
            val scored = matcher.rank(toTrackQuery(track), listOf(details)).firstOrNull()
            return listOf(
                PlaybackVariant(
                    sourceId = MusicSourceId.YOUTUBE.code,
                    mediaId = details.videoId,
                    title = details.title,
                    subtitle = details.channelTitle,
                    durationSec = details.durationSec ?: 0,
                    score = scored?.score ?: 100.0,
                    thumbnailUrl = details.thumbnailUrl,
                ),
            )
        }
        val q = trimmed.ifEmpty { "${track.artists.firstOrNull()?.name.orEmpty()} ${track.name}".trim() }
        if (q.isEmpty()) return emptyList()
        val items = runCatching { innerTube.searchVideos(q, limit) }.getOrDefault(emptyList())
        if (items.isEmpty()) return emptyList()
        val ranked = matcher.rank(toTrackQuery(track), items).associateBy { it.video.videoId }
        return items.map { item ->
            PlaybackVariant(
                sourceId = MusicSourceId.YOUTUBE.code,
                mediaId = item.videoId,
                title = item.title,
                subtitle = item.channelTitle,
                durationSec = item.durationSec ?: 0,
                score = ranked[item.videoId]?.score ?: 0.0,
                thumbnailUrl = item.thumbnailUrl,
            )
        }.sortedByDescending { it.score }
    }
}

class SoundCloudMusicSource(
    private val soundCloud: SoundCloudService,
    private val matcher: TrackMatcher,
) : MusicSource {
    override val id: MusicSourceId = MusicSourceId.SOUNDCLOUD

    override fun ownsEntityId(uri: String): Boolean = SoundCloudParser.isSoundCloudId(uri)

    override suspend fun home(): List<Shelf> = soundCloud.home()

    override suspend fun search(query: String, limit: Int): SearchResults =
        soundCloud.search(query, limit)

    override suspend fun playlistTracks(uri: String, offset: Int, limit: Int): Pair<Page<Track>, Playlist> {
        if (offset > 0) return Page<Track>(emptyList(), offset, offset, offset, false) to Playlist(uri, "")
        val (pl, tracks) = soundCloud.playlist(uri)
        return Page(
            items = tracks,
            offset = 0,
            total = maxOf(pl.totalTracks, tracks.size),
            nextOffset = tracks.size,
            hasMore = false,
        ) to pl
    }

    override suspend fun album(uri: String): Album = soundCloud.album(uri)

    override suspend fun artistPage(uri: String): ArtistPageData = soundCloud.artistPage(uri)

    override suspend fun radio(seed: PlaybackRadioSeed, limit: Int): List<Track> {
        return when (seed.kind) {
            PlaybackRadioSeedKind.TRACK -> soundCloud.relatedTracks(seed.id, limit = limit)
            PlaybackRadioSeedKind.ARTIST -> {
                val page = runCatching { soundCloud.artistPage(seed.id) }.getOrNull() ?: return emptyList()
                val related = page.topTracks.take(2).flatMap { t ->
                    runCatching { soundCloud.relatedTracks(t.id, limit = 12) }.getOrDefault(emptyList())
                }
                (page.topTracks.take(10) + related).distinctBy { it.id }.take(limit)
            }
            PlaybackRadioSeedKind.ALBUM, PlaybackRadioSeedKind.PLAYLIST -> {
                val tracks = seed.seedTracks.ifEmpty {
                    runCatching { soundCloud.playlist(seed.id).second }.getOrDefault(emptyList())
                }
                tracks.take(2).flatMap { t ->
                    runCatching { soundCloud.relatedTracks(t.id, limit = 15) }.getOrDefault(emptyList())
                }.distinctBy { it.id }.take(limit)
            }
        }
    }

    override suspend fun findVariants(track: Track, manualQuery: String, limit: Int): List<PlaybackVariant> {
        val q = manualQuery.trim().ifEmpty { "${track.artists.firstOrNull()?.name.orEmpty()} ${track.name}".trim() }
        if (q.isEmpty()) return emptyList()
        val found = runCatching { soundCloud.searchTracks(q, limit = limit) }.getOrDefault(emptyList())
        if (found.isEmpty()) return emptyList()
        val items = found.map { t ->
            VideoSearchItem(
                videoId = t.id,
                title = t.name,
                channelTitle = t.artistLine,
                durationSec = t.durationMs / 1000,
                thumbnailUrl = t.album.images.firstOrNull()?.url.orEmpty(),
            )
        }
        val ranked = matcher.rank(toTrackQuery(track), items).associateBy { it.video.videoId }
        return found.filter { it.playable }.map { t ->
            PlaybackVariant(
                sourceId = MusicSourceId.SOUNDCLOUD.code,
                mediaId = t.id,
                title = t.name,
                subtitle = t.artistLine,
                durationSec = t.durationMs / 1000,
                score = ranked[t.id]?.score ?: 0.0,
                thumbnailUrl = t.album.images.firstOrNull()?.url.orEmpty(),
                isPreview = t.isPreview,
            )
        }.sortedByDescending { it.score }
    }
}

class LocalFilesMusicSource(
    private val localTrackDao: LocalTrackDao,
) : MusicSource {
    override val id: MusicSourceId = MusicSourceId.LOCAL

    override fun ownsEntityId(uri: String): Boolean =
        uri.startsWith(LocalLibraryScanner.LOCAL_TRACK_PREFIX) ||
            uri.startsWith(LOCAL_ARTIST_PREFIX) ||
            uri.startsWith(LOCAL_ALBUM_PREFIX)

    override suspend fun home(): List<Shelf> = withContext(Dispatchers.IO) {
        val all = localTrackDao.getAll()
        if (all.isEmpty()) return@withContext emptyList()
        val tracks = all.sortedByDescending { it.modifiedMs }.map(LocalLibraryScanner::toTrack)
        val albums = all.groupBy { it.albumName }.entries.take(15).map { (albumName, rows) ->
            val first = rows.first()
            val imgs = if (first.coverCachePath.isNotEmpty()) listOf(ImageRef("file://${first.coverCachePath}")) else emptyList()
            CardItem(
                kind = CardKind.ALBUM,
                id = "$LOCAL_ALBUM_PREFIX$albumName",
                title = albumName,
                subtitle = first.artistName,
                images = imgs,
            )
        }
        buildList {
            add(
                Shelf(
                    id = "local_recent",
                    title = "Local Audio Files",
                    label = "OFFLINE",
                    items = tracks.take(20).map { t ->
                        CardItem(CardKind.TRACK, t.id, t.name, t.artistLine, t.album.images, track = t, artists = t.artists)
                    },
                ),
            )
            if (albums.isNotEmpty()) {
                add(Shelf(id = "local_albums", title = "Local Albums", label = "OFFLINE", items = albums))
            }
        }
    }

    override suspend fun search(query: String, limit: Int): SearchResults = withContext(Dispatchers.IO) {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return@withContext SearchResults()
        val all = localTrackDao.getAll()
        val matchedEntities = all.filter { e ->
            e.title.lowercase(Locale.ROOT).contains(q) ||
                e.artistName.lowercase(Locale.ROOT).contains(q) ||
                e.albumName.lowercase(Locale.ROOT).contains(q) ||
                e.genre.lowercase(Locale.ROOT).contains(q)
        }
        val tracks = matchedEntities.take(limit).map(LocalLibraryScanner::toTrack)
        val artists = all.groupBy { it.artistName }
            .filter { (name, _) -> name.lowercase(Locale.ROOT).contains(q) }
            .entries.take(10)
            .map { (name, rows) ->
                val img = rows.firstOrNull { it.coverCachePath.isNotEmpty() }?.coverCachePath
                Artist(
                    id = "$LOCAL_ARTIST_PREFIX$name",
                    name = name,
                    images = if (!img.isNullOrEmpty()) listOf(ImageRef("file://$img")) else emptyList(),
                )
            }
        val albums = all.groupBy { it.albumName }
            .filter { (name, rows) ->
                name.lowercase(Locale.ROOT).contains(q) || rows.any { it.artistName.lowercase(Locale.ROOT).contains(q) }
            }
            .entries.take(10)
            .map { (name, rows) ->
                val first = rows.first()
                val img = rows.firstOrNull { it.coverCachePath.isNotEmpty() }?.coverCachePath
                Album(
                    id = "$LOCAL_ALBUM_PREFIX$name",
                    name = name,
                    artists = listOf(ArtistRef("$LOCAL_ARTIST_PREFIX${first.artistName}", first.artistName)),
                    images = if (!img.isNullOrEmpty()) listOf(ImageRef("file://$img")) else emptyList(),
                    primaryType = "Local",
                    totalTracks = rows.size,
                    tracks = rows.sortedBy { it.trackNumber }.map(LocalLibraryScanner::toTrack),
                )
            }
        val top = when {
            tracks.isNotEmpty() -> "track"
            artists.isNotEmpty() -> "artist"
            albums.isNotEmpty() -> "album"
            else -> ""
        }
        SearchResults(topResult = top, tracks = tracks, albums = albums, artists = artists)
    }

    override suspend fun album(uri: String): Album = withContext(Dispatchers.IO) {
        val albumName = uri.removePrefix(LOCAL_ALBUM_PREFIX)
        val rows = localTrackDao.getAll()
            .filter { it.albumName.equals(albumName, ignoreCase = true) }
            .sortedWith(compareBy({ it.discNumber }, { it.trackNumber }, { it.title }))
        val first = rows.firstOrNull()
        val img = rows.firstOrNull { it.coverCachePath.isNotEmpty() }?.coverCachePath
        Album(
            id = uri,
            name = first?.albumName ?: albumName,
            artists = first?.let { listOf(ArtistRef("$LOCAL_ARTIST_PREFIX${it.artistName}", it.artistName)) }.orEmpty(),
            images = if (!img.isNullOrEmpty()) listOf(ImageRef("file://$img")) else emptyList(),
            primaryType = "Local",
            releaseDate = first?.year.orEmpty(),
            totalTracks = rows.size,
            tracks = rows.map(LocalLibraryScanner::toTrack),
        )
    }

    override suspend fun artistPage(uri: String): ArtistPageData = withContext(Dispatchers.IO) {
        val artistName = uri.removePrefix(LOCAL_ARTIST_PREFIX)
        val rows = localTrackDao.getAll().filter { it.artistName.equals(artistName, ignoreCase = true) }
        val img = rows.firstOrNull { it.coverCachePath.isNotEmpty() }?.coverCachePath
        val albums = rows.groupBy { it.albumName }.entries.map { (alName, alRows) ->
            val alImg = alRows.firstOrNull { it.coverCachePath.isNotEmpty() }?.coverCachePath
            Album(
                id = "$LOCAL_ALBUM_PREFIX$alName",
                name = alName,
                artists = listOf(ArtistRef(uri, artistName)),
                images = if (!alImg.isNullOrEmpty()) listOf(ImageRef("file://$alImg")) else emptyList(),
                primaryType = "Local",
                totalTracks = alRows.size,
                tracks = alRows.sortedBy { it.trackNumber }.map(LocalLibraryScanner::toTrack),
            )
        }
        ArtistPageData(
            artist = Artist(
                id = uri,
                name = rows.firstOrNull()?.artistName ?: artistName,
                images = if (!img.isNullOrEmpty()) listOf(ImageRef("file://$img")) else emptyList(),
            ),
            topTracks = rows.map(LocalLibraryScanner::toTrack),
            albums = albums,
        )
    }

    override suspend fun radio(seed: PlaybackRadioSeed, limit: Int): List<Track> = withContext(Dispatchers.IO) {
        val all = localTrackDao.getAll()
        if (all.isEmpty()) return@withContext emptyList()
        val targetArtist = when (seed.kind) {
            PlaybackRadioSeedKind.ARTIST -> seed.id.removePrefix(LOCAL_ARTIST_PREFIX)
            else -> seed.seedTrack?.artists?.firstOrNull()?.name.orEmpty()
        }.lowercase(Locale.ROOT)
        val targetGenre = seed.seedTrack?.genre?.lowercase(Locale.ROOT).orEmpty()

        val ranked = all.sortedByDescending { e ->
            var s = 0
            if (targetArtist.isNotEmpty() && e.artistName.lowercase(Locale.ROOT) == targetArtist) s += 10
            if (targetGenre.isNotEmpty() && e.genre.lowercase(Locale.ROOT).contains(targetGenre)) s += 5
            s
        }
        ranked.map(LocalLibraryScanner::toTrack)
            .filterNot { it.id == seed.id }
            .take(limit)
    }

    override suspend fun findVariants(track: Track, manualQuery: String, limit: Int): List<PlaybackVariant> =
        withContext(Dispatchers.IO) {
            val all = localTrackDao.getAll()
            if (all.isEmpty()) return@withContext emptyList()
            val qTokens = (manualQuery.trim().ifEmpty { "${track.artists.firstOrNull()?.name.orEmpty()} ${track.name}" })
                .lowercase(Locale.ROOT)
                .split(Regex("""[\s\-_()\[\]]+"""))
                .filter { it.length >= 2 }
                .toSet()
            if (qTokens.isEmpty()) return@withContext emptyList()

            all.mapNotNull { e ->
                val hay = "${e.artistName} ${e.title} ${e.albumName}".lowercase(Locale.ROOT)
                val hits = qTokens.count { it in hay }
                if (hits == 0) return@mapNotNull null
                val score = (hits.toDouble() / qTokens.size.toDouble()) * 100.0
                PlaybackVariant(
                    sourceId = MusicSourceId.LOCAL.code,
                    mediaId = e.trackId,
                    title = e.title.ifBlank { e.displayName },
                    subtitle = "${e.artistName} • ${e.albumName}",
                    durationSec = e.durationMs / 1000,
                    score = score,
                    thumbnailUrl = if (e.coverCachePath.isNotEmpty()) "file://${e.coverCachePath}" else "",
                )
            }.sortedByDescending { it.score }.take(limit)
        }

    companion object {
        const val LOCAL_ARTIST_PREFIX = "local_artist:"
        const val LOCAL_ALBUM_PREFIX = "local_album:"
    }
}

private fun toTrackQuery(track: Track): TrackQuery = TrackQuery(
    title = track.name,
    artists = track.artists.map { it.name },
    durationMs = track.durationMs.takeIf { it > 0 },
    album = track.album.name,
)
