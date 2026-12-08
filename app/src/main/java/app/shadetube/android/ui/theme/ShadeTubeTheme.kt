package app.shadetube.android.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.shadetube.android.R
import app.shadetube.android.core.ThemeMode

val ShadeVolt = Color(0xFFDDFF47)
val ShadeVoltLight = Color(0xFFAED600)
val ShadeSpotifyGreen = Color(0xFF1ED760)
val ShadeYoutubeRed = Color(0xFFFF3D3D)
val ShadeYouTubeClassicRed = Color(0xFFFF0033)
val ShadeSoundCloudOrange = Color(0xFFFF5500)
val ShadeLocalCyan = Color(0xFF4DD0E1)

data class CornerRadiiSpec(
    val surface: Dp = 12.dp,
    val art: Dp = 6.dp,
    val badge: Dp = 4.dp,
)

val LocalCompactRows = compositionLocalOf { false }
val LocalCornerRadii = compositionLocalOf { CornerRadiiSpec() }
val LocalActiveThemeSpec = compositionLocalOf<ThemeSpec?> { null }

@kotlin.OptIn(ExperimentalTextApi::class)
val BricolageFontFamily = FontFamily(
    Font(
        resId = R.font.bricolage_grotesque,
        weight = FontWeight.Normal,
        variationSettings = FontVariation.Settings(FontVariation.weight(400)),
    ),
    Font(
        resId = R.font.bricolage_grotesque,
        weight = FontWeight.Medium,
        variationSettings = FontVariation.Settings(FontVariation.weight(500)),
    ),
    Font(
        resId = R.font.bricolage_grotesque,
        weight = FontWeight.SemiBold,
        variationSettings = FontVariation.Settings(FontVariation.weight(600)),
    ),
    Font(
        resId = R.font.bricolage_grotesque,
        weight = FontWeight.Bold,
        variationSettings = FontVariation.Settings(FontVariation.weight(700)),
    ),
    Font(
        resId = R.font.bricolage_grotesque,
        weight = FontWeight.ExtraBold,
        variationSettings = FontVariation.Settings(FontVariation.weight(800)),
    ),
)

@kotlin.OptIn(ExperimentalTextApi::class)
val JetBrainsMonoFontFamily = FontFamily(
    Font(
        resId = R.font.jetbrains_mono,
        weight = FontWeight.Normal,
        variationSettings = FontVariation.Settings(FontVariation.weight(400)),
    ),
    Font(
        resId = R.font.jetbrains_mono,
        weight = FontWeight.Medium,
        variationSettings = FontVariation.Settings(FontVariation.weight(500)),
    ),
    Font(
        resId = R.font.jetbrains_mono,
        weight = FontWeight.Bold,
        variationSettings = FontVariation.Settings(FontVariation.weight(700)),
    ),
)

fun buildShadeTubeTypography(fontStyle: UiFontStyle): Typography {
    val uiFamily = when (fontStyle) {
        UiFontStyle.BRICOLAGE -> BricolageFontFamily
        UiFontStyle.SYSTEM -> FontFamily.SansSerif
        UiFontStyle.MONO -> JetBrainsMonoFontFamily
        UiFontStyle.SERIF -> FontFamily.Serif
    }
    return Typography(
        displaySmall = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 32.sp,
            lineHeight = 36.sp,
            letterSpacing = (-1.0).sp,
        ),
        headlineMedium = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 24.sp,
            lineHeight = 28.sp,
            letterSpacing = (-0.5).sp,
        ),
        headlineSmall = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 20.sp,
            lineHeight = 24.sp,
            letterSpacing = (-0.3).sp,
        ),
        titleLarge = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
            lineHeight = 22.sp,
            letterSpacing = (-0.2).sp,
        ),
        titleMedium = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 15.sp,
            lineHeight = 20.sp,
        ),
        titleSmall = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.sp,
            lineHeight = 18.sp,
        ),
        bodyLarge = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 15.sp,
            lineHeight = 22.sp,
        ),
        bodyMedium = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 14.sp,
            lineHeight = 19.sp,
        ),
        bodySmall = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 12.sp,
            lineHeight = 16.sp,
        ),
        labelLarge = TextStyle(
            fontFamily = uiFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.sp,
            lineHeight = 18.sp,
        ),
        labelMedium = TextStyle(
            fontFamily = JetBrainsMonoFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            letterSpacing = 0.8.sp,
        ),
        labelSmall = TextStyle(
            fontFamily = JetBrainsMonoFontFamily,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            lineHeight = 12.sp,
            letterSpacing = 0.8.sp,
        ),
    )
}

val ShadeTubeTypography = buildShadeTubeTypography(UiFontStyle.BRICOLAGE)

fun cornerRadiiFor(style: CornerStyle): CornerRadiiSpec = when (style) {
    CornerStyle.SHARP -> CornerRadiiSpec(surface = 0.dp, art = 0.dp, badge = 0.dp)
    CornerStyle.DEFAULT -> CornerRadiiSpec(surface = 10.dp, art = 6.dp, badge = 4.dp)
    CornerStyle.ROUND -> CornerRadiiSpec(surface = 20.dp, art = 14.dp, badge = 8.dp)
}

fun shapesFor(style: CornerStyle): Shapes = when (style) {
    CornerStyle.SHARP -> Shapes(
        extraSmall = RoundedCornerShape(0.dp),
        small = RoundedCornerShape(0.dp),
        medium = RoundedCornerShape(0.dp),
        large = RoundedCornerShape(0.dp),
        extraLarge = RoundedCornerShape(0.dp),
    )
    CornerStyle.DEFAULT -> Shapes(
        extraSmall = RoundedCornerShape(4.dp),
        small = RoundedCornerShape(8.dp),
        medium = RoundedCornerShape(12.dp),
        large = RoundedCornerShape(16.dp),
        extraLarge = RoundedCornerShape(24.dp),
    )
    CornerStyle.ROUND -> Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = RoundedCornerShape(14.dp),
        medium = RoundedCornerShape(20.dp),
        large = RoundedCornerShape(26.dp),
        extraLarge = RoundedCornerShape(32.dp),
    )
}

fun ThemeSpec.toMaterialColorScheme(accentOverrideArgb: Long? = null): ColorScheme {
    val rawAccent = accentOverrideArgb ?: accent
    val adaptedAccent = ThemeColorMath.adaptAccent(rawAccent, background, isLight)
    val onAccent = ThemeColorMath.deriveOnAccent(adaptedAccent)
    val primaryContainerArgb = ThemeColorMath.mixArgb(background, adaptedAccent, if (isLight) 0.22f else 0.18f)
    val onPrimaryContainerArgb = if (isLight) {
        ThemeColorMath.adaptAccent(adaptedAccent, primaryContainerArgb, true, 4.5)
    } else {
        adaptedAccent
    }
    val outlineVariantArgb = ThemeColorMath.mixArgb(background, outline, 0.55f)

    return if (isLight) {
        lightColorScheme(
            primary = Color(adaptedAccent),
            onPrimary = Color(onAccent),
            primaryContainer = Color(primaryContainerArgb),
            onPrimaryContainer = Color(onPrimaryContainerArgb),
            secondary = Color(textSecondary),
            onSecondary = Color(textInverse),
            secondaryContainer = Color(surfaceSunken),
            onSecondaryContainer = Color(textPrimary),
            tertiary = Color(success),
            onTertiary = Color(ThemeColorMath.deriveOnAccent(success)),
            background = Color(background),
            onBackground = Color(textPrimary),
            surface = Color(background),
            onSurface = Color(textPrimary),
            surfaceVariant = Color(surfaceSunken),
            onSurfaceVariant = Color(textSecondary),
            surfaceContainerLowest = Color(surfaceElevated),
            surfaceContainerLow = Color(surface),
            surfaceContainer = Color(background),
            surfaceContainerHigh = Color(surfaceSunken),
            surfaceContainerHighest = Color(ThemeColorMath.mixArgb(surfaceSunken, textPrimary, 0.06f)),
            outline = Color(outline),
            outlineVariant = Color(outlineVariantArgb),
            error = Color(error),
            onError = Color(ThemeColorMath.deriveOnAccent(error)),
        )
    } else {
        darkColorScheme(
            primary = Color(adaptedAccent),
            onPrimary = Color(onAccent),
            primaryContainer = Color(primaryContainerArgb),
            onPrimaryContainer = Color(onPrimaryContainerArgb),
            secondary = Color(textSecondary),
            onSecondary = Color(textInverse),
            secondaryContainer = Color(surfaceOverlay),
            onSecondaryContainer = Color(textPrimary),
            tertiary = Color(success),
            onTertiary = Color(ThemeColorMath.deriveOnAccent(success)),
            background = Color(background),
            onBackground = Color(textPrimary),
            surface = Color(background),
            onSurface = Color(textPrimary),
            surfaceVariant = Color(surfaceOverlay),
            onSurfaceVariant = Color(textSecondary),
            surfaceContainerLowest = Color(surfaceSunken),
            surfaceContainerLow = Color(surface),
            surfaceContainer = Color(ThemeColorMath.mixArgb(surface, surfaceOverlay, 0.5f)),
            surfaceContainerHigh = Color(surfaceOverlay),
            surfaceContainerHighest = Color(surfaceElevated),
            outline = Color(outline),
            outlineVariant = Color(outlineVariantArgb),
            error = Color(error),
            onError = Color(ThemeColorMath.deriveOnAccent(error)),
        )
    }
}

@Composable
fun isThemeDark(themeMode: ThemeMode): Boolean = when (themeMode) {
    ThemeMode.AMOLED, ThemeMode.DARK -> true
    ThemeMode.LIGHT -> false
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
}

@Composable
fun ShadeTubeTheme(
    themeSpec: ThemeSpec,
    accentMode: AccentMode = AccentMode.THEME,
    dynamicCoverAccent: Color? = null,
    fixedAccentHex: String = "#DDFF47",
    cornerStyle: CornerStyle = CornerStyle.DEFAULT,
    fontStyle: UiFontStyle = UiFontStyle.BRICOLAGE,
    compactRows: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current

    val colorScheme: ColorScheme = if (accentMode == AccentMode.MATERIAL_YOU && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val base = if (themeSpec.isLight) dynamicLightColorScheme(context) else dynamicDarkColorScheme(context)
        if (themeSpec.id == "amoled") {
            base.copy(
                background = Color.Black,
                surface = Color.Black,
                surfaceContainerLowest = Color.Black,
                surfaceContainerLow = Color(0xFF0A0A0A),
                surfaceContainer = Color(0xFF121212),
            )
        } else {
            base
        }
    } else {
        val overrideArgb: Long? = when (accentMode) {
            AccentMode.COVER -> dynamicCoverAccent?.let { 0xFF000000L or (it.toArgb().toLong() and 0x00FFFFFFL) }
            AccentMode.FIXED -> ThemeColorMath.parseColor(fixedAccentHex)
            AccentMode.THEME, AccentMode.MATERIAL_YOU -> null
        }
        themeSpec.toMaterialColorScheme(accentOverrideArgb = overrideArgb)
    }

    CompositionLocalProvider(
        LocalCompactRows provides compactRows,
        LocalCornerRadii provides cornerRadiiFor(cornerStyle),
        LocalActiveThemeSpec provides themeSpec,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = buildShadeTubeTypography(fontStyle),
            shapes = shapesFor(cornerStyle),
            content = content,
        )
    }
}
