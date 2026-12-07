package app.shadetube.android.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class LanguageDescriptor(
    val language: AppLanguage,
    val code: String,
    val nativeName: String,
    val bcp47: String,
)

/**
 * CLDR cardinal plural rules covering all 11 supported ShadeTube UI languages:
 * tr, en, ru, uk, de, es, fr, pt, id, ja, ko.
 */
object CldrPlurals {
    fun category(langCode: String, count: Long): String {
        val n = abs(count)
        return when (langCode.lowercase(Locale.US)) {
            "ru", "uk" -> {
                val mod10 = n % 10L
                val mod100 = n % 100L
                when {
                    mod10 == 1L && mod100 != 11L -> "one"
                    mod10 in 2L..4L && mod100 !in 12L..14L -> "few"
                    else -> "many"
                }
            }
            "fr" -> if (n == 0L || n == 1L) "one" else "other"
            "en", "de", "es", "pt" -> if (n == 1L) "one" else "other"
            "tr", "id", "ja", "ko" -> "other"
            else -> if (n == 1L) "one" else "other"
        }
    }
}

sealed interface I18nEntry {
    data class Plain(val text: String) : I18nEntry
    data class Plural(val forms: Map<String, String>) : I18nEntry
}

class I18nCatalog(
    val code: String,
    private val entries: Map<String, I18nEntry>,
    private val fallback: I18nCatalog? = null,
) {
    val size: Int get() = entries.size

    fun tr(turkishKey: String): String {
        if (code == "tr") return turkishKey
        return when (val e = entries[turkishKey]) {
            is I18nEntry.Plain -> e.text
            is I18nEntry.Plural -> e.forms["other"] ?: e.forms.values.firstOrNull()
                ?: fallback?.tr(turkishKey) ?: turkishKey
            null -> fallback?.tr(turkishKey) ?: turkishKey
        }
    }

    fun format(pattern: String, vararg args: Any): String {
        if (args.isEmpty() || !pattern.contains("{}")) return pattern
        val sb = StringBuilder(pattern.length + 16)
        var cursor = 0
        var argIdx = 0
        while (cursor < pattern.length) {
            val next = pattern.indexOf("{}", cursor)
            if (next < 0 || argIdx >= args.size) {
                sb.append(pattern, cursor, pattern.length)
                break
            }
            sb.append(pattern, cursor, next)
            sb.append(args[argIdx++].toString())
            cursor = next + 2
        }
        return sb.toString()
    }

    fun plural(turkishKey: String, count: Long, vararg extraArgs: Any): String {
        val pattern = if (code == "tr") {
            turkishKey
        } else {
            when (val e = entries[turkishKey]) {
                is I18nEntry.Plain -> e.text
                is I18nEntry.Plural -> {
                    val cat = CldrPlurals.category(code, count)
                    e.forms[cat] ?: e.forms["other"] ?: e.forms.values.firstOrNull()
                        ?: fallback?.pluralPattern(turkishKey, count) ?: turkishKey
                }
                null -> fallback?.pluralPattern(turkishKey, count) ?: turkishKey
            }
        }
        return if (extraArgs.isEmpty()) {
            format(pattern, count)
        } else {
            format(pattern, *extraArgs)
        }
    }

    private fun pluralPattern(turkishKey: String, count: Long): String {
        if (code == "tr") return turkishKey
        return when (val e = entries[turkishKey]) {
            is I18nEntry.Plain -> e.text
            is I18nEntry.Plural -> {
                val cat = CldrPlurals.category(code, count)
                e.forms[cat] ?: e.forms["other"] ?: e.forms.values.firstOrNull() ?: turkishKey
            }
            null -> turkishKey
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(code: String, jsonText: String, fallback: I18nCatalog? = null): I18nCatalog {
            val obj = runCatching { json.parseToJsonElement(jsonText) as? JsonObject }
                .onFailure { SafeFormat.safeLogW("ShadeTubeI18n", "Malformed i18n JSON for '$code': ${it.message}") }
                .getOrNull()
                ?: return I18nCatalog(code, emptyMap(), fallback)
            val map = HashMap<String, I18nEntry>(obj.size)
            for ((k, v) in obj) {
                when (v) {
                    is JsonPrimitive -> map[k] = I18nEntry.Plain(v.content)
                    is JsonObject -> {
                        val forms = HashMap<String, String>(v.size)
                        for ((fk, fv) in v) {
                            (fv as? JsonPrimitive)?.content?.let { forms[fk] = it }
                        }
                        if (forms.isNotEmpty()) map[k] = I18nEntry.Plural(forms)
                    }
                    else -> {}
                }
            }
            return I18nCatalog(code, map, fallback)
        }
    }
}

/**
 * Loads upstream `assets/i18n/{de,en,es,fr,id,ja,ko,pt,ru,uk}.json` + source `tr`
 * for full 11-language support with CLDR plurals, English fallback, and instant in-app switching.
 */
class I18nManager(private val context: Context) {
    private val cache = ConcurrentHashMap<String, I18nCatalog>()
    private val _activeCode = MutableStateFlow(resolveCode(AppLanguage.SYSTEM))
    val activeCode: StateFlow<String> = _activeCode.asStateFlow()

    fun setLanguage(language: AppLanguage) {
        val code = runCatching { resolveCode(language) }.getOrElse { "en" }
        runCatching { ensureLoaded(code) }
            .onFailure { SafeFormat.safeLogW("ShadeTubeI18n", "Catalog load error for $code", it) }
        _activeCode.value = code
    }

    fun verifyCatalogLoads(code: String): Boolean {
        if (code == "tr") return true
        val catalog = ensureLoaded(code)
        return catalog.size > 0
    }

    fun currentCatalog(): I18nCatalog = ensureLoaded(_activeCode.value)

    fun tr(turkishKey: String): String = currentCatalog().tr(turkishKey)

    fun plural(turkishKey: String, count: Long): String = currentCatalog().plural(turkishKey, count)

    private fun loadEnglishFallback(): I18nCatalog {
        return cache.getOrPut("en") {
            runCatching {
                val raw = context.assets.open("i18n/en.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                I18nCatalog.parse("en", raw)
            }.getOrElse { err ->
                SafeFormat.safeLogW("ShadeTubeI18n", "Failed to load fallback en.json: ${err.message}")
                I18nCatalog("en", emptyMap())
            }
        }
    }

    private fun ensureLoaded(code: String): I18nCatalog {
        if (code == "tr") return I18nCatalog("tr", emptyMap())
        if (code == "en") return loadEnglishFallback()
        return cache.getOrPut(code) {
            val enFallback = loadEnglishFallback()
            runCatching {
                val raw = context.assets.open("i18n/$code.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                val parsed = I18nCatalog.parse(code, raw, fallback = enFallback)
                if (parsed.size == 0) {
                    SafeFormat.safeLogW("ShadeTubeI18n", "Catalog '$code' parsed empty; using English fallback")
                    enFallback
                } else {
                    parsed
                }
            }.getOrElse { err ->
                SafeFormat.safeLogW("ShadeTubeI18n", "Failed to load i18n/$code.json; using English fallback: ${err.message}")
                enFallback
            }
        }
    }

    companion object {
        val SUPPORTED_LANGUAGES: List<LanguageDescriptor> = listOf(
            LanguageDescriptor(AppLanguage.RU, "ru", "Русский", "ru-RU"),
            LanguageDescriptor(AppLanguage.EN, "en", "English", "en-US"),
            LanguageDescriptor(AppLanguage.TR, "tr", "Türkçe", "tr-TR"),
            LanguageDescriptor(AppLanguage.UK, "uk", "Українська", "uk-UA"),
            LanguageDescriptor(AppLanguage.DE, "de", "Deutsch", "de-DE"),
            LanguageDescriptor(AppLanguage.ES, "es", "Español", "es-ES"),
            LanguageDescriptor(AppLanguage.FR, "fr", "Français", "fr-FR"),
            LanguageDescriptor(AppLanguage.PT, "pt", "Português", "pt-BR"),
            LanguageDescriptor(AppLanguage.ID, "id", "Bahasa Indonesia", "id-ID"),
            LanguageDescriptor(AppLanguage.JA, "ja", "日本語", "ja-JP"),
            LanguageDescriptor(AppLanguage.KO, "ko", "한국어", "ko-KR"),
        )

        fun resolveCode(language: AppLanguage, systemLocale: Locale = LocaleSafety.systemLocale()): String {
            if (language != AppLanguage.SYSTEM) {
                return SUPPORTED_LANGUAGES.firstOrNull { it.language == language }?.code ?: "en"
            }
            val sys = when (val l = systemLocale.language.lowercase(Locale.ROOT)) {
                "in" -> "id" // legacy Android ISO code for Indonesian
                else -> l
            }
            return if (SUPPORTED_LANGUAGES.any { it.code == sys }) sys else "en"
        }

        fun localeFor(language: AppLanguage): Locale? {
            if (language == AppLanguage.SYSTEM) return null
            val desc = SUPPORTED_LANGUAGES.firstOrNull { it.language == language } ?: return null
            val parsed = runCatching { Locale.forLanguageTag(desc.bcp47) }.getOrNull()
            return if (LocaleSafety.isUsableLocale(parsed)) parsed else Locale.US
        }
    }
}
