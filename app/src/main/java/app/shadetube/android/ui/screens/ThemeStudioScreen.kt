package app.shadetube.android.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.ui.theme.AccentMode
import app.shadetube.android.ui.theme.CornerStyle
import app.shadetube.android.ui.theme.ThemeColorMath
import app.shadetube.android.ui.theme.ThemeJsonCodec
import app.shadetube.android.ui.theme.ThemeSpec
import app.shadetube.android.ui.theme.UiFontStyle
import kotlinx.coroutines.launch
import java.util.Locale

private val ACCENT_SWATCHES = listOf(
    "#DDFF47", "#1ED760", "#88C0D0", "#E3A857", "#FFD166",
    "#FF5C8A", "#7C6BFF", "#4CC9F0", "#FF7B54", "#A3BE8C",
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ThemeStudioScreen(
    container: AppContainer,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by container.settings.settings.collectAsState()
    val customThemes by container.themeStudio.customThemes.collectAsState()
    val builtIns = container.themeStudio.builtInPresets

    // Custom theme editor draft state initialized from current theme
    val currentResolved = remember(settings.themePresetId, customThemes) {
        container.themeStudio.resolve(settings.themePresetId, systemDark = true)
    }
    var draftName by remember { mutableStateOf("My ShadeTube") }
    var draftLight by remember { mutableStateOf(currentResolved.isLight) }
    var draftBgHex by remember { mutableStateOf(ThemeColorMath.toHexRgb(currentResolved.background)) }
    var draftSurfHex by remember { mutableStateOf(ThemeColorMath.toHexRgb(currentResolved.surface)) }
    var draftTextHex by remember { mutableStateOf(ThemeColorMath.toHexRgb(currentResolved.textPrimary)) }
    var draftOutlineHex by remember { mutableStateOf(ThemeColorMath.toHexRgb(currentResolved.outline)) }
    var draftAccentHex by remember { mutableStateOf(ThemeColorMath.toHexRgb(currentResolved.accent)) }

    var fixedAccentInput by remember(settings.fixedAccentHex) { mutableStateOf(settings.fixedAccentHex) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importText by remember { mutableStateOf("") }

    val draftSpec = remember(draftName, draftLight, draftBgHex, draftSurfHex, draftTextHex, draftOutlineHex, draftAccentHex) {
        ThemeJsonCodec.buildFromKeys(
            id = "user:draft",
            name = draftName,
            isLight = draftLight,
            background = ThemeColorMath.parseColor(draftBgHex) ?: 0xFF000000L,
            surface = ThemeColorMath.parseColor(draftSurfHex) ?: 0xFF101010L,
            textPrimary = ThemeColorMath.parseColor(draftTextHex) ?: 0xFFF4F4F4L,
            outline = ThemeColorMath.parseColor(draftOutlineHex) ?: 0xFF444444L,
            accent = ThemeColorMath.parseColor(draftAccentHex) ?: 0xFFDDFF47L,
            isCustom = true,
        )
    }
    val textBgRatio = remember(draftSpec) { ThemeColorMath.contrastRatio(draftSpec.textPrimary, draftSpec.background) }
    val accentBgRatio = remember(draftSpec) { ThemeColorMath.contrastRatio(draftSpec.accent, draftSpec.background) }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.theme_studio_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                }
            },
            actions = {
                IconButton(onClick = { showImportDialog = true }) {
                    Icon(Icons.Rounded.Download, contentDescription = stringResource(R.string.theme_import_json))
                }
            },
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Built-in 8 Upstream Presets + System
            item {
                StudioSectionCard(title = stringResource(R.string.theme_presets_section)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = settings.themePresetId == "system",
                            onClick = { scope.launch { container.settings.setThemePresetId("system") } },
                            label = { Text(stringResource(R.string.theme_system)) },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        builtIns.chunked(2).forEach { pair ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                pair.forEach { preset ->
                                    ThemePresetTile(
                                        spec = preset,
                                        selected = settings.themePresetId == preset.id,
                                        onSelect = {
                                            scope.launch { container.settings.setThemePresetId(preset.id) }
                                            draftLight = preset.isLight
                                            draftBgHex = ThemeColorMath.toHexRgb(preset.background)
                                            draftSurfHex = ThemeColorMath.toHexRgb(preset.surface)
                                            draftTextHex = ThemeColorMath.toHexRgb(preset.textPrimary)
                                            draftOutlineHex = ThemeColorMath.toHexRgb(preset.outline)
                                            draftAccentHex = ThemeColorMath.toHexRgb(preset.accent)
                                        },
                                        onDelete = null,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }

                    if (customThemes.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        Text(stringResource(R.string.theme_custom_saved), style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            customThemes.forEach { custom ->
                                ThemePresetTile(
                                    spec = custom,
                                    selected = settings.themePresetId == custom.id,
                                    onSelect = { scope.launch { container.settings.setThemePresetId(custom.id) } },
                                    onDelete = {
                                        container.themeStudio.deleteCustomTheme(custom.id)
                                        if (settings.themePresetId == custom.id) {
                                            scope.launch { container.settings.setThemePresetId("amoled") }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }

            // 2. Dynamic Accent & Cover Gradient
            item {
                StudioSectionCard(title = stringResource(R.string.theme_accent_section)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val modes = buildList {
                            add(AccentMode.COVER to stringResource(R.string.accent_cover))
                            add(AccentMode.THEME to stringResource(R.string.accent_theme))
                            add(AccentMode.FIXED to stringResource(R.string.accent_fixed))
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                add(AccentMode.MATERIAL_YOU to "Material You")
                            }
                        }
                        modes.forEach { (mode, label) ->
                            FilterChip(
                                selected = settings.accentMode == mode,
                                onClick = { scope.launch { container.settings.setAccentMode(mode) } },
                                label = { Text(label) },
                            )
                        }
                    }

                    if (settings.accentMode == AccentMode.FIXED) {
                        Spacer(Modifier.height(10.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ACCENT_SWATCHES.forEach { hex ->
                                val parsed = ThemeColorMath.parseColor(hex) ?: 0xFFDDFF47L
                                val isSel = settings.fixedAccentHex.equals(hex, ignoreCase = true)
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .background(Color(parsed))
                                        .border(
                                            width = if (isSel) 2.5.dp else 1.dp,
                                            color = if (isSel) MaterialTheme.colorScheme.onSurface else Color.Transparent,
                                            shape = CircleShape,
                                        )
                                        .clickable {
                                            fixedAccentInput = hex
                                            scope.launch { container.settings.setFixedAccentHex(hex) }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (isSel) {
                                        Icon(
                                            Icons.Rounded.Check,
                                            contentDescription = null,
                                            tint = Color(ThemeColorMath.deriveOnAccent(parsed)),
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = fixedAccentInput,
                                onValueChange = { fixedAccentInput = it },
                                label = { Text("HEX (#RRGGBB)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Button(onClick = {
                                if (ThemeColorMath.parseColor(fixedAccentInput) != null) {
                                    scope.launch { container.settings.setFixedAccentHex(fixedAccentInput) }
                                }
                            }) {
                                Text(stringResource(R.string.apply))
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.theme_cover_gradient), style = MaterialTheme.typography.titleSmall)
                            Text(
                                stringResource(R.string.theme_cover_gradient_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.coverGradientEnabled,
                            onCheckedChange = { scope.launch { container.settings.setCoverGradientEnabled(it) } },
                        )
                    }
                }
            }

            // 3. Corners, Fonts, Compact Rows & UI Scale (80-150%)
            item {
                StudioSectionCard(title = stringResource(R.string.theme_layout_section)) {
                    Text(stringResource(R.string.theme_corners), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            CornerStyle.SHARP to stringResource(R.string.corner_sharp),
                            CornerStyle.DEFAULT to stringResource(R.string.corner_default),
                            CornerStyle.ROUND to stringResource(R.string.corner_round),
                        ).forEach { (style, label) ->
                            FilterChip(
                                selected = settings.cornerStyle == style,
                                onClick = { scope.launch { container.settings.setCornerStyle(style) } },
                                label = { Text(label) },
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Text(stringResource(R.string.theme_font), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            UiFontStyle.BRICOLAGE to "Bricolage",
                            UiFontStyle.SYSTEM to "System Sans",
                            UiFontStyle.MONO to "JetBrains Mono",
                            UiFontStyle.SERIF to "Serif",
                        ).forEach { (style, label) ->
                            FilterChip(
                                selected = settings.uiFontStyle == style,
                                onClick = { scope.launch { container.settings.setUiFontStyle(style) } },
                                label = { Text(label) },
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Text(
                        stringResource(R.string.theme_ui_scale, settings.uiScalePercent),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(80, 90, 100, 110, 120, 135, 150).forEach { pct ->
                            FilterChip(
                                selected = settings.uiScalePercent == pct,
                                onClick = { scope.launch { container.settings.setUiScalePercent(pct) } },
                                label = { Text("$pct%") },
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.theme_compact_rows), style = MaterialTheme.typography.titleSmall)
                            Text(
                                stringResource(R.string.theme_compact_rows_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings.compactRows,
                            onCheckedChange = { scope.launch { container.settings.setCompactRows(it) } },
                        )
                    }
                }
            }

            // 4. Custom Theme Editor (shadetube-theme/1 + WCAG 2.1 Validator)
            item {
                StudioSectionCard(title = stringResource(R.string.theme_editor_section)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = draftName,
                            onValueChange = { draftName = it },
                            label = { Text(stringResource(R.string.theme_name_label)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        FilterChip(
                            selected = !draftLight,
                            onClick = { draftLight = false },
                            label = { Text(stringResource(R.string.theme_dark)) },
                        )
                        FilterChip(
                            selected = draftLight,
                            onClick = { draftLight = true },
                            label = { Text(stringResource(R.string.theme_light)) },
                        )
                    }
                    Spacer(Modifier.height(10.dp))

                    ColorHexInputRow(label = "Background", value = draftBgHex, onValueChange = { draftBgHex = it })
                    Spacer(Modifier.height(6.dp))
                    ColorHexInputRow(label = "Surface", value = draftSurfHex, onValueChange = { draftSurfHex = it })
                    Spacer(Modifier.height(6.dp))
                    ColorHexInputRow(label = "Text", value = draftTextHex, onValueChange = { draftTextHex = it })
                    Spacer(Modifier.height(6.dp))
                    ColorHexInputRow(label = "Outline", value = draftOutlineHex, onValueChange = { draftOutlineHex = it })
                    Spacer(Modifier.height(6.dp))
                    ColorHexInputRow(label = "Accent", value = draftAccentHex, onValueChange = { draftAccentHex = it })

                    Spacer(Modifier.height(12.dp))
                    // Live preview + WCAG 2.1 contrast badge
                    Surface(
                        color = Color(draftSpec.background),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color(draftSpec.outline)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(CircleShape)
                                        .background(Color(draftSpec.accent)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        Icons.Rounded.Palette,
                                        contentDescription = null,
                                        tint = Color(ThemeColorMath.deriveOnAccent(draftSpec.accent)),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = draftSpec.name,
                                        color = Color(draftSpec.textPrimary),
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        text = String.format(
                                            Locale.US,
                                            "WCAG Text %.1f:1 (%s) • Accent %.1f:1 (%s)",
                                            textBgRatio,
                                            ThemeColorMath.wcagGrade(textBgRatio),
                                            accentBgRatio,
                                            ThemeColorMath.wcagGrade(accentBgRatio),
                                        ),
                                        color = Color(draftSpec.textSecondary),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                            if (textBgRatio < 4.5) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = stringResource(R.string.theme_wcag_warning),
                                    color = Color(draftSpec.warning),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val saved = container.themeStudio.saveCustomTheme(draftSpec)
                            scope.launch {
                                container.settings.setThemePresetId(saved.id)
                                snackbarHostState.showSnackbar("Theme '${saved.name}' applied")
                            }
                        }) {
                            Text(stringResource(R.string.theme_save_apply))
                        }
                        OutlinedButton(onClick = {
                            val exported = ThemeJsonCodec.exportThemeJson(draftSpec)
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("shadetube-theme", exported))
                            scope.launch { snackbarHostState.showSnackbar("Copied shadetube-theme/1 JSON") }
                        }) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("JSON")
                        }
                    }
                }
            }
        }
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text(stringResource(R.string.theme_import_json)) },
            text = {
                OutlinedTextField(
                    value = importText,
                    onValueChange = { importText = it },
                    placeholder = { Text("""{"${'$'}schema":"shadetube-theme/1",...}""") },
                    minLines = 5,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(onClick = {
                    container.themeStudio.importThemeJson(importText)
                        .onSuccess { spec ->
                            showImportDialog = false
                            importText = ""
                            scope.launch {
                                container.settings.setThemePresetId(spec.id)
                                snackbarHostState.showSnackbar("Imported '${spec.name}'")
                            }
                        }
                        .onFailure { err ->
                            scope.launch { snackbarHostState.showSnackbar(err.message ?: "Invalid theme JSON") }
                        }
                }) {
                    Text(stringResource(R.string.apply))
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun ThemePresetTile(
    spec: ThemeSpec,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(spec.background),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) Color(spec.accent) else Color(spec.outline),
        ),
        modifier = modifier.clickable(onClick = onSelect),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = spec.name,
                    color = Color(spec.textPrimary),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    SwatchDot(Color(spec.surface))
                    SwatchDot(Color(spec.textPrimary))
                    SwatchDot(Color(spec.accent))
                }
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Rounded.Delete, contentDescription = null, tint = Color(spec.error), modifier = Modifier.size(16.dp))
                }
            } else if (selected) {
                Icon(Icons.Rounded.Check, contentDescription = null, tint = Color(spec.accent), modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun SwatchDot(color: Color) {
    Box(
        modifier = Modifier
            .size(14.dp)
            .clip(CircleShape)
            .background(color)
            .border(0.5.dp, Color.Gray.copy(alpha = 0.4f), CircleShape),
    )
}

@Composable
private fun ColorHexInputRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
) {
    val parsed = ThemeColorMath.parseColor(value)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (parsed != null) Color(parsed) else Color.Transparent)
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(6.dp)),
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun StudioSectionCard(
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
