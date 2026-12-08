package app.shadetube.android.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.LocalContext
import app.shadetube.android.catalog.ArtistConcert
import app.shadetube.android.catalog.MetadataContextRepository
import app.shadetube.android.catalog.UpcomingPreRelease
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Verified
import app.shadetube.android.core.HomePin
import app.shadetube.android.offline.OfflineSyncManager
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.model.Album
import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.LIKED_SONGS_URI
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.PublicUserProfile
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import app.shadetube.android.model.formatDurationMs
import app.shadetube.android.soundcloud.SoundCloudParser
import app.shadetube.android.youtube.YouTubeWebParser
import app.shadetube.android.spotify.SessionState
import app.shadetube.android.ui.components.ArtworkImage
import app.shadetube.android.ui.components.EntityActionsBottomSheet
import app.shadetube.android.ui.components.MediaCard
import app.shadetube.android.ui.components.PlaylistEditorDialog
import app.shadetube.android.ui.components.ShelfSection
import app.shadetube.android.ui.components.TrackRow
import kotlinx.coroutines.launch
import java.text.NumberFormat

data class PlaylistEditContext(
    val playlistUri: String,
    val trackIndex: Int,
    val track: Track,
    val canMoveUp: Boolean,
    val canMoveDown: Boolean,
    val onRemove: () -> Unit,
    val onMoveUp: () -> Unit,
    val onMoveDown: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistDetailScreen(
    uri: String,
    container: AppContainer,
    bottomPadding: Dp,
    currentTrackId: String?,
    isPlaying: Boolean,
    onBack: () -> Unit,
    onPlayTracks: (List<Track>, Int, Boolean) -> Unit,
    onTrackMore: (Track, PlaylistEditContext?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var playlist by remember(uri) { mutableStateOf<Playlist?>(null) }
    var tracks by remember(uri) { mutableStateOf<List<Track>>(emptyList()) }
    var nextOffset by remember(uri) { mutableStateOf(0) }
    var hasMore by remember(uri) { mutableStateOf(false) }
    var loading by remember(uri) { mutableStateOf(true) }
    var loadingMore by remember(uri) { mutableStateOf(false) }
    var error by remember(uri) { mutableStateOf<String?>(null) }
    var showEditDialog by remember(uri) { mutableStateOf(false) }
    var showDeleteConfirm by remember(uri) { mutableStateOf(false) }

    suspend fun loadInitial() {
        loading = true
        error = null
        runCatching { container.catalog.playlistTracks(uri, offset = 0, limit = 100) }
            .onSuccess { (page, meta) ->
                playlist = meta
                tracks = page.items
                nextOffset = page.nextOffset
                hasMore = page.hasMore
            }
            .onFailure { error = it.message ?: "Failed to load playlist" }
        loading = false
    }

    suspend fun loadNext() {
        if (!hasMore || loadingMore) return
        loadingMore = true
        runCatching { container.catalog.playlistTracks(uri, offset = nextOffset, limit = 100) }
            .onSuccess { (page, _) ->
                tracks = tracks + page.items
                nextOffset = page.nextOffset
                hasMore = page.hasMore
            }
        loadingMore = false
    }

    LaunchedEffect(uri) { loadInitial() }

    val isEditableSpotify = playlist?.editable == true && uri.startsWith("spotify:playlist:")
    val homeLayout by container.homeLayout.layout.collectAsState()
    val isPinnedHome = homeLayout.isPinned("playlist", uri)
    var showPlaylistMenu by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(playlist?.name.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                }
            },
            actions = {
                playlist?.let { pl ->
                    IconButton(onClick = {
                        container.homeLayout.togglePin(
                            HomePin(
                                kind = "playlist",
                                id = uri,
                                name = pl.name,
                                subtitle = pl.ownerName,
                                image = pl.images.bestUrl(320).orEmpty(),
                            ),
                        )
                    }) {
                        Icon(
                            Icons.Rounded.PushPin,
                            contentDescription = stringResource(R.string.home_pin_action),
                            tint = if (isPinnedHome) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { showPlaylistMenu = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = null)
                    }
                }
                if (isEditableSpotify) {
                    IconButton(onClick = { showEditDialog = true }) {
                        Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.edit_playlist))
                    }
                    IconButton(onClick = { showDeleteConfirm = true }) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.delete_playlist))
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        )

        when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
            error != null && tracks.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { scope.launch { loadInitial() } }) { Text(stringResource(R.string.retry)) }
                }
            }
            else -> LazyColumn(contentPadding = PaddingValues(bottom = bottomPadding + 20.dp)) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val imgUrl = playlist?.images?.bestUrl(512)
                        if (uri == LIKED_SONGS_URI && imgUrl.isNullOrBlank()) {
                            LikedSongsTile(modifier = Modifier.size(180.dp))
                        } else {
                            ArtworkImage(url = imgUrl, contentDescription = playlist?.name, modifier = Modifier.size(180.dp), shape = RoundedCornerShape(10.dp))
                        }
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = if (uri == LIKED_SONGS_URI) stringResource(R.string.liked_songs) else playlist?.name.orEmpty(),
                            style = MaterialTheme.typography.headlineMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val totalDurationMs = playlist?.durationMs?.takeIf { it > 0L }
                            ?: tracks.sumOf { it.durationMs.toLong() }
                        val metaSub = listOfNotNull(
                            when {
                                SoundCloudParser.isSoundCloudId(uri) -> stringResource(R.string.source_soundcloud)
                                YouTubeWebParser.isYouTubeId(uri) -> stringResource(R.string.source_youtube)
                                else -> null
                            },
                            playlist?.ownerName?.takeIf { it.isNotEmpty() },
                            playlist?.takeIf { it.totalTracks > 0 }?.let { stringResource(R.string.songs_count, it.totalTracks) },
                            totalDurationMs.takeIf { it > 0L }?.let { formatDurationMs(it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) },
                        ).joinToString(" • ")
                        if (metaSub.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text(metaSub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (!playlist?.description.isNullOrBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(playlist!!.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        Spacer(Modifier.height(16.dp))
                        PlayShuffleRow(
                            enabled = tracks.isNotEmpty(),
                            onPlay = { onPlayTracks(tracks, 0, false) },
                            onShuffle = { onPlayTracks(tracks, 0, true) },
                            onStartRadio = {
                                val plName = if (uri == LIKED_SONGS_URI) "Liked Songs" else playlist?.name.orEmpty()
                                container.playbackController.startPlaylistRadio(uri, plName, tracks)
                            },
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                enabled = tracks.isNotEmpty(),
                                onClick = { container.downloadManager.enqueueAll(tracks) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.action_download), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(
                                enabled = tracks.isNotEmpty(),
                                onClick = {
                                    scope.launch {
                                        val kind = if (uri == LIKED_SONGS_URI) OfflineSyncManager.KIND_LIKED else OfflineSyncManager.KIND_PLAYLIST
                                        container.offlineSync.addRule(
                                            kind = kind,
                                            id = uri,
                                            name = playlist?.name?.ifBlank { "Liked Songs" } ?: "Playlist",
                                            imageUrl = playlist?.images?.bestUrl(320).orEmpty(),
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.action_auto_sync), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                itemsIndexed(tracks, key = { idx, t -> "${idx}_${t.id}_${t.uid}" }) { idx, track ->
                    val editCtx = if (isEditableSpotify && track.uid.isNotEmpty()) {
                        PlaylistEditContext(
                            playlistUri = uri,
                            trackIndex = idx,
                            track = track,
                            canMoveUp = idx > 0 && tracks[idx - 1].uid.isNotEmpty(),
                            canMoveDown = idx < tracks.lastIndex && tracks[idx + 1].uid.isNotEmpty(),
                            onRemove = {
                                scope.launch {
                                    if (container.spotifySession.removeTracksFromPlaylist(uri, listOf(track.uid))) {
                                        tracks = tracks.filterIndexed { i, _ -> i != idx }
                                        playlist = playlist?.copy(totalTracks = (playlist!!.totalTracks - 1).coerceAtLeast(0))
                                    }
                                }
                            },
                            onMoveUp = {
                                if (idx > 0) {
                                    val targetUid = tracks[idx - 1].uid
                                    scope.launch {
                                        if (container.spotifySession.moveTrackInPlaylist(uri, track.uid, "BEFORE_UID", targetUid)) {
                                            val mutable = tracks.toMutableList()
                                            val moved = mutable.removeAt(idx)
                                            mutable.add(idx - 1, moved)
                                            tracks = mutable
                                        }
                                    }
                                }
                            },
                            onMoveDown = {
                                if (idx < tracks.lastIndex) {
                                    val targetUid = tracks[idx + 1].uid
                                    scope.launch {
                                        if (container.spotifySession.moveTrackInPlaylist(uri, track.uid, "AFTER_UID", targetUid)) {
                                            val mutable = tracks.toMutableList()
                                            val moved = mutable.removeAt(idx)
                                            mutable.add(idx + 1, moved)
                                            tracks = mutable
                                        }
                                    }
                                }
                            },
                        )
                    } else null

                    TrackRow(
                        track = track,
                        isPlaying = isPlaying,
                        isCurrent = track.id == currentTrackId,
                        onClick = { onPlayTracks(tracks, idx, false) },
                        onMoreClick = { onTrackMore(track, editCtx) },
                    )
                }
                if (hasMore) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            if (loadingMore) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            } else {
                                OutlinedButton(onClick = { scope.launch { loadNext() } }) {
                                    Text(stringResource(R.string.load_more))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPlaylistMenu && playlist != null) {
        val pl = playlist!!
        EntityActionsBottomSheet(
            title = if (uri == LIKED_SONGS_URI) stringResource(R.string.liked_songs) else pl.name,
            subtitle = pl.ownerName,
            imageUrl = pl.images.bestUrl(160),
            onDismiss = { showPlaylistMenu = false },
            onStartRadio = {
                val plName = if (uri == LIKED_SONGS_URI) "Liked Songs" else pl.name
                container.playbackController.startPlaylistRadio(uri, plName, tracks)
            },
            onPinToHome = {
                container.homeLayout.togglePin(
                    HomePin("playlist", uri, pl.name, pl.ownerName, pl.images.bestUrl(320).orEmpty()),
                )
            },
            isPinned = isPinnedHome,
        )
    }

    if (showEditDialog && playlist != null) {
        PlaylistEditorDialog(
            title = stringResource(R.string.edit_playlist),
            initialName = playlist!!.name,
            initialDescription = playlist!!.description,
            allowCoverEdit = true,
            onConfirm = { newName, newDesc, coverBytes, removeCover ->
                showEditDialog = false
                scope.launch {
                    val ok = container.spotifySession.updatePlaylistDetails(uri, newName, newDesc, coverBytes, removeCover)
                    if (ok) loadInitial()
                }
            },
            onDismiss = { showEditDialog = false },
        )
    }

    if (showDeleteConfirm && playlist != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.delete_playlist)) },
            text = { Text(stringResource(R.string.delete_playlist_confirm, playlist!!.name)) },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        scope.launch {
                            if (container.spotifySession.deletePlaylist(uri)) onBack()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(stringResource(R.string.delete_playlist))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlbumDetailScreen(
    uri: String,
    container: AppContainer,
    bottomPadding: Dp,
    currentTrackId: String?,
    isPlaying: Boolean,
    onBack: () -> Unit,
    onOpenArtist: (String) -> Unit,
    onPlayTracks: (List<Track>, Int, Boolean) -> Unit,
    onTrackMore: (Track) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sessionState by container.spotifySession.state.collectAsState()
    val savedAlbumIds by container.spotifySession.savedAlbumIds.collectAsState()
    var album by remember(uri) { mutableStateOf<Album?>(null) }
    var loading by remember(uri) { mutableStateOf(true) }
    var error by remember(uri) { mutableStateOf<String?>(null) }
    val saved = uri in savedAlbumIds
    val homeLayout by container.homeLayout.layout.collectAsState()
    val isPinnedHome = homeLayout.isPinned("album", uri)
    var showAlbumMenu by remember { mutableStateOf(false) }

    LaunchedEffect(uri) {
        loading = true
        error = null
        runCatching { container.catalog.album(uri) }
            .onSuccess { album = it }
            .onFailure { error = it.message ?: "Failed to load album" }
        loading = false
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(album?.name.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null) }
            },
            actions = {
                val al = album
                if (al != null) {
                    IconButton(onClick = {
                        container.homeLayout.togglePin(
                            HomePin(
                                kind = "album",
                                id = uri,
                                name = al.name,
                                subtitle = al.artistLine,
                                image = al.images.bestUrl(320).orEmpty(),
                            ),
                        )
                    }) {
                        Icon(
                            Icons.Rounded.PushPin,
                            contentDescription = stringResource(R.string.home_pin_action),
                            tint = if (isPinnedHome) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { showAlbumMenu = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = null)
                    }
                }
                if (al != null && al.tracks.isNotEmpty()) {
                    IconButton(onClick = { container.downloadManager.enqueueAll(al.tracks) }) {
                        Icon(Icons.Rounded.Download, contentDescription = stringResource(R.string.action_download))
                    }
                    IconButton(onClick = {
                        scope.launch {
                            container.offlineSync.addRule(
                                kind = OfflineSyncManager.KIND_ALBUM,
                                id = uri,
                                name = al.name,
                                imageUrl = al.images.bestUrl(320).orEmpty(),
                            )
                        }
                    }) {
                        Icon(Icons.Rounded.Sync, contentDescription = stringResource(R.string.action_auto_sync))
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        )
        when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
            error != null -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            }
            album != null -> {
                val al = album!!
                LazyColumn(contentPadding = PaddingValues(bottom = bottomPadding + 20.dp)) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            ArtworkImage(url = al.images.bestUrl(512), contentDescription = al.name, modifier = Modifier.size(196.dp), shape = RoundedCornerShape(10.dp))
                            Spacer(Modifier.height(14.dp))
                            Text(al.name, style = MaterialTheme.typography.headlineMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(4.dp))
                            val firstArtist = al.artists.firstOrNull()
                            Text(
                                text = al.artistLine,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.clickable(enabled = firstArtist != null && firstArtist.id.isNotEmpty()) {
                                    firstArtist?.id?.let(onOpenArtist)
                                },
                            )
                            val albumDurMs = al.tracks.sumOf { it.durationMs.toLong() }
                            val sub = listOfNotNull(
                                when {
                                    SoundCloudParser.isSoundCloudId(uri) -> stringResource(R.string.source_soundcloud)
                                    YouTubeWebParser.isYouTubeId(uri) -> stringResource(R.string.source_youtube)
                                    uri.startsWith("local_album:") -> stringResource(R.string.source_local)
                                    else -> null
                                },
                                al.primaryType.takeIf { it.isNotEmpty() },
                                al.releaseDate.takeIf { it.isNotEmpty() },
                                al.totalTracks.takeIf { it > 0 }?.let { stringResource(R.string.songs_count, it) },
                                albumDurMs.takeIf { it > 0L }?.let { formatDurationMs(it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) },
                            ).joinToString(" • ")
                            if (sub.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Spacer(Modifier.height(16.dp))
                            PlayShuffleRow(
                                enabled = al.tracks.isNotEmpty(),
                                onPlay = { onPlayTracks(al.tracks, 0, false) },
                                onShuffle = { onPlayTracks(al.tracks, 0, true) },
                                onStartRadio = {
                                    container.playbackController.startAlbumRadio(uri, al.name, al.tracks)
                                },
                                extraAction = if (sessionState is SessionState.SignedIn && uri.startsWith("spotify:album:")) {
                                    {
                                        OutlinedButton(onClick = {
                                            scope.launch { container.spotifySession.toggleSaveAlbum(uri) }
                                        }) {
                                            Text(stringResource(if (saved) R.string.saved else R.string.save))
                                        }
                                    }
                                } else null,
                            )
                        }
                    }
                    itemsIndexed(al.tracks, key = { idx, t -> "${idx}_${t.id}" }) { idx, track ->
                        TrackRow(
                            track = track,
                            isPlaying = isPlaying,
                            isCurrent = track.id == currentTrackId,
                            indexNumber = track.trackNumber.takeIf { it > 0 } ?: (idx + 1),
                            showArtwork = false,
                            onClick = { onPlayTracks(al.tracks, idx, false) },
                            onMoreClick = { onTrackMore(track) },
                        )
                    }
                }
            }
        }
    }

    if (showAlbumMenu && album != null) {
        val al = album!!
        EntityActionsBottomSheet(
            title = al.name,
            subtitle = al.artistLine,
            imageUrl = al.images.bestUrl(160),
            onDismiss = { showAlbumMenu = false },
            onStartRadio = { container.playbackController.startAlbumRadio(uri, al.name, al.tracks) },
            onPinToHome = {
                container.homeLayout.togglePin(
                    HomePin("album", uri, al.name, al.artistLine, al.images.bestUrl(320).orEmpty()),
                )
            },
            isPinned = isPinnedHome,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtistDetailScreen(
    uri: String,
    container: AppContainer,
    bottomPadding: Dp,
    currentTrackId: String?,
    isPlaying: Boolean,
    onBack: () -> Unit,
    onOpenAlbum: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onPlayTracks: (List<Track>, Int, Boolean) -> Unit,
    onTrackMore: (Track) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sessionState by container.spotifySession.state.collectAsState()
    val followedArtistIds by container.spotifySession.followedArtistIds.collectAsState()
    var page by remember(uri) { mutableStateOf<ArtistPageData?>(null) }
    var bioExpanded by remember(uri) { mutableStateOf(false) }
    var loading by remember(uri) { mutableStateOf(true) }
    var error by remember(uri) { mutableStateOf<String?>(null) }
    val followed = uri in followedArtistIds
    val context = LocalContext.current
    var concerts by remember(uri) { mutableStateOf<List<ArtistConcert>>(emptyList()) }
    var preReleases by remember(uri) { mutableStateOf<List<UpcomingPreRelease>>(emptyList()) }

    LaunchedEffect(uri) {
        loading = true
        error = null
        runCatching { container.catalog.artistPage(uri) }
            .onSuccess { p ->
                page = p
                val (ev, pre) = container.metadataContext.fetchArtistEventsAndReleases(p.artist.name)
                concerts = ev
                preReleases = pre
            }
            .onFailure { error = it.message ?: "Failed to load artist" }
        loading = false
    }

    val homeLayout by container.homeLayout.layout.collectAsState()
    val isPinnedHome = homeLayout.isPinned("artist", uri)
    var showArtistMenu by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(page?.artist?.name.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null) }
            },
            actions = {
                page?.artist?.let { ar ->
                    IconButton(onClick = {
                        container.homeLayout.togglePin(
                            HomePin(
                                kind = "artist",
                                id = uri,
                                name = ar.name,
                                subtitle = "",
                                image = ar.images.bestUrl(320).orEmpty(),
                            ),
                        )
                    }) {
                        Icon(
                            Icons.Rounded.PushPin,
                            contentDescription = stringResource(R.string.home_pin_action),
                            tint = if (isPinnedHome) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { showArtistMenu = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = null)
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        )
        when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
            error != null -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            }
            page != null -> {
                val p = page!!
                LazyColumn(contentPadding = PaddingValues(bottom = bottomPadding + 20.dp)) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            ArtworkImage(
                                url = p.artist.images.bestUrl(512),
                                contentDescription = p.artist.name,
                                modifier = Modifier.size(164.dp),
                                circular = true,
                            )
                            Spacer(Modifier.height(12.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(p.artist.name, style = MaterialTheme.typography.headlineMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (p.verified) {
                                    Spacer(Modifier.width(6.dp))
                                    Icon(Icons.Rounded.Verified, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                                }
                            }
                            val artistMeta = listOfNotNull(
                                when {
                                    SoundCloudParser.isSoundCloudId(uri) -> stringResource(R.string.source_soundcloud)
                                    YouTubeWebParser.isYouTubeId(uri) -> stringResource(R.string.source_youtube)
                                    uri.startsWith("local_artist:") -> stringResource(R.string.source_local)
                                    else -> null
                                },
                                if (p.monthlyListeners > 0L) {
                                    stringResource(R.string.monthly_listeners, NumberFormat.getInstance().format(p.monthlyListeners))
                                } else if (p.followers > 0L) {
                                    stringResource(R.string.followers_count, NumberFormat.getInstance().format(p.followers))
                                } else null,
                            ).joinToString(" • ")
                            if (artistMeta.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = artistMeta,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.height(14.dp))
                            PlayShuffleRow(
                                enabled = p.topTracks.isNotEmpty(),
                                onPlay = { onPlayTracks(p.topTracks, 0, false) },
                                onShuffle = { onPlayTracks(p.topTracks, 0, true) },
                                onStartRadio = {
                                    container.playbackController.startArtistRadio(uri, p.artist.name)
                                },
                                extraAction = if (sessionState is SessionState.SignedIn && uri.startsWith("spotify:artist:")) {
                                    {
                                        OutlinedButton(onClick = {
                                            scope.launch { container.spotifySession.toggleFollowArtist(uri) }
                                        }) {
                                            Text(stringResource(if (followed) R.string.following else R.string.follow))
                                        }
                                    }
                                } else null,
                            )
                        }
                    }

                    if (p.topTracks.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.popular_tracks),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                        itemsIndexed(p.topTracks.take(10), key = { idx, t -> "${idx}_${t.id}" }) { idx, track ->
                            TrackRow(
                                track = track,
                                isPlaying = isPlaying,
                                isCurrent = track.id == currentTrackId,
                                indexNumber = idx + 1,
                                onClick = { onPlayTracks(p.topTracks, idx, false) },
                                onMoreClick = { onTrackMore(track) },
                            )
                        }
                    }

                    if (preReleases.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.artist_prereleases),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                        items(preReleases, key = { it.id }) { pre ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ArtworkImage(url = pre.imageUrl, contentDescription = pre.title, modifier = Modifier.size(52.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(pre.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        text = "${pre.releaseDateLabel} • ${MetadataContextRepository.formatCountdown(pre.releaseEpochSec)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }

                    if (concerts.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.artist_concerts),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                        items(concerts, key = { it.id }) { concert ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(concert.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        text = listOf(concert.dateIso, concert.venue, concert.city).filter { it.isNotEmpty() }.joinToString(" • "),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                                if (concert.ticketUrl.isNotEmpty()) {
                                    OutlinedButton(onClick = {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(concert.ticketUrl)))
                                    }) {
                                        Text(stringResource(R.string.tickets_btn))
                                    }
                                }
                            }
                        }
                    }

                    if (p.albums.isNotEmpty()) {
                        item {
                            ReleaseCarousel(
                                title = stringResource(R.string.albums_section),
                                releases = p.albums,
                                onOpenAlbum = onOpenAlbum,
                            )
                        }
                    }
                    if (p.singles.isNotEmpty()) {
                        item {
                            ReleaseCarousel(
                                title = stringResource(R.string.singles_section),
                                releases = p.singles,
                                onOpenAlbum = onOpenAlbum,
                            )
                        }
                    }
                    if (p.similar.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.similar_artists),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                            )
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(p.similar, key = { it.id }) { sim ->
                                    MediaCard(
                                        item = CardItem(CardKind.ARTIST, sim.id, sim.name, images = sim.images),
                                        onClick = { onOpenArtist(sim.id) },
                                    )
                                }
                            }
                        }
                    }
                    if (p.playlists.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.filter_playlists),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                            )
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(p.playlists, key = { it.id }) { pl ->
                                    MediaCard(
                                        item = CardItem(CardKind.PLAYLIST, pl.id, pl.name, pl.ownerName, pl.images),
                                        onClick = { onOpenPlaylist(pl.id) },
                                    )
                                }
                            }
                        }
                    }
                    if (p.bio.isNotEmpty()) {
                        item {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text(stringResource(R.string.about_artist), style = MaterialTheme.typography.titleLarge)
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = p.bio,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = if (bioExpanded) Int.MAX_VALUE else 4,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(onClick = { bioExpanded = !bioExpanded }) {
                                    Text(if (bioExpanded) "−" else "+")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showArtistMenu && page != null) {
        val ar = page!!.artist
        EntityActionsBottomSheet(
            title = ar.name,
            subtitle = stringResource(R.string.filter_artists),
            imageUrl = ar.images.bestUrl(160),
            circular = true,
            onDismiss = { showArtistMenu = false },
            onStartRadio = { container.playbackController.startArtistRadio(uri, ar.name) },
            onPinToHome = {
                container.homeLayout.togglePin(
                    HomePin("artist", uri, ar.name, "", ar.images.bestUrl(320).orEmpty()),
                )
            },
            isPinned = isPinnedHome,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UserProfileScreen(
    username: String,
    container: AppContainer,
    bottomPadding: Dp,
    onBack: () -> Unit,
    onOpenPlaylist: (String) -> Unit,
) {
    var profile by remember(username) { mutableStateOf<PublicUserProfile?>(null) }
    var loading by remember(username) { mutableStateOf(true) }
    var error by remember(username) { mutableStateOf<String?>(null) }

    LaunchedEffect(username) {
        loading = true
        error = null
        runCatching { container.catalog.publicUserProfile(username) }
            .onSuccess { profile = it }
            .onFailure { error = it.message ?: "Failed to load profile" }
        loading = false
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(profile?.name ?: username, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null) }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        )
        when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
            error != null -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            }
            profile != null -> {
                val p = profile!!
                LazyColumn(contentPadding = PaddingValues(bottom = bottomPadding + 20.dp)) {
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            ArtworkImage(
                                url = p.imageUrl.takeIf { it.isNotEmpty() },
                                contentDescription = p.name,
                                modifier = Modifier.size(132.dp),
                                circular = true,
                            )
                            Spacer(Modifier.height(12.dp))
                            Text(p.name, style = MaterialTheme.typography.headlineMedium)
                            if (p.followersCount > 0L) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.followers_count, NumberFormat.getInstance().format(p.followersCount)),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (p.publicPlaylists.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.public_playlists),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                        items(p.publicPlaylists, key = { it.id }) { pl ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenPlaylist(pl.id) }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ArtworkImage(
                                    url = pl.images.bestUrl(160),
                                    contentDescription = pl.name,
                                    modifier = Modifier.size(52.dp),
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(pl.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(pl.ownerName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoodDetailScreen(
    title: String,
    browseId: String,
    params: String,
    container: AppContainer,
    bottomPadding: Dp,
    onBack: () -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onOpenAlbum: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onPlayTrack: (Track) -> Unit,
) {
    var shelves by remember(browseId, params) { mutableStateOf<List<Shelf>>(emptyList()) }
    var loading by remember(browseId, params) { mutableStateOf(true) }
    var error by remember(browseId, params) { mutableStateOf<String?>(null) }

    LaunchedEffect(browseId, params) {
        loading = true
        error = null
        runCatching { container.catalog.moodShelves(browseId, params) }
            .onSuccess { shelves = it }
            .onFailure { error = it.message ?: "Failed to load category" }
        loading = false
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null) }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        )
        when {
            loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
            error != null -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
            }
            else -> LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = bottomPadding + 20.dp)) {
                items(shelves, key = { "${it.id}_${it.title}" }) { shelf ->
                    ShelfSection(
                        shelf = shelf,
                        onItemClick = { card ->
                            when (card.kind) {
                                CardKind.PLAYLIST -> onOpenPlaylist(card.id)
                                CardKind.ALBUM -> onOpenAlbum(card.id)
                                CardKind.ARTIST -> onOpenArtist(card.id)
                                CardKind.TRACK -> card.track?.let(onPlayTrack)
                                CardKind.PODCAST, CardKind.PROFILE -> {}
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ReleaseCarousel(
    title: String,
    releases: List<Album>,
    onOpenAlbum: (String) -> Unit,
) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(releases, key = { it.id }) { al ->
                MediaCard(
                    item = CardItem(CardKind.ALBUM, al.id, al.name, listOfNotNull(al.releaseDate.takeIf { it.isNotEmpty() }, al.primaryType).joinToString(" • "), al.images),
                    onClick = { onOpenAlbum(al.id) },
                )
            }
        }
    }
}

@Composable
private fun PlayShuffleRow(
    enabled: Boolean,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onStartRadio: (() -> Unit)? = null,
    extraAction: (@Composable () -> Unit)? = null,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = onPlay,
                enabled = enabled,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.play_all))
            }
            OutlinedButton(onClick = onShuffle, enabled = enabled) {
                Icon(Icons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.shuffle_play))
            }
        }
        if (onStartRadio != null || extraAction != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onStartRadio != null) {
                    OutlinedButton(onClick = onStartRadio) {
                        Icon(Icons.Rounded.Radio, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_start_radio))
                    }
                }
                if (extraAction != null) extraAction()
            }
        }
    }
}
