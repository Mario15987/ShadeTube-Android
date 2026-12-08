package app.shadetube.android.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shuffle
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
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.model.Track
import app.shadetube.android.smart.AiFilterMode
import app.shadetube.android.smart.CustomRadioStation
import app.shadetube.android.smart.DjSourceMode
import app.shadetube.android.smart.DjSteerAction
import app.shadetube.android.smart.PlaylistImportExport
import app.shadetube.android.smart.RadioAndStationsRepository
import app.shadetube.android.smart.RadioSeed
import app.shadetube.android.smart.RadioStation
import app.shadetube.android.smart.RuleClause
import app.shadetube.android.smart.RuleField
import app.shadetube.android.smart.RuleGroup
import app.shadetube.android.smart.RuleListDefinition
import app.shadetube.android.smart.RuleListEvaluator
import app.shadetube.android.smart.RuleOp
import app.shadetube.android.smart.RuleSortKey
import app.shadetube.android.smart.SmartReorderArc
import app.shadetube.android.smart.SmartReorderEngine
import app.shadetube.android.smart.TrackEvalContext
import app.shadetube.android.ui.components.ArtworkImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

private enum class RadioTab { INTERNET_RADIO, RADIO_BUILDER, SMART_QUEUES, SMART_LISTS_FILTERS }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RadioAndSmartScreen(
    container: AppContainer,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onPlayTracks: (List<Track>, Int) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountId by container.spotifySession.activeAccountId.collectAsState()
    val favStations by container.radioRepo.favoriteStations.collectAsState()
    val customStations by container.radioRepo.customStations.collectAsState()
    val namedQueues by container.queueManager.queues.collectAsState()
    val activeQueueId by container.queueManager.activeQueueId.collectAsState()
    val endlessRadio by container.queueManager.endlessRadioEnabled.collectAsState()
    val smartShuffle by container.queueManager.smartShuffleEnabled.collectAsState()
    val aiMode by container.contentFilters.aiFilterMode.collectAsState()
    val aiCount by container.contentFilters.aiArtists.collectAsState()
    val skipExplicit by container.contentFilters.skipExplicit.collectAsState()
    val blacklist by container.contentFilters.observeBlacklist(accountId).collectAsState(initial = emptyList())
    val snoozed by container.contentFilters.observeSnoozed(accountId).collectAsState(initial = emptyList())
    val ruleLists by container.contentFilters.observeRuleLists(accountId).collectAsState(initial = emptyList())
    val playbackState by container.playbackController.uiState.collectAsState()
    val djState by container.playbackController.djState.collectAsState()
    val appSettings by container.settings.settings.collectAsState()

    var tab by rememberSaveable { mutableStateOf(RadioTab.INTERNET_RADIO) }
    var djPrompt by rememberSaveable { mutableStateOf("") }
    var djSourceMode by rememberSaveable { mutableStateOf(DjSourceMode.ALL_ENABLED) }
    var radioQuery by rememberSaveable { mutableStateOf("") }
    var stations by remember { mutableStateOf<List<RadioStation>>(emptyList()) }
    var loadingStations by remember { mutableStateOf(false) }

    // Radio Builder state
    var stationName by remember { mutableStateOf("") }
    var seedInput by remember { mutableStateOf("") }
    var seeds by remember { mutableStateOf<List<RadioSeed>>(emptyList()) }
    var externalImportUrl by remember { mutableStateOf("") }

    // Quick Rule-List creator
    var newRuleName by remember { mutableStateOf("") }
    var newRuleQuery by remember { mutableStateOf("") }

    val playlistFileImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: return@launch
            val parsed = PlaylistImportExport.importText(text)
            val tracks = PlaylistImportExport.toPlaceholderTracks(parsed)
            if (tracks.isNotEmpty()) {
                onPlayTracks(tracks, 0)
                snackbarHostState.showSnackbar("Imported ${parsed.name} (${tracks.size} tracks)")
            } else {
                snackbarHostState.showSnackbar("No tracks found in playlist file")
            }
        }
    }

    LaunchedEffect(tab, radioQuery) {
        if (tab != RadioTab.INTERNET_RADIO) return@LaunchedEffect
        loadingStations = true
        if (radioQuery.isNotBlank()) delay(280L)
        stations = if (radioQuery.isBlank()) container.radioRepo.topInternetRadio()
        else container.radioRepo.searchInternetRadio(query = radioQuery)
        loadingStations = false
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.radio_smart_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null) }
            },
            actions = {
                IconButton(onClick = { playlistFileImporter.launch(arrayOf("*/*")) }) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = "Import M3U/CSV/XSPF/JSON")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(
                RadioTab.INTERNET_RADIO to R.string.tab_internet_radio,
                RadioTab.RADIO_BUILDER to R.string.tab_radio_builder,
                RadioTab.SMART_QUEUES to R.string.tab_named_queues,
                RadioTab.SMART_LISTS_FILTERS to R.string.tab_rules_filters,
            ).forEach { (t, resId) ->
                FilterChip(selected = tab == t, onClick = { tab = t }, label = { Text(stringResource(resId)) })
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (tab) {
                RadioTab.INTERNET_RADIO -> {
                    item {
                        OutlinedTextField(
                            value = radioQuery,
                            onValueChange = { radioQuery = it },
                            placeholder = { Text("Search radio-browser.info (jazz, lofi, rock…)") },
                            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                            trailingIcon = { if (loadingStations) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (favStations.isNotEmpty() && radioQuery.isBlank()) {
                        item { Text("Favorites", style = MaterialTheme.typography.titleMedium) }
                        items(favStations, key = { "fav_${it.stationUuid}" }) { st ->
                            RadioStationRow(
                                station = st,
                                isFav = true,
                                onToggleFav = { container.radioRepo.toggleFavoriteStation(st) },
                                onPlay = { onPlayTracks(listOf(RadioAndStationsRepository.toTrack(st)), 0) },
                            )
                        }
                        item { HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant) }
                    }
                    items(stations, key = { it.stationUuid }) { st ->
                        RadioStationRow(
                            station = st,
                            isFav = favStations.any { it.stationUuid == st.stationUuid },
                            onToggleFav = { container.radioRepo.toggleFavoriteStation(st) },
                            onPlay = { onPlayTracks(listOf(RadioAndStationsRepository.toTrack(st)), 0) },
                        )
                    }
                }
                RadioTab.RADIO_BUILDER -> {
                    // AI DJ card (integrating user taste, time of day, harmonic flow, and SoundCloud)
                    item {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = stringResource(R.string.ai_dj_title).uppercase(java.util.Locale.ROOT),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = stringResource(R.string.ai_dj_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                OutlinedTextField(
                                    value = djPrompt,
                                    onValueChange = { djPrompt = it },
                                    placeholder = { Text(stringResource(R.string.ai_dj_prompt_hint)) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (appSettings.soundCloudEnabled) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FilterChip(
                                            selected = djSourceMode == DjSourceMode.ALL_ENABLED,
                                            onClick = { djSourceMode = DjSourceMode.ALL_ENABLED },
                                            label = { Text(stringResource(R.string.ai_dj_include_sc)) },
                                        )
                                        FilterChip(
                                            selected = djSourceMode == DjSourceMode.SOUNDCLOUD_ONLY,
                                            onClick = { djSourceMode = DjSourceMode.SOUNDCLOUD_ONLY },
                                            label = { Text(stringResource(R.string.ai_dj_only_sc)) },
                                        )
                                        FilterChip(
                                            selected = djSourceMode == DjSourceMode.PRIMARY_ONLY,
                                            onClick = { djSourceMode = DjSourceMode.PRIMARY_ONLY },
                                            label = { Text(stringResource(R.string.source_spotify) + " / " + stringResource(R.string.source_ytmusic)) },
                                        )
                                    }
                                }
                                Button(
                                    enabled = !playbackState.isLoadingRadio && !djState.isLoadingBlock,
                                    onClick = {
                                        container.playbackController.startAiDj(
                                            vibePrompt = djPrompt,
                                            sourceMode = djSourceMode,
                                        )
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    if (playbackState.isLoadingRadio || djState.isLoadingBlock) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    Text(stringResource(R.string.ai_dj_start))
                                }
                                if (djState.active) {
                                    djState.currentBlock?.let { blk ->
                                        Text(
                                            text = "${blk.title} • ${blk.introLine}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedButton(
                                            enabled = !djState.isLoadingBlock,
                                            onClick = { container.playbackController.steerAiDj(DjSteerAction.NEXT_VIBE) },
                                        ) { Text(stringResource(R.string.ai_dj_steer_next_vibe)) }
                                        OutlinedButton(
                                            enabled = !djState.isLoadingBlock,
                                            onClick = { container.playbackController.steerAiDj(DjSteerAction.MORE_LIKE_THIS) },
                                        ) { Text(stringResource(R.string.ai_dj_steer_more_like)) }
                                        OutlinedButton(
                                            onClick = {
                                                scope.launch {
                                                    container.playbackController.saveAiDjSetAsPlaylist()
                                                        .onSuccess { snackbarHostState.showSnackbar("Saved DJ set: $it") }
                                                }
                                            },
                                        ) { Text(stringResource(R.string.ai_dj_save_playlist)) }
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("RADIO BUILDER (UP TO 5 SEEDS)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                OutlinedTextField(value = stationName, onValueChange = { stationName = it }, label = { Text("Station name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedTextField(value = seedInput, onValueChange = { seedInput = it }, label = { Text("Artist, track or mood seed") }, singleLine = true, modifier = Modifier.weight(1f))
                                    IconButton(
                                        enabled = seedInput.isNotBlank() && seeds.size < 5,
                                        onClick = {
                                            seeds = seeds + RadioSeed("artist", seedInput.trim())
                                            seedInput = ""
                                        },
                                    ) { Icon(Icons.Rounded.Add, contentDescription = null) }
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    seeds.forEach { s ->
                                        FilterChip(selected = true, onClick = { seeds = seeds - s }, label = { Text("${s.label} ×") })
                                    }
                                }
                                Button(
                                    enabled = seeds.isNotEmpty(),
                                    onClick = {
                                        val st = CustomRadioStation(
                                            id = UUID.randomUUID().toString(),
                                            name = stationName.ifBlank { seeds.joinToString(" + ") { it.label } },
                                            seeds = seeds,
                                        )
                                        container.radioRepo.saveCustomStation(st)
                                        scope.launch {
                                            val raw = container.radioRepo.generateStationTracks(st)
                                            val tracks = container.contentFilters.filterTracksForRecommendations(accountId, raw)
                                            if (tracks.isNotEmpty()) onPlayTracks(tracks, 0)
                                        }
                                        stationName = ""; seeds = emptyList()
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("Create & Play Radio") }
                            }
                        }
                    }
                    items(customStations, key = { it.id }) { st ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth().clickable {
                                scope.launch {
                                    val raw = container.radioRepo.generateStationTracks(st)
                                    val tracks = container.contentFilters.filterTracksForRecommendations(accountId, raw)
                                    if (tracks.isNotEmpty()) onPlayTracks(tracks, 0)
                                }
                            },
                        ) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Radio, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(st.name, style = MaterialTheme.typography.titleSmall)
                                    Text(st.seeds.joinToString(" • ") { it.label }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(onClick = { container.radioRepo.deleteCustomStation(st.id) }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
                                }
                            }
                        }
                    }
                    // External Playlist URL Import (Deezer / Apple Music / TIDAL)
                    item {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("IMPORT EXTERNAL PLAYLIST URL", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                OutlinedTextField(
                                    value = externalImportUrl,
                                    onValueChange = { externalImportUrl = it },
                                    placeholder = { Text("Deezer / Apple Music / TIDAL playlist URL") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedButton(
                                    enabled = externalImportUrl.startsWith("http"),
                                    onClick = {
                                        val u = externalImportUrl.trim()
                                        scope.launch {
                                            PlaylistImportExport.importFromExternalUrl(container.http, u)
                                                .onSuccess { pl ->
                                                    onPlayTracks(PlaylistImportExport.toPlaceholderTracks(pl), 0)
                                                    snackbarHostState.showSnackbar("Loaded ${pl.name} (${pl.tracks.size})")
                                                }
                                                .onFailure { snackbarHostState.showSnackbar(it.message ?: "Import failed") }
                                        }
                                    },
                                ) { Text("Import URL") }
                            }
                        }
                    }
                }
                RadioTab.SMART_QUEUES -> {
                    item {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(stringResource(R.string.settings_autoplay), style = MaterialTheme.typography.titleSmall)
                                    Switch(checked = endlessRadio, onCheckedChange = { enabled ->
                                        container.queueManager.setEndlessRadio(enabled)
                                        scope.launch { container.settings.setAutoplayEnabled(enabled) }
                                    })
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Smart Shuffle", style = MaterialTheme.typography.titleSmall)
                                    Switch(checked = smartShuffle, onCheckedChange = { container.queueManager.setSmartShuffle(it) })
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        enabled = playbackState.queue.size >= 3,
                                        onClick = {
                                            val reordered = SmartReorderEngine.reorder(playbackState.queue, emptyMap(), SmartReorderArc.FLOW)
                                            container.playbackController.replaceQueueOrder(reordered)
                                            scope.launch { snackbarHostState.showSnackbar("Queue smart-reordered by harmonic flow") }
                                        },
                                    ) {
                                        Icon(Icons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Smart Reorder")
                                    }
                                    OutlinedButton(
                                        enabled = namedQueues.size < 10,
                                        onClick = {
                                            scope.launch { container.queueManager.createQueue("Queue ${namedQueues.size + 1}") }
                                        },
                                    ) {
                                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Text("New Queue (${namedQueues.size}/10)")
                                    }
                                }
                            }
                        }
                    }
                    items(namedQueues, key = { it.id }) { q ->
                        val active = q.id == activeQueueId
                        Surface(
                            color = if (active) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) else MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth().clickable { container.playbackController.switchNamedQueue(q.id) },
                        ) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(q.name, style = MaterialTheme.typography.titleSmall, color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                    Text("${q.trackCount} tracks", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (namedQueues.size > 1) {
                                    IconButton(onClick = { scope.launch { container.queueManager.deleteQueue(q.id) } }) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
                                    }
                                }
                            }
                        }
                    }
                }
                RadioTab.SMART_LISTS_FILTERS -> {
                    // Content Filters: AI Music Filter, Skip Explicit, Blacklist, 30-day Snooze
                    item {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("CONTENT FILTERS (AI: ${aiCount.size} ARTISTS)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    AiFilterMode.entries.forEach { m ->
                                        FilterChip(selected = aiMode == m, onClick = { container.contentFilters.setAiFilterMode(m) }, label = { Text("AI: ${m.name}") })
                                    }
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Skip Explicit tracks", style = MaterialTheme.typography.titleSmall)
                                    Switch(checked = skipExplicit, onCheckedChange = { container.contentFilters.setSkipExplicit(it) })
                                }
                                Text("Blacklisted: ${blacklist.size} • Snoozed (30d): ${snoozed.size}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    // Quick Rule-Based Smart List creator
                    item {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("RULE-BASED SMART LISTS", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                OutlinedTextField(value = newRuleName, onValueChange = { newRuleName = it }, label = { Text("Smart List name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                OutlinedTextField(value = newRuleQuery, onValueChange = { newRuleQuery = it }, label = { Text("Artist or title contains…") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                Button(
                                    enabled = newRuleName.isNotBlank() && newRuleQuery.isNotBlank(),
                                    onClick = {
                                        val def = RuleListDefinition(
                                            id = UUID.randomUUID().toString(),
                                            name = newRuleName.trim(),
                                            groups = listOf(
                                                RuleGroup(
                                                    matchAll = false,
                                                    clauses = listOf(
                                                        RuleClause(RuleField.ARTIST, RuleOp.CONTAINS, newRuleQuery.trim()),
                                                        RuleClause(RuleField.TITLE, RuleOp.CONTAINS, newRuleQuery.trim()),
                                                    ),
                                                ),
                                            ),
                                            sortKey = RuleSortKey.FLOW,
                                        )
                                        scope.launch { container.contentFilters.saveRuleList(accountId, def) }
                                        newRuleName = ""; newRuleQuery = ""
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("Save Smart List") }
                            }
                        }
                    }
                    items(ruleLists, key = { it.id }) { entity ->
                        val def = remember(entity.definitionJson) { container.contentFilters.decodeRuleList(entity) }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth().clickable {
                                if (def != null) {
                                    val pool = playbackState.queue.map { TrackEvalContext(track = it) }
                                    val matched = RuleListEvaluator.evaluate(def, pool)
                                    if (matched.isNotEmpty()) onPlayTracks(matched, 0)
                                    else scope.launch { snackbarHostState.showSnackbar("No tracks in active pool matched rule") }
                                }
                            },
                        ) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(entity.name, style = MaterialTheme.typography.titleSmall)
                                    Text(def?.sortKey?.name ?: "FLOW", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(onClick = { scope.launch { container.contentFilters.deleteRuleList(entity.id) } }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null)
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
private fun RadioStationRow(
    station: RadioStation,
    isFav: Boolean,
    onToggleFav: () -> Unit,
    onPlay: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onPlay).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ArtworkImage(url = station.favicon, contentDescription = station.name, modifier = Modifier.size(46.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(station.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = listOf(station.country, station.codec, if (station.bitrate > 0) "${station.bitrate}k" else "").filter { it.isNotEmpty() }.joinToString(" • "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        IconButton(onClick = onToggleFav) {
            Icon(
                imageVector = if (isFav) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                contentDescription = null,
                tint = if (isFav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
