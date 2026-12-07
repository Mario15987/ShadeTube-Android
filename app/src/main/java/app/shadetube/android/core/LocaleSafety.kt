package app.shadetube.android.core

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import android.util.Log
import app.shadetube.android.R
import java.util.Locale

/**
 * Crash-safe wrapper around [String.format] so a malformed translation placeholder
 * or unexpected locale decimal rule can never crash the UI at runtime.
 */
object SafeFormat {
    private const val TAG = "ShadeTubeLocale"

    fun format(template: String, vararg args: Any?, locale: Locale = Locale.getDefault()): String {
        if (args.isEmpty()) return template
        return runCatching {
            String.format(locale, template, *args)
        }.getOrElse { err ->
            safeLogW(TAG, "SafeFormat fallback for template='$template': ${err.message}")
            buildString {
                append(template)
                val joined = args.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }.joinToString(", ")
                if (joined.isNotEmpty()) {
                    append(" (")
                    append(joined)
                    append(')')
                }
            }
        }
    }

    internal fun safeLogW(tag: String, msg: String, err: Throwable? = null) {
        runCatching {
            if (err != null) Log.w(tag, msg, err) else Log.w(tag, msg)
        }
    }

    internal fun safeLogE(tag: String, msg: String, err: Throwable? = null) {
        runCatching {
            if (err != null) Log.e(tag, msg, err) else Log.e(tag, msg)
        }
    }
}

data class LocaleParseResult(
    val language: AppLanguage,
    val wasCorrupted: Boolean = false,
    val rawValue: String? = null,
)

data class LocaleFallbackNotice(
    val requestedLanguage: String,
    val fallbackLanguage: AppLanguage,
    val reason: String,
    val timestampMs: Long = System.currentTimeMillis(),
)

sealed interface LocaleValidationResult {
    data class Valid(
        val language: AppLanguage,
        val locale: Locale,
        val code: String,
    ) : LocaleValidationResult

    data class Invalid(
        val requested: AppLanguage,
        val fallbackLanguage: AppLanguage,
        val reason: String,
    ) : LocaleValidationResult
}

data class StartupLocaleDecision(
    val language: AppLanguage,
    val recoveredFromCrash: Boolean = false,
    val wasCorrupted: Boolean = false,
    val brokenValue: String? = null,
    val reason: String? = null,
)

data class ResolvedLocaleContext(
    val context: Context,
    val resources: Resources,
    val configuration: Configuration,
    val appliedLanguage: AppLanguage,
    val appliedLocale: Locale,
    val fallbackReason: String? = null,
)

/**
 * Activity-preserving [ContextWrapper] that swaps ONLY [getResources] and [getAssets]
 * to a locale-configured [Resources] instance while keeping [baseContext] pointing
 * directly to the hosting `ComponentActivity`.
 *
 * Why this matters: replacing `LocalContext` with `base.createConfigurationContext(config)`
 * returns a bare `android.app.ContextImpl` (not an `Activity` and not a `ContextWrapper`),
 * which breaks `LocalActivityResultRegistryOwner` (`rememberLauncherForActivityResult`),
 * `LocalOnBackPressedDispatcherOwner` (`BackHandler`), `startActivity()` without
 * `FLAG_ACTIVITY_NEW_TASK`, dialogs, and `WebView` inflation — crashing immediately on startup.
 */
class LocalizedContextWrapper(
    base: Context,
    private val localizedResources: Resources,
    private val localizedConfig: Configuration,
) : ContextWrapper(base) {

    override fun getResources(): Resources = localizedResources

    override fun getAssets(): AssetManager = localizedResources.assets

    override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
        val merged = Configuration(overrideConfiguration).apply {
            setLocales(localizedConfig.locales)
        }
        return super.createConfigurationContext(merged)
    }
}

/**
 * Lightweight synchronous SharedPreferences mirror for the selected [AppLanguage]
 * plus a two-phase startup crash guard ("pending apply" sentinel).
 *
 * - Enables frame-0 language resolution before DataStore finishes its async IO read.
 * - If a custom locale ever causes a startup crash before the first Compose frame confirms,
 *   the very next launch detects the unfinished sentinel and self-heals to [AppLanguage.SYSTEM].
 */
object LocaleBootstrapStore {
    private const val TAG = "ShadeTubeLocale"
    private const val PREFS_NAME = "shadetube_locale_bootstrap"
    private const val KEY_SAVED_LANG = "saved_app_language"
    private const val KEY_PENDING_STARTUP_LANG = "pending_startup_language"

    fun loadAndGuardStartup(context: Context): StartupLocaleDecision {
        return runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val pending = prefs.getString(KEY_PENDING_STARTUP_LANG, null)
            if (!pending.isNullOrBlank()) {
                SafeFormat.safeLogE(
                    TAG,
                    "Detected incomplete previous startup with locale '$pending'; auto-reverting to SYSTEM",
                )
                prefs.edit()
                    .remove(KEY_PENDING_STARTUP_LANG)
                    .putString(KEY_SAVED_LANG, AppLanguage.SYSTEM.name)
                    .commit()
                return@runCatching StartupLocaleDecision(
                    language = AppLanguage.SYSTEM,
                    recoveredFromCrash = true,
                    brokenValue = pending,
                    reason = "previous_startup_crash",
                )
            }

            val raw = prefs.getString(KEY_SAVED_LANG, null)
            val parsed = LocaleSafety.parseStoredLanguage(raw)
            if (parsed.wasCorrupted) {
                SafeFormat.safeLogW(
                    TAG,
                    "Corrupted bootstrap language '$raw'; resetting to SYSTEM",
                )
                prefs.edit()
                    .putString(KEY_SAVED_LANG, AppLanguage.SYSTEM.name)
                    .remove(KEY_PENDING_STARTUP_LANG)
                    .commit()
                return@runCatching StartupLocaleDecision(
                    language = AppLanguage.SYSTEM,
                    wasCorrupted = true,
                    brokenValue = raw,
                    reason = "corrupted_saved_locale",
                )
            }

            if (parsed.language != AppLanguage.SYSTEM) {
                // Arm two-phase startup sentinel synchronously before UI boots.
                prefs.edit()
                    .putString(KEY_PENDING_STARTUP_LANG, parsed.language.name)
                    .commit()
            }
            StartupLocaleDecision(language = parsed.language)
        }.getOrElse { err ->
            SafeFormat.safeLogE(TAG, "Bootstrap locale store read failed; falling back to SYSTEM", err)
            StartupLocaleDecision(
                language = AppLanguage.SYSTEM,
                reason = err.message ?: "bootstrap_read_error",
            )
        }
    }

    fun saveValidatedLanguage(context: Context, language: AppLanguage) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_SAVED_LANG, language.name)
                .remove(KEY_PENDING_STARTUP_LANG)
                .apply()
        }.onFailure { err ->
            SafeFormat.safeLogW(TAG, "Failed to mirror language $language to bootstrap prefs", err)
        }
    }

    /**
     * Mirrors a DataStore-loaded language into bootstrap prefs without clearing an active
     * startup crash-guard sentinel (used when migrating settings saved before bootstrap existed).
     */
    fun syncSavedLanguageWithoutDisarming(context: Context, language: AppLanguage) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getString(KEY_SAVED_LANG, null) != language.name) {
                prefs.edit().putString(KEY_SAVED_LANG, language.name).apply()
            }
        }.onFailure { err ->
            SafeFormat.safeLogW(TAG, "Failed to sync language $language to bootstrap prefs", err)
        }
    }

    fun confirmStartupSuccess(context: Context) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_PENDING_STARTUP_LANG)) {
                prefs.edit().remove(KEY_PENDING_STARTUP_LANG).apply()
            }
        }.onFailure { err ->
            SafeFormat.safeLogW(TAG, "Failed to clear pending startup locale flag", err)
        }
    }
}

/**
 * Pure + Android-aware safe locale resolution, pre-save validation, and fallback engine.
 */
object LocaleSafety {
    private const val TAG = "ShadeTubeLocale"

    private val capturedProcessDefaultLocale: Locale = runCatching {
        Locale.getDefault()
    }.getOrElse { Locale.US }

    /**
     * Returns the device's real system locale even after [Locale.setDefault] has been changed
     * for an in-app override, falling back safely to [Locale.US] if unavailable.
     */
    fun systemLocale(): Locale {
        val fromSystemRes = runCatching {
            val locales = Resources.getSystem()?.configuration?.locales
            if (locales != null && !locales.isEmpty) locales.get(0) else null
        }.getOrNull()
        val candidate = fromSystemRes ?: capturedProcessDefaultLocale
        return if (isUsableLocale(candidate)) candidate else Locale.US
    }

    fun isUsableLocale(locale: Locale?): Boolean {
        if (locale == null) return false
        val lang = locale.language.trim().lowercase(Locale.ROOT)
        return lang.isNotEmpty() && lang != "und" && lang.all { it in 'a'..'z' }
    }

    /**
     * Safely parses a persisted language value from DataStore or SharedPreferences.
     * Supports enum names (`"RU"`, `"SYSTEM"`), ISO/BCP-47 tags (`"ru"`, `"ru-RU"`, `"in"`, `"pt-BR"`),
     * and gracefully flags corrupted/unknown values while falling back to [AppLanguage.SYSTEM].
     */
    fun parseStoredLanguage(raw: String?): LocaleParseResult {
        if (raw == null) {
            return LocaleParseResult(language = AppLanguage.SYSTEM, wasCorrupted = false, rawValue = null)
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return LocaleParseResult(language = AppLanguage.SYSTEM, wasCorrupted = true, rawValue = raw)
        }

        val upper = trimmed.uppercase(Locale.ROOT)
        AppLanguage.entries.firstOrNull { it.name == upper }?.let { exact ->
            return LocaleParseResult(language = exact, wasCorrupted = false, rawValue = raw)
        }

        // Accept normalized ISO / BCP-47 tags (e.g. "ru", "ru-RU", "pt_BR", "in-ID")
        val normalizedTag = trimmed.replace('_', '-').lowercase(Locale.ROOT)
        if (normalizedTag == "system" || normalizedTag == "default" || normalizedTag == "auto") {
            return LocaleParseResult(language = AppLanguage.SYSTEM, wasCorrupted = false, rawValue = raw)
        }
        val primarySubtag = normalizedTag.substringBefore('-')
        val canonicalCode = if (primarySubtag == "in") "id" else primarySubtag
        I18nManager.SUPPORTED_LANGUAGES.firstOrNull {
            it.code == canonicalCode || it.bcp47.lowercase(Locale.ROOT) == normalizedTag
        }?.let { desc ->
            return LocaleParseResult(language = desc.language, wasCorrupted = false, rawValue = raw)
        }

        return LocaleParseResult(language = AppLanguage.SYSTEM, wasCorrupted = true, rawValue = raw)
    }

    fun isLanguageSupported(language: AppLanguage): Boolean {
        return language == AppLanguage.SYSTEM ||
            I18nManager.SUPPORTED_LANGUAGES.any { it.language == language }
    }

    /**
     * Resolves a valid, usable [Locale] for [language], falling back cleanly to [systemFallback]
     * or [Locale.US] if the tag is invalid.
     */
    fun resolveTargetLocale(
        language: AppLanguage,
        systemFallback: Locale = systemLocale(),
    ): Locale {
        val safeSystem = if (isUsableLocale(systemFallback)) systemFallback else Locale.US
        if (language == AppLanguage.SYSTEM) return safeSystem
        val desc = I18nManager.SUPPORTED_LANGUAGES.firstOrNull { it.language == language }
            ?: return safeSystem
        val parsed = runCatching { Locale.forLanguageTag(desc.bcp47) }.getOrNull()
        return if (isUsableLocale(parsed)) parsed!! else Locale.US
    }

    /**
     * Pre-save validation run before persisting a language switch in Settings.
     * Dry-runs BCP-47 parsing, Android resource resolution, format-string smoke tests,
     * and upstream JSON catalog verification without mutating the active UI or saved config.
     */
    fun validateLanguageForSwitch(
        context: Context,
        language: AppLanguage,
        i18n: I18nManager? = null,
    ): LocaleValidationResult {
        if (!isLanguageSupported(language)) {
            return LocaleValidationResult.Invalid(
                requested = language,
                fallbackLanguage = AppLanguage.SYSTEM,
                reason = "Unsupported language: ${language.name}",
            )
        }
        return runCatching {
            val targetLocale = resolveTargetLocale(language)
            if (!isUsableLocale(targetLocale)) {
                return@runCatching LocaleValidationResult.Invalid(
                    requested = language,
                    fallbackLanguage = AppLanguage.SYSTEM,
                    reason = "Unusable locale resolved for ${language.name}",
                )
            }
            val config = buildLocaleConfiguration(context.resources.configuration, language, targetLocale)
            val testCtx = context.createConfigurationContext(config)
            val res = testCtx.resources
            verifyCoreResources(res, targetLocale)

            val code = I18nManager.resolveCode(language, systemLocale())
            i18n?.verifyCatalogLoads(code)

            LocaleValidationResult.Valid(
                language = language,
                locale = targetLocale,
                code = code,
            )
        }.getOrElse { err ->
            SafeFormat.safeLogE(TAG, "Language validation failed for $language", err)
            LocaleValidationResult.Invalid(
                requested = language,
                fallbackLanguage = AppLanguage.SYSTEM,
                reason = err.message ?: err.javaClass.simpleName,
            )
        }
    }

    /**
     * Safely builds an Activity-preserving [ResolvedLocaleContext] for Compose & Android APIs.
     * Never returns a bare `ContextImpl` detached from `base`, and automatically falls back
     * to the system/English resources if anything fails.
     */
    fun buildLocalizedContext(
        base: Context,
        language: AppLanguage,
        baseConfiguration: Configuration = base.resources.configuration,
    ): ResolvedLocaleContext {
        return runCatching {
            val sysLocale = systemLocale()
            val targetLocale = resolveTargetLocale(language, sysLocale)
            runCatching { Locale.setDefault(targetLocale) }

            val baseConfig = baseConfiguration
            val currentPrimary = baseConfig.locales.takeIf { !it.isEmpty }?.get(0)

            // If SYSTEM is requested and base already matches the real system locale, avoid extra wrapper overhead.
            if (language == AppLanguage.SYSTEM &&
                currentPrimary != null &&
                currentPrimary.language.equals(targetLocale.language, ignoreCase = true) &&
                currentPrimary.country.equals(targetLocale.country, ignoreCase = true)
            ) {
                return@runCatching ResolvedLocaleContext(
                    context = base,
                    resources = base.resources,
                    configuration = baseConfig,
                    appliedLanguage = AppLanguage.SYSTEM,
                    appliedLocale = targetLocale,
                )
            }

            val config = buildLocaleConfiguration(baseConfig, language, targetLocale)
            val resourceContext = base.createConfigurationContext(config)
            val localizedRes = resourceContext.resources
            verifyCoreResources(localizedRes, targetLocale)

            val wrapped = LocalizedContextWrapper(
                base = base,
                localizedResources = localizedRes,
                localizedConfig = localizedRes.configuration,
            )
            ResolvedLocaleContext(
                context = wrapped,
                resources = localizedRes,
                configuration = localizedRes.configuration,
                appliedLanguage = language,
                appliedLocale = targetLocale,
            )
        }.getOrElse { err ->
            SafeFormat.safeLogE(TAG, "Failed to apply language $language; falling back safely to SYSTEM", err)
            val safeSys = systemLocale()
            runCatching { Locale.setDefault(safeSys) }
            ResolvedLocaleContext(
                context = base,
                resources = base.resources,
                configuration = baseConfiguration,
                appliedLanguage = AppLanguage.SYSTEM,
                appliedLocale = safeSys,
                fallbackReason = err.message ?: err.javaClass.simpleName,
            )
        }
    }

    private fun buildLocaleConfiguration(
        baseConfig: Configuration,
        language: AppLanguage,
        targetLocale: Locale,
    ): Configuration {
        val config = Configuration(baseConfig)
        val localeList = if (language == AppLanguage.SYSTEM) {
            val sysList = runCatching { Resources.getSystem()?.configuration?.locales }.getOrNull()
            if (sysList != null && !sysList.isEmpty) {
                sysList
            } else {
                buildFallbackLocaleList(targetLocale)
            }
        } else {
            buildFallbackLocaleList(targetLocale)
        }
        config.setLocales(localeList)
        return config
    }

    private fun buildFallbackLocaleList(primary: Locale): LocaleList {
        return if (primary.language.equals("en", ignoreCase = true)) {
            LocaleList(primary)
        } else {
            // Always fall back to English (complete 391-key base strings.xml) for untranslated keys
            LocaleList(primary, Locale.ENGLISH)
        }
    }

    private fun verifyCoreResources(res: Resources, locale: Locale) {
        val required = intArrayOf(
            R.string.app_name,
            R.string.nav_home,
            R.string.nav_search,
            R.string.nav_library,
            R.string.nav_settings,
            R.string.settings_language,
            R.string.lang_system,
        )
        for (id in required) {
            val text = res.getString(id)
            require(text.isNotBlank()) { "Empty core string resource $id for locale ${locale.toLanguageTag()}" }
        }
        // Verify parameterized format templates do not throw IllegalFormatException
        String.format(locale, res.getString(R.string.added_to_playlist), "Test")
        String.format(locale, res.getString(R.string.radio_started_msg), "Mix", "10")
        String.format(locale, res.getString(R.string.radio_empty_msg), "Mix")
        String.format(locale, res.getString(R.string.autoplay_added_msg), "5")
    }
}
