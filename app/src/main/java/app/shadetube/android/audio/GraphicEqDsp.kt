package app.shadetube.android.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class EqPreset(
    val id: String,
    val name: String,
    val bandsDb: FloatArray,
) {
    override fun equals(other: Any?): Boolean = other is EqPreset && id == other.id
    override fun hashCode(): Int = id.hashCode()
}

/**
 * Port of upstream src/audio/Equalizer.cpp:
 * 10-band double-precision RBJ Audio EQ Cookbook peaking biquads (TDF-II)
 * with 1/12-octave grid auto-headroom calculation.
 */
class GraphicEqDsp {
    private var sampleRate = 48_000
    private var channels = 2
    private var enabled = false
    private var preampDb = 0.0
    private val gainsDb = DoubleArray(BAND_COUNT)

    // Coefficients per band: b0, b1, b2, a1, a2
    private val b0 = DoubleArray(BAND_COUNT) { 1.0 }
    private val b1 = DoubleArray(BAND_COUNT)
    private val b2 = DoubleArray(BAND_COUNT)
    private val a1 = DoubleArray(BAND_COUNT)
    private val a2 = DoubleArray(BAND_COUNT)
    private val active = BooleanArray(BAND_COUNT)

    // TDF-II state: [band * MAX_CHANNELS + ch]
    private val z1 = DoubleArray(BAND_COUNT * MAX_CHANNELS)
    private val z2 = DoubleArray(BAND_COUNT * MAX_CHANNELS)

    private var linearGain = 1.0
    private var headroomDb = 0.0

    fun configure(sampleRate: Int, channels: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(8_000)
        this.channels = channels.coerceIn(1, MAX_CHANNELS)
        reset()
        recomputeAll()
    }

    fun reset() {
        z1.fill(0.0)
        z2.fill(0.0)
    }

    fun setParams(enabled: Boolean, preampDb: Float, bandsDb: FloatArray) {
        this.enabled = enabled
        this.preampDb = preampDb.toDouble().coerceIn(-12.0, 12.0)
        for (i in 0 until BAND_COUNT) {
            val g = if (i < bandsDb.size) bandsDb[i].toDouble().coerceIn(-12.0, 12.0) else 0.0
            gainsDb[i] = g
        }
        recomputeAll()
    }

    fun currentHeadroomDb(): Double = headroomDb

    fun process(interleaved: FloatArray, frameCount: Int) {
        if (!enabled) return
        val chCount = channels
        val gain = linearGain.toFloat()
        val totalSamples = frameCount * chCount
        var anyActive = false
        for (b in 0 until BAND_COUNT) {
            if (active[b]) {
                anyActive = true
                break
            }
        }
        if (!anyActive && abs(gain - 1f) < 1e-6f) return

        for (i in 0 until totalSamples) {
            interleaved[i] *= gain
        }
        if (!anyActive) return

        for (b in 0 until BAND_COUNT) {
            if (!active[b]) continue
            val cb0 = b0[b]
            val cb1 = b1[b]
            val cb2 = b2[b]
            val ca1 = a1[b]
            val ca2 = a2[b]
            val stateBase = b * MAX_CHANNELS
            for (ch in 0 until chCount) {
                var sz1 = z1[stateBase + ch]
                var sz2 = z2[stateBase + ch]
                var idx = ch
                while (idx < totalSamples) {
                    val x = interleaved[idx].toDouble()
                    val y = cb0 * x + sz1
                    sz1 = cb1 * x - ca1 * y + sz2
                    sz2 = cb2 * x - ca2 * y
                    interleaved[idx] = y.toFloat()
                    idx += chCount
                }
                if (abs(sz1) < 1e-20) sz1 = 0.0
                if (abs(sz2) < 1e-20) sz2 = 0.0
                z1[stateBase + ch] = sz1
                z2[stateBase + ch] = sz2
            }
        }
    }

    /**
     * Evaluates combined frequency response at frequency Hz (in dB) for auto-headroom & tests.
     */
    fun magnitudeDbAt(freqHz: Double): Double {
        val w = 2.0 * PI * freqHz / sampleRate.toDouble()
        val cw = cos(w)
        val sw = sin(w)
        val c2w = cos(2.0 * w)
        val s2w = sin(2.0 * w)
        var totalDb = 0.0
        for (b in 0 until BAND_COUNT) {
            if (!active[b]) continue
            val numRe = b0[b] + b1[b] * cw + b2[b] * c2w
            val numIm = -(b1[b] * sw + b2[b] * s2w)
            val denRe = 1.0 + a1[b] * cw + a2[b] * c2w
            val denIm = -(a1[b] * sw + a2[b] * s2w)
            val mag2 = (numRe * numRe + numIm * numIm) / (denRe * denRe + denIm * denIm + 1e-30)
            totalDb += 10.0 * log10(mag2.coerceAtLeast(1e-30))
        }
        return totalDb
    }

    private fun recomputeAll() {
        val fs = sampleRate.toDouble()
        val maxF = 0.45 * fs
        for (b in 0 until BAND_COUNT) {
            val g = gainsDb[b]
            if (abs(g) < 0.01) {
                active[b] = false
                b0[b] = 1.0; b1[b] = 0.0; b2[b] = 0.0; a1[b] = 0.0; a2[b] = 0.0
                continue
            }
            active[b] = true
            val f = min(BAND_FREQS[b], maxF)
            val a = 10.0.pow(g / 40.0)
            val w0 = 2.0 * PI * f / fs
            val alpha = sin(w0) / (2.0 * Q_VALUE)
            val cosW0 = cos(w0)
            val invA0 = 1.0 / (1.0 + alpha / a)
            b0[b] = (1.0 + alpha * a) * invA0
            b1[b] = (-2.0 * cosW0) * invA0
            b2[b] = (1.0 - alpha * a) * invA0
            a1[b] = b1[b]
            a2[b] = (1.0 - alpha / a) * invA0
        }

        // 1/12-octave grid peak boost for automatic headroom
        var peakDb = 0.0
        val fCap = min(20_000.0, 0.49 * fs)
        var f = 20.0
        val step = 2.0.pow(1.0 / 12.0)
        while (f <= fCap) {
            val db = magnitudeDbAt(f)
            if (db > peakDb) peakDb = db
            f *= step
        }
        headroomDb = peakDb
        linearGain = 10.0.pow((preampDb - peakDb) / 20.0)
    }

    companion object {
        const val BAND_COUNT = 10
        private const val MAX_CHANNELS = 8
        private const val Q_VALUE = 1.41

        val BAND_FREQS = doubleArrayOf(
            31.0, 62.0, 125.0, 250.0, 500.0,
            1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
        )

        val BAND_LABELS = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")

        val PRESETS = listOf(
            EqPreset("flat", "Flat", floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
            EqPreset("bass", "Bass Boost", floatArrayOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f)),
            EqPreset("bass-cut", "Bass Cut", floatArrayOf(-6f, -5f, -3f, -1f, 0f, 0f, 0f, 0f, 0f, 0f)),
            EqPreset("treble", "Treble Boost", floatArrayOf(0f, 0f, 0f, 0f, 0f, 1f, 2f, 4f, 5f, 6f)),
            EqPreset("treble-cut", "Treble Cut", floatArrayOf(0f, 0f, 0f, 0f, 0f, -1f, -2f, -4f, -5f, -6f)),
            EqPreset("vocal", "Vocal", floatArrayOf(-2f, -2f, -1f, 1f, 3f, 4f, 3f, 1f, 0f, -1f)),
            EqPreset("pop", "Pop", floatArrayOf(-1f, 2f, 4f, 4f, 2f, 0f, -1f, -1f, 2f, 3f)),
            EqPreset("rock", "Rock", floatArrayOf(4f, 3f, 2f, 0f, -1f, -1f, 1f, 3f, 4f, 4f)),
            EqPreset("hiphop", "Hip-Hop", floatArrayOf(5f, 5f, 3f, 1f, -1f, -1f, 1f, 1f, 2f, 3f)),
            EqPreset("electronic", "Electronic", floatArrayOf(5f, 4f, 2f, 0f, -2f, 1f, 2f, 3f, 4f, 5f)),
            EqPreset("jazz", "Jazz", floatArrayOf(3f, 2f, 1f, 2f, -1f, -1f, 0f, 1f, 2f, 3f)),
            EqPreset("classical", "Classical", floatArrayOf(4f, 3f, 2f, 1f, -1f, -1f, 0f, 2f, 3f, 4f)),
            EqPreset("acoustic", "Acoustic", floatArrayOf(3f, 2f, 1f, 1f, 2f, 1f, 2f, 3f, 2f, 1f)),
            EqPreset("loudness", "Loudness", floatArrayOf(5f, 4f, 1f, 0f, -2f, -1f, 0f, 1f, 4f, 5f)),
            EqPreset("speech", "Speech", floatArrayOf(-5f, -4f, -2f, 1f, 3f, 4f, 4f, 2f, -1f, -3f)),
        )
    }
}
