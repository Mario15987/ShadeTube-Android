package app.shadetube.android.core

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.shadetube.android.audio.CrossfeedMode
import app.shadetube.android.audio.GraphicEqDsp
import app.shadetube.android.audio.LoudnessMode
import app.shadetube.android.audio.TransitionMode
import app.shadetube.android.model.LibrarySortMode
import app.shadetube.android.sources.MusicSourceId
import app.shadetube.android.sources.MusicSourcePolicy
import app.shadetube.android.ui.theme.AccentMode
import app.shadetube.android.ui.theme.CornerStyle
import app.shadetube.android.ui.theme.UiFontStyle
import app.shadetube.android.youtube.SponsorBlockClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "shadetube_settings")

enum class ThemeMode { AMOLED, DARK, LIGHT, SYSTEM }
enum class CatalogPreference { AUTO, YTMUSIC, YOUTUBE, SOUNDCLOUD, LOCAL }
enum class AppLanguage { SYSTEM, RU, EN, TR, UK, DE, ES, FR, PT, ID, JA, KO }
enum class AltSourceMode { OFF, PIPED, INVIDIOUS }
enum class CallFocusMode { NOTHING, DUCK, PAUSE }
enum class SoundCloudUnavailableMode { AUTO_SKIP, FALLBACK_YOUTUBE, STOP_WITH_ERROR }
enum class AiDjCommentaryMode { VOICE_AND_TEXT, TEXT_ONLY, MUSIC_ONLY }
enum class AiDjProviderMode { LOCAL, GEMINI, OPENAI_COMPAT }

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.AMOLED,
    val dynamicColor: Boolean = false,
    val dataSaver: Boolean = false,
    val sponsorBlockEnabled: Boolean = true,
    val catalogPreference: CatalogPreference = CatalogPreference.AUTO,
    val audioCacheLimitMb: Int = 512,
    val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    // Phase 1: AltSource & Proxy & Library Sort
    val altSourceMode: AltSourceMode = AltSourceMode.OFF,
    val altSourceCustomUrl: String = "",
    val altSoundCloudEnabled: Boolean = true,
    val soundCloudEnabled: Boolean = true,
    val soundCloudUnavailableMode: SoundCloudUnavailableMode = SoundCloudUnavailableMode.AUTO_SKIP,
    val soundCloudAllowPreviews: Boolean = false,
    val enabledSources: Set<MusicSourceId> = MusicSourcePolicy.DEFAULT_ENABLED,
    val sourcePriority: List<MusicSourceId> = MusicSourcePolicy.DEFAULT_PRIORITY,
    val proxyMode: ProxyMode = ProxyMode.SYSTEM,
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val proxyUsername: String = "",
    val proxyBypassLocal: Boolean = true,
    val librarySortMode: LibrarySortMode = LibrarySortMode.RECENT,
    // Phase 2: Audio DSP, Transitions & Smart Playback
    val eqEnabled: Boolean = false,
    val eqPresetId: String = "flat",
    val eqPreampDb: Float = 0f,
    val eqBandsDb: List<Float> = List(GraphicEqDsp.BAND_COUNT) { 0f },
    val crossfeedMode: CrossfeedMode = CrossfeedMode.OFF,
    val loudnessMode: LoudnessMode = LoudnessMode.NORMAL,
    val playbackSpeed: Float = 1.0f,
    val transitionMode: TransitionMode = TransitionMode.SMART,
    val crossfadeDurationSec: Int = 6,
    val sponsorBlockCategories: Set<String> = SponsorBlockClient.DEFAULT_CATEGORIES.toSet(),
    val privateSession: Boolean = false,
    val pauseOnDeviceLoss: Boolean = true,
    val resumeOnDeviceReturn: Boolean = true,
    val callFocusMode: CallFocusMode = CallFocusMode.DUCK,
    val holdPreviewEnabled: Boolean = true,
    val autoplayEnabled: Boolean = true,
    // AI DJ (Spotify-style interactive continuous host)
    val aiDjCommentaryMode: AiDjCommentaryMode = AiDjCommentaryMode.VOICE_AND_TEXT,
    val aiDjBlockLength: Int = 4,
    val aiDjAutoMixEnabled: Boolean = true,
    val aiDjProviderMode: AiDjProviderMode = AiDjProviderMode.LOCAL,
    val aiDjVoiceName: String = "",
    val aiDjVoiceSpeed: Float = 1.05f,
    val aiDjCustomModel: String = "",
    val aiDjCustomBaseUrl: String = "",
    // Phase 6: Theme Studio, Personalization & Updates
    val themePresetId: String = "amoled",
    val accentMode: AccentMode = AccentMode.COVER,
    val fixedAccentHex: String = "#DDFF47",
    val cornerStyle: CornerStyle = CornerStyle.DEFAULT,
    val uiFontStyle: UiFontStyle = UiFontStyle.BRICOLAGE,
    val compactRows: Boolean = false,
    val uiScalePercent: Int = 100,
    val coverGradientEnabled: Boolean = true,
    val autoCheckUpdates: Boolean = true,
    val lastUpdateCheckMs: Long = 0L,
    val skippedUpdateVersion: String = "",
)

class SettingsRepository(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val startupLocaleDecision: StartupLocaleDecision = LocaleBootstrapStore.loadAndGuardStartup(context)

    @Volatile
    private var forceResetLanguageAfterCrash: Boolean = startupLocaleDecision.recoveredFromCrash

    @Volatile
    private var lastHealedRawLanguage: String? = null

    private val _localeFallbackNotice = MutableStateFlow(
        when {
            startupLocaleDecision.recoveredFromCrash -> LocaleFallbackNotice(
                requestedLanguage = startupLocaleDecision.brokenValue.orEmpty(),
                fallbackLanguage = AppLanguage.SYSTEM,
                reason = startupLocaleDecision.reason ?: "previous_startup_crash",
            )
            startupLocaleDecision.wasCorrupted -> LocaleFallbackNotice(
                requestedLanguage = startupLocaleDecision.brokenValue.orEmpty(),
                fallbackLanguage = AppLanguage.SYSTEM,
                reason = startupLocaleDecision.reason ?: "corrupted_saved_locale",
            )
            else -> null
        },
    )
    val localeFallbackNotice: StateFlow<LocaleFallbackNotice?> = _localeFallbackNotice.asStateFlow()

    init {
        if (startupLocaleDecision.recoveredFromCrash || startupLocaleDecision.wasCorrupted) {
            scope.launch {
                runCatching {
                    context.settingsDataStore.edit { it[KEY_LANGUAGE] = AppLanguage.SYSTEM.name }
                }.onFailure { err ->
                    SafeFormat.safeLogE("ShadeTubeSettings", "Failed to persist safe SYSTEM language reset", err)
                }
                forceResetLanguageAfterCrash = false
            }
        }
    }

    val settings: StateFlow<AppSettings> = context.settingsDataStore.data
        .catch { err ->
            SafeFormat.safeLogE("ShadeTubeSettings", "DataStore read error; using safe default preferences", err)
            emit(emptyPreferences())
        }
        .map { prefs ->
            val rawBands = prefs[KEY_EQ_BANDS]?.split(',')
                ?.mapNotNull { it.toFloatOrNull()?.coerceIn(-12f, 12f) }
                ?.take(GraphicEqDsp.BAND_COUNT)
            val bands = if (rawBands != null && rawBands.size == GraphicEqDsp.BAND_COUNT) {
                rawBands
            } else {
                List(GraphicEqDsp.BAND_COUNT) { 0f }
            }
            val rawSbCats = prefs[KEY_SPONSORBLOCK_CATS]
            val sbCats = if (rawSbCats == null) {
                SponsorBlockClient.DEFAULT_CATEGORIES.toSet()
            } else if (rawSbCats.isBlank()) {
                emptySet()
            } else {
                rawSbCats.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }

            val rawLanguage = prefs[KEY_LANGUAGE]
            val resolvedLanguage = if (forceResetLanguageAfterCrash) {
                AppLanguage.SYSTEM
            } else {
                val parsed = LocaleSafety.parseStoredLanguage(rawLanguage)
                if (parsed.wasCorrupted) {
                    if (lastHealedRawLanguage != rawLanguage) {
                        lastHealedRawLanguage = rawLanguage
                        SafeFormat.safeLogW(
                            "ShadeTubeSettings",
                            "Corrupted persisted language '$rawLanguage'; auto-healing to SYSTEM",
                        )
                        _localeFallbackNotice.value = LocaleFallbackNotice(
                            requestedLanguage = rawLanguage.orEmpty(),
                            fallbackLanguage = AppLanguage.SYSTEM,
                            reason = "corrupted_datastore_locale",
                        )
                        LocaleBootstrapStore.saveValidatedLanguage(context, AppLanguage.SYSTEM)
                        scope.launch {
                            runCatching {
                                context.settingsDataStore.edit { it[KEY_LANGUAGE] = AppLanguage.SYSTEM.name }
                            }
                        }
                    }
                    AppLanguage.SYSTEM
                } else {
                    if (rawLanguage != null) {
                        LocaleBootstrapStore.syncSavedLanguageWithoutDisarming(context, parsed.language)
                    }
                    parsed.language
                }
            }

            val scLegacyEnabled = prefs[KEY_SC_ENABLED] ?: true
            val parsedEnabled = if (prefs[KEY_ENABLED_SOURCES] != null) {
                MusicSourcePolicy.parseEnabledCsv(prefs[KEY_ENABLED_SOURCES])
            } else {
                if (scLegacyEnabled) MusicSourcePolicy.DEFAULT_ENABLED
                else MusicSourcePolicy.DEFAULT_ENABLED - MusicSourceId.SOUNDCLOUD
            }
            val parsedPriority = MusicSourcePolicy.parsePriorityCsv(prefs[KEY_SOURCE_PRIORITY])

            AppSettings(
                themeMode = prefs[KEY_THEME]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.AMOLED,
                dynamicColor = prefs[KEY_DYNAMIC_COLOR] ?: false,
                dataSaver = prefs[KEY_DATA_SAVER] ?: false,
                sponsorBlockEnabled = prefs[KEY_SPONSORBLOCK] ?: true,
                catalogPreference = prefs[KEY_CATALOG]?.let { runCatching { CatalogPreference.valueOf(it) }.getOrNull() }
                    ?: CatalogPreference.AUTO,
                audioCacheLimitMb = prefs[KEY_CACHE_LIMIT_MB] ?: 512,
                appLanguage = resolvedLanguage,
                altSourceMode = prefs[KEY_ALT_SOURCE]?.let { runCatching { AltSourceMode.valueOf(it) }.getOrNull() }
                    ?: AltSourceMode.OFF,
                altSourceCustomUrl = prefs[KEY_ALT_CUSTOM_URL] ?: "",
                altSoundCloudEnabled = prefs[KEY_ALT_SOUNDCLOUD] ?: true,
                soundCloudEnabled = MusicSourceId.SOUNDCLOUD in parsedEnabled,
                soundCloudUnavailableMode = prefs[KEY_SC_UNAVAILABLE_MODE]
                    ?.let { runCatching { SoundCloudUnavailableMode.valueOf(it) }.getOrNull() }
                    ?: SoundCloudUnavailableMode.AUTO_SKIP,
                soundCloudAllowPreviews = prefs[KEY_SC_ALLOW_PREVIEWS] ?: false,
                enabledSources = parsedEnabled,
                sourcePriority = parsedPriority,
                proxyMode = prefs[KEY_PROXY_MODE]?.let { runCatching { ProxyMode.valueOf(it) }.getOrNull() }
                    ?: ProxyMode.SYSTEM,
                proxyHost = prefs[KEY_PROXY_HOST] ?: "",
                proxyPort = prefs[KEY_PROXY_PORT] ?: 0,
                proxyUsername = prefs[KEY_PROXY_USER] ?: "",
                proxyBypassLocal = prefs[KEY_PROXY_BYPASS_LOCAL] ?: true,
                librarySortMode = prefs[KEY_LIBRARY_SORT]?.let { runCatching { LibrarySortMode.valueOf(it) }.getOrNull() }
                    ?: LibrarySortMode.RECENT,
                eqEnabled = prefs[KEY_EQ_ENABLED] ?: false,
                eqPresetId = prefs[KEY_EQ_PRESET] ?: "flat",
                eqPreampDb = (prefs[KEY_EQ_PREAMP] ?: 0f).coerceIn(-12f, 12f),
                eqBandsDb = bands,
                crossfeedMode = prefs[KEY_CROSSFEED]?.let { runCatching { CrossfeedMode.valueOf(it) }.getOrNull() }
                    ?: CrossfeedMode.OFF,
                loudnessMode = prefs[KEY_LOUDNESS]?.let { runCatching { LoudnessMode.valueOf(it) }.getOrNull() }
                    ?: LoudnessMode.NORMAL,
                playbackSpeed = (prefs[KEY_SPEED] ?: 1.0f).coerceIn(0.5f, 3.0f),
                transitionMode = prefs[KEY_TRANSITION_MODE]?.let { runCatching { TransitionMode.valueOf(it) }.getOrNull() }
                    ?: TransitionMode.SMART,
                crossfadeDurationSec = (prefs[KEY_CROSSFADE_SEC] ?: 6).coerceIn(1, 12),
                sponsorBlockCategories = sbCats,
                privateSession = prefs[KEY_PRIVATE_SESSION] ?: false,
                pauseOnDeviceLoss = prefs[KEY_PAUSE_DEVICE_LOSS] ?: true,
                resumeOnDeviceReturn = prefs[KEY_RESUME_DEVICE_RETURN] ?: true,
                callFocusMode = prefs[KEY_CALL_FOCUS]?.let { runCatching { CallFocusMode.valueOf(it) }.getOrNull() }
                    ?: CallFocusMode.DUCK,
                holdPreviewEnabled = prefs[KEY_HOLD_PREVIEW] ?: true,
                autoplayEnabled = prefs[KEY_AUTOPLAY_ENABLED] ?: true,
                aiDjCommentaryMode = prefs[KEY_AI_DJ_COMMENTARY]?.let {
                    runCatching { AiDjCommentaryMode.valueOf(it) }.getOrNull()
                } ?: AiDjCommentaryMode.VOICE_AND_TEXT,
                aiDjBlockLength = (prefs[KEY_AI_DJ_BLOCK_LEN] ?: 4).coerceIn(3, 8),
                aiDjAutoMixEnabled = prefs[KEY_AI_DJ_AUTOMIX] ?: true,
                aiDjProviderMode = prefs[KEY_AI_DJ_PROVIDER]?.let {
                    runCatching { AiDjProviderMode.valueOf(it) }.getOrNull()
                } ?: AiDjProviderMode.LOCAL,
                aiDjVoiceName = prefs[KEY_AI_DJ_VOICE_NAME] ?: "",
                aiDjVoiceSpeed = (prefs[KEY_AI_DJ_VOICE_SPEED] ?: 1.05f).coerceIn(0.75f, 1.5f),
                aiDjCustomModel = prefs[KEY_AI_DJ_MODEL] ?: "",
                aiDjCustomBaseUrl = prefs[KEY_AI_DJ_BASE_URL] ?: "",
                themePresetId = prefs[KEY_THEME_PRESET_ID] ?: when (prefs[KEY_THEME]) {
                    ThemeMode.DARK.name -> "dark"
                    ThemeMode.LIGHT.name -> "light"
                    ThemeMode.SYSTEM.name -> "system"
                    else -> "amoled"
                },
                accentMode = prefs[KEY_ACCENT_MODE]?.let { runCatching { AccentMode.valueOf(it) }.getOrNull() }
                    ?: if (prefs[KEY_DYNAMIC_COLOR] == true) AccentMode.MATERIAL_YOU else AccentMode.COVER,
                fixedAccentHex = prefs[KEY_FIXED_ACCENT_HEX] ?: "#DDFF47",
                cornerStyle = prefs[KEY_CORNER_STYLE]?.let { runCatching { CornerStyle.valueOf(it) }.getOrNull() }
                    ?: CornerStyle.DEFAULT,
                uiFontStyle = prefs[KEY_UI_FONT_STYLE]?.let { runCatching { UiFontStyle.valueOf(it) }.getOrNull() }
                    ?: UiFontStyle.BRICOLAGE,
                compactRows = prefs[KEY_COMPACT_ROWS] ?: false,
                uiScalePercent = (prefs[KEY_UI_SCALE_PERCENT] ?: 100).coerceIn(80, 150),
                coverGradientEnabled = prefs[KEY_COVER_GRADIENT] ?: true,
                autoCheckUpdates = prefs[KEY_AUTO_CHECK_UPDATES] ?: true,
                lastUpdateCheckMs = prefs[KEY_LAST_UPDATE_CHECK_MS] ?: 0L,
                skippedUpdateVersion = prefs[KEY_SKIPPED_UPDATE_VER] ?: "",
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, AppSettings(appLanguage = startupLocaleDecision.language))

    suspend fun setThemeMode(mode: ThemeMode) {
        context.settingsDataStore.edit {
            it[KEY_THEME] = mode.name
            it[KEY_THEME_PRESET_ID] = when (mode) {
                ThemeMode.AMOLED -> "amoled"
                ThemeMode.DARK -> "dark"
                ThemeMode.LIGHT -> "light"
                ThemeMode.SYSTEM -> "system"
            }
        }
    }

    suspend fun setThemePresetId(presetId: String) {
        context.settingsDataStore.edit {
            it[KEY_THEME_PRESET_ID] = presetId
            it[KEY_THEME] = when (presetId) {
                "amoled" -> ThemeMode.AMOLED.name
                "light", "pastel", "snow" -> ThemeMode.LIGHT.name
                "system" -> ThemeMode.SYSTEM.name
                else -> ThemeMode.DARK.name
            }
        }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        context.settingsDataStore.edit {
            it[KEY_DYNAMIC_COLOR] = enabled
            if (enabled) it[KEY_ACCENT_MODE] = AccentMode.MATERIAL_YOU.name
            else if (it[KEY_ACCENT_MODE] == AccentMode.MATERIAL_YOU.name) it[KEY_ACCENT_MODE] = AccentMode.COVER.name
        }
    }

    suspend fun setAccentMode(mode: AccentMode) {
        context.settingsDataStore.edit {
            it[KEY_ACCENT_MODE] = mode.name
            it[KEY_DYNAMIC_COLOR] = (mode == AccentMode.MATERIAL_YOU)
        }
    }

    suspend fun setFixedAccentHex(hex: String) {
        context.settingsDataStore.edit { it[KEY_FIXED_ACCENT_HEX] = hex.trim() }
    }

    suspend fun setCornerStyle(style: CornerStyle) {
        context.settingsDataStore.edit { it[KEY_CORNER_STYLE] = style.name }
    }

    suspend fun setUiFontStyle(style: UiFontStyle) {
        context.settingsDataStore.edit { it[KEY_UI_FONT_STYLE] = style.name }
    }

    suspend fun setCompactRows(compact: Boolean) {
        context.settingsDataStore.edit { it[KEY_COMPACT_ROWS] = compact }
    }

    suspend fun setUiScalePercent(percent: Int) {
        context.settingsDataStore.edit { it[KEY_UI_SCALE_PERCENT] = percent.coerceIn(80, 150) }
    }

    suspend fun setCoverGradientEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_COVER_GRADIENT] = enabled }
    }

    suspend fun setAutoCheckUpdates(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_AUTO_CHECK_UPDATES] = enabled }
    }

    suspend fun setLastUpdateCheckMs(tsMs: Long) {
        context.settingsDataStore.edit { it[KEY_LAST_UPDATE_CHECK_MS] = tsMs }
    }

    suspend fun setSkippedUpdateVersion(version: String) {
        context.settingsDataStore.edit { it[KEY_SKIPPED_UPDATE_VER] = version.trim() }
    }

    suspend fun setDataSaver(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_DATA_SAVER] = enabled }
    }

    suspend fun setSponsorBlockEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_SPONSORBLOCK] = enabled }
    }

    suspend fun setSponsorBlockCategories(categories: Set<String>) {
        context.settingsDataStore.edit { it[KEY_SPONSORBLOCK_CATS] = categories.joinToString(",") }
    }

    suspend fun setCatalogPreference(pref: CatalogPreference) {
        context.settingsDataStore.edit { it[KEY_CATALOG] = pref.name }
    }

    suspend fun setAudioCacheLimitMb(limitMb: Int) {
        context.settingsDataStore.edit { it[KEY_CACHE_LIMIT_MB] = limitMb }
    }

    /**
     * Validates a candidate language (locale tag, core string resources, format templates,
     * and i18n catalog) BEFORE persisting it so an invalid or broken language cannot break
     * the current session or next startup.
     */
    suspend fun setAppLanguage(
        language: AppLanguage,
        i18n: I18nManager? = null,
    ): LocaleValidationResult {
        val validation = LocaleSafety.validateLanguageForSwitch(context, language, i18n)
        if (validation is LocaleValidationResult.Invalid) {
            SafeFormat.safeLogE(
                "ShadeTubeSettings",
                "Rejected switching to language ${language.name}: ${validation.reason}",
            )
            return validation
        }
        forceResetLanguageAfterCrash = false
        lastHealedRawLanguage = null
        LocaleBootstrapStore.saveValidatedLanguage(context, language)
        context.settingsDataStore.edit { it[KEY_LANGUAGE] = language.name }
        return validation
    }

    suspend fun revertLanguageToSafeFallback(requested: AppLanguage, reason: String) {
        SafeFormat.safeLogE(
            "ShadeTubeSettings",
            "Reverting language ${requested.name} to SYSTEM due to runtime error: $reason",
        )
        forceResetLanguageAfterCrash = false
        LocaleBootstrapStore.saveValidatedLanguage(context, AppLanguage.SYSTEM)
        runCatching {
            context.settingsDataStore.edit { it[KEY_LANGUAGE] = AppLanguage.SYSTEM.name }
        }
        _localeFallbackNotice.value = LocaleFallbackNotice(
            requestedLanguage = requested.name,
            fallbackLanguage = AppLanguage.SYSTEM,
            reason = reason,
        )
    }

    fun dismissLocaleFallbackNotice() {
        _localeFallbackNotice.value = null
    }

    suspend fun setAltSourceMode(mode: AltSourceMode) {
        context.settingsDataStore.edit { it[KEY_ALT_SOURCE] = mode.name }
    }

    suspend fun setAltSourceCustomUrl(url: String) {
        context.settingsDataStore.edit { it[KEY_ALT_CUSTOM_URL] = url.trim() }
    }

    suspend fun setAltSoundCloudEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_ALT_SOUNDCLOUD] = enabled }
    }

    suspend fun setSoundCloudEnabled(enabled: Boolean) {
        setSourceEnabled(MusicSourceId.SOUNDCLOUD, enabled)
    }

    suspend fun setSourceEnabled(id: MusicSourceId, enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            val current = if (prefs[KEY_ENABLED_SOURCES] != null) {
                MusicSourcePolicy.parseEnabledCsv(prefs[KEY_ENABLED_SOURCES])
            } else {
                MusicSourcePolicy.DEFAULT_ENABLED
            }
            val next = MusicSourcePolicy.toggleSource(current, id, enabled)
            prefs[KEY_ENABLED_SOURCES] = MusicSourcePolicy.formatEnabledCsv(next)
            prefs[KEY_SC_ENABLED] = MusicSourceId.SOUNDCLOUD in next
            val curPref = prefs[KEY_CATALOG]?.let { runCatching { CatalogPreference.valueOf(it) }.getOrNull() }
            val prefRemoved = when (curPref) {
                CatalogPreference.YTMUSIC -> MusicSourceId.YTMUSIC !in next
                CatalogPreference.YOUTUBE -> MusicSourceId.YOUTUBE !in next
                CatalogPreference.SOUNDCLOUD -> MusicSourceId.SOUNDCLOUD !in next
                CatalogPreference.LOCAL -> MusicSourceId.LOCAL !in next
                else -> false
            }
            if (prefRemoved) {
                prefs[KEY_CATALOG] = CatalogPreference.AUTO.name
            }
        }
    }

    suspend fun moveSourcePriority(id: MusicSourceId, delta: Int) {
        context.settingsDataStore.edit { prefs ->
            val cur = MusicSourcePolicy.parsePriorityCsv(prefs[KEY_SOURCE_PRIORITY])
            val next = MusicSourcePolicy.moveSource(cur, id, delta)
            prefs[KEY_SOURCE_PRIORITY] = MusicSourcePolicy.formatPriorityCsv(next)
        }
    }

    suspend fun resetSourcePriority() {
        context.settingsDataStore.edit { prefs ->
            prefs[KEY_SOURCE_PRIORITY] = MusicSourcePolicy.formatPriorityCsv(MusicSourcePolicy.DEFAULT_PRIORITY)
        }
    }

    suspend fun setSoundCloudUnavailableMode(mode: SoundCloudUnavailableMode) {
        context.settingsDataStore.edit { it[KEY_SC_UNAVAILABLE_MODE] = mode.name }
    }

    suspend fun setSoundCloudAllowPreviews(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_SC_ALLOW_PREVIEWS] = enabled }
    }

    suspend fun setProxySettings(
        mode: ProxyMode,
        host: String,
        port: Int,
        username: String,
        bypassLocal: Boolean,
    ) {
        context.settingsDataStore.edit {
            it[KEY_PROXY_MODE] = mode.name
            it[KEY_PROXY_HOST] = host.trim()
            it[KEY_PROXY_PORT] = port.coerceIn(0, 65535)
            it[KEY_PROXY_USER] = username.trim()
            it[KEY_PROXY_BYPASS_LOCAL] = bypassLocal
        }
    }

    suspend fun setLibrarySortMode(mode: LibrarySortMode) {
        context.settingsDataStore.edit { it[KEY_LIBRARY_SORT] = mode.name }
    }

    // --- Phase 2 DSP & Playback Mutators ---

    suspend fun setEqEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_EQ_ENABLED] = enabled }
    }

    suspend fun setEqPreampDb(preampDb: Float) {
        context.settingsDataStore.edit { it[KEY_EQ_PREAMP] = preampDb.coerceIn(-12f, 12f) }
    }

    suspend fun setEqBands(bandsDb: List<Float>, presetId: String = "custom") {
        val norm = List(GraphicEqDsp.BAND_COUNT) { i ->
            (bandsDb.getOrNull(i) ?: 0f).coerceIn(-12f, 12f)
        }
        context.settingsDataStore.edit {
            it[KEY_EQ_BANDS] = norm.joinToString(",") { v -> "%.2f".format(java.util.Locale.US, v) }
            it[KEY_EQ_PRESET] = presetId
        }
    }

    suspend fun setEqPreset(presetId: String) {
        val preset = GraphicEqDsp.PRESETS.firstOrNull { it.id == presetId } ?: return
        setEqBands(preset.bandsDb.toList(), presetId)
    }

    suspend fun setCrossfeedMode(mode: CrossfeedMode) {
        context.settingsDataStore.edit { it[KEY_CROSSFEED] = mode.name }
    }

    suspend fun setLoudnessMode(mode: LoudnessMode) {
        context.settingsDataStore.edit { it[KEY_LOUDNESS] = mode.name }
    }

    suspend fun setPlaybackSpeed(speed: Float) {
        context.settingsDataStore.edit { it[KEY_SPEED] = speed.coerceIn(0.5f, 3.0f) }
    }

    suspend fun setTransitionMode(mode: TransitionMode) {
        context.settingsDataStore.edit { it[KEY_TRANSITION_MODE] = mode.name }
    }

    suspend fun setCrossfadeDurationSec(seconds: Int) {
        context.settingsDataStore.edit { it[KEY_CROSSFADE_SEC] = seconds.coerceIn(1, 12) }
    }

    suspend fun setPrivateSession(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_PRIVATE_SESSION] = enabled }
    }

    suspend fun setPauseOnDeviceLoss(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_PAUSE_DEVICE_LOSS] = enabled }
    }

    suspend fun setResumeOnDeviceReturn(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_RESUME_DEVICE_RETURN] = enabled }
    }

    suspend fun setCallFocusMode(mode: CallFocusMode) {
        context.settingsDataStore.edit { it[KEY_CALL_FOCUS] = mode.name }
    }

    suspend fun setHoldPreviewEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_HOLD_PREVIEW] = enabled }
    }

    suspend fun setAutoplayEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_AUTOPLAY_ENABLED] = enabled }
    }

    // --- AI DJ Mutators ---

    suspend fun setAiDjCommentaryMode(mode: AiDjCommentaryMode) {
        context.settingsDataStore.edit { it[KEY_AI_DJ_COMMENTARY] = mode.name }
    }

    suspend fun setAiDjBlockLength(tracksPerBlock: Int) {
        context.settingsDataStore.edit { it[KEY_AI_DJ_BLOCK_LEN] = tracksPerBlock.coerceIn(3, 8) }
    }

    suspend fun setAiDjAutoMixEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_AI_DJ_AUTOMIX] = enabled }
    }

    suspend fun setAiDjProviderMode(mode: AiDjProviderMode) {
        context.settingsDataStore.edit { it[KEY_AI_DJ_PROVIDER] = mode.name }
    }

    suspend fun setAiDjVoiceName(voiceName: String) {
        context.settingsDataStore.edit { it[KEY_AI_DJ_VOICE_NAME] = voiceName.trim() }
    }

    suspend fun setAiDjVoiceSpeed(speed: Float) {
        context.settingsDataStore.edit { it[KEY_AI_DJ_VOICE_SPEED] = speed.coerceIn(0.75f, 1.5f) }
    }

    suspend fun setAiDjCustomEndpoint(model: String, baseUrl: String) {
        context.settingsDataStore.edit {
            it[KEY_AI_DJ_MODEL] = model.trim()
            it[KEY_AI_DJ_BASE_URL] = baseUrl.trim()
        }
    }

    companion object {
        private val KEY_THEME = stringPreferencesKey("theme_mode")
        private val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        private val KEY_DATA_SAVER = booleanPreferencesKey("data_saver")
        private val KEY_SPONSORBLOCK = booleanPreferencesKey("sponsorblock_enabled")
        private val KEY_SPONSORBLOCK_CATS = stringPreferencesKey("sponsorblock_categories")
        private val KEY_CATALOG = stringPreferencesKey("catalog_preference")
        private val KEY_CACHE_LIMIT_MB = intPreferencesKey("audio_cache_limit_mb")
        private val KEY_LANGUAGE = stringPreferencesKey("app_language")
        private val KEY_ALT_SOURCE = stringPreferencesKey("alt_source_mode")
        private val KEY_ALT_CUSTOM_URL = stringPreferencesKey("alt_source_custom_url")
        private val KEY_ALT_SOUNDCLOUD = booleanPreferencesKey("alt_soundcloud_enabled")
        private val KEY_SC_ENABLED = booleanPreferencesKey("soundcloud_enabled")
        private val KEY_SC_UNAVAILABLE_MODE = stringPreferencesKey("soundcloud_unavailable_mode")
        private val KEY_SC_ALLOW_PREVIEWS = booleanPreferencesKey("soundcloud_allow_previews")
        private val KEY_ENABLED_SOURCES = stringPreferencesKey("enabled_music_sources")
        private val KEY_SOURCE_PRIORITY = stringPreferencesKey("music_source_priority")
        private val KEY_PROXY_MODE = stringPreferencesKey("proxy_mode")
        private val KEY_PROXY_HOST = stringPreferencesKey("proxy_host")
        private val KEY_PROXY_PORT = intPreferencesKey("proxy_port")
        private val KEY_PROXY_USER = stringPreferencesKey("proxy_username")
        private val KEY_PROXY_BYPASS_LOCAL = booleanPreferencesKey("proxy_bypass_local")
        private val KEY_LIBRARY_SORT = stringPreferencesKey("library_sort_mode")

        private val KEY_EQ_ENABLED = booleanPreferencesKey("eq_enabled")
        private val KEY_EQ_PRESET = stringPreferencesKey("eq_preset")
        private val KEY_EQ_PREAMP = floatPreferencesKey("eq_preamp_db")
        private val KEY_EQ_BANDS = stringPreferencesKey("eq_bands_db")
        private val KEY_CROSSFEED = stringPreferencesKey("crossfeed_mode")
        private val KEY_LOUDNESS = stringPreferencesKey("loudness_mode")
        private val KEY_SPEED = floatPreferencesKey("playback_speed")
        private val KEY_TRANSITION_MODE = stringPreferencesKey("transition_mode")
        private val KEY_CROSSFADE_SEC = intPreferencesKey("crossfade_duration_sec")
        private val KEY_PRIVATE_SESSION = booleanPreferencesKey("private_session")
        private val KEY_PAUSE_DEVICE_LOSS = booleanPreferencesKey("pause_on_device_loss")
        private val KEY_RESUME_DEVICE_RETURN = booleanPreferencesKey("resume_on_device_return")
        private val KEY_CALL_FOCUS = stringPreferencesKey("call_focus_mode")
        private val KEY_HOLD_PREVIEW = booleanPreferencesKey("hold_preview_enabled")
        private val KEY_AUTOPLAY_ENABLED = booleanPreferencesKey("autoplay_enabled")
        private val KEY_AI_DJ_COMMENTARY = stringPreferencesKey("ai_dj_commentary_mode")
        private val KEY_AI_DJ_BLOCK_LEN = intPreferencesKey("ai_dj_block_length")
        private val KEY_AI_DJ_AUTOMIX = booleanPreferencesKey("ai_dj_automix_enabled")
        private val KEY_AI_DJ_PROVIDER = stringPreferencesKey("ai_dj_provider_mode")
        private val KEY_AI_DJ_VOICE_NAME = stringPreferencesKey("ai_dj_voice_name")
        private val KEY_AI_DJ_VOICE_SPEED = floatPreferencesKey("ai_dj_voice_speed")
        private val KEY_AI_DJ_MODEL = stringPreferencesKey("ai_dj_custom_model")
        private val KEY_AI_DJ_BASE_URL = stringPreferencesKey("ai_dj_custom_base_url")

        private val KEY_THEME_PRESET_ID = stringPreferencesKey("theme_preset_id")
        private val KEY_ACCENT_MODE = stringPreferencesKey("accent_mode")
        private val KEY_FIXED_ACCENT_HEX = stringPreferencesKey("fixed_accent_hex")
        private val KEY_CORNER_STYLE = stringPreferencesKey("corner_style")
        private val KEY_UI_FONT_STYLE = stringPreferencesKey("ui_font_style")
        private val KEY_COMPACT_ROWS = booleanPreferencesKey("compact_rows")
        private val KEY_UI_SCALE_PERCENT = intPreferencesKey("ui_scale_percent")
        private val KEY_COVER_GRADIENT = booleanPreferencesKey("cover_gradient_enabled")
        private val KEY_AUTO_CHECK_UPDATES = booleanPreferencesKey("auto_check_updates")
        private val KEY_LAST_UPDATE_CHECK_MS = longPreferencesKey("last_update_check_ms")
        private val KEY_SKIPPED_UPDATE_VER = stringPreferencesKey("skipped_update_version")
    }
}
