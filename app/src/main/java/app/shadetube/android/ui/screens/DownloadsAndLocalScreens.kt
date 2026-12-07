package app.shadetube.android.ui.screens

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.db.LocalTrackEntity
import app.shadetube.android.model.LIKED_SONGS_URI
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import app.shadetube.android.model.formatDurationMs
import app.shadetube.android.offline.AudioTagData
import app.shadetube.android.offline.DownloadFormat
import app.shadetube.android.offline.DownloadManager
import app.shadetube.android.offline.LocalLibraryScanner
import app.shadetube.android.offline.OfflineSyncManager
import app.shadetube.android.ui.components.ArtworkImage
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DownloadsScreen(
    container: AppContainer,
    bottomPadding: Dp,
    onBack: () -> Unit,
    onPlayTracks: (List<Track>, Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val downloads by container.downloadManager.downloads.collectAsState(initial = emptyList())
    val progressMap by container.downloadManager.progress.collectAsState()
    val syncRules by container.offlineSync.rules.collectAsState(initial = emptyList())
    val syncing by container.offlineSync.syncing.collectAsState()

    val completedTracks = remember(downloads) {
        downloads.filter { it.status == DownloadManager.STATUS_DONE }
            .mapNotNull { container.downloadManager.decodeTrack(it) }
    }
    val hasFailed = downloads.any { it.status == DownloadManager.STATUS_FAILED }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.downloads_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                }
            },
            actions = {
                if (hasFailed) {
                    TextButton(onClick = { container.downloadManager.retryFailed() }) {
                        Text(stringResource(R.string.download_retry_failed))
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Auto-sync rules card
            item {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.sync_rules_section).uppercase(),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            OutlinedButton(
                                enabled = !syncing,
                                onClick = { container.offlineSync.syncAllAsync(allowMetered = true) },
                            ) {
                                if (syncing) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.sync_now))
                            }
                        }
                        if (syncRules.none { it.id == LIKED_SONGS_URI } && container.spotifySession.isSignedIn) {
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        container.offlineSync.addRule(
                                            kind = OfflineSyncManager.KIND_LIKED,
                                            id = LIKED_SONGS_URI,
                                            name = "Liked Songs",
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.sync_add_liked))
                            }
                        }
                        syncRules.forEach { rule ->
                            Spacer(Modifier.height(8.dp))
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Spacer(Modifier.height(8.dp))
                            val count = container.offlineSync.decodeIdList(rule.trackIdsJson).size
                            val excl = container.offlineSync.decodeIdList(rule.excludedIdsJson).size
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(rule.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        text = "${rule.kind.uppercase()} • ${stringResource(R.string.sync_tracks_count, count)}" +
                                            (if (excl > 0) " • ${stringResource(R.string.sync_excluded_count, excl)}" else "") +
                                            (if (rule.paused) " • ${stringResource(R.string.sync_paused)}" else ""),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = { scope.launch { container.offlineSync.setRulePaused(rule.id, !rule.paused) } }) {
                                    Icon(
                                        imageVector = if (rule.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                        contentDescription = null,
                                    )
                                }
                                IconButton(onClick = { scope.launch { container.offlineSync.removeRule(rule.id, deleteTracks = false) } }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
                                }
                            }
                        }
                    }
                }
            }

            if (completedTracks.isNotEmpty()) {
                item {
                    Button(
                        onClick = { onPlayTracks(completedTracks, 0) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("${stringResource(R.string.play_all)} (${completedTracks.size})")
                    }
                }
            }

            if (downloads.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.nothing_here), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else {
                items(downloads, key = { it.trackId }) { entity ->
                    val track = remember(entity.trackJson) { container.downloadManager.decodeTrack(entity) }
                    val prog = progressMap[entity.trackId]
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = entity.status == DownloadManager.STATUS_DONE && track != null) {
                                val idx = completedTracks.indexOfFirst { it.id == entity.trackId }.coerceAtLeast(0)
                                onPlayTracks(completedTracks, idx)
                            },
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ArtworkImage(
                                    url = track?.album?.images?.bestUrl(160),
                                    contentDescription = track?.name,
                                    modifier = Modifier.size(46.dp),
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = track?.name ?: entity.trackId,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val sub = buildString {
                                        append(track?.artistLine.orEmpty())
                                        if (entity.status == DownloadManager.STATUS_DONE) {
                                            append(" • ${entity.format.uppercase()} • ${entity.sizeBytes / 1024} KB")
                                            if (entity.cutSegments > 0) append(" • -${entity.cutMs / 1000}s SB")
                                        } else if (entity.status == DownloadManager.STATUS_FAILED) {
                                            append(" • ${entity.error}")
                                        } else {
                                            append(" • ${entity.status}")
                                        }
                                    }
                                    Text(
                                        text = sub,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (entity.status == DownloadManager.STATUS_FAILED) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (entity.status == DownloadManager.STATUS_DONE) {
                                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { scope.launch { container.downloadManager.removeDownload(entity.trackId) } }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(20.dp))
                                }
                            }
                            if (prog != null) {
                                Spacer(Modifier.height(6.dp))
                                LinearProgressIndicator(progress = { prog }, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
    }
}

private enum class LocalTab { SONGS, FOLDERS, ALBUMS }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun LocalLibraryScreen(
    container: AppContainer,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onPlayLocal: (List<LocalTrackEntity>, Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val folders by container.localLibrary.folders.collectAsState()
    val allTracks by container.localLibrary.tracks.collectAsState(initial = emptyList())
    val scanning by container.localLibrary.scanning.collectAsState()

    var tab by rememberSaveable { mutableStateOf(LocalTab.SONGS) }
    var selectedFolderUri by rememberSaveable { mutableStateOf("") }
    var selectedAlbumName by rememberSaveable { mutableStateOf("") }
    var batchSelectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var tagEditorTargets by remember { mutableStateOf<List<LocalTrackEntity>>(emptyList()) }
    val tagSavedFmt = stringResource(R.string.tag_saved)

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            scope.launch { container.localLibrary.addFolder(uri) }
        }
    }

    val displayedTracks = remember(allTracks, tab, selectedFolderUri, selectedAlbumName) {
        when {
            tab == LocalTab.FOLDERS && selectedFolderUri.isNotEmpty() -> allTracks.filter { it.folderUri == selectedFolderUri }
            tab == LocalTab.ALBUMS && selectedAlbumName.isNotEmpty() -> allTracks.filter { it.albumName == selectedAlbumName }
            else -> allTracks
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Text(
                    when {
                        batchSelectedIds.isNotEmpty() -> "${batchSelectedIds.size} selected"
                        selectedAlbumName.isNotEmpty() -> selectedAlbumName
                        selectedFolderUri.isNotEmpty() -> folders.firstOrNull { it.uri == selectedFolderUri }?.displayName ?: stringResource(R.string.local_files_title)
                        else -> stringResource(R.string.local_files_title)
                    },
                )
            },
            navigationIcon = {
                IconButton(onClick = {
                    when {
                        batchSelectedIds.isNotEmpty() -> batchSelectedIds = emptySet()
                        selectedAlbumName.isNotEmpty() -> selectedAlbumName = ""
                        selectedFolderUri.isNotEmpty() -> selectedFolderUri = ""
                        else -> onBack()
                    }
                }) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                }
            },
            actions = {
                if (batchSelectedIds.isNotEmpty()) {
                    TextButton(onClick = {
                        tagEditorTargets = allTracks.filter { it.trackId in batchSelectedIds }
                    }) {
                        Text(stringResource(R.string.local_batch_edit, batchSelectedIds.size))
                    }
                } else {
                    IconButton(onClick = { scope.launch { container.localLibrary.rescanAll() } }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.local_rescan))
                    }
                    IconButton(onClick = { folderPicker.launch(null) }) {
                        Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.local_add_folder))
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        if (scanning) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = tab == LocalTab.SONGS,
                onClick = { tab = LocalTab.SONGS; selectedFolderUri = ""; selectedAlbumName = "" },
                label = { Text(stringResource(R.string.local_tab_songs)) },
            )
            FilterChip(
                selected = tab == LocalTab.FOLDERS,
                onClick = { tab = LocalTab.FOLDERS; selectedAlbumName = "" },
                label = { Text(stringResource(R.string.local_tab_folders)) },
            )
            FilterChip(
                selected = tab == LocalTab.ALBUMS,
                onClick = { tab = LocalTab.ALBUMS; selectedFolderUri = "" },
                label = { Text(stringResource(R.string.local_tab_albums)) },
            )
        }

        if (folders.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.nothing_here), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { folderPicker.launch(null) }) {
                        Icon(Icons.Rounded.Folder, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.local_add_folder))
                    }
                }
            }
        } else if (tab == LocalTab.FOLDERS && selectedFolderUri.isEmpty()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(folders, key = { it.uri }) { folder ->
                    val count = allTracks.count { it.folderUri == folder.uri }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().clickable { selectedFolderUri = folder.uri },
                    ) {
                        Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(folder.displayName, style = MaterialTheme.typography.titleSmall)
                                Text(stringResource(R.string.songs_count, count), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(onClick = { scope.launch { container.localLibrary.removeFolder(folder.uri) } }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
                            }
                        }
                    }
                }
            }
        } else if (tab == LocalTab.ALBUMS && selectedAlbumName.isEmpty()) {
            val albumsGrouped = remember(allTracks) { allTracks.groupBy { it.albumName }.entries.sortedBy { it.key.lowercase() } }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(albumsGrouped, key = { it.key }) { (albumName, tracks) ->
                    val sample = tracks.first()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedAlbumName = albumName }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ArtworkImage(
                            url = sample.coverCachePath.takeIf { it.isNotEmpty() }?.let { "file://$it" },
                            contentDescription = albumName,
                            modifier = Modifier.size(52.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(albumName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${sample.artistName} • ${stringResource(R.string.songs_count, tracks.size)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = bottomPadding + 24.dp),
            ) {
                itemsIndexed(displayedTracks, key = { _, t -> t.trackId }) { idx, entity ->
                    val isSelected = entity.trackId in batchSelectedIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = {
                                    if (batchSelectedIds.isNotEmpty()) {
                                        batchSelectedIds = if (isSelected) batchSelectedIds - entity.trackId else batchSelectedIds + entity.trackId
                                    } else {
                                        onPlayLocal(displayedTracks, idx)
                                    }
                                },
                                onLongClick = {
                                    batchSelectedIds = batchSelectedIds + entity.trackId
                                },
                            )
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (batchSelectedIds.isNotEmpty()) {
                            Checkbox(
                                checked = isSelected,
                                onCheckedChange = { checked ->
                                    batchSelectedIds = if (checked) batchSelectedIds + entity.trackId else batchSelectedIds - entity.trackId
                                },
                            )
                        }
                        ArtworkImage(
                            url = entity.coverCachePath.takeIf { it.isNotEmpty() }?.let { "file://$it" },
                            contentDescription = entity.title,
                            modifier = Modifier.size(46.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(entity.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${entity.artistName} • ${entity.albumName}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (entity.durationMs > 0) {
                            Text(formatDurationMs(entity.durationMs), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { tagEditorTargets = listOf(entity) }) {
                            Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.local_edit_tags), modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }

    if (tagEditorTargets.isNotEmpty()) {
        TagEditorDialog(
            targets = tagEditorTargets,
            onDismiss = { tagEditorTargets = emptyList() },
            onSave = { updates ->
                val list = tagEditorTargets
                tagEditorTargets = emptyList()
                batchSelectedIds = emptySet()
                scope.launch {
                    container.localLibrary.updateTagsForTracks(list, updates)
                        .onSuccess { count ->
                            snackbarHostState.showSnackbar(app.shadetube.android.core.SafeFormat.format(tagSavedFmt, count))
                        }
                        .onFailure { err -> snackbarHostState.showSnackbar(err.message ?: "Failed to save tags") }
                }
            },
        )
    }
}

@Composable
private fun TagEditorDialog(
    targets: List<LocalTrackEntity>,
    onDismiss: () -> Unit,
    onSave: (AudioTagData) -> Unit,
) {
    val context = LocalContext.current
    val single = targets.size == 1
    val first = targets.first()
    var title by remember { mutableStateOf(if (single) first.title else "") }
    var artist by remember { mutableStateOf(if (single) first.artistName else "") }
    var albumArtist by remember { mutableStateOf(if (single) first.albumArtist else "") }
    var album by remember { mutableStateOf(if (single) first.albumName else "") }
    var genre by remember { mutableStateOf(if (single) first.genre else "") }
    var year by remember { mutableStateOf(if (single) first.year else "") }
    var trackNum by remember { mutableStateOf(if (single && first.trackNumber > 0) first.trackNumber.toString() else "") }
    var discNum by remember { mutableStateOf(if (single && first.discNumber > 0) first.discNumber.toString() else "") }
    var bpm by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var coverBytes by remember { mutableStateOf<ByteArray?>(null) }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            runCatching {
                val bmp = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return@runCatching
                val out = ByteArrayOutputStream()
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, out)
                coverBytes = out.toByteArray()
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (single) stringResource(R.string.local_edit_tags)
                else stringResource(R.string.local_batch_edit, targets.size),
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (single) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text(stringResource(R.string.tag_title)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                OutlinedTextField(value = artist, onValueChange = { artist = it }, label = { Text(stringResource(R.string.tag_artist)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = albumArtist, onValueChange = { albumArtist = it }, label = { Text(stringResource(R.string.tag_album_artist)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = album, onValueChange = { album = it }, label = { Text(stringResource(R.string.tag_album)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = genre, onValueChange = { genre = it }, label = { Text(stringResource(R.string.tag_genre)) }, singleLine = true, modifier = Modifier.weight(1.4f))
                    OutlinedTextField(value = year, onValueChange = { year = it.take(4) }, label = { Text(stringResource(R.string.tag_year)) }, singleLine = true, modifier = Modifier.weight(1f))
                }
                if (single) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = trackNum, onValueChange = { trackNum = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.tag_track_num)) }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = discNum, onValueChange = { discNum = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.tag_disc_num)) }, singleLine = true, modifier = Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = bpm, onValueChange = { bpm = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.tag_bpm)) }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text(stringResource(R.string.tag_key)) }, singleLine = true, modifier = Modifier.weight(1f))
                    }
                }
                OutlinedButton(onClick = { imagePicker.launch("image/*") }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (coverBytes != null) "${stringResource(R.string.change_cover)} (${coverBytes!!.size / 1024} KB)" else stringResource(R.string.change_cover))
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(
                    AudioTagData(
                        title = title.takeIf { it.isNotBlank() },
                        artist = artist.takeIf { it.isNotBlank() },
                        albumArtist = albumArtist.takeIf { it.isNotBlank() },
                        album = album.takeIf { it.isNotBlank() },
                        genre = genre.takeIf { it.isNotBlank() },
                        year = year.takeIf { it.isNotBlank() },
                        trackNumber = trackNum.toIntOrNull(),
                        discNumber = discNum.toIntOrNull(),
                        bpm = bpm.toIntOrNull(),
                        initialKey = key.takeIf { it.isNotBlank() },
                        coverJpeg = coverBytes,
                    ),
                )
            }) {
                Text(stringResource(R.string.apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
