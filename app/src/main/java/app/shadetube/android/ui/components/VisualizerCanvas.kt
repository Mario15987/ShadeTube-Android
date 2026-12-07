package app.shadetube.android.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.shadetube.android.R
import app.shadetube.android.audio.AudioDspHub
import app.shadetube.android.audio.VisualizerAnalyzer
import app.shadetube.android.audio.VisualizerFrame
import app.shadetube.android.audio.VisualizerMode
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Full-screen 120 Hz AMOLED Audio Visualizer driven directly from AudioDspHub.spectrumTap:
 * Supports 4 modes: Spectrum Bars, Radial Ring, Oscilloscope Wave, and Lissajous Aurora.
 */
@Composable
fun FullScreenVisualizerOverlay(
    track: Track,
    dspHub: AudioDspHub,
    accentColor: Color,
    onDismiss: () -> Unit,
) {
    var mode by remember { mutableStateOf(VisualizerMode.BARS) }
    val analyzer = remember { VisualizerAnalyzer() }
    var frame by remember {
        mutableStateOf(
            VisualizerFrame(
                bands = FloatArray(VisualizerAnalyzer.BAND_COUNT),
                waveform = FloatArray(VisualizerAnalyzer.WAVE_POINTS),
                bassEnergy = 0f,
                midEnergy = 0f,
                highEnergy = 0f,
                beatPulse = 0f,
            ),
        )
    }
    var timeSec by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        var lastNs = 0L
        while (true) {
            withFrameNanos { ns ->
                val dt = if (lastNs == 0L) 0.008f else ((ns - lastNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastNs = ns
                timeSec += dt
                frame = analyzer.analyze(dspHub.spectrumTap)
            }
        }
    }

    val secondaryColor = remember(accentColor) {
        Color(
            red = (accentColor.blue * 0.8f + 0.2f).coerceIn(0f, 1f),
            green = (accentColor.red * 0.65f + 0.25f).coerceIn(0f, 1f),
            blue = (accentColor.green * 0.85f + 0.15f).coerceIn(0f, 1f),
            alpha = 1f,
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w * 0.5f
            val cy = h * 0.5f

            when (mode) {
                VisualizerMode.BARS -> {
                    val count = 64
                    val gap = 4.dp.toPx()
                    val barW = ((w - gap * (count + 1)) / count).coerceAtLeast(2f)
                    val maxH = h * 0.44f
                    val baseY = h * 0.72f
                    val brush = Brush.verticalGradient(
                        colors = listOf(Color.White, accentColor, secondaryColor.copy(alpha = 0.6f)),
                        startY = baseY - maxH,
                        endY = baseY,
                    )
                    for (i in 0 until count) {
                        val bIdx = (i * VisualizerAnalyzer.BAND_COUNT) / count
                        val v = frame.bands[bIdx]
                        val barH = (v * maxH * (1f + frame.beatPulse * 0.15f)).coerceAtLeast(4f)
                        val x = gap + i * (barW + gap)
                        drawRoundRect(
                            brush = brush,
                            topLeft = Offset(x, baseY - barH),
                            size = Size(barW, barH),
                            cornerRadius = CornerRadius(barW * 0.5f, barW * 0.5f),
                        )
                        // Subtle reflection below baseline
                        drawRoundRect(
                            color = accentColor.copy(alpha = 0.22f),
                            topLeft = Offset(x, baseY + 4f),
                            size = Size(barW, barH * 0.28f),
                            cornerRadius = CornerRadius(barW * 0.5f, barW * 0.5f),
                        )
                    }
                }
                VisualizerMode.RING -> {
                    val baseRadius = minOf(w, h) * 0.22f * (1f + frame.beatPulse * 0.08f)
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(accentColor.copy(alpha = 0.35f + frame.beatPulse * 0.2f), Color.Transparent),
                            center = Offset(cx, cy),
                            radius = baseRadius * 2.2f,
                        ),
                        radius = baseRadius * 2.2f,
                        center = Offset(cx, cy),
                    )
                    val count = VisualizerAnalyzer.BAND_COUNT
                    val maxSpoke = minOf(w, h) * 0.22f
                    for (i in 0 until count) {
                        val angle = (2.0 * PI * i / count) - PI / 2.0 + timeSec * 0.18
                        val v = frame.bands[i]
                        val r0 = baseRadius
                        val r1 = baseRadius + 6f + v * maxSpoke
                        val x0 = cx + (cos(angle) * r0).toFloat()
                        val y0 = cy + (sin(angle) * r0).toFloat()
                        val x1 = cx + (cos(angle) * r1).toFloat()
                        val y1 = cy + (sin(angle) * r1).toFloat()
                        drawLine(
                            color = if (i % 2 == 0) accentColor else secondaryColor,
                            start = Offset(x0, y0),
                            end = Offset(x1, y1),
                            strokeWidth = 3.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }
                VisualizerMode.WAVE -> {
                    val pts = frame.waveform
                    val amp = h * 0.24f * (1f + frame.bassEnergy * 0.5f)
                    val path = Path()
                    val stepX = w / (pts.size - 1).coerceAtLeast(1)
                    for (i in pts.indices) {
                        val x = i * stepX
                        val y = cy - pts[i] * amp
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    // Outer glow stroke
                    drawPath(
                        path = path,
                        color = accentColor.copy(alpha = 0.28f),
                        style = Stroke(width = 12.dp.toPx(), cap = StrokeCap.Round),
                    )
                    // Sharp inner core
                    drawPath(
                        path = path,
                        brush = Brush.horizontalGradient(listOf(secondaryColor, Color.White, accentColor)),
                        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
                    )
                }
                VisualizerMode.AURORA -> {
                    val ribbonCount = 5
                    for (r in 0 until ribbonCount) {
                        val phase = timeSec * (0.45f + r * 0.12f) + r * 1.1f
                        val energy = when (r % 3) {
                            0 -> frame.bassEnergy
                            1 -> frame.midEnergy
                            else -> frame.highEnergy
                        }
                        val path = Path()
                        val segs = 64
                        for (s in 0..segs) {
                            val u = s.toFloat() / segs
                            val x = u * w
                            val band = frame.bands[((u * 70f).toInt() + r * 4).coerceIn(0, VisualizerAnalyzer.BAND_COUNT - 1)]
                            val y = cy +
                                sin(u * 4.5 + phase).toFloat() * (h * 0.14f + energy * h * 0.18f) +
                                cos(u * 9.0 - phase * 1.3).toFloat() * (band * h * 0.16f) +
                                (r - 2) * h * 0.06f
                            if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        val col = if (r % 2 == 0) accentColor else secondaryColor
                        drawPath(
                            path = path,
                            color = col.copy(alpha = (0.22f + energy * 0.45f).coerceIn(0.15f, 0.75f)),
                            style = Stroke(width = (18f + frame.beatPulse * 14f).dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                }
            }
        }

        // Ring center cover art
        if (mode == VisualizerMode.RING) {
            ArtworkImage(
                url = track.album.images.bestUrl(512),
                contentDescription = track.name,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(132.dp),
                circular = true,
            )
        }

        // Top close + track info
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(track.name, style = MaterialTheme.typography.titleMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(track.artistLine, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.7f), maxLines = 1)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = null, tint = Color.White)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                listOf(
                    VisualizerMode.BARS to R.string.viz_bars,
                    VisualizerMode.RING to R.string.viz_ring,
                    VisualizerMode.WAVE to R.string.viz_wave,
                    VisualizerMode.AURORA to R.string.viz_aurora,
                ).forEach { (m, resId) ->
                    FilterChip(
                        selected = mode == m,
                        onClick = { mode = m },
                        label = { Text(stringResource(resId)) },
                        shape = RoundedCornerShape(16.dp),
                    )
                }
            }
        }
    }
}
