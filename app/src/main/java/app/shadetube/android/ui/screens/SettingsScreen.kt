package app.shadetube.android.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.core.AiDjCommentaryMode
import app.shadetube.android.core.AiDjProviderMode
import app.shadetube.android.core.AltSourceMode
import app.shadetube.android.core.AppLanguage
import app.shadetube.android.core.CatalogPreference
import app.shadetube.android.core.I18nManager
import app.shadetube.android.core.LocaleValidationResult
import app.shadetube.android.core.ProxyConfig
import app.shadetube.android.core.ProxyMode
import app.shadetube.android.core.ProxySupport
import app.shadetube.android.core.ProxyTestResult
import app.shadetube.android.core.SafeFormat
import app.shadetube.android.core.SoundCloudUnavailableMode
import app.shadetube.android.core.UpdateUiState
import app.shadetube.android.sources.MusicSourceId
import app.shadetube.android.spotify.SessionState
import app.shadetube.android.ui.components.ArtworkImage
import app.shadetube.android.ui.theme.ShadeLocalCyan
import app.shadetube.android.ui.theme.ShadeSoundCloudOrange
import app.shadetube.android.ui.theme.ShadeSpotifyGreen
import app.shadetube.android.ui.theme.ShadeYouTubeClassicRed
import app.shadetube.android.ui.theme.ShadeYoutubeRed
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onOpenLogin: () -> Unit,
    onOpenAccountSwitcher: () -> Unit,
    onOpenAudioStudio: () -> Unit,
    onOpenThemeStudio: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by container.settings.settings.collectAsState()
    val sessionState by container.spotifySession.state.collectAsState()
    val accounts by container.spotifySession.accounts.collectAsState()
    val updateState by container.updater.state.collectAsState()
    var cacheBytes by remember { mutableLongStateOf(container.audioCache.cacheSizeBytes()) }
    val clearedMsg = stringResource(R.string.cache_cleared)
    val proxySavedMsg = stringResource(R.string.proxy_saved)
    val langSwitchFailedFmt = stringResource(R.string.lang_switch_failed)
    val langSystemLabel = stringResource(R.string.lang_system)

    // Proxy editor local state
    var proxyMode by remember(settings.proxyMode) { mutableStateOf(settings.proxyMode) }
    var proxyHost by remember(settings.proxyHost) { mutableStateOf(settings.proxyHost) }
    var proxyPort by remember(settings.proxyPort) {
        mutableStateOf(if (settings.proxyPort > 0) settings.proxyPort.toString() else "")
    }
    var proxyUser by remember(settings.proxyUsername) { mutableStateOf(settings.proxyUsername) }
    val proxyPassState = rememberTextFieldState(initialText = container.getProxyPassword())
    var proxyBypassLocal by remember(settings.proxyBypassLocal) { mutableStateOf(settings.proxyBypassLocal) }
    var testingProxy by remember { mutableStateOf(false) }
    var proxyTestResult by remember { mutableStateOf<ProxyTestResult?>(null) }

    // AltSource custom URL state
    var customAltUrl by remember(settings.altSourceCustomUrl) { mutableStateOf(settings.altSourceCustomUrl) }

    // SoundCloud optional credentials & test state (stored in Android Keystore)
    val scClientIdState = rememberTextFieldState(initialText = container.matchService.soundCloud.getCustomClientId())
    val scOAuthState = rememberTextFieldState(initialText = container.matchService.soundCloud.getOAuthToken())
    var testingSoundCloud by remember { mutableStateOf(false) }
    var soundCloudTestResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val scCredsSavedMsg = stringResource(R.string.sc_creds_saved)

    // AI DJ settings state (API key encrypted in Android Keystore)
    val djApiKeyState = rememberTextFieldState(initialText = container.aiDj.getApiKey())
    var djModelText by remember(settings.aiDjCustomModel) { mutableStateOf(settings.aiDjCustomModel) }
    var djBaseUrlText by remember(settings.aiDjCustomBaseUrl) { mutableStateOf(settings.aiDjCustomBaseUrl) }
    var testingDjProvider by remember { mutableStateOf(false) }
    var djTestResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val djVoices by container.aiDjVoiceHost.availableVoices.collectAsState()
    val djConfigSavedMsg = stringResource(R.string.ai_dj_config_saved)
    androidx.compose.runtime.LaunchedEffect(Unit) {
        container.aiDjVoiceHost.warmUp()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottomPadding + 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Text(stringResource(R.string.nav_settings), style = MaterialTheme.typography.headlineMedium)
        }

        // Account & Catalog
        item {
            SettingsCard(title = stringResource(R.string.settings_account)) {
                when (val s = sessionState) {
                    is SessionState.SignedIn -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ArtworkImage(
                                url = s.profile.imageUrl,
                                contentDescription = s.profile.name,
                                modifier = Modifier.size(44.dp),
                                circular = true,
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(s.profile.name.ifEmpty { s.profile.username }, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    stringResource(R.string.signed_in_as, s.profile.username),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            OutlinedButton(onClick = onOpenAccountSwitcher) {
                                Text(
                                    if (accounts.size > 1) "${stringResource(R.string.switch_account)} (${accounts.size})"
                                    else stringResource(R.string.accounts_title),
                                )
                            }
                        }
                    }
                    else -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.not_signed_in),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (accounts.isNotEmpty()) {
                                OutlinedButton(onClick = onOpenAccountSwitcher) {
                                    Text(stringResource(R.string.switch_account))
                                }
                            } else {
                                Button(onClick = onOpenLogin) {
                                    Text(stringResource(R.string.connect_spotify))
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.settings_catalog_mode), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = settings.catalogPreference == CatalogPreference.AUTO,
                        onClick = { scope.launch { container.settings.setCatalogPreference(CatalogPreference.AUTO) } },
                        label = { Text(stringResource(R.string.catalog_auto)) },
                    )
                    if (MusicSourceId.YTMUSIC in settings.enabledSources) {
                        FilterChip(
                            selected = settings.catalogPreference == CatalogPreference.YTMUSIC,
                            onClick = { scope.launch { container.settings.setCatalogPreference(CatalogPreference.YTMUSIC) } },
                            label = { Text(stringResource(R.string.catalog_ytm)) },
                        )
                    }
                    if (MusicSourceId.YOUTUBE in settings.enabledSources) {
                        FilterChip(
                            selected = settings.catalogPreference == CatalogPreference.YOUTUBE,
                            onClick = { scope.launch { container.settings.setCatalogPreference(CatalogPreference.YOUTUBE) } },
                            label = { Text(stringResource(R.string.source_youtube)) },
                        )
                    }
                    if (MusicSourceId.SOUNDCLOUD in settings.enabledSources) {
                        FilterChip(
                            selected = settings.catalogPreference == CatalogPreference.SOUNDCLOUD,
                            onClick = { scope.launch { container.settings.setCatalogPreference(CatalogPreference.SOUNDCLOUD) } },
                            label = { Text(stringResource(R.string.catalog_soundcloud)) },
                        )
                    }
                    if (MusicSourceId.LOCAL in settings.enabledSources) {
                        FilterChip(
                            selected = settings.catalogPreference == CatalogPreference.LOCAL,
                            onClick = { scope.launch { container.settings.setCatalogPreference(CatalogPreference.LOCAL) } },
                            label = { Text(stringResource(R.string.source_local)) },
                        )
                    }
                }
            }
        }

        // Modular Music Sources: Per-Source Enablement & Priority Order
        item {
            SettingsCard(title = stringResource(R.string.settings_sources_priority)) {
                Text(
                    text = stringResource(R.string.settings_sources_priority_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                val ordered = settings.sourcePriority
                ordered.forEachIndexed { idx, srcId ->
                    val enabled = srcId in settings.enabledSources
                    val canDisable = !enabled || settings.enabledSources.size > 1
                    val dotColor = when (srcId) {
                        MusicSourceId.SPOTIFY -> ShadeSpotifyGreen
                        MusicSourceId.YTMUSIC -> ShadeYoutubeRed
                        MusicSourceId.YOUTUBE -> ShadeYouTubeClassicRed
                        MusicSourceId.SOUNDCLOUD -> ShadeSoundCloudOrange
                        MusicSourceId.LOCAL -> ShadeLocalCyan
                    }
                    val srcName = when (srcId) {
                        MusicSourceId.SPOTIFY -> stringResource(R.string.source_spotify)
                        MusicSourceId.YTMUSIC -> stringResource(R.string.source_ytmusic)
                        MusicSourceId.YOUTUBE -> stringResource(R.string.source_youtube)
                        MusicSourceId.SOUNDCLOUD -> stringResource(R.string.source_soundcloud)
                        MusicSourceId.LOCAL -> stringResource(R.string.source_local)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "#${idx + 1}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.width(26.dp),
                        )
                        Canvas(modifier = Modifier.size(8.dp)) {
                            drawCircle(color = dotColor)
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = srcName,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            enabled = idx > 0,
                            onClick = { scope.launch { container.settings.moveSourcePriority(srcId, -1) } },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(Icons.Rounded.ArrowUpward, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        IconButton(
                            enabled = idx < ordered.lastIndex,
                            onClick = { scope.launch { container.settings.moveSourcePriority(srcId, +1) } },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(Icons.Rounded.ArrowDownward, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        Switch(
                            checked = enabled,
                            enabled = canDisable,
                            onCheckedChange = { checked ->
                                scope.launch { container.settings.setSourceEnabled(srcId, checked) }
                            },
                        )
                    }
                    if (idx < ordered.lastIndex) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { scope.launch { container.settings.resetSourcePriority() } },
                ) {
                    Text(stringResource(R.string.home_reset_layout))
                }
            }
        }

        // SoundCloud standalone source, backup fallback & credentials
        item {
            SettingsCard(title = stringResource(R.string.settings_soundcloud)) {
                SettingsToggleRow(
                    title = stringResource(R.string.sc_enable_standalone),
                    subtitle = stringResource(R.string.sc_enable_standalone_desc),
                    checked = settings.soundCloudEnabled,
                    onCheckedChange = { scope.launch { container.settings.setSoundCloudEnabled(it) } },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
                SettingsToggleRow(
                    title = stringResource(R.string.sc_enable_fallback),
                    subtitle = stringResource(R.string.sc_enable_fallback_desc),
                    checked = settings.altSoundCloudEnabled,
                    onCheckedChange = { scope.launch { container.settings.setAltSoundCloudEnabled(it) } },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
                SettingsToggleRow(
                    title = stringResource(R.string.sc_allow_previews),
                    subtitle = stringResource(R.string.sc_allow_previews_desc),
                    checked = settings.soundCloudAllowPreviews,
                    onCheckedChange = { scope.launch { container.settings.setSoundCloudAllowPreviews(it) } },
                )
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.sc_unavailable_behavior), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val behaviors = listOf(
                        SoundCloudUnavailableMode.AUTO_SKIP to stringResource(R.string.sc_behavior_skip),
                        SoundCloudUnavailableMode.FALLBACK_YOUTUBE to stringResource(R.string.sc_behavior_youtube),
                        SoundCloudUnavailableMode.STOP_WITH_ERROR to stringResource(R.string.sc_behavior_stop),
                    )
                    behaviors.forEach { (mode, label) ->
                        FilterChip(
                            selected = settings.soundCloudUnavailableMode == mode,
                            onClick = { scope.launch { container.settings.setSoundCloudUnavailableMode(mode) } },
                            label = { Text(label) },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedSecureTextField(
                    state = scClientIdState,
                    label = { Text(stringResource(R.string.sc_client_id_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                OutlinedSecureTextField(
                    state = scOAuthState,
                    label = { Text(stringResource(R.string.sc_oauth_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            container.matchService.soundCloud.saveCredentials(
                                clientId = scClientIdState.text.toString(),
                                oauthToken = scOAuthState.text.toString(),
                            )
                            soundCloudTestResult = null
                            scope.launch { snackbarHostState.showSnackbar(scCredsSavedMsg) }
                        },
                    ) {
                        Text(stringResource(R.string.sc_save_creds))
                    }
                    OutlinedButton(
                        enabled = !testingSoundCloud,
                        onClick = {
                            scope.launch {
                                testingSoundCloud = true
                                soundCloudTestResult = null
                                container.matchService.soundCloud.saveCredentials(
                                    clientId = scClientIdState.text.toString(),
                                    oauthToken = scOAuthState.text.toString(),
                                )
                                soundCloudTestResult = container.matchService.soundCloud.testConnection()
                                testingSoundCloud = false
                            }
                        },
                    ) {
                        if (testingSoundCloud) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.proxy_testing))
                        } else {
                            Text(stringResource(R.string.sc_test_btn))
                        }
                    }
                }
                soundCloudTestResult?.let { (ok, msg) ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        // Backup Audio Sources (Piped / Invidious)
        item {
            SettingsCard(title = stringResource(R.string.settings_altsource)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val modes = listOf(
                        AltSourceMode.OFF to stringResource(R.string.altsource_off),
                        AltSourceMode.PIPED to stringResource(R.string.altsource_piped),
                        AltSourceMode.INVIDIOUS to stringResource(R.string.altsource_invidious),
                    )
                    modes.forEach { (mode, label) ->
                        FilterChip(
                            selected = settings.altSourceMode == mode,
                            onClick = { scope.launch { container.settings.setAltSourceMode(mode) } },
                            label = { Text(label) },
                        )
                    }
                }
                if (settings.altSourceMode != AltSourceMode.OFF) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = customAltUrl,
                        onValueChange = { customAltUrl = it },
                        label = { Text(stringResource(R.string.altsource_custom_url)) },
                        placeholder = { Text("https://...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = { scope.launch { container.settings.setAltSourceCustomUrl(customAltUrl) } },
                    ) {
                        Text(stringResource(R.string.apply))
                    }
                }
            }
        }

        // AI DJ (Voice commentary, block cadence, AutoMix & Local/LLM provider)
        item {
            SettingsCard(title = stringResource(R.string.ai_dj_settings_title)) {
                Text(stringResource(R.string.ai_dj_commentary_mode), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        AiDjCommentaryMode.VOICE_AND_TEXT to R.string.ai_dj_mode_voice_text,
                        AiDjCommentaryMode.TEXT_ONLY to R.string.ai_dj_mode_text_only,
                        AiDjCommentaryMode.MUSIC_ONLY to R.string.ai_dj_mode_music_only,
                    ).forEach { (mode, res) ->
                        FilterChip(
                            selected = settings.aiDjCommentaryMode == mode,
                            onClick = { scope.launch { container.settings.setAiDjCommentaryMode(mode) } },
                            label = { Text(stringResource(res)) },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.ai_dj_block_freq), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(3, 4, 5, 6, 8).forEach { len ->
                        FilterChip(
                            selected = settings.aiDjBlockLength == len,
                            onClick = { scope.launch { container.settings.setAiDjBlockLength(len) } },
                            label = { Text("$len") },
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                SettingsToggleRow(
                    title = stringResource(R.string.ai_dj_automix_toggle),
                    subtitle = stringResource(R.string.ai_dj_automix_desc),
                    checked = settings.aiDjAutoMixEnabled,
                    onCheckedChange = { scope.launch { container.settings.setAiDjAutoMixEnabled(it) } },
                )
                if (settings.aiDjCommentaryMode == AiDjCommentaryMode.VOICE_AND_TEXT) {
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.ai_dj_voice_speed), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(0.9f to "0.9x", 1.05f to "1.05x", 1.2f to "1.2x").forEach { (spd, lbl) ->
                            FilterChip(
                                selected = kotlin.math.abs(settings.aiDjVoiceSpeed - spd) < 0.04f,
                                onClick = { scope.launch { container.settings.setAiDjVoiceSpeed(spd) } },
                                label = { Text(lbl) },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.ai_dj_voice_select), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = settings.aiDjVoiceName.isBlank(),
                            onClick = { scope.launch { container.settings.setAiDjVoiceName("") } },
                            label = { Text(stringResource(R.string.ai_dj_voice_default)) },
                        )
                        djVoices.take(6).forEach { voice ->
                            FilterChip(
                                selected = settings.aiDjVoiceName == voice.name,
                                onClick = { scope.launch { container.settings.setAiDjVoiceName(voice.name) } },
                                label = { Text(voice.label) },
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = {
                            val isRu = java.util.Locale.getDefault().language.equals("ru", ignoreCase = true)
                            val sample = if (isRu) {
                                "Привет! В эфире ИИ Диджей ShadeTube. Переходим к новому музыкальному блоку."
                            } else {
                                "Hey, this is your ShadeTube AI DJ. Rolling right into the next vibe."
                            }
                            container.aiDjVoiceHost.speak(
                                text = sample,
                                isRussian = isRu,
                                preferredVoiceName = settings.aiDjVoiceName,
                                speechRate = settings.aiDjVoiceSpeed,
                            )
                        },
                    ) {
                        Text(stringResource(R.string.ai_dj_test_voice))
                    }
                }
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.ai_dj_provider_label), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        AiDjProviderMode.LOCAL to R.string.ai_dj_provider_local,
                        AiDjProviderMode.GEMINI to R.string.ai_dj_provider_gemini,
                        AiDjProviderMode.OPENAI_COMPAT to R.string.ai_dj_provider_openai,
                    ).forEach { (pMode, res) ->
                        FilterChip(
                            selected = settings.aiDjProviderMode == pMode,
                            onClick = {
                                djTestResult = null
                                scope.launch { container.settings.setAiDjProviderMode(pMode) }
                            },
                            label = { Text(stringResource(res)) },
                        )
                    }
                }
                if (settings.aiDjProviderMode != AiDjProviderMode.LOCAL) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedSecureTextField(
                        state = djApiKeyState,
                        label = { Text(stringResource(R.string.ai_dj_api_key_label)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = djModelText,
                        onValueChange = { djModelText = it },
                        label = { Text(stringResource(R.string.ai_dj_model_label)) },
                        placeholder = {
                            Text(if (settings.aiDjProviderMode == AiDjProviderMode.GEMINI) "gemini-2.5-flash" else "gpt-4o-mini")
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (settings.aiDjProviderMode == AiDjProviderMode.OPENAI_COMPAT) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = djBaseUrlText,
                            onValueChange = { djBaseUrlText = it },
                            label = { Text(stringResource(R.string.ai_dj_baseurl_label)) },
                            placeholder = { Text("https://api.openai.com/v1") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                container.aiDj.saveApiKey(djApiKeyState.text.toString())
                                scope.launch {
                                    container.settings.setAiDjCustomEndpoint(djModelText, djBaseUrlText)
                                    snackbarHostState.showSnackbar(djConfigSavedMsg)
                                }
                            },
                        ) {
                            Text(stringResource(R.string.ai_dj_save_key))
                        }
                        OutlinedButton(
                            enabled = !testingDjProvider,
                            onClick = {
                                container.aiDj.saveApiKey(djApiKeyState.text.toString())
                                testingDjProvider = true
                                djTestResult = null
                                scope.launch {
                                    container.settings.setAiDjCustomEndpoint(djModelText, djBaseUrlText)
                                    val isRu = java.util.Locale.getDefault().language.equals("ru", ignoreCase = true)
                                    djTestResult = container.aiDj.testProviderConnection(
                                        providerMode = settings.aiDjProviderMode,
                                        customModel = djModelText,
                                        customBaseUrl = djBaseUrlText,
                                        isRussian = isRu,
                                    )
                                    testingDjProvider = false
                                }
                            },
                        ) {
                            if (testingDjProvider) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(stringResource(R.string.ai_dj_test_provider))
                        }
                    }
                    djTestResult?.let { (ok, msg) ->
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }

        // Network & Proxy (HTTP / SOCKS5h)
        item {
            SettingsCard(title = stringResource(R.string.settings_network)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val pModes = listOf(
                        ProxyMode.SYSTEM to stringResource(R.string.proxy_mode_system),
                        ProxyMode.OFF to stringResource(R.string.proxy_mode_off),
                        ProxyMode.HTTP to stringResource(R.string.proxy_mode_http),
                        ProxyMode.SOCKS5 to stringResource(R.string.proxy_mode_socks5),
                    )
                    pModes.forEach { (mode, label) ->
                        FilterChip(
                            selected = proxyMode == mode,
                            onClick = {
                                proxyMode = mode
                                proxyTestResult = null
                                if (mode == ProxyMode.SYSTEM || mode == ProxyMode.OFF) {
                                    scope.launch {
                                        container.settings.setProxySettings(
                                            mode = mode,
                                            host = proxyHost,
                                            port = proxyPort.toIntOrNull() ?: 0,
                                            username = proxyUser,
                                            bypassLocal = proxyBypassLocal,
                                        )
                                        snackbarHostState.showSnackbar(proxySavedMsg)
                                    }
                                }
                            },
                            label = { Text(label) },
                        )
                    }
                }

                if (proxyMode == ProxyMode.HTTP || proxyMode == ProxyMode.SOCKS5) {
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = proxyHost,
                            onValueChange = { proxyHost = it; proxyTestResult = null },
                            label = { Text(stringResource(R.string.proxy_host)) },
                            placeholder = { Text("127.0.0.1") },
                            singleLine = true,
                            modifier = Modifier.weight(2f),
                        )
                        OutlinedTextField(
                            value = proxyPort,
                            onValueChange = { proxyPort = it.filter { ch -> ch in '0'..'9' }.take(5); proxyTestResult = null },
                            label = { Text(stringResource(R.string.proxy_port)) },
                            placeholder = { Text("1080") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = proxyUser,
                            onValueChange = { proxyUser = it },
                            label = { Text(stringResource(R.string.proxy_username)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedSecureTextField(
                            state = proxyPassState,
                            label = { Text(stringResource(R.string.proxy_password)) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    SettingsToggleRow(
                        title = stringResource(R.string.proxy_bypass_local),
                        subtitle = "localhost, .local, LAN",
                        checked = proxyBypassLocal,
                        onCheckedChange = { proxyBypassLocal = it },
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (proxyMode == ProxyMode.HTTP || proxyMode == ProxyMode.SOCKS5) {
                        Button(
                            onClick = {
                                scope.launch {
                                    container.saveProxyPassword(proxyPassState.text.toString())
                                    container.settings.setProxySettings(
                                        mode = proxyMode,
                                        host = proxyHost,
                                        port = proxyPort.toIntOrNull() ?: 0,
                                        username = proxyUser,
                                        bypassLocal = proxyBypassLocal,
                                    )
                                    snackbarHostState.showSnackbar(proxySavedMsg)
                                }
                            },
                        ) {
                            Text(stringResource(R.string.apply))
                        }
                    }
                    OutlinedButton(
                        enabled = !testingProxy,
                        onClick = {
                            scope.launch {
                                testingProxy = true
                                proxyTestResult = null
                                val cfg = ProxyConfig(
                                    mode = proxyMode,
                                    host = proxyHost,
                                    port = proxyPort.toIntOrNull() ?: 0,
                                    username = proxyUser,
                                    password = proxyPassState.text.toString(),
                                    bypassLocal = proxyBypassLocal,
                                )
                                proxyTestResult = ProxySupport.testConnection(cfg)
                                testingProxy = false
                            }
                        },
                    ) {
                        if (testingProxy) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.proxy_testing))
                        } else {
                            Text(stringResource(R.string.proxy_test))
                        }
                    }
                }
                proxyTestResult?.let { res ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = res.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (res.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        // Appearance & 11-Language Localization
        item {
            SettingsCard(title = stringResource(R.string.settings_appearance)) {
                Button(
                    onClick = onOpenThemeStudio,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.theme_studio_title))
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.theme_studio_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.settings_theme), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = settings.themePresetId == "system",
                        onClick = { scope.launch { container.settings.setThemePresetId("system") } },
                        label = { Text(stringResource(R.string.theme_system)) },
                    )
                    container.themeStudio.builtInPresets.forEach { preset ->
                        FilterChip(
                            selected = settings.themePresetId == preset.id,
                            onClick = { scope.launch { container.settings.setThemePresetId(preset.id) } },
                            label = { Text(preset.name) },
                        )
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Spacer(Modifier.height(8.dp))
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_dynamic_color),
                        subtitle = stringResource(R.string.settings_dynamic_color_desc),
                        checked = settings.dynamicColor,
                        onCheckedChange = { scope.launch { container.settings.setDynamicColor(it) } },
                    )
                }

                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.settings_language), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = settings.appLanguage == AppLanguage.SYSTEM,
                        onClick = {
                            if (settings.appLanguage != AppLanguage.SYSTEM) {
                                scope.launch {
                                    val res = container.settings.setAppLanguage(AppLanguage.SYSTEM, container.i18n)
                                    if (res is LocaleValidationResult.Invalid) {
                                        snackbarHostState.showSnackbar(SafeFormat.format(langSwitchFailedFmt, langSystemLabel))
                                    }
                                }
                            }
                        },
                        label = { Text(langSystemLabel) },
                    )
                    I18nManager.SUPPORTED_LANGUAGES.forEach { desc ->
                        FilterChip(
                            selected = settings.appLanguage == desc.language,
                            onClick = {
                                if (settings.appLanguage != desc.language) {
                                    scope.launch {
                                        val res = container.settings.setAppLanguage(desc.language, container.i18n)
                                        if (res is LocaleValidationResult.Invalid) {
                                            snackbarHostState.showSnackbar(SafeFormat.format(langSwitchFailedFmt, desc.nativeName))
                                        }
                                    }
                                }
                            },
                            label = { Text(desc.nativeName) },
                        )
                    }
                }
            }
        }

        // Playback & Audio
        item {
            SettingsCard(title = stringResource(R.string.settings_playback)) {
                Button(
                    onClick = onOpenAudioStudio,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.audio_studio_title))
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.audio_studio_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 10.dp))
                SettingsToggleRow(
                    title = stringResource(R.string.settings_autoplay),
                    subtitle = stringResource(R.string.settings_autoplay_desc),
                    checked = settings.autoplayEnabled,
                    onCheckedChange = { scope.launch { container.settings.setAutoplayEnabled(it) } },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
                SettingsToggleRow(
                    title = stringResource(R.string.private_session),
                    subtitle = stringResource(R.string.private_session_desc),
                    checked = settings.privateSession,
                    onCheckedChange = { scope.launch { container.settings.setPrivateSession(it) } },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
                SettingsToggleRow(
                    title = stringResource(R.string.settings_data_saver),
                    subtitle = stringResource(R.string.settings_data_saver_desc),
                    checked = settings.dataSaver,
                    onCheckedChange = { scope.launch { container.settings.setDataSaver(it) } },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.padding(vertical = 8.dp))
                SettingsToggleRow(
                    title = stringResource(R.string.settings_sponsorblock),
                    subtitle = stringResource(R.string.settings_sponsorblock_desc),
                    checked = settings.sponsorBlockEnabled,
                    onCheckedChange = { scope.launch { container.settings.setSponsorBlockEnabled(it) } },
                )
            }
        }

        // Storage & Cache
        item {
            SettingsCard(title = stringResource(R.string.settings_storage)) {
                Text(stringResource(R.string.settings_cache_limit), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(128, 256, 512, 1024).forEach { mb ->
                        FilterChip(
                            selected = settings.audioCacheLimitMb == mb,
                            onClick = { scope.launch { container.settings.setAudioCacheLimitMb(mb) } },
                            label = { Text("$mb MB") },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text(stringResource(R.string.settings_clear_audio_cache), style = MaterialTheme.typography.titleSmall)
                        Text(
                            stringResource(R.string.cache_used, formatBytes(cacheBytes)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(onClick = {
                        container.audioCache.clearCache()
                        cacheBytes = container.audioCache.cacheSizeBytes()
                        scope.launch { snackbarHostState.showSnackbar(clearedMsg) }
                    }) {
                        Text(stringResource(R.string.settings_clear_audio_cache))
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        container.matchService.clearAllCaches()
                        scope.launch { snackbarHostState.showSnackbar(clearedMsg) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_clear_match_cache))
                }
            }
        }

        // Scrobbling & Discord (Phase 5)
        item {
            val lfmKeyState = rememberTextFieldState(container.scrobbler.getLastFmApiKey())
            val lfmSecretState = rememberTextFieldState(container.scrobbler.getLastFmApiSecret())
            val lfmSkState = rememberTextFieldState(container.scrobbler.getLastFmSessionKey())
            val lbTokenState = rememberTextFieldState(container.scrobbler.getListenBrainzToken())
            val discordState = rememberTextFieldState(container.scrobbler.getDiscordToken())

            SettingsCard(title = stringResource(R.string.scrobble_section)) {
                OutlinedSecureTextField(state = lbTokenState, label = { Text("ListenBrainz User Token") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                OutlinedSecureTextField(state = lfmKeyState, label = { Text("Last.fm API Key") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                OutlinedSecureTextField(state = lfmSecretState, label = { Text("Last.fm API Secret") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                OutlinedSecureTextField(state = lfmSkState, label = { Text("Last.fm Session Key") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                OutlinedSecureTextField(state = discordState, label = { Text("Discord Gateway Token (optional)") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                Button(onClick = {
                    container.scrobbler.saveListenBrainzToken(lbTokenState.text.toString())
                    container.scrobbler.saveLastFmCredentials(
                        lfmKeyState.text.toString(),
                        lfmSecretState.text.toString(),
                        lfmSkState.text.toString(),
                    )
                    container.scrobbler.saveDiscordToken(discordState.text.toString())
                    scope.launch { snackbarHostState.showSnackbar("Integrations saved (Keystore)") }
                }) {
                    Text(stringResource(R.string.apply))
                }
            }
        }

        // About & GitHub Releases Updater
        item {
            SettingsCard(title = stringResource(R.string.settings_about)) {
                Text(stringResource(R.string.settings_version), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                SettingsToggleRow(
                    title = stringResource(R.string.updates_auto_check),
                    subtitle = stringResource(R.string.updates_auto_check_desc),
                    checked = settings.autoCheckUpdates,
                    onCheckedChange = { scope.launch { container.settings.setAutoCheckUpdates(it) } },
                )
                Spacer(Modifier.height(8.dp))
                when (val u = updateState) {
                    is UpdateUiState.Checking -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.updates_checking), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    is UpdateUiState.UpToDate -> {
                        Text(
                            stringResource(R.string.updates_up_to_date, u.currentVersion),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    is UpdateUiState.NoReleases -> {
                        Text(
                            stringResource(R.string.updates_none_yet),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is UpdateUiState.Available -> {
                        Text(
                            stringResource(R.string.updates_available, u.release.version),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (u.apkAsset != null) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "${u.apkAsset.name} • ${formatBytes(u.apkAsset.sizeBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.updates_no_compatible_apk),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        if (u.release.body.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                u.release.body.take(220),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (u.apkAsset != null) {
                                Button(onClick = {
                                    scope.launch { container.updater.downloadAndVerifyApk(u.release, u.apkAsset) }
                                }) {
                                    Text(stringResource(R.string.updates_download_apk))
                                }
                            } else if (u.release.htmlUrl.isNotEmpty()) {
                                Button(onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u.release.htmlUrl)))
                                    }
                                }) {
                                    Text(stringResource(R.string.updates_open_release))
                                }
                            }
                            OutlinedButton(onClick = {
                                scope.launch { container.updater.skipVersion(u.release.version) }
                            }) {
                                Text(stringResource(R.string.updates_skip))
                            }
                        }
                    }
                    is UpdateUiState.Downloading -> {
                        val hasTotal = u.totalBytes > 0L
                        val pct = if (hasTotal) ((u.downloadedBytes * 100L) / u.totalBytes).toInt().coerceIn(0, 100) else 0
                        val sizePart = if (hasTotal) {
                            "${formatBytes(u.downloadedBytes)} / ${formatBytes(u.totalBytes)}"
                        } else {
                            formatBytes(u.downloadedBytes)
                        }
                        Text(
                            "${stringResource(R.string.updates_downloading, u.release.version)} ($pct% • $sizePart)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.height(6.dp))
                        if (hasTotal) {
                            LinearProgressIndicator(
                                progress = { (u.downloadedBytes.toFloat() / u.totalBytes.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    is UpdateUiState.Verifying -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.updates_verifying), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    is UpdateUiState.ReadyToInstall -> {
                        Text(
                            text = stringResource(
                                R.string.updates_verified_summary,
                                "${u.assetName} (${formatBytes(u.fileSizeBytes)})",
                                u.sha256Hex.take(12),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (u.signatureVerified) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.updates_verified_sig_ok),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!u.statusNotice.isNullOrBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = u.statusNotice,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(10.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = { container.updater.launchInstall(context, u) }) {
                                Text(stringResource(R.string.updates_install_now))
                            }
                            if (u.release.htmlUrl.isNotEmpty()) {
                                OutlinedButton(onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u.release.htmlUrl)))
                                    }
                                }) {
                                    Text(stringResource(R.string.updates_open_release))
                                }
                            }
                        }
                    }
                    is UpdateUiState.Error -> {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text(
                                    text = u.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                if (u.hint.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = u.hint,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (u.failedAsset != null || u.release?.htmlUrl?.isNotEmpty() == true) {
                                    Spacer(Modifier.height(8.dp))
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (u.release != null && u.failedAsset != null) {
                                            Button(onClick = {
                                                scope.launch { container.updater.downloadAndVerifyApk(u.release, u.failedAsset) }
                                            }) {
                                                Text(stringResource(R.string.updates_retry_download))
                                            }
                                        }
                                        val releaseUrl = u.release?.htmlUrl.orEmpty()
                                        if (releaseUrl.isNotEmpty()) {
                                            OutlinedButton(onClick = {
                                                runCatching {
                                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(releaseUrl)))
                                                }
                                            }) {
                                                Text(stringResource(R.string.updates_open_release))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    UpdateUiState.Idle -> {}
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    enabled = updateState !is UpdateUiState.Checking && updateState !is UpdateUiState.Downloading,
                    onClick = { scope.launch { container.updater.checkForUpdates(force = true) } },
                ) {
                    Text(stringResource(R.string.updates_check_btn))
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.settings_github),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/shadesofdeath/ShadeTube")),
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun SettingsCard(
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
private fun SettingsToggleRow(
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

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%d KB".format(bytes / 1024L)
    else -> "$bytes B"
}
