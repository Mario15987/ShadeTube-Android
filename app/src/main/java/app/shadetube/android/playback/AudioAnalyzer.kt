package app.shadetube.android.playback

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import app.shadetube.android.audio.AutoMixPlanner
import app.shadetube.android.audio.BeatGridAnalysis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Decodes local or cached audio tracks to 11025 Hz mono float PCM using Android's MediaExtractor + MediaCodec
 * to compute BeatGridAnalysis (BPM, confidence, firstDownbeat, lastPhraseDownbeat, soundEnd) for AutoMix.
 */
object AudioAnalyzer {
    private const val TARGET_SR = 11_025
    private const val MAX_DECODE_SECONDS = 90

    suspend fun analyzeUrlOrFile(
        sourcePathOrUrl: String,
        headers: Map<String, String> = emptyMap(),
    ): BeatGridAnalysis? = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            if (sourcePathOrUrl.startsWith("http://") || sourcePathOrUrl.startsWith("https://")) {
                extractor.setDataSource(sourcePathOrUrl, headers)
            } else {
                val f = File(sourcePathOrUrl)
                if (!f.exists() || !f.canRead()) return@withContext null
                extractor.setDataSource(f.absolutePath)
            }
            var audioTrackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val tf = extractor.getTrackFormat(i)
                val mime = tf.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    format = tf
                    break
                }
            }
            if (audioTrackIdx < 0 || format == null) return@withContext null
            extractor.selectTrack(audioTrackIdx)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: return@withContext null
            val sr = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
            val ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(format, null, null, 0)
            dec.start()

            val maxOutSamples = TARGET_SR * MAX_DECODE_SECONDS
            val mono = FloatArray(maxOutSamples)
            var outLen = 0
            val step = sr.toDouble() / TARGET_SR.toDouble()
            var phase = 0.0

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val inv16 = 1.0f / 32768.0f

            while (!outputDone && outLen < maxOutSamples) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val read = extractor.readSampleData(inBuf, 0)
                            if (read < 0) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                dec.queueInputBuffer(inIdx, 0, read, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = dec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val outBuf = dec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val ordered = outBuf.order(ByteOrder.LITTLE_ENDIAN)
                        val totalShorts = info.size / 2
                        val frameCount = totalShorts / ch
                        var f = 0
                        while (f < frameCount && outLen < maxOutSamples) {
                            var sum = 0f
                            for (c in 0 until ch) {
                                sum += ordered.short.toFloat() * inv16
                            }
                            if (phase < 1.0) {
                                mono[outLen++] = sum / ch
                                phase += step
                            }
                            phase -= 1.0
                            f++
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }

            if (outLen < TARGET_SR * 6) return@withContext null
            AutoMixPlanner.estimateBeatGrid(mono.copyOf(outLen), TARGET_SR)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
