package app.shadetube.android.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.core.HomePin
import app.shadetube.android.model.Album
import app.shadetube.android.model.Artist
import app.shadetube.android.model.LIKED_SONGS_URI
import app.shadetube.android.model.LibrarySortMode
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.PlaylistFolder
import app.shadetube.android.model.PlaylistTree
import app.shadetube.android.model.bestUrl
import app.shadetube.android.spotify.LibraryTreeRow
import app.shadetube.android.spotify.PlaylistTreeParser
import app.shadetube.android.spotify.SessionState
import app.shadetube.android.ui.components.AccountAvatarChip
import app.shadetube.android.ui.components.ArtworkImage
import app.shadetube.android.ui.components.EntityActionsBottomSheet
import app.shadetube.android.ui.components.PlaylistEditorDialog
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private enum class LibraryTab { PLAYLISTS, ALBUMS, ARTISTS }

private data class LibraryEntityMenuTarget(
    val kind: String, // "playlist" | "album" | "artist"
    val id: String,
    val title: String,
    val subtitle: String,
    val imageUrl: String?,
    val circular: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    container: AppContainer,
    bottomPadding: Dp,
    onOpenPlaylist: (String) -> Unit,
    onOpenAlbum: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenLogin: () -> Unit,
    onOpenAccountSwitcher: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenLocalFiles: () -> Unit,
    onOpenPodcasts: () -> Unit,
    onOpenAudiobooks: () -> Unit,
    onOpenStats: () -> Unit = {},
    onOpenTogether: () -> Unit = {},
    onOpenRadioSmart: () -> Unit = {},
) {
    val sessionState by container.spotifySession.state.collectAsState()
    val accounts by container.spotifySession.accounts.collectAsState()
    val activeAccountId by container.spotifySession.activeAccountId.collectAsState()
    val libraryRev by container.spotifySession.libraryRevision.collectAsState()
    val settings by container.settings.settings.collectAsState()
    val scope = rememberCoroutineScope()

    var tab by rememberSaveable { mutableStateOf(LibraryTab.PLAYLISTS) }
    var gridMode by rememberSaveable { mutableStateOf(false) }
    var filterText by rememberSaveable { mutableStateOf("") }
    var currentFolderId by rememberSaveable { mutableStateOf("") }
    var showCreateDialog by remember { mutableStateOf(false) }
    var entityMenuTarget by remember { mutableStateOf<LibraryEntityMenuTarget?>(null) }
    val homeLayout by container.homeLayout.layout.collectAsState()

    var playlists by remember { mutableStateOf<List<Playlist>>(emptyList()) }
    var playlistTree by remember { mutableStateOf(PlaylistTree()) }
    var albums by remember { mutableStateOf<List<Album>>(emptyList()) }
    var artists by remember { mutableStateOf<List<Artist>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun loadLibrary(isRefresh: Boolean = false) {
        if (sessionState !is SessionState.SignedIn) return
        if (isRefresh) refreshing = true else if (playlists.isEmpty()) loading = true
        error = null
        runCatching {
            coroutineScope {
                val p = async { container.spotifyApi.libraryPlaylistsWithTree() }
                val al = async { container.spotifyApi.libraryAlbums() }
                val ar = async { container.spotifyApi.libraryArtists() }
                Triple(p.await(), al.await(), ar.await())
            }
        }.onSuccess { (pRes, al, ar) ->
            playlists = pRes.playlists
            playlistTree = pRes.tree
            albums = al
            artists = ar
        }.onFailure {
            error = it.message ?: "Failed to load library"
        }
        loading = false
        refreshing = false
    }

    LaunchedEffect(sessionState, activeAccountId, libraryRev) {
        currentFolderId = ""
        if (sessionState is SessionState.SignedIn) {
            loadLibrary(isRefresh = false)
        }
    }

    if (sessionState !is SessionState.SignedIn) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottomPadding + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(stringResource(R.string.nav_library), style = MaterialTheme.typography.headlineMedium)
            }
            item {
                OfflineMediaHubRow(
                    onOpenDownloads = onOpenDownloads,
                    onOpenLocalFiles = onOpenLocalFiles,
                    onOpenPodcasts = onOpenPodcasts,
                    onOpenAudiobooks = onOpenAudiobooks,
                    onOpenStats = onOpenStats,
                    onOpenTogether = onOpenTogether,
                    onOpenRadioSmart = onOpenRadioSmart,
                )
            }
            item {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text(
                            text = stringResource(R.string.library_guest_title),
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.library_guest_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(16.dp))
                        Button(
                            onClick = onOpenLogin,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.connect_spotify))
                        }
                    }
                }
            }
        }
        return
    }

    val sortMode = settings.librarySortMode
    val q = filterText.trim().lowercase()

    fun sortPlaylists(list: List<Playlist>): List<Playlist> {
        val liked = list.filter { it.id == LIKED_SONGS_URI }
        val rest = list.filter { it.id != LIKED_SONGS_URI }
        val sortedRest = when (sortMode) {
            LibrarySortMode.RECENT -> rest
            LibrarySortMode.ADDED -> rest.sortedByDescending { it.addedAtSec }
            LibrarySortMode.ALPHABETICAL -> rest.sortedBy { it.name.lowercase() }
            LibrarySortMode.CREATOR -> rest.sortedWith(compareBy({ it.ownerName.lowercase() }, { it.name.lowercase() }))
        }
        return liked + sortedRest
    }

    val displayedPlaylistRows: List<LibraryTreeRow> = remember(playlists, playlistTree, currentFolderId, q, sortMode) {
        if (q.isNotEmpty()) {
            sortPlaylists(playlists.filter { it.name.lowercase().contains(q) || it.ownerName.lowercase().contains(q) })
                .map { LibraryTreeRow.PlaylistRow(it) }
        } else if (sortMode == LibrarySortMode.RECENT && playlistTree.folders.isNotEmpty()) {
            PlaylistTreeParser.rowsForFolder(playlists, playlistTree, currentFolderId)
        } else if (currentFolderId.isNotEmpty()) {
            val childRows = PlaylistTreeParser.rowsForFolder(playlists, playlistTree, currentFolderId)
            val folders = childRows.filterIsInstance<LibraryTreeRow.FolderRow>()
            val pls = sortPlaylists(childRows.filterIsInstance<LibraryTreeRow.PlaylistRow>().map { it.playlist })
            folders + pls.map { LibraryTreeRow.PlaylistRow(it) }
        } else {
            val rootFolders = playlistTree.folders.filter { it.parentId.isEmpty() }.map { LibraryTreeRow.FolderRow(it) }
            val rootPlaylists = sortPlaylists(playlists.filter { playlistTree.folderOf[it.id].isNullOrEmpty() })
                .map { LibraryTreeRow.PlaylistRow(it) }
            val likedRows = rootPlaylists.filter { it.playlist.id == LIKED_SONGS_URI }
            val otherRows = rootPlaylists.filter { it.playlist.id != LIKED_SONGS_URI }
            likedRows + rootFolders + otherRows
        }
    }

    val filteredAlbums = remember(albums, q, sortMode) {
        val base = albums.filter { q.isEmpty() || it.name.lowercase().contains(q) || it.artistLine.lowercase().contains(q) }
        when (sortMode) {
            LibrarySortMode.ALPHABETICAL -> base.sortedBy { it.name.lowercase() }
            LibrarySortMode.CREATOR -> base.sortedBy { it.artistLine.lowercase() }
            else -> base
        }
    }
    val filteredArtists = remember(artists, q, sortMode) {
        val base = artists.filter { q.isEmpty() || it.name.lowercase().contains(q) }
        if (sortMode == LibrarySortMode.ALPHABETICAL) base.sortedBy { it.name.lowercase() } else base
    }
    val activeFolder = playlistTree.folders.firstOrNull { it.id == currentFolderId }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (activeFolder != null && tab == LibraryTab.PLAYLISTS) {
                IconButton(onClick = { currentFolderId = activeFolder.parentId }) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                }
                Text(
                    text = activeFolder.name,
                    style = MaterialTheme.typography.headlineSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Text(
                    text = stringResource(R.string.nav_library),
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.weight(1f),
                )
            }
            IconButton(onClick = { showCreateDialog = true }) {
                Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.create_playlist))
            }
            IconButton(onClick = { gridMode = !gridMode }) {
                Icon(
                    imageVector = if (gridMode) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
                    contentDescription = null,
                )
            }
            AccountAvatarChip(
                sessionState = sessionState,
                accountsCount = accounts.size,
                onClick = onOpenAccountSwitcher,
            )
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                FilterChip(
                    selected = tab == LibraryTab.PLAYLISTS,
                    onClick = { tab = LibraryTab.PLAYLISTS },
                    label = { Text(stringResource(R.string.filter_playlists)) },
                )
            }
            item {
                FilterChip(
                    selected = tab == LibraryTab.ALBUMS,
                    onClick = { tab = LibraryTab.ALBUMS },
                    label = { Text(stringResource(R.string.filter_albums)) },
                )
            }
            item {
                FilterChip(
                    selected = tab == LibraryTab.ARTISTS,
                    onClick = { tab = LibraryTab.ARTISTS },
                    label = { Text(stringResource(R.string.filter_artists)) },
                )
            }
            item {
                FilterChip(
                    selected = false,
                    onClick = onOpenDownloads,
                    leadingIcon = { Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(stringResource(R.string.downloads_title)) },
                )
            }
            item {
                FilterChip(
                    selected = false,
                    onClick = onOpenLocalFiles,
                    leadingIcon = { Icon(Icons.Rounded.Folder, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(stringResource(R.string.local_files_title)) },
                )
            }
            item {
                FilterChip(
                    selected = false,
                    onClick = onOpenPodcasts,
                    leadingIcon = { Icon(Icons.Rounded.Podcasts, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(stringResource(R.string.podcasts_title)) },
                )
            }
            item {
                FilterChip(
                    selected = false,
                    onClick = onOpenAudiobooks,
                    leadingIcon = { Icon(Icons.Rounded.AutoStories, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(stringResource(R.string.audiobooks_title)) },
                )
            }
            item {
                FilterChip(
                    selected = false,
                    onClick = onOpenStats,
                    leadingIcon = { Icon(Icons.Rounded.BarChart, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(stringResource(R.string.stats_title)) },
                )
            }
            item {
                FilterChip(
                    selected = false,
                    onClick = onOpenRadioSmart,
                    leadingIcon = { Icon(Icons.Rounded.Radio, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(stringResource(R.string.radio_smart_title)) },
                )
            }
            item {
                FilterChip(
                    selected = false,
                    onClick = onOpenTogether,
                    leadingIcon = { Icon(Icons.Rounded.Groups, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(stringResource(R.string.together_title)) },
                )
            }
        }

        // Sort bar
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val sorts = listOf(
                LibrarySortMode.RECENT to R.string.sort_recent,
                LibrarySortMode.ADDED to R.string.sort_added,
                LibrarySortMode.ALPHABETICAL to R.string.sort_alpha,
                LibrarySortMode.CREATOR to R.string.sort_creator,
            )
            items(sorts) { (mode, resId) ->
                FilterChip(
                    selected = sortMode == mode,
                    onClick = { scope.launch { container.settings.setLibrarySortMode(mode) } },
                    label = { Text(stringResource(resId), style = MaterialTheme.typography.labelMedium) },
                )
            }
        }

        OutlinedTextField(
            value = filterText,
            onValueChange = { filterText = it },
            placeholder = { Text(stringResource(R.string.library_filter_hint)) },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = {
                if (filterText.isNotEmpty()) {
                    IconButton(onClick = { filterText = "" }) {
                        Icon(Icons.Rounded.Close, contentDescription = null)
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(999.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
        )

        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { scope.launch { loadLibrary(isRefresh = true) } },
            modifier = Modifier.fillMaxSize(),
        ) {
            when {
                loading && playlists.isEmpty() -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    }
                }
                error != null && playlists.isEmpty() -> {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = { scope.launch { loadLibrary() } }) {
                                Text(stringResource(R.string.retry))
                            }
                        }
                    }
                }
                gridMode -> {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 150.dp),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = bottomPadding + 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        when (tab) {
                            LibraryTab.PLAYLISTS -> items(
                                displayedPlaylistRows,
                                key = { row ->
                                    when (row) {
                                        is LibraryTreeRow.FolderRow -> "folder_${row.folder.id}"
                                        is LibraryTreeRow.PlaylistRow -> row.playlist.id
                                    }
                                },
                            ) { row ->
                                when (row) {
                                    is LibraryTreeRow.FolderRow -> FolderGridCard(
                                        folder = row.folder,
                                        onClick = { currentFolderId = row.folder.id },
                                    )
                                    is LibraryTreeRow.PlaylistRow -> {
                                        val pl = row.playlist
                                        LibraryGridCard(
                                            title = if (pl.id == LIKED_SONGS_URI) stringResource(R.string.liked_songs) else pl.name,
                                            subtitle = if (pl.countKnown) stringResource(R.string.songs_count, pl.totalTracks) else pl.ownerName,
                                            imageUrl = pl.images.bestUrl(320),
                                            isLikedCard = pl.id == LIKED_SONGS_URI,
                                            circular = false,
                                            onClick = { onOpenPlaylist(pl.id) },
                                        )
                                    }
                                }
                            }
                            LibraryTab.ALBUMS -> items(filteredAlbums, key = { it.id }) { al ->
                                LibraryGridCard(
                                    title = al.name,
                                    subtitle = al.artistLine,
                                    imageUrl = al.images.bestUrl(320),
                                    isLikedCard = false,
                                    circular = false,
                                    onClick = { onOpenAlbum(al.id) },
                                )
                            }
                            LibraryTab.ARTISTS -> items(filteredArtists, key = { it.id }) { ar ->
                                LibraryGridCard(
                                    title = ar.name,
                                    subtitle = stringResource(R.string.filter_artists),
                                    imageUrl = ar.images.bestUrl(320),
                                    isLikedCard = false,
                                    circular = true,
                                    onClick = { onOpenArtist(ar.id) },
                                )
                            }
                        }
                    }
                }
                else -> {
                    LazyColumn(
                        contentPadding = PaddingValues(top = 4.dp, bottom = bottomPadding + 16.dp),
                    ) {
                        when (tab) {
                            LibraryTab.PLAYLISTS -> items(
                                displayedPlaylistRows,
                                key = { row ->
                                    when (row) {
                                        is LibraryTreeRow.FolderRow -> "folder_${row.folder.id}"
                                        is LibraryTreeRow.PlaylistRow -> row.playlist.id
                                    }
                                },
                            ) { row ->
                                when (row) {
                                    is LibraryTreeRow.FolderRow -> FolderListRow(
                                        folder = row.folder,
                                        onClick = { currentFolderId = row.folder.id },
                                    )
                                    is LibraryTreeRow.PlaylistRow -> {
                                        val pl = row.playlist
                                        val title = if (pl.id == LIKED_SONGS_URI) stringResource(R.string.liked_songs) else pl.name
                                        val sub = if (pl.countKnown) stringResource(R.string.songs_count, pl.totalTracks) else pl.ownerName
                                        LibraryListRow(
                                            title = title,
                                            subtitle = sub,
                                            imageUrl = pl.images.bestUrl(160),
                                            isLikedCard = pl.id == LIKED_SONGS_URI,
                                            circular = false,
                                            onClick = { onOpenPlaylist(pl.id) },
                                            onMoreClick = {
                                                entityMenuTarget = LibraryEntityMenuTarget(
                                                    kind = "playlist",
                                                    id = pl.id,
                                                    title = title,
                                                    subtitle = sub,
                                                    imageUrl = pl.images.bestUrl(160),
                                                    circular = false,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                            LibraryTab.ALBUMS -> items(filteredAlbums, key = { it.id }) { al ->
                                LibraryListRow(
                                    title = al.name,
                                    subtitle = al.artistLine,
                                    imageUrl = al.images.bestUrl(160),
                                    isLikedCard = false,
                                    circular = false,
                                    onClick = { onOpenAlbum(al.id) },
                                    onMoreClick = {
                                        entityMenuTarget = LibraryEntityMenuTarget(
                                            kind = "album",
                                            id = al.id,
                                            title = al.name,
                                            subtitle = al.artistLine,
                                            imageUrl = al.images.bestUrl(160),
                                            circular = false,
                                        )
                                    },
                                )
                            }
                            LibraryTab.ARTISTS -> items(filteredArtists, key = { it.id }) { ar ->
                                val arSub = stringResource(R.string.filter_artists)
                                LibraryListRow(
                                    title = ar.name,
                                    subtitle = arSub,
                                    imageUrl = ar.images.bestUrl(160),
                                    isLikedCard = false,
                                    circular = true,
                                    onClick = { onOpenArtist(ar.id) },
                                    onMoreClick = {
                                        entityMenuTarget = LibraryEntityMenuTarget(
                                            kind = "artist",
                                            id = ar.id,
                                            title = ar.name,
                                            subtitle = arSub,
                                            imageUrl = ar.images.bestUrl(160),
                                            circular = true,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        PlaylistEditorDialog(
            title = stringResource(R.string.create_playlist),
            allowCoverEdit = false,
            onConfirm = { name, desc, _, _ ->
                showCreateDialog = false
                scope.launch {
                    container.spotifySession.createPlaylist(name, desc)
                        .onSuccess { uri -> onOpenPlaylist(uri) }
                }
            },
            onDismiss = { showCreateDialog = false },
        )
    }

    entityMenuTarget?.let { target ->
        EntityActionsBottomSheet(
            title = target.title,
            subtitle = target.subtitle,
            imageUrl = target.imageUrl,
            circular = target.circular,
            onDismiss = { entityMenuTarget = null },
            onStartRadio = {
                when (target.kind) {
                    "playlist" -> container.playbackController.startPlaylistRadio(target.id, target.title)
                    "album" -> container.playbackController.startAlbumRadio(target.id, target.title)
                    "artist" -> container.playbackController.startArtistRadio(target.id, target.title)
                }
            },
            onOpen = {
                when (target.kind) {
                    "playlist" -> onOpenPlaylist(target.id)
                    "album" -> onOpenAlbum(target.id)
                    "artist" -> onOpenArtist(target.id)
                }
            },
            onPinToHome = {
                container.homeLayout.togglePin(
                    HomePin(target.kind, target.id, target.title, target.subtitle, target.imageUrl.orEmpty()),
                )
            },
            isPinned = homeLayout.isPinned(target.kind, target.id),
        )
    }
}

@Composable
private fun FolderListRow(folder: PlaylistFolder, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(folder.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                stringResource(R.string.folder_playlists_count, folder.playlistCount),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FolderGridCard(folder: PlaylistFolder, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(48.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(folder.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            stringResource(R.string.folder_playlists_count, folder.playlistCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
private fun LibraryListRow(
    title: String,
    subtitle: String,
    imageUrl: String?,
    isLikedCard: Boolean,
    circular: Boolean,
    onClick: () -> Unit,
    onMoreClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = if (onMoreClick != null) 4.dp else 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isLikedCard && imageUrl.isNullOrBlank()) {
            LikedSongsTile(modifier = Modifier.size(56.dp))
        } else {
            ArtworkImage(
                url = imageUrl,
                contentDescription = title,
                modifier = Modifier.size(56.dp),
                circular = circular,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotEmpty()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
        if (onMoreClick != null) {
            IconButton(onClick = onMoreClick) {
                Icon(Icons.Rounded.MoreVert, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun LibraryGridCard(
    title: String,
    subtitle: String,
    imageUrl: String?,
    isLikedCard: Boolean,
    circular: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(4.dp),
        horizontalAlignment = if (circular) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        if (isLikedCard && imageUrl.isNullOrBlank()) {
            LikedSongsTile(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f),
            )
        } else {
            ArtworkImage(
                url = imageUrl,
                contentDescription = title,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f),
                circular = circular,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (subtitle.isNotEmpty()) {
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

@Composable
fun LikedSongsTile(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF450AF5), Color(0xFF8E8EE5), Color(0xFFDDFF47)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.Favorite,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(28.dp),
        )
    }
}

@Composable
private fun OfflineMediaHubRow(
    onOpenDownloads: () -> Unit,
    onOpenLocalFiles: () -> Unit,
    onOpenPodcasts: () -> Unit,
    onOpenAudiobooks: () -> Unit,
    onOpenStats: () -> Unit,
    onOpenTogether: () -> Unit,
    onOpenRadioSmart: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            HubTile(
                icon = Icons.Rounded.Download,
                label = stringResource(R.string.downloads_title),
                onClick = onOpenDownloads,
                modifier = Modifier.weight(1f),
            )
            HubTile(
                icon = Icons.Rounded.Folder,
                label = stringResource(R.string.local_files_title),
                onClick = onOpenLocalFiles,
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            HubTile(
                icon = Icons.Rounded.Podcasts,
                label = stringResource(R.string.podcasts_title),
                onClick = onOpenPodcasts,
                modifier = Modifier.weight(1f),
            )
            HubTile(
                icon = Icons.Rounded.AutoStories,
                label = stringResource(R.string.audiobooks_title),
                onClick = onOpenAudiobooks,
                modifier = Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            HubTile(
                icon = Icons.Rounded.BarChart,
                label = stringResource(R.string.stats_title),
                onClick = onOpenStats,
                modifier = Modifier.weight(1f),
            )
            HubTile(
                icon = Icons.Rounded.Radio,
                label = stringResource(R.string.radio_smart_title),
                onClick = onOpenRadioSmart,
                modifier = Modifier.weight(1f),
            )
        }
        HubTile(
            icon = Icons.Rounded.Groups,
            label = stringResource(R.string.together_title),
            onClick = onOpenTogether,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun HubTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Text(label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
