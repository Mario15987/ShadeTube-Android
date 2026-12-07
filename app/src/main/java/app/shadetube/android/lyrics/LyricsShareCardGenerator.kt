package app.shadetube.android.lyrics

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.FileProvider
import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

enum class ShareCardTheme { GRADIENT, BLURRED, DARK, LIGHT }
enum class ShareCardAspect(val width: Int, val height: Int) {
    SQUARE(1080, 1080),
    STORY(1080, 1920),
    WIDE(1600, 900),
}

/**
 * Renders 1–6 selected lyric lines with cover art & attribution into a high-res PNG
 * and triggers Android Share Sheet via FileProvider.
 */
object LyricsShareCardGenerator {

    suspend fun renderAndShare(
        context: Context,
        http: HttpClient,
        track: Track,
        lines: List<String>,
        theme: ShareCardTheme,
        aspect: ShareCardAspect,
        accentArgb: Int,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val coverBmp = track.album.images.bestUrl(512)?.let { url ->
                runCatching {
                    val res = http.getBytesLimited(url, maxBytes = 2 * 1024 * 1024, timeoutMs = 10_000L)
                    if (res.isSuccess && res.bytes.isNotEmpty()) {
                        BitmapFactory.decodeByteArray(res.bytes, 0, res.bytes.size)
                    } else null
                }.getOrNull()
            }
            val file = renderToPngFile(context, track, lines.take(6), theme, aspect, accentArgb, coverBmp)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, "${track.name} — ${track.artistLine}")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(share, track.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            file
        }
    }

    fun renderToPngFile(
        context: Context,
        track: Track,
        lines: List<String>,
        theme: ShareCardTheme,
        aspect: ShareCardAspect,
        accentArgb: Int,
        coverBmp: Bitmap?,
    ): File {
        val w = aspect.width
        val h = aspect.height
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        val isLight = theme == ShareCardTheme.LIGHT
        val fgColor = if (isLight) Color.parseColor("#121212") else Color.WHITE
        val subColor = if (isLight) Color.parseColor("#555555") else Color.parseColor("#CCFFFFFF")

        when (theme) {
            ShareCardTheme.GRADIENT -> {
                val darkAccent = darkenColor(accentArgb, 0.35f)
                paint.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), accentArgb, darkAccent, Shader.TileMode.CLAMP)
                canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                paint.shader = null
            }
            ShareCardTheme.BLURRED -> {
                if (coverBmp != null) {
                    val small = Bitmap.createScaledBitmap(coverBmp, 24, 24, true)
                    val blurred = Bitmap.createScaledBitmap(small, w, h, true)
                    canvas.drawBitmap(blurred, 0f, 0f, paint)
                    paint.color = Color.argb(145, 0, 0, 0)
                    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                } else {
                    canvas.drawColor(darkenColor(accentArgb, 0.3f))
                }
            }
            ShareCardTheme.DARK -> canvas.drawColor(Color.parseColor("#0D0D0F"))
            ShareCardTheme.LIGHT -> canvas.drawColor(Color.parseColor("#F5F4F0"))
        }

        val pad = (minOf(w, h) * 0.085f)
        val artSize = (minOf(w, h) * 0.14f)

        // Header: cover art + track title + artist
        if (coverBmp != null) {
            val dest = RectF(pad, pad, pad + artSize, pad + artSize)
            val rounded = Paint(Paint.ANTI_ALIAS_FLAG)
            val scaled = Bitmap.createScaledBitmap(coverBmp, artSize.toInt(), artSize.toInt(), true)
            canvas.drawBitmap(scaled, null, dest, rounded)
        } else {
            paint.color = accentArgb
            canvas.drawRoundRect(RectF(pad, pad, pad + artSize, pad + artSize), 16f, 16f, paint)
        }

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            textSize = minOf(w, h) * 0.036f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = subColor
            textSize = minOf(w, h) * 0.026f
        }
        val textStartX = pad + artSize + 28f
        canvas.drawText(track.name.take(36), textStartX, pad + artSize * 0.44f, titlePaint)
        canvas.drawText(track.artistLine.take(44), textStartX, pad + artSize * 0.80f, artistPaint)

        // Lyric quotes block
        val quoteSize = when {
            lines.size <= 2 -> minOf(w, h) * 0.062f
            lines.size <= 4 -> minOf(w, h) * 0.048f
            else -> minOf(w, h) * 0.038f
        }
        val quotePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            textSize = quoteSize
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val quoteText = lines.joinToString("\n\n")
        val contentWidth = (w - pad * 2f).toInt().coerceAtLeast(200)
        val layout = StaticLayout.Builder.obtain(quoteText, 0, quoteText.length, quotePaint, contentWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(10f, 1.05f)
            .build()

        val quoteTop = pad + artSize + ((h - pad * 2.6f - artSize - layout.height) * 0.45f).coerceAtLeast(36f)
        canvas.save()
        canvas.translate(pad, quoteTop)
        layout.draw(canvas)
        canvas.restore()

        // Footer branding
        val footPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = subColor
            textSize = minOf(w, h) * 0.022f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText("ShadeTube", pad, h - pad * 0.7f, footPaint)

        val outDir = File(context.cacheDir, "share_cards").apply { mkdirs() }
        val outFile = File(outDir, "lyrics_${System.currentTimeMillis()}.png")
        FileOutputStream(outFile).use { fos ->
            bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
        }
        bmp.recycle()
        return outFile
    }

    private fun darkenColor(argb: Int, factor: Float): Int {
        val r = (Color.red(argb) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(argb) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(argb) * factor).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }
}
