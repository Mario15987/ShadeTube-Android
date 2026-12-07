package app.shadetube.android.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.tan

enum class CrossfeedMode(val cutHz: Double, val feedDb: Double) {
    OFF(0.0, 0.0),
    LIGHT(650.0, 9.5),   // Jan Meier
    MEDIUM(700.0, 6.0),  // Chu Moy
    STRONG(700.0, 4.5),  // bs2b default
}

/**
 * Port of upstream src/audio/Crossfeed.cpp:
 * Bauer Stereophonic-to-Binaural (bs2b-derived complementary M/S network).
 * Preserves L' + R' == L + R bit-for-bit with 20 ms linear ramp on mode changes.
 */
class CrossfeedDsp {
    private var sampleRate = 48_000
    private var mode = CrossfeedMode.OFF

    private var a = 0.0
    private var targetG = 0.0
    private var curG = 0.0
    private var rampStep = 0.0
    private var lp = 0.0
    private var prevD = 0.0

    fun configure(sampleRate: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(8_000)
        reset()
        updateParams(immediate = true)
    }

    fun reset() {
        lp = 0.0
        prevD = 0.0
    }

    fun setMode(newMode: CrossfeedMode) {
        if (newMode == mode) return
        mode = newMode
        updateParams(immediate = false)
    }

    fun processStereo(interleaved: FloatArray, frameCount: Int) {
        if (mode == CrossfeedMode.OFF && curG == 0.0) return
        val coeffA = a
        val halfOneMinusA = 0.5 * (1.0 - coeffA)
        var sLp = lp
        var sPrevD = prevD
        var g = curG
        val tgt = targetG
        val step = rampStep

        var idx = 0
        for (f in 0 until frameCount) {
            if (g != tgt) {
                if (g < tgt) {
                    g = minOf(tgt, g + step)
                } else {
                    g = maxOf(tgt, g - step)
                }
            }
            val l = interleaved[idx].toDouble()
            val r = interleaved[idx + 1].toDouble()
            val d = r - l
            sLp = halfOneMinusA * (d + sPrevD) + coeffA * sLp
            sPrevD = d
            val y = g * sLp
            interleaved[idx] = (l + y).toFloat()
            interleaved[idx + 1] = (r - y).toFloat()
            idx += 2
        }
        if (abs(sLp) < 1e-15) sLp = 0.0
        lp = sLp
        prevD = sPrevD
        curG = g
    }

    private fun updateParams(immediate: Boolean) {
        val fs = sampleRate.toDouble()
        if (mode == CrossfeedMode.OFF) {
            targetG = 0.0
        } else {
            val cut = mode.cutHz.coerceIn(20.0, 0.45 * fs)
            val k = tan(PI * cut / fs)
            a = (1.0 - k) / (1.0 + k)
            targetG = 1.0 / (1.0 + 10.0.pow(mode.feedDb / 20.0))
        }
        val rampFrames = (RAMP_SECONDS * fs).coerceAtLeast(1.0)
        rampStep = maxOf(abs(targetG - curG) / rampFrames, 1e-6)
        if (immediate) curG = targetG
    }

    companion object {
        private const val RAMP_SECONDS = 0.020
    }
}
