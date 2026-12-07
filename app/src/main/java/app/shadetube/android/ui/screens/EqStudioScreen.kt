package app.shadetube.android.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Usb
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.audio.AutoEqEntry
import app.shadetube.android.audio.CrossfeedMode
import app.shadetube.android.audio.GraphicEqDsp
import app.shadetube.android.audio.LoudnessMode
import app.shadetube.android.audio.ParametricEqDsp
import app.shadetube.android.audio.TransitionMode
import app.shadetube.android.core.CallFocusMode
import app.shadetube.android.playback.OutputDeviceType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EqStudioScreen(
    container: AppContainer,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onOpenOutputPicker: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by container.settings.settings.collectAsState()
    val playbackState by container.playbackController.uiState.collectAsState()
    val activeDevice by container.deviceMonitor.activeDevice.collectAsState()
    val autoEqBindings by container.autoEq.bindings.collectAsState()

    val currentDeviceBinding = autoEqBindings[activeDevice.id]

    // AutoEq search state
    var autoEqQuery by remember { mutableStateOf("") }
    var autoEqResults by remember { mutableStateOf<List<AutoEqEntry>>(emptyList()) }
    var autoEqSearching by remember { mutableStateOf(false) }
    var autoEqApplyingPath by remember { mutableStateOf<String?>(null) }

    val appliedFmt = stringResource(R.string.autoeq_applied)

    // Compute live auto-headroom preview from current bands
    val eqHeadroomDb = remember(settings.eqEnabled, settings.eqBandsDb) {
        if (!settings.eqEnabled) 0.0
        else GraphicEqDsp().apply {
            configure(48_000, 2)
            setParams(true, settings.eqPreampDb, settings.eqBandsDb.toFloatArray())
        }.currentHeadroomDb()
    }

    LaunchedEffect(autoEqQuery) {
        if (autoEqQuery.trim().length < 2) {
            autoEqResults = emptyList()
            autoEqSearching = false
            return@LaunchedEffect
        }
        autoEqSearching = true
        delay(220L)
        autoEqResults = runCatching { container.autoEq.search(autoEqQuery, limit = 25) }.getOrDefault(emptyList())
        autoEqSearching = false
    }

    val apoImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: error("Cannot read file")
                val fileName = uri.lastPathSegment?.substringAfterLast('/')?.removeSuffix(".txt") ?: "Custom APO"
                val parsed = ParametricEqDsp.parseApoText(text, name = fileName, source = "Equalizer APO")
                if (parsed.profile.filters.isEmpty()) error("No valid Filter lines found")
                container.autoEq.setDeviceBinding(activeDevice.id, activeDevice.name, parsed.profile, enabled = true)
                snackbarHostState.showSnackbar(app.shadetube.android.core.SafeFormat.format(appliedFmt, parsed.profile.name, activeDevice.name))
            }.onFailure { err ->
                snackbarHostState.showSnackbar(err.message ?: "Import failed")
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.audio_studio_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Active Output Device & Hardware Telemetry
            item {
                StudioCard(title = stringResource(R.string.output_device_section)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val icon = when (activeDevice.type) {
                            OutputDeviceType.BLUETOOTH -> Icons.Rounded.BluetoothAudio
                            OutputDeviceType.USB_DAC -> Icons.Rounded.Usb
                            OutputDeviceType.WIRED_HEADSET -> Icons.Rounded.Headphones
                            else -> Icons.Rounded.Speaker
                        }
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(activeDevice.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val fmt = playbackState.liveFormat
                            val streamDetail = buildString {
                                append(activeDevice.detail)
                                if (fmt.codec.isNotEmpty()) append(" • ${fmt.codec}")
                                if (fmt.sampleRateLabel.isNotEmpty()) append(" ${fmt.sampleRateLabel}")
                                if (fmt.bitrateKbps > 0) append(" ${fmt.bitrateKbps} kbps")
                            }
                            Text(
                                text = streamDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onOpenOutputPicker) {
                            Text(stringResource(R.string.output_picker_title))
                        }
                        OutlinedButton(onClick = { container.deviceMonitor.openSystemOutputSwitcher(context) }) {
                            Text(stringResource(R.string.output_system_switcher))
                        }
                    }
                }
            }

            // 2. 10-Band Graphic Equalizer
            item {
                StudioCard(title = stringResource(R.string.eq_section)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.eq_enable), style = MaterialTheme.typography.titleSmall)
                            if (eqHeadroomDb > 0.05) {
                                Text(
                                    text = stringResource(R.string.eq_headroom, eqHeadroomDb),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        Switch(
                            checked = settings.eqEnabled,
                            onCheckedChange = { scope.launch { container.settings.setEqEnabled(it) } },
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(GraphicEqDsp.PRESETS, key = { it.id }) { preset ->
                            FilterChip(
                                selected = settings.eqPresetId == preset.id,
                                onClick = {
                                    scope.launch {
                                        if (!settings.eqEnabled) container.settings.setEqEnabled(true)
                                        container.settings.setEqPreset(preset.id)
                                    }
                                },
                                label = { Text(preset.name) },
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.eq_preamp, settings.eqPreampDb),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = {
                            scope.launch {
                                container.settings.setEqPreampDb(0f)
                                container.settings.setEqPreset("flat")
                            }
                        }) {
                            Text(stringResource(R.string.eq_reset))
                        }
                    }
                    HorizontalStudioSlider(
                        value = settings.eqPreampDb,
                        onValueChange = { v -> scope.launch { container.settings.setEqPreampDb((v * 2f).roundToInt() / 2f) } },
                        valueRange = -12f..12f,
                        enabled = settings.eqEnabled,
                    )

                    Spacer(Modifier.height(6.dp))
                    // 10 crisp true-vertical EQ band sliders
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        GraphicEqDsp.BAND_LABELS.forEachIndexed { idx, label ->
                            val db = settings.eqBandsDb.getOrElse(idx) { 0f }
                            Column(
                                modifier = Modifier.weight(1f),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = if (db == 0f) "0" else "%+.0f".format(Locale.US, db),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (settings.eqEnabled && db != 0f) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                VerticalEqBandSlider(
                                    value = db,
                                    onValueChange = { v ->
                                        val snapped = (v * 2f).roundToInt() / 2f
                                        val next = settings.eqBandsDb.toMutableList()
                                        if (idx < next.size) {
                                            next[idx] = snapped
                                            scope.launch { container.settings.setEqBands(next, "custom") }
                                        }
                                    },
                                    enabled = settings.eqEnabled,
                                    modifier = Modifier.height(140.dp).fillMaxWidth(),
                                )
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // 3. AutoEq Headphone Correction (Per-Device)
            item {
                StudioCard(title = stringResource(R.string.autoeq_section)) {
                    Text(
                        text = stringResource(R.string.autoeq_bound_to, activeDevice.name),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    if (currentDeviceBinding != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(currentDeviceBinding.profile.name, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    text = "${currentDeviceBinding.profile.source} • ${currentDeviceBinding.profile.filters.size} filters • preamp ${"%.1f".format(Locale.US, currentDeviceBinding.profile.preampDb)} dB",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = currentDeviceBinding.enabled,
                                onCheckedChange = { container.autoEq.setDeviceEnabled(activeDevice.id, it) },
                            )
                            IconButton(onClick = { container.autoEq.removeDeviceBinding(activeDevice.id) }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.autoeq_remove))
                            }
                        }
                    } else {
                        Text(
                            text = stringResource(R.string.autoeq_no_profile),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = autoEqQuery,
                        onValueChange = { autoEqQuery = it },
                        placeholder = { Text(stringResource(R.string.autoeq_search_hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        trailingIcon = {
                            if (autoEqSearching) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (autoEqResults.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            autoEqResults.take(10).forEach { entry ->
                                val isApplying = autoEqApplyingPath == entry.path
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !isApplying) {
                                            autoEqApplyingPath = entry.path
                                            scope.launch {
                                                container.autoEq.fetchProfile(entry)
                                                    .onSuccess { prof ->
                                                        container.autoEq.setDeviceBinding(activeDevice.id, activeDevice.name, prof, true)
                                                        autoEqQuery = ""
                                                        autoEqResults = emptyList()
                                                        snackbarHostState.showSnackbar(app.shadetube.android.core.SafeFormat.format(appliedFmt, prof.name, activeDevice.name))
                                                    }
                                                    .onFailure { err ->
                                                        snackbarHostState.showSnackbar(err.message ?: "Failed to load profile")
                                                    }
                                                autoEqApplyingPath = null
                                            }
                                        }
                                        .padding(vertical = 8.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(entry.model, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            text = if (entry.rig.isNotEmpty()) "${entry.source} • ${entry.rig}" else entry.source,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                        )
                                    }
                                    if (isApplying) {
                                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { apoImporter.launch(arrayOf("text/plain", "*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.FileUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.autoeq_import_apo))
                    }

                    if (autoEqBindings.size > 1 || (autoEqBindings.size == 1 && currentDeviceBinding == null)) {
                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.autoeq_saved_devices), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(4.dp))
                        autoEqBindings.values.forEach { b ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(b.deviceName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(b.profile.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                                IconButton(onClick = { container.autoEq.removeDeviceBinding(b.deviceId) }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }

            // 4. Crossfeed, Loudness & Pitch-Preserving Speed
            item {
                StudioCard(title = stringResource(R.string.crossfeed_section)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            CrossfeedMode.OFF to R.string.crossfeed_off,
                            CrossfeedMode.LIGHT to R.string.crossfeed_light,
                            CrossfeedMode.MEDIUM to R.string.crossfeed_medium,
                            CrossfeedMode.STRONG to R.string.crossfeed_strong,
                        ).forEach { (mode, resId) ->
                            FilterChip(
                                selected = settings.crossfeedMode == mode,
                                onClick = { scope.launch { container.settings.setCrossfeedMode(mode) } },
                                label = { Text(stringResource(resId)) },
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.loudness_section), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            LoudnessMode.OFF to R.string.loudness_off,
                            LoudnessMode.QUIET to R.string.loudness_quiet,
                            LoudnessMode.NORMAL to R.string.loudness_normal,
                            LoudnessMode.LOUD to R.string.loudness_loud,
                        ).forEach { (mode, resId) ->
                            FilterChip(
                                selected = settings.loudnessMode == mode,
                                onClick = { scope.launch { container.settings.setLoudnessMode(mode) } },
                                label = { Text(stringResource(resId)) },
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(stringResource(R.string.speed_section), style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = "%.2fx".format(Locale.US, settings.playbackSpeed),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    HorizontalStudioSlider(
                        value = settings.playbackSpeed,
                        onValueChange = { v ->
                            val snapped = (v * 20f).roundToInt() / 20f
                            scope.launch { container.settings.setPlaybackSpeed(snapped) }
                        },
                        valueRange = 0.5f..3.0f,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { spd ->
                            FilterChip(
                                selected = kotlin.math.abs(settings.playbackSpeed - spd) < 0.02f,
                                onClick = { scope.launch { container.settings.setPlaybackSpeed(spd) } },
                                label = { Text("${spd}x") },
                            )
                        }
                    }
                }
            }

            // 5. Transitions & AutoMix
            item {
                StudioCard(title = stringResource(R.string.transitions_section)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            TransitionMode.GAPLESS to R.string.transition_gapless,
                            TransitionMode.CROSSFADE to R.string.transition_crossfade,
                            TransitionMode.SMART to R.string.transition_smart,
                            TransitionMode.AUTOMIX to R.string.transition_automix,
                        ).forEach { (mode, resId) ->
                            FilterChip(
                                selected = settings.transitionMode == mode,
                                onClick = { scope.launch { container.settings.setTransitionMode(mode) } },
                                label = { Text(stringResource(resId)) },
                            )
                        }
                    }
                    when (settings.transitionMode) {
                        TransitionMode.SMART -> {
                            Spacer(Modifier.height(4.dp))
                            Text(stringResource(R.string.transition_smart_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TransitionMode.AUTOMIX -> {
                            Spacer(Modifier.height(4.dp))
                            Text(stringResource(R.string.transition_automix_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        else -> Unit
                    }
                    if (settings.transitionMode != TransitionMode.GAPLESS) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = stringResource(R.string.crossfade_duration, settings.crossfadeDurationSec),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        HorizontalStudioSlider(
                            value = settings.crossfadeDurationSec.toFloat(),
                            onValueChange = { v -> scope.launch { container.settings.setCrossfadeDurationSec(v.roundToInt()) } },
                            valueRange = 1f..12f,
                        )
                    }
                }
            }

            // 6. System Behavior, Private Session & SponsorBlock Categories
            item {
                StudioCard(title = stringResource(R.string.behavior_section)) {
                    StudioToggle(
                        title = stringResource(R.string.private_session),
                        subtitle = stringResource(R.string.private_session_desc),
                        checked = settings.privateSession,
                        onCheckedChange = { scope.launch { container.settings.setPrivateSession(it) } },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
                    StudioToggle(
                        title = stringResource(R.string.hold_preview),
                        subtitle = stringResource(R.string.hold_preview_desc),
                        checked = settings.holdPreviewEnabled,
                        onCheckedChange = { scope.launch { container.settings.setHoldPreviewEnabled(it) } },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
                    StudioToggle(
                        title = stringResource(R.string.pause_device_loss),
                        subtitle = stringResource(R.string.pause_device_loss_desc),
                        checked = settings.pauseOnDeviceLoss,
                        onCheckedChange = { scope.launch { container.settings.setPauseOnDeviceLoss(it) } },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
                    StudioToggle(
                        title = stringResource(R.string.resume_device_return),
                        subtitle = stringResource(R.string.resume_device_return_desc),
                        checked = settings.resumeOnDeviceReturn,
                        onCheckedChange = { scope.launch { container.settings.setResumeOnDeviceReturn(it) } },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
                    Text(stringResource(R.string.call_focus_title), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            CallFocusMode.NOTHING to R.string.call_focus_nothing,
                            CallFocusMode.DUCK to R.string.call_focus_duck,
                            CallFocusMode.PAUSE to R.string.call_focus_pause,
                        ).forEach { (mode, resId) ->
                            FilterChip(
                                selected = settings.callFocusMode == mode,
                                onClick = { scope.launch { container.settings.setCallFocusMode(mode) } },
                                label = { Text(stringResource(resId)) },
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 10.dp))
                    StudioToggle(
                        title = stringResource(R.string.settings_sponsorblock),
                        subtitle = stringResource(R.string.settings_sponsorblock_desc),
                        checked = settings.sponsorBlockEnabled,
                        onCheckedChange = { scope.launch { container.settings.setSponsorBlockEnabled(it) } },
                    )
                    if (settings.sponsorBlockEnabled) {
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.sponsorblock_categories), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                "music_offtopic" to R.string.sb_cat_music_offtopic,
                                "sponsor" to R.string.sb_cat_sponsor,
                                "selfpromo" to R.string.sb_cat_selfpromo,
                                "interaction" to R.string.sb_cat_interaction,
                            ).forEach { (cat, resId) ->
                                val selected = cat in settings.sponsorBlockCategories
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        val next = settings.sponsorBlockCategories.toMutableSet()
                                        if (selected) next.remove(cat) else next.add(cat)
                                        scope.launch { container.settings.setSponsorBlockCategories(next) }
                                    },
                                    label = { Text(stringResource(resId)) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title.uppercase(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun StudioToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun HorizontalStudioSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean = true,
) {
    var widthPx by remember { mutableStateOf(1f) }
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-4f)
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    val activeColor = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
    val trackColor = MaterialTheme.colorScheme.outlineVariant

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(32.dp)
            .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(enabled, valueRange) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val f = (offset.x / widthPx).coerceIn(0f, 1f)
                    onValueChange(valueRange.start + f * span)
                }
            }
            .pointerInput(enabled, valueRange) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures { change, _ ->
                    val f = (change.position.x / widthPx).coerceIn(0f, 1f)
                    onValueChange(valueRange.start + f * span)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(16.dp)) {
            val cy = size.height / 2f
            val stroke = 4.dp.toPx()
            drawLine(trackColor, Offset(0f, cy), Offset(size.width, cy), strokeWidth = stroke, cap = StrokeCap.Round)
            val fillX = size.width * fraction
            drawLine(activeColor, Offset(0f, cy), Offset(fillX, cy), strokeWidth = stroke, cap = StrokeCap.Round)
            drawCircle(activeColor, radius = 7.dp.toPx(), center = Offset(fillX, cy))
        }
    }
}

@Composable
private fun VerticalEqBandSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    var heightPx by remember { mutableStateOf(1f) }
    val fraction = ((value + 12f) / 24f).coerceIn(0f, 1f) // 0 at bottom (-12 dB), 1 at top (+12 dB)
    val activeColor = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    val trackColor = MaterialTheme.colorScheme.outlineVariant

    Box(
        modifier = modifier
            .onSizeChanged { heightPx = it.height.toFloat().coerceAtLeast(1f) }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val f = (1f - offset.y / heightPx).coerceIn(0f, 1f)
                    onValueChange(-12f + f * 24f)
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectVerticalDragGestures { change, _ ->
                    val f = (1f - change.position.y / heightPx).coerceIn(0f, 1f)
                    onValueChange(-12f + f * 24f)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(vertical = 8.dp)) {
            val cx = size.width / 2f
            val cyMid = size.height / 2f
            val thumbY = size.height * (1f - fraction)
            val stroke = 3.5.dp.toPx()
            drawLine(trackColor, Offset(cx, 0f), Offset(cx, size.height), strokeWidth = stroke, cap = StrokeCap.Round)
            drawLine(activeColor, Offset(cx, cyMid), Offset(cx, thumbY), strokeWidth = stroke, cap = StrokeCap.Round)
            drawCircle(activeColor, radius = 6.dp.toPx(), center = Offset(cx, thumbY))
        }
    }
}
