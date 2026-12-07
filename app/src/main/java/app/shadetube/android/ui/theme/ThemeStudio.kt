package app.shadetube.android.ui.theme

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

enum class CornerStyle { SHARP, DEFAULT, ROUND }

enum class UiFontStyle { BRICOLAGE, SYSTEM, MONO, SERIF }

enum class AccentMode { COVER, THEME, FIXED, MATERIAL_YOU }

data class ThemeSpec(
    val id: String,
    val name: String,
    val isLight: Boolean,
    val background: Long,
    val surface: Long,
    val surfaceOverlay: Long,
    val surfaceSunken: Long,
    val surfaceElevated: Long,
    val textPrimary: Long,
    val textSecondary: Long,
    val textTertiary: Long,
    val textDisabled: Long,
    val textInverse: Long,
    val outline: Long,
    val accent: Long,
    val error: Long,
    val warning: Long,
    val success: Long,
    val info: Long,
    val youtube: Long,
    val note: String = "",
    val isCustom: Boolean = false,
)

object ThemeColorMath {
    fun parseColor(raw: String?): Long? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        if (s.startsWith("#")) {
            val hex = s.substring(1)
            return when (hex.length) {
                6 -> hex.toLongOrNull(16)?.let { 0xFF000000L or it }
                8 -> hex.toLongOrNull(16)
                3 -> {
                    val r = hex[0].digitToIntOrNull(16) ?: return null
                    val g = hex[1].digitToIntOrNull(16) ?: return null
                    val b = hex[2].digitToIntOrNull(16) ?: return null
                    0xFF000000L or ((r * 17L) shl 16) or ((g * 17L) shl 8) or (b * 17L)
                }
                else -> null
            }
        }
        if (s.startsWith("rgba(", ignoreCase = true) && s.endsWith(")")) {
            val parts = s.substring(5, s.length - 1).split(',').map { it.trim() }
            if (parts.size == 4) {
                val r = parts[0].toIntOrNull()?.coerceIn(0, 255) ?: return null
                val g = parts[1].toIntOrNull()?.coerceIn(0, 255) ?: return null
                val b = parts[2].toIntOrNull()?.coerceIn(0, 255) ?: return null
                val aFloat = parts[3].toFloatOrNull()?.coerceIn(0f, 1f) ?: return null
                val a = (aFloat * 255f).roundToInt().coerceIn(0, 255)
                return ((a.toLong() and 0xFFL) shl 24) or
                    ((r.toLong() and 0xFFL) shl 16) or
                    ((g.toLong() and 0xFFL) shl 8) or
                    (b.toLong() and 0xFFL)
            }
        }
        return null
    }

    fun toHexRgb(argb: Long): String {
        val r = ((argb shr 16) and 0xFFL).toInt()
        val g = ((argb shr 8) and 0xFFL).toInt()
        val b = (argb and 0xFFL).toInt()
        return String.format(Locale.US, "#%02X%02X%02X", r, g, b)
    }

    fun toRgbaString(argb: Long, alphaOverride: Float? = null): String {
        val r = ((argb shr 16) and 0xFFL).toInt()
        val g = ((argb shr 8) and 0xFFL).toInt()
        val b = (argb and 0xFFL).toInt()
        val a = alphaOverride ?: (((argb shr 24) and 0xFFL).toFloat() / 255f)
        return String.format(Locale.US, "rgba(%d,%d,%d,%.2f)", r, g, b, a.coerceIn(0f, 1f))
    }

    /**
     * WCAG 2.1 relative luminance in [0.0, 1.0].
     */
    fun relativeLuminance(argb: Long): Double {
        fun lin(ch: Long): Double {
            val s = ch.toDouble() / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = lin((argb shr 16) and 0xFFL)
        val g = lin((argb shr 8) and 0xFFL)
        val b = lin(argb and 0xFFL)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    /**
     * WCAG 2.1 contrast ratio in [1.0, 21.0].
     */
    fun contrastRatio(fgArgb: Long, bgArgb: Long): Double {
        val l1 = relativeLuminance(fgArgb)
        val l2 = relativeLuminance(bgArgb)
        val hi = max(l1, l2)
        val lo = min(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }

    fun wcagGrade(ratio: Double): String = when {
        ratio >= 7.0 -> "AAA"
        ratio >= 4.5 -> "AA"
        ratio >= 3.0 -> "AA Large"
        else -> "Low"
    }

    fun mixArgb(a: Long, b: Long, t: Float): Long {
        val f = t.coerceIn(0f, 1f)
        val aA = ((a shr 24) and 0xFFL).toFloat()
        val aR = ((a shr 16) and 0xFFL).toFloat()
        val aG = ((a shr 8) and 0xFFL).toFloat()
        val aB = (a and 0xFFL).toFloat()
        val bA = ((b shr 24) and 0xFFL).toFloat()
        val bR = ((b shr 16) and 0xFFL).toFloat()
        val bG = ((b shr 8) and 0xFFL).toFloat()
        val bB = (b and 0xFFL).toFloat()
        val oA = (aA + (bA - aA) * f).roundToInt().coerceIn(0, 255).toLong()
        val oR = (aR + (bR - aR) * f).roundToInt().coerceIn(0, 255).toLong()
        val oG = (aG + (bG - aG) * f).roundToInt().coerceIn(0, 255).toLong()
        val oB = (aB + (bB - aB) * f).roundToInt().coerceIn(0, 255).toLong()
        return (oA shl 24) or (oR shl 16) or (oG shl 8) or oB
    }

    fun withAlpha(argb: Long, alpha: Float): Long {
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255).toLong()
        return (a shl 24) or (argb and 0x00FFFFFFL)
    }

    /**
     * Picks black or white text on top of an accent fill for maximum WCAG readability.
     */
    fun deriveOnAccent(accentArgb: Long): Long {
        val darkRatio = contrastRatio(0xFF0F0D0BL, accentArgb)
        val lightRatio = contrastRatio(0xFFFFFFFFL, accentArgb)
        return if (darkRatio >= lightRatio) 0xFF0F0D0BL else 0xFFFFFFFFL
    }

    /**
     * Upstream tokens.light.json / Theme::adaptAccent rule:
     * ensures the accent reaches at least 3.0:1 contrast against `bgArgb` by darkening
     * on light backgrounds or lightening on dark backgrounds while preserving hue.
     */
    fun adaptAccent(accentArgb: Long, bgArgb: Long, isLight: Boolean, minRatio: Double = 3.0): Long {
        val opaque = 0xFF000000L or (accentArgb and 0x00FFFFFFL)
        if (contrastRatio(opaque, bgArgb) >= minRatio) return opaque
        val target = if (isLight) 0xFF000000L else 0xFFFFFFFFL
        var lo = 0f
        var hi = 1f
        var best = opaque
        repeat(16) {
            val mid = (lo + hi) * 0.5f
            val cand = mixArgb(opaque, target, mid)
            if (contrastRatio(cand, bgArgb) >= minRatio) {
                best = cand
                hi = mid
            } else {
                lo = mid
            }
        }
        return best
    }
}

object ThemeJsonCodec {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    fun parseThemeJson(id: String, jsonText: String, isCustom: Boolean = false): ThemeSpec {
        val root = json.parseToJsonElement(jsonText) as? JsonObject
            ?: throw IllegalArgumentException("Theme JSON must be an object")
        val schema = root.str("\$schema")
        val colorObj = root.obj("color")
        val bgObj = colorObj?.obj("bg")
        val fgObj = colorObj?.obj("fg")
        val accentObj = colorObj?.obj("accent")
        val statusObj = colorObj?.obj("status")
        val keysObj = root.obj("keys")

        val isLight = when {
            root.str("base").equals("light", ignoreCase = true) -> true
            root.str("theme").equals("light", ignoreCase = true) -> true
            root.str("base").equals("dark", ignoreCase = true) -> false
            root.str("theme").equals("dark", ignoreCase = true) -> false
            else -> {
                val bgGuess = ThemeColorMath.parseColor(keysObj?.str("background") ?: bgObj?.str("base"))
                bgGuess != null && ThemeColorMath.relativeLuminance(bgGuess) > 0.45
            }
        }

        val bg = ThemeColorMath.parseColor(bgObj?.str("base"))
            ?: ThemeColorMath.parseColor(keysObj?.str("background"))
            ?: if (isLight) 0xFFF4EFE6L else 0xFF0F0D0BL
        val surface = ThemeColorMath.parseColor(bgObj?.str("raised"))
            ?: ThemeColorMath.parseColor(keysObj?.str("surface"))
            ?: ThemeColorMath.mixArgb(bg, if (isLight) 0xFFFFFFFFL else 0xFFFFFFFFL, if (isLight) 0.4f else 0.05f)
        val textPrimary = ThemeColorMath.parseColor(fgObj?.str("primary"))
            ?: ThemeColorMath.parseColor(keysObj?.str("text"))
            ?: if (isLight) 0xFF14110EL else 0xFFF3EDE4L
        val outlineKey = ThemeColorMath.parseColor(keysObj?.str("outline")) ?: textPrimary
        val accent = ThemeColorMath.parseColor(accentObj?.str("base"))
            ?: ThemeColorMath.parseColor(keysObj?.str("accent"))
            ?: if (isLight) 0xFFAED600L else 0xFFDDFF47L

        val base = buildFromKeys(
            id = id,
            name = root.str("name").ifEmpty {
                when (id) {
                    "dark" -> "Nocturne Dark"
                    "light" -> "Paper Light"
                    else -> id.replaceFirstChar { it.uppercase() }
                }
            },
            isLight = isLight,
            background = bg,
            surface = surface,
            textPrimary = textPrimary,
            outline = outlineKey,
            accent = accent,
            note = root.str("note"),
            isCustom = isCustom,
        )

        if (schema.isNotEmpty() && !schema.startsWith("shadetube-theme/") && !schema.startsWith("shadetube-tokens/")) {
            throw IllegalArgumentException("Unsupported theme schema: $schema")
        }

        val outlineResolved = ThemeColorMath.parseColor(colorObj?.obj("hairline")?.str("strong"))
            ?.let { alphaColor ->
                val a = ((alphaColor shr 24) and 0xFFL).toFloat() / 255f
                ThemeColorMath.mixArgb(bg, 0xFF000000L or (alphaColor and 0x00FFFFFFL), a.coerceAtLeast(0.16f))
            } ?: base.outline

        return base.copy(
            surfaceOverlay = ThemeColorMath.parseColor(bgObj?.str("overlay")) ?: base.surfaceOverlay,
            surfaceSunken = ThemeColorMath.parseColor(bgObj?.str("sunken")) ?: base.surfaceSunken,
            surfaceElevated = ThemeColorMath.parseColor(bgObj?.str("elevated")) ?: base.surfaceElevated,
            textSecondary = ThemeColorMath.parseColor(fgObj?.str("secondary")) ?: base.textSecondary,
            textTertiary = ThemeColorMath.parseColor(fgObj?.str("tertiary")) ?: base.textTertiary,
            textDisabled = ThemeColorMath.parseColor(fgObj?.str("disabled")) ?: base.textDisabled,
            textInverse = ThemeColorMath.parseColor(fgObj?.str("inverse")) ?: base.textInverse,
            outline = outlineResolved,
            error = ThemeColorMath.parseColor(statusObj?.str("error")) ?: base.error,
            warning = ThemeColorMath.parseColor(statusObj?.str("warning")) ?: base.warning,
            success = ThemeColorMath.parseColor(statusObj?.str("success")) ?: base.success,
            info = ThemeColorMath.parseColor(statusObj?.str("info")) ?: base.info,
            youtube = ThemeColorMath.parseColor(statusObj?.str("youtube")) ?: base.youtube,
        )
    }

    fun buildFromKeys(
        id: String,
        name: String,
        isLight: Boolean,
        background: Long,
        surface: Long,
        textPrimary: Long,
        outline: Long,
        accent: Long,
        note: String = "",
        isCustom: Boolean = false,
    ): ThemeSpec {
        val bg = 0xFF000000L or (background and 0x00FFFFFFL)
        val surf = 0xFF000000L or (surface and 0x00FFFFFFL)
        val txt = 0xFF000000L or (textPrimary and 0x00FFFFFFL)
        val out = 0xFF000000L or (outline and 0x00FFFFFFL)
        val acc = 0xFF000000L or (accent and 0x00FFFFFFL)

        val surfaceOverlay = if (isLight) {
            ThemeColorMath.mixArgb(surf, 0xFFFFFFFFL, 0.55f)
        } else {
            ThemeColorMath.mixArgb(surf, txt, 0.05f)
        }
        val surfaceElevated = if (isLight) {
            0xFFFFFFFFL
        } else {
            ThemeColorMath.mixArgb(surf, txt, 0.10f)
        }
        val surfaceSunken = if (isLight) {
            ThemeColorMath.mixArgb(bg, txt, 0.05f)
        } else {
            ThemeColorMath.mixArgb(bg, 0xFF000000L, 0.35f)
        }
        val textSecondary = ThemeColorMath.mixArgb(txt, bg, 0.30f)
        val textTertiary = ThemeColorMath.mixArgb(txt, bg, 0.50f)
        val textDisabled = ThemeColorMath.mixArgb(txt, bg, 0.68f)
        val outlineBlended = ThemeColorMath.mixArgb(bg, out, if (isLight) 0.20f else 0.18f)

        return ThemeSpec(
            id = id,
            name = name.ifBlank { "Custom Theme" },
            isLight = isLight,
            background = bg,
            surface = surf,
            surfaceOverlay = surfaceOverlay,
            surfaceSunken = surfaceSunken,
            surfaceElevated = surfaceElevated,
            textPrimary = txt,
            textSecondary = textSecondary,
            textTertiary = textTertiary,
            textDisabled = textDisabled,
            textInverse = bg,
            outline = outlineBlended,
            accent = acc,
            error = if (isLight) 0xFFC8321FL else 0xFFFF5C5CL,
            warning = if (isLight) 0xFFB5730AL else 0xFFFFB547L,
            success = if (isLight) 0xFF1E8A55L else 0xFF7CE0A6L,
            info = if (isLight) 0xFF0A7AA6L else 0xFF7CE0FFL,
            youtube = if (isLight) 0xFFD92626L else 0xFFFF3D3DL,
            note = note,
            isCustom = isCustom,
        )
    }

    fun exportThemeJson(spec: ThemeSpec): String {
        val obj = buildJsonObject {
            put("\$schema", "shadetube-theme/1")
            put("name", spec.name)
            put("base", if (spec.isLight) "light" else "dark")
            if (spec.note.isNotEmpty()) put("note", spec.note)
            put(
                "keys",
                buildJsonObject {
                    put("background", ThemeColorMath.toHexRgb(spec.background))
                    put("surface", ThemeColorMath.toHexRgb(spec.surface))
                    put("text", ThemeColorMath.toHexRgb(spec.textPrimary))
                    put("outline", ThemeColorMath.toHexRgb(spec.outline))
                    put("accent", ThemeColorMath.toHexRgb(spec.accent))
                },
            )
            put(
                "color",
                buildJsonObject {
                    put(
                        "bg",
                        buildJsonObject {
                            put("base", ThemeColorMath.toHexRgb(spec.background))
                            put("raised", ThemeColorMath.toHexRgb(spec.surface))
                            put("overlay", ThemeColorMath.toHexRgb(spec.surfaceOverlay))
                            put("sunken", ThemeColorMath.toHexRgb(spec.surfaceSunken))
                            put("elevated", ThemeColorMath.toHexRgb(spec.surfaceElevated))
                        },
                    )
                    put(
                        "fg",
                        buildJsonObject {
                            put("primary", ThemeColorMath.toHexRgb(spec.textPrimary))
                            put("secondary", ThemeColorMath.toHexRgb(spec.textSecondary))
                            put("tertiary", ThemeColorMath.toHexRgb(spec.textTertiary))
                            put("disabled", ThemeColorMath.toHexRgb(spec.textDisabled))
                            put("inverse", ThemeColorMath.toHexRgb(spec.textInverse))
                        },
                    )
                    put(
                        "hairline",
                        buildJsonObject {
                            put("subtle", ThemeColorMath.toRgbaString(spec.textPrimary, 0.07f))
                            put("default", ThemeColorMath.toRgbaString(spec.textPrimary, 0.11f))
                            put("strong", ThemeColorMath.toRgbaString(spec.textPrimary, 0.18f))
                            put("control", ThemeColorMath.toRgbaString(spec.textPrimary, 0.24f))
                        },
                    )
                    put("accent", buildJsonObject { put("base", ThemeColorMath.toHexRgb(spec.accent)) })
                    put(
                        "status",
                        buildJsonObject {
                            put("error", ThemeColorMath.toHexRgb(spec.error))
                            put("warning", ThemeColorMath.toHexRgb(spec.warning))
                            put("success", ThemeColorMath.toHexRgb(spec.success))
                            put("info", ThemeColorMath.toHexRgb(spec.info))
                            put("youtube", ThemeColorMath.toHexRgb(spec.youtube))
                        },
                    )
                },
            )
        }
        return json.encodeToString(JsonObject.serializer(), obj)
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.content.orEmpty()
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
}

class ThemeStudioStore(private val context: Context) {
    private val customDir: File = File(context.filesDir, "custom_themes").apply { mkdirs() }

    val builtInPresets: List<ThemeSpec> = loadBuiltInPresets()

    private val _customThemes = MutableStateFlow<List<ThemeSpec>>(loadCustomThemes())
    val customThemes: StateFlow<List<ThemeSpec>> = _customThemes.asStateFlow()

    fun allThemes(): List<ThemeSpec> = builtInPresets + _customThemes.value

    fun resolve(themeId: String, systemDark: Boolean): ThemeSpec {
        if (themeId == "system") {
            return builtInPresets.firstOrNull { it.id == if (systemDark) "amoled" else "light" }
                ?: builtInPresets.first()
        }
        return allThemes().firstOrNull { it.id == themeId }
            ?: builtInPresets.firstOrNull { it.id == "amoled" }
            ?: builtInPresets.first()
    }

    fun saveCustomTheme(spec: ThemeSpec): ThemeSpec {
        val slug = spec.id.removePrefix("user:").ifBlank {
            spec.name.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "custom" }
        }
        val finalSpec = spec.copy(id = "user:$slug", isCustom = true)
        val file = File(customDir, "$slug.json")
        file.writeText(ThemeJsonCodec.exportThemeJson(finalSpec), Charsets.UTF_8)
        _customThemes.value = loadCustomThemes()
        return finalSpec
    }

    fun importThemeJson(jsonText: String): Result<ThemeSpec> = runCatching {
        val parsed = ThemeJsonCodec.parseThemeJson("user:imported", jsonText, isCustom = true)
        val slug = parsed.name.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "imported" }
        saveCustomTheme(parsed.copy(id = "user:$slug"))
    }

    fun deleteCustomTheme(id: String) {
        if (!id.startsWith("user:")) return
        val slug = id.removePrefix("user:")
        File(customDir, "$slug.json").delete()
        _customThemes.value = loadCustomThemes()
    }

    private fun loadBuiltInPresets(): List<ThemeSpec> {
        val entries = listOf(
            "amoled" to "themes/amoled.json",
            "dark" to "tokens/tokens.dark.json",
            "nord" to "themes/nord.json",
            "sepia" to "themes/sepia.json",
            "graphite" to "themes/graphite.json",
            "light" to "tokens/tokens.light.json",
            "pastel" to "themes/pastel.json",
            "snow" to "themes/snow.json",
        )
        return entries.map { (id, assetPath) ->
            runCatching {
                val raw = context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
                ThemeJsonCodec.parseThemeJson(id, raw, isCustom = false)
            }.getOrElse {
                // Safe hardcoded fallback if asset is ever unreachable
                if (id == "light" || id == "pastel" || id == "snow") {
                    ThemeJsonCodec.buildFromKeys(id, id, true, 0xFFF4EFE6L, 0xFFFBF8F2L, 0xFF14110EL, 0xFF14110EL, 0xFFAED600L)
                } else {
                    ThemeJsonCodec.buildFromKeys(id, id, false, 0xFF000000L, 0xFF0B0B0BL, 0xFFF4F4F4L, 0xFFF4F4F4L, 0xFFDDFF47L)
                }
            }
        }
    }

    private fun loadCustomThemes(): List<ThemeSpec> {
        return customDir.listFiles { f -> f.isFile && f.extension.equals("json", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase(Locale.US) }
            ?.mapNotNull { file ->
                runCatching {
                    val slug = file.nameWithoutExtension
                    ThemeJsonCodec.parseThemeJson("user:$slug", file.readText(Charsets.UTF_8), isCustom = true)
                }.getOrNull()
            }.orEmpty()
    }

    companion object {
        val PRESET_IDS = listOf("amoled", "dark", "nord", "sepia", "graphite", "light", "pastel", "snow")
    }
}
