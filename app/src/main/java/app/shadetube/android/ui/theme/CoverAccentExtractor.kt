package app.shadetube.android.ui.theme

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.palette.graphics.Palette
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun rememberCoverAccent(imageUrl: String?, fallback: Color): Color {
    val palette = rememberCoverPalette5(imageUrl, fallback)
    return palette.firstOrNull() ?: fallback
}

/**
 * Extracts up to 5 harmonious colors from track cover art using AndroidX Palette
 * (Vibrant, LightVibrant, DarkVibrant, Muted, Dominant) for dynamic accent & 5-color Lissajous wash.
 */
@Composable
fun rememberCoverPalette5(imageUrl: String?, fallback: Color): List<Color> {
    val context = LocalContext.current
    var colors by remember(imageUrl, fallback) { mutableStateOf(listOf(fallback)) }

    LaunchedEffect(imageUrl) {
        if (imageUrl.isNullOrBlank()) {
            colors = listOf(fallback)
            return@LaunchedEffect
        }
        val extracted = withContext(Dispatchers.IO) {
            runCatching {
                val loader = SingletonImageLoader.get(context)
                val req = ImageRequest.Builder(context)
                    .data(imageUrl)
                    .size(96)
                    .allowHardware(false)
                    .build()
                val res = loader.execute(req) as? SuccessResult ?: return@runCatching null
                val bitmap = res.image.toBitmap()
                val palette = Palette.from(bitmap).maximumColorCount(16).generate()
                val raw = listOfNotNull(
                    palette.vibrantSwatch?.rgb,
                    palette.lightVibrantSwatch?.rgb,
                    palette.darkVibrantSwatch?.rgb,
                    palette.mutedSwatch?.rgb,
                    palette.dominantSwatch?.rgb,
                    palette.darkMutedSwatch?.rgb,
                ).distinct().take(5).map { Color(it) }
                raw.ifEmpty { null }
            }.getOrNull()
        }
        if (extracted != null) colors = extracted
    }
    return colors
}

/**
 * Upstream-inspired 5-color Lissajous ambient cover gradient running smoothly at 120 Hz on Galaxy S25 Ultra.
 */
@Composable
fun CoverGradientBackground(
    colors: List<Color>,
    baseColor: Color,
    modifier: Modifier = Modifier,
    intensity: Float = 0.28f,
) {
    val safeColors = if (colors.isEmpty()) listOf(baseColor) else colors
    val transition = rememberInfiniteTransition(label = "cover_lissajous")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 28_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "lissajous_phase",
    )

    Canvas(modifier = modifier) {
        drawRect(color = baseColor)
        val w = size.width
        val h = size.height
        val minDim = minOf(w, h).coerceAtLeast(1f)
        val count = minOf(5, safeColors.size)
        val freqsX = floatArrayOf(1f, 2f, 1f, 3f, 2f)
        val freqsY = floatArrayOf(2f, 1f, 3f, 2f, 3f)
        val offsets = floatArrayOf(0f, 1.3f, 2.5f, 3.8f, 5.1f)
        for (i in 0 until count) {
            val t = phase + offsets[i]
            val cx = w * (0.5f + 0.34f * sin(freqsX[i] * t))
            val cy = h * (0.42f + 0.30f * cos(freqsY[i] * t))
            val radius = minDim * (0.62f + 0.08f * i)
            val c = safeColors[i]
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(c.copy(alpha = intensity), Color.Transparent),
                    center = Offset(cx, cy),
                    radius = radius,
                ),
                radius = radius,
                center = Offset(cx, cy),
            )
        }
    }
}
