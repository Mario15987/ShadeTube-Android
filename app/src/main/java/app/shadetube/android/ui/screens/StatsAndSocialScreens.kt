package app.shadetube.android.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.model.Track
import app.shadetube.android.recognize.RecognizedSong
import app.shadetube.android.social.BlendEngine
import app.shadetube.android.social.BlendResult
import app.shadetube.android.social.BlendTasteProfile
import app.shadetube.android.spotify.SessionState
import app.shadetube.android.stats.ListeningStatsSummary
import app.shadetube.android.stats.LocalSmartMix
import app.shadetube.android.stats.StatsWindow
import app.shadetube.android.stats.WorldMapAtlas
import app.shadetube.android.stats.WrappedSummary
import app.shadetube.android.ui.components.ArtworkImage
import kotlinx.coroutines.launch
import java.time.Year

private enum class StatsSubTab { OVERVIEW, WRAPPED, HEATMAP, WORLD_MAP, MADE_FOR_YOU }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsScreen(
    container: AppContainer,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onPlayTracks: (List<Track>, Int) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountId by container.spotifySession.activeAccountId.collectAsState()

    var subTab by rememberSaveable { mutableStateOf(StatsSubTab.OVERVIEW) }
    var window by rememberSaveable { mutableStateOf(StatsWindow.DAYS_30) }
    var summary by remember { mutableStateOf(ListeningStatsSummary()) }
    var wrappedYear by rememberSaveable { mutableIntStateOf(Year.now().value) }
    var wrapped by remember { mutableStateOf<WrappedSummary?>(null) }
    var countryCounts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var localMixes by remember { mutableStateOf<List<LocalSmartMix>>(emptyList()) }
    var refreshNonce by remember { mutableIntStateOf(0) }

    val historyImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "history.json"
            val stream = context.contentResolver.openInputStream(uri)
            if (stream != null) {
                container.statsRepo.importHistoryStream(accountId, name, stream)
                    .onSuccess { count ->
                        refreshNonce++
                        snackbarHostState.showSnackbar("Imported $count streams")
                    }
                    .onFailure { snackbarHostState.showSnackbar(it.message ?: "Import failed") }
            }
        }
    }

    LaunchedEffect(accountId, window, wrappedYear, subTab, refreshNonce) {
        summary = container.statsRepo.computeSummary(accountId, window)
        if (subTab == StatsSubTab.WRAPPED) {
            wrapped = container.statsRepo.computeYearlyWrapped(accountId, wrappedYear)
        } else if (subTab == StatsSubTab.WORLD_MAP) {
            countryCounts = container.statsRepo.computeArtistWorldMapCounts(accountId)
        } else if (subTab == StatsSubTab.MADE_FOR_YOU) {
            localMixes = container.statsRepo.buildLocalMadeForYou(accountId)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.stats_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null) }
            },
            actions = {
                IconButton(onClick = { historyImporter.launch(arrayOf("application/zip", "application/json", "text/*", "*/*")) }) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = stringResource(R.string.stats_import_history))
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(
                StatsSubTab.OVERVIEW to R.string.stats_tab_overview,
                StatsSubTab.WRAPPED to R.string.stats_tab_wrapped,
                StatsSubTab.HEATMAP to R.string.stats_tab_heatmap,
                StatsSubTab.WORLD_MAP to R.string.stats_tab_map,
                StatsSubTab.MADE_FOR_YOU to R.string.stats_tab_mixes,
            ).forEach { (t, resId) ->
                FilterChip(
                    selected = subTab == t,
                    onClick = { subTab = t },
                    label = { Text(stringResource(resId), maxLines = 1) },
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (subTab) {
                StatsSubTab.OVERVIEW -> {
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(StatsWindow.DAYS_7 to "7d", StatsWindow.DAYS_30 to "30d", StatsWindow.ALL_TIME to "All").forEach { (w, lbl) ->
                                FilterChip(selected = window == w, onClick = { window = w }, label = { Text(lbl) })
                            }
                        }
                    }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            StatMetricCard("${summary.totalPlays}", stringResource(R.string.stats_streams), Modifier.weight(1f))
                            StatMetricCard("${summary.totalMs / 60_000L}m", stringResource(R.string.stats_minutes), Modifier.weight(1f))
                            StatMetricCard("${summary.uniqueArtists}", stringResource(R.string.filter_artists), Modifier.weight(1f))
                        }
                    }
                    if (summary.topTracks.isNotEmpty()) {
                        item { Text(stringResource(R.string.stats_top_tracks), style = MaterialTheme.typography.titleMedium) }
                        items(summary.topTracks.take(10), key = { it.id }) { item ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                ArtworkImage(url = item.imageUrl, contentDescription = item.title, modifier = Modifier.size(44.dp))
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                                Text("${item.playCount}×", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                    if (summary.topArtists.isNotEmpty()) {
                        item { Text(stringResource(R.string.stats_top_artists), style = MaterialTheme.typography.titleMedium) }
                        items(summary.topArtists.take(10), key = { "a_${it.id}" }) { item ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Text("${item.playCount}× • ${item.totalMs / 60_000L}m", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
                StatsSubTab.WRAPPED -> {
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val nowYr = Year.now().value
                            listOf(nowYr, nowYr - 1, nowYr - 2).forEach { y ->
                                FilterChip(selected = wrappedYear == y, onClick = { wrappedYear = y }, label = { Text("$y") })
                            }
                        }
                    }
                    wrapped?.let { w ->
                        item {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("${w.year} Wrapped • ${w.listeningPersonality}", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
                                    Text("${w.totalMinutes} min • ${w.totalPlays} streams • Peak ${w.peakHour}:00", style = MaterialTheme.typography.titleMedium)
                                    w.topArtist?.let { Text("#1 Artist: ${it.title} (${it.playCount} plays)", style = MaterialTheme.typography.bodyLarge) }
                                    w.topTrack?.let { Text("#1 Song: ${it.title} — ${it.subtitle} (${it.playCount} plays)", style = MaterialTheme.typography.bodyLarge) }
                                    w.topAlbum?.let { Text("#1 Album: ${it.title}", style = MaterialTheme.typography.bodyMedium) }
                                }
                            }
                        }
                    }
                }
                StatsSubTab.HEATMAP -> {
                    item {
                        Text(stringResource(R.string.stats_heatmap_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        ListeningHeatmap7x24(heatmap = summary.heatmap7x24, accent = MaterialTheme.colorScheme.primary)
                    }
                }
                StatsSubTab.WORLD_MAP -> {
                    item {
                        val atlas = container.statsRepo.atlas
                        if (atlas != null) {
                            WorldMapCanvas(atlas = atlas, countryCounts = countryCounts, accent = MaterialTheme.colorScheme.primary)
                        } else {
                            Text("world.bin asset unavailable", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(countryCounts.entries.sortedByDescending { it.value }.take(15), key = { it.key }) { (cc, count) ->
                        val label = container.statsRepo.atlas?.countryName(cc) ?: cc
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("$label ($cc)", style = MaterialTheme.typography.titleSmall)
                            Text("$count plays", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
                StatsSubTab.MADE_FOR_YOU -> {
                    if (localMixes.isEmpty()) {
                        item { Text(stringResource(R.string.nothing_here), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    } else {
                        items(localMixes, key = { it.id }) { mix ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().clickable { onPlayTracks(mix.tracks, 0) },
                            ) {
                                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(mix.title, style = MaterialTheme.typography.titleMedium)
                                        Text(mix.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                                    }
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatMetricCard(value: String, label: String, modifier: Modifier = Modifier) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = modifier) {
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(value, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ListeningHeatmap7x24(heatmap: Array<IntArray>, accent: Color) {
    val maxVal = heatmap.maxOfOrNull { row -> row.maxOrNull() ?: 0 }?.coerceAtLeast(1) ?: 1
    val days = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (d in 0 until 7) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(days[d], style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(32.dp))
                for (h in 0 until 24) {
                    val v = heatmap[d][h].toFloat() / maxVal.toFloat()
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(18.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(if (v <= 0f) Color.White.copy(alpha = 0.06f) else accent.copy(alpha = 0.2f + v * 0.8f)),
                    )
                }
            }
        }
    }
}

@Composable
fun WorldMapCanvas(
    atlas: WorldMapAtlas,
    countryCounts: Map<String, Int>,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val maxCount = (countryCounts.values.maxOrNull() ?: 1).coerceAtLeast(1)
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.fillMaxWidth().aspectRatio(1.9f),
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(8.dp)) {
            val mapW = (atlas.maxX - atlas.minX).coerceAtLeast(1e-4f)
            val mapH = (atlas.maxY - atlas.minY).coerceAtLeast(1e-4f)
            val scale = minOf(size.width / mapW, size.height / mapH)
            val offX = (size.width - mapW * scale) * 0.5f - atlas.minX * scale
            val offY = (size.height - mapH * scale) * 0.5f - atlas.minY * scale

            val baseFill = Color.White.copy(alpha = 0.12f)
            val border = Color.Black.copy(alpha = 0.45f)

            for (country in atlas.countries) {
                val plays = countryCounts[country.code] ?: 0
                val fill = if (plays > 0) {
                    val t = (plays.toFloat() / maxCount.toFloat()).coerceIn(0.25f, 1f)
                    accent.copy(alpha = t)
                } else baseFill

                if (country.isPoint) {
                    if (plays > 0) {
                        drawCircle(fill, radius = 3.dp.toPx(), center = Offset(country.label.x * scale + offX, country.label.y * scale + offY))
                    }
                    continue
                }
                for (ring in country.rings) {
                    if (ring.size < 3) continue
                    val path = Path()
                    ring.forEachIndexed { idx, pt ->
                        val sx = pt.x * scale + offX
                        val sy = pt.y * scale + offY
                        if (idx == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
                    }
                    path.close()
                    drawPath(path, color = fill)
                    drawPath(path, color = border, style = Stroke(width = 0.6f))
                }
            }
        }
    }
}

// ==================== LISTEN TOGETHER, BLEND, CAST, WEB REMOTE & SHAZAM ====================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TogetherAndConnectScreen(
    container: AppContainer,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onPlayTracks: (List<Track>, Int) -> Unit,
    onSearchRecognized: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val jamState by container.listenTogether.state.collectAsState()
    val pendingBlend by container.listenTogether.pendingBlendOffer.collectAsState()
    val castDevices by container.castEngine.devices.collectAsState()
    val activeCast by container.castEngine.activeDevice.collectAsState()
    val remoteState by container.webRemote.state.collectAsState()
    val playbackState by container.playbackController.uiState.collectAsState()
    val sessionState by container.spotifySession.state.collectAsState()

    val displayName = (sessionState as? SessionState.SignedIn)?.profile?.name?.ifBlank { "ShadeTube User" } ?: "ShadeTube User"

    var joinLink by remember { mutableStateOf("") }
    var blendResult by remember { mutableStateOf<BlendResult?>(null) }
    var scanningCast by remember { mutableStateOf(false) }
    var recognizing by remember { mutableStateOf(false) }
    var recognizedSong by remember { mutableStateOf<RecognizedSong?>(null) }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            scope.launch {
                recognizing = true
                recognizedSong = null
                container.shazam.recognizeFromMicrophone(5)
                    .onSuccess { song ->
                        recognizedSong = song
                        if (song == null) snackbarHostState.showSnackbar("No song matched")
                    }
                    .onFailure { snackbarHostState.showSnackbar(it.message ?: "Recognition error") }
                recognizing = false
            }
        }
    }

    fun copyToClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ShadeTube", text))
        scope.launch { snackbarHostState.showSnackbar("Copied to clipboard") }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.together_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null) }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. Listen Together & Serverless Blend (E2EE MQTT/WSS)
            item {
                ConnectCard(title = stringResource(R.string.jam_section), icon = Icons.Rounded.Groups) {
                    if (jamState.inviteLink.isNotEmpty()) {
                        Text("${jamState.statusMessage} • Peers: ${jamState.peerCount}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(jamState.inviteLink, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            IconButton(onClick = { copyToClipboard(jamState.inviteLink) }) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                        }
                        if (jamState.isHost) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Allow guests to control playback", style = MaterialTheme.typography.bodySmall)
                                Switch(checked = jamState.allowGuestControl, onCheckedChange = { container.listenTogether.setAllowGuestControl(it) })
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    val accId = container.spotifySession.activeAccountId.value
                                    val stats = container.statsRepo.computeSummary(accId, StatsWindow.ALL_TIME)
                                    val profile = BlendTasteProfile(
                                        displayName = displayName,
                                        topArtists = stats.topArtists.take(20).map { it.title },
                                        topTracks = playbackState.queue.take(25),
                                    )
                                    container.listenTogether.sendBlendProfile(profile)
                                    snackbarHostState.showSnackbar("Sent encrypted taste profile for Blend")
                                }
                            }) { Text("Send Blend") }
                            OutlinedButton(onClick = { container.listenTogether.leaveRoom() }) { Text("Leave") }
                        }
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { container.listenTogether.createRoom(displayName, isBlend = false) }) {
                                Text("Host Jam")
                            }
                            OutlinedButton(onClick = { container.listenTogether.createRoom(displayName, isBlend = true) }) {
                                Text("Start Blend")
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = joinLink,
                            onValueChange = { joinLink = it },
                            placeholder = { Text("shadetube://jam/...#k=...") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedButton(
                            enabled = joinLink.isNotBlank(),
                            onClick = {
                                if (!container.listenTogether.joinRoomByLink(joinLink, displayName)) {
                                    scope.launch { snackbarHostState.showSnackbar("Invalid invite link") }
                                }
                            },
                        ) { Text("Join room") }
                    }
                    blendResult?.let { br ->
                        Spacer(Modifier.height(8.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Spacer(Modifier.height(8.dp))
                        Text("Blend: ${br.title} • ${br.matchScorePercent}% match!", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                        if (br.sharedArtists.isNotEmpty()) {
                            Text("Shared: ${br.sharedArtists.take(5).joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.height(6.dp))
                        Button(onClick = { onPlayTracks(br.mergedTracks, 0) }) { Text("Play Blend (${br.mergedTracks.size})") }
                    }
                }
            }

            // 2. Song Recognition (Shazam fingerprint-only)
            item {
                ConnectCard(title = stringResource(R.string.shazam_section), icon = Icons.Rounded.GraphicEq) {
                    Text(stringResource(R.string.shazam_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    Button(
                        enabled = !recognizing,
                        onClick = {
                            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                            if (granted) {
                                scope.launch {
                                    recognizing = true
                                    recognizedSong = null
                                    container.shazam.recognizeFromMicrophone(5)
                                        .onSuccess { song ->
                                            recognizedSong = song
                                            if (song == null) snackbarHostState.showSnackbar("No song matched")
                                        }
                                        .onFailure { snackbarHostState.showSnackbar(it.message ?: "Recognition error") }
                                    recognizing = false
                                }
                            } else {
                                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (recognizing) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            Spacer(Modifier.width(8.dp))
                            Text("Listening (5s)…")
                        } else {
                            Text(stringResource(R.string.shazam_listen_btn))
                        }
                    }
                    recognizedSong?.let { song ->
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { onSearchRecognized("${song.artist} ${song.title}") },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ArtworkImage(url = song.coverUrl, contentDescription = song.title, modifier = Modifier.size(48.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(song.title, style = MaterialTheme.typography.titleSmall)
                                Text(song.artist, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text("Play", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }

            // 3. Cast (Chromecast CASTV2 & UPnP / DLNA / Sonos)
            item {
                ConnectCard(title = stringResource(R.string.cast_section), icon = Icons.Rounded.Cast) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !scanningCast,
                            onClick = {
                                scope.launch {
                                    scanningCast = true
                                    container.castEngine.discoverDevices()
                                    scanningCast = false
                                }
                            },
                        ) {
                            Text(if (scanningCast) "Scanning LAN…" else "Scan speakers")
                        }
                        if (activeCast != null) {
                            OutlinedButton(onClick = { container.castEngine.disconnect() }) { Text("Return to phone") }
                        }
                    }
                    activeCast?.let { dev ->
                        Spacer(Modifier.height(6.dp))
                        Text("Casting to ${dev.name} (${dev.protocol.name})", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    castDevices.forEach { dev ->
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                val cur = playbackState.currentTrack
                                val url = playbackState.streamInfo?.url
                                if (cur != null && !url.isNullOrEmpty()) {
                                    scope.launch {
                                        container.castEngine.castStream(dev, cur, url)
                                            .onSuccess { snackbarHostState.showSnackbar("Casting to ${dev.name}") }
                                            .onFailure { snackbarHostState.showSnackbar(it.message ?: "Cast failed") }
                                    }
                                } else {
                                    scope.launch { snackbarHostState.showSnackbar("Play a track first to cast") }
                                }
                            }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(dev.name, style = MaterialTheme.typography.titleSmall)
                                Text("${dev.host}:${dev.port} • ${dev.protocol.name}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text("Cast", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }

            // 4. Wi-Fi Web Remote (LAN HTTP/1.1 + SSE)
            item {
                ConnectCard(title = stringResource(R.string.remote_section), icon = Icons.Rounded.QrCode2) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(if (remoteState.running) "Running • ${remoteState.pairedDevicesCount} paired" else "Stopped", style = MaterialTheme.typography.titleSmall)
                        Switch(
                            checked = remoteState.running,
                            onCheckedChange = { on -> if (on) container.webRemote.start() else container.webRemote.stop() },
                        )
                    }
                    if (remoteState.running) {
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(remoteState.pairingUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 2, modifier = Modifier.weight(1f))
                            IconButton(onClick = { copyToClipboard(remoteState.pairingUrl) }) {
                                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    // Blend Consent Preview Dialog
    pendingBlend?.let { peer ->
        AlertDialog(
            onDismissRequest = { container.listenTogether.dismissBlendOffer() },
            title = { Text("Blend with ${peer.displayName}?") },
            text = {
                Text("Top artists: ${peer.topArtists.take(5).joinToString(", ")}\nTracks: ${peer.topTracks.size}")
            },
            confirmButton = {
                Button(onClick = {
                    scope.launch {
                        val accId = container.spotifySession.activeAccountId.value
                        val myStats = container.statsRepo.computeSummary(accId, StatsWindow.ALL_TIME)
                        val mine = BlendTasteProfile(displayName, myStats.topArtists.take(20).map { it.title }, playbackState.queue.take(25))
                        blendResult = BlendEngine.mergeProfiles(mine, peer)
                        container.listenTogether.dismissBlendOffer()
                    }
                }) { Text("Merge Blend") }
            },
            dismissButton = {
                TextButton(onClick = { container.listenTogether.dismissBlendOffer() }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun ConnectCard(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    content: @Composable () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(title.uppercase(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}
