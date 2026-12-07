package app.shadetube.android.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class TransitionMode { GAPLESS, CROSSFADE, SMART, AUTOMIX }

/**
 * Port of upstream src/audio/AutoMix.cpp Linkwitz-Riley 4th-order 160 Hz crossover.
 * Two cascaded 2nd-order Butterworth LP & HP biquads so (lo + hi) is a flat-magnitude allpass.
 * Allows independent high-band crossfade and middle-downbeat bass swap without kick stacking.
 */
class Lr4CrossoverDsp {
    private var sampleRate = 48_000
    private var channels = 2

    private var lpB0 = 0.0; private var lpB1 = 0.0; private var lpB2 = 0.0
    private var hpB0 = 0.0; private var hpB1 = 0.0; private var hpB2 = 0.0
    private var a1 = 0.0; private var a2 = 0.0

    // Two cascaded stages per band per channel
    private val lp1z1 = DoubleArray(MAX_CH); private val lp1z2 = DoubleArray(MAX_CH)
    private val lp2z1 = DoubleArray(MAX_CH); private val lp2z2 = DoubleArray(MAX_CH)
    private val hp1z1 = DoubleArray(MAX_CH); private val hp1z2 = DoubleArray(MAX_CH)
    private val hp2z1 = DoubleArray(MAX_CH); private val hp2z2 = DoubleArray(MAX_CH)

    fun configure(sampleRate: Int, channels: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(8_000)
        this.channels = channels.coerceIn(1, MAX_CH)
        val w0 = 2.0 * PI * CROSSOVER_HZ / this.sampleRate.toDouble()
        val cw = cos(w0)
        val sw = sin(w0)
        val alpha = sw / (2.0 * BUTTERWORTH_Q)
        val invA0 = 1.0 / (1.0 + alpha)
        lpB0 = ((1.0 - cw) * 0.5) * invA0
        lpB1 = (1.0 - cw) * invA0
        lpB2 = lpB0
        hpB0 = ((1.0 + cw) * 0.5) * invA0
        hpB1 = (-(1.0 + cw)) * invA0
        hpB2 = hpB0
        a1 = (-2.0 * cw) * invA0
        a2 = (1.0 - alpha) * invA0
        reset()
    }

    fun reset() {
        lp1z1.fill(0.0); lp1z2.fill(0.0); lp2z1.fill(0.0); lp2z2.fill(0.0)
        hp1z1.fill(0.0); hp1z2.fill(0.0); hp2z1.fill(0.0); hp2z2.fill(0.0)
    }

    /**
     * Splits signal into low (<160 Hz) and high (>160 Hz) and recombines with lowGain/highGain.
     */
    fun process(interleaved: FloatArray, frameCount: Int, lowGain: Float, highGain: Float) {
        val chCount = channels
        val lg = lowGain.toDouble()
        val hg = highGain.toDouble()
        var idx = 0
        for (f in 0 until frameCount) {
            for (c in 0 until chCount) {
                val x = interleaved[idx + c].toDouble()
                // LP stage 1 & 2
                val l1 = lpB0 * x + lp1z1[c]
                lp1z1[c] = lpB1 * x - a1 * l1 + lp1z2[c]
                lp1z2[c] = lpB2 * x - a2 * l1
                val lo = lpB0 * l1 + lp2z1[c]
                lp2z1[c] = lpB1 * l1 - a1 * lo + lp2z2[c]
                lp2z2[c] = lpB2 * l1 - a2 * lo

                // HP stage 1 & 2
                val h1 = hpB0 * x + hp1z1[c]
                hp1z1[c] = hpB1 * x - a1 * h1 + hp1z2[c]
                hp1z2[c] = hpB2 * x - a2 * h1
                val hi = hpB0 * h1 + hp2z1[c]
                hp2z1[c] = hpB1 * h1 - a1 * hi + hp2z2[c]
                hp2z2[c] = hpB2 * h1 - a2 * hi

                interleaved[idx + c] = (lo * lg + hi * hg).toFloat()
            }
            idx += chCount
        }
    }

    companion object {
        const val CROSSOVER_HZ = 160.0
        private const val BUTTERWORTH_Q = 0.7071067811865476
        private const val MAX_CH = 8
    }
}

data class BeatGridAnalysis(
    val bpm: Double,
    val confidence: Double,
    val firstDownbeatSec: Double,
    val lastPhraseDownbeatSec: Double,
    val soundEndSec: Double,
)

data class AutoMixPlan(
    val outgoingStartSec: Double,
    val incomingStartSec: Double,
    val overlapSec: Double,
    val bassSwapAtSec: Double,
    val bassSwapLenSec: Double,
    val incomingSpeed: Float,
    val tempoRampSec: Double,
    val bars: Int,
)

/**
 * Port of upstream src/audio/AutoMix.cpp & Tempo.cpp transition planner:
 * Plans beat-locked phrase transitions with ±8% pitch-preserving tempo matching
 * and middle-downbeat bass swap.
 */
object AutoMixPlanner {
    const val MAX_STRETCH = 0.08
    const val SILENCE_THRESHOLD = 0.00316f // -50 dBFS
    const val SILENT_TAIL_MS = 1_500L
    const val SILENT_TAIL_WINDOW_MS = 20_000L

    fun planTransition(
        outgoing: BeatGridAnalysis,
        incoming: BeatGridAnalysis,
        outgoingDurationSec: Double,
        incomingDurationSec: Double,
    ): AutoMixPlan? {
        if (outgoing.bpm !in 50.0..210.0 || incoming.bpm !in 50.0..210.0) return null
        if (outgoing.confidence < 0.08 || incoming.confidence < 0.08) return null

        // Choose multiplier in {1.0, 0.5, 2.0} minimizing |ln(outBpm * m / inBpm)|
        val mults = doubleArrayOf(1.0, 0.5, 2.0)
        var bestSpeed = 1.0
        var bestLogDiff = Double.MAX_VALUE
        for (m in mults) {
            val s = (outgoing.bpm * m) / incoming.bpm
            val d = abs(ln(s))
            if (d < bestLogDiff) {
                bestLogDiff = d
                bestSpeed = s
            }
        }
        if (abs(bestSpeed - 1.0) > MAX_STRETCH) return null
        val speed = if (abs(bestSpeed - 1.0) < 0.00015) 1.0 else bestSpeed

        val beatSec = 60.0 / outgoing.bpm
        val barSec = beatSec * 4.0
        val outEnd = min(outgoing.soundEndSec, outgoingDurationSec)
        val inStart = incoming.firstDownbeatSec.coerceIn(0.0, min(40.0, incomingDurationSec * 0.4))

        // Try 8, 16, 4 bars constrained to [7.0, 24.5] s and <= 50% of either song
        for (bars in intArrayOf(8, 16, 4)) {
            val overlap = bars * barSec
            if (overlap < 7.0 || overlap > 24.5) continue
            if (overlap > outgoingDurationSec * 0.5 || overlap > incomingDurationSec * 0.5) continue

            val latestStart = (outEnd - overlap).coerceAtLeast(0.0)
            // Snap to phrase downbeat if within 8 bars
            val outStart = if (outgoing.lastPhraseDownbeatSec in (latestStart - 8 * barSec)..latestStart) {
                outgoing.lastPhraseDownbeatSec
            } else {
                latestStart
            }
            if (outStart < 4.0) continue

            val swapAt = (bars / 2) * barSec
            val swapLen = (0.5 * beatSec).coerceAtLeast(0.15)
            val ramp = max(2.0, abs(speed - 1.0) / 0.005)
            return AutoMixPlan(
                outgoingStartSec = outStart,
                incomingStartSec = inStart,
                overlapSec = overlap,
                bassSwapAtSec = swapAt,
                bassSwapLenSec = swapLen,
                incomingSpeed = speed.toFloat(),
                tempoRampSec = ramp,
                bars = bars,
            )
        }
        return null
    }

    /**
     * Computes equal-power high-band gains and middle-downbeat bass-swap gains at progress tSec in [0, overlapSec].
     * Returns (outLow, outHigh, inLow, inHigh).
     */
    fun mixGainsAt(plan: AutoMixPlan, tSec: Double): FloatArray {
        val u = (tSec / plan.overlapSec).coerceIn(0.0, 1.0)
        val outHigh = cos(u * PI * 0.5).toFloat()
        val inHigh = sin(u * PI * 0.5).toFloat()

        val swapStart = plan.bassSwapAtSec - plan.bassSwapLenSec * 0.5
        val q = ((tSec - swapStart) / plan.bassSwapLenSec).coerceIn(0.0, 1.0)
        val outLow = cos(q * PI * 0.5).toFloat()
        val inLow = sin(q * PI * 0.5).toFloat()
        return floatArrayOf(outLow, outHigh, inLow, inHigh)
    }

    /**
     * Quick mono BPM + downbeat estimation on 11025 Hz PCM samples (used for both AutoMix and BPM analysis).
     */
    fun estimateBeatGrid(monoSamples: FloatArray, sampleRate: Int = 11_025): BeatGridAnalysis {
        if (monoSamples.size < sampleRate * 4) {
            return BeatGridAnalysis(0.0, 0.0, 0.0, 0.0, monoSamples.size.toDouble() / sampleRate)
        }
        // RMS normalize to 0.1 and find audible end
        var sumSq = 0.0
        var lastSoundSample = monoSamples.lastIndex
        for (i in monoSamples.indices) {
            val s = monoSamples[i].toDouble()
            sumSq += s * s
            if (abs(monoSamples[i]) >= SILENCE_THRESHOLD) lastSoundSample = i
        }
        val rms = sqrt(sumSq / monoSamples.size).coerceAtLeast(1e-6)
        val scale = (0.1 / rms).toFloat()

        val nFft = 512
        val hop = 128
        val fps = sampleRate.toDouble() / hop.toDouble()
        val frames = (monoSamples.size - nFft) / hop
        if (frames < 32) {
            return BeatGridAnalysis(0.0, 0.0, 0.0, 0.0, lastSoundSample.toDouble() / sampleRate)
        }

        val hann = FloatArray(nFft) { i -> (0.5 * (1.0 - cos(2.0 * PI * i / nFft))).toFloat() }
        val bands = 20
        val bandEdges = IntArray(bands + 1) { b ->
            val f = 40.0 * (5000.0 / 40.0).let { Math.pow(it, b.toDouble() / bands) }
            (f * nFft / sampleRate).roundToInt().coerceIn(1, nFft / 2 - 1)
        }
        val prevBand = DoubleArray(bands)
        val rawFlux = DoubleArray(frames)
        val re = DoubleArray(nFft)
        val im = DoubleArray(nFft)

        for (fr in 0 until frames) {
            val base = fr * hop
            for (i in 0 until nFft) {
                re[i] = (monoSamples[base + i] * scale * hann[i]).toDouble()
                im[i] = 0.0
            }
            Radix2Fft.fft(re, im)
            var flux = 0.0
            for (b in 0 until bands) {
                val lo = bandEdges[b]
                val hi = max(lo + 1, bandEdges[b + 1])
                var mag = 0.0
                for (k in lo until hi) {
                    mag += sqrt(re[k] * re[k] + im[k] * im[k])
                }
                val lv = ln(1.0 + 100.0 * (mag / (hi - lo)))
                val diff = lv - prevBand[b]
                if (diff > 0.0) flux += diff
                prevBand[b] = lv
            }
            rawFlux[fr] = flux
        }

        // High-pass by subtracting ±0.5 s moving average, rectify, and 5-tap smooth
        val halfWin = (0.5 * fps).roundToInt().coerceAtLeast(2)
        val hp = DoubleArray(frames)
        var winSum = 0.0
        var l = 0
        var r = 0
        for (i in 0 until frames) {
            val targetR = min(frames, i + halfWin + 1)
            val targetL = max(0, i - halfWin)
            while (r < targetR) winSum += rawFlux[r++]
            while (l < targetL) winSum -= rawFlux[l++]
            val v = rawFlux[i] - winSum / (r - l).coerceAtLeast(1)
            hp[i] = if (v > 0.0) v else 0.0
        }
        val env = DoubleArray(frames)
        for (i in 2 until frames - 2) {
            env[i] = (hp[i - 2] + 2 * hp[i - 1] + 3 * hp[i] + 2 * hp[i + 1] + hp[i + 2]) / 9.0
        }

        val meanEnv = env.average()
        if (meanEnv < 0.05) {
            return BeatGridAnalysis(0.0, 0.0, 0.0, 0.0, lastSoundSample.toDouble() / sampleRate)
        }

        // Normalized autocorrelation
        val lagMin = (60.0 * fps / 210.0).toInt().coerceAtLeast(4)
        val lagMax = min((frames * 2) / 3, (60.0 * fps / 50.0).toInt())
        val maxAcfLag = min(frames - 1, lagMax * 4 + 4)
        val acf = DoubleArray(maxAcfLag + 1)
        var energy0 = 0.0
        for (x in env) energy0 += x * x
        if (energy0 < 1e-12) {
            return BeatGridAnalysis(0.0, 0.0, 0.0, 0.0, lastSoundSample.toDouble() / sampleRate)
        }
        for (lag in 1..maxAcfLag) {
            var s = 0.0
            val count = frames - lag
            for (i in 0 until count) s += env[i] * env[i + lag]
            acf[lag] = (s / count) / (energy0 / frames)
        }
        fun acfAt(lagF: Double): Double {
            val i = lagF.toInt()
            if (i < 1 || i + 1 >= acf.size) return 0.0
            val frac = lagF - i
            return acf[i] * (1.0 - frac) + acf[i + 1] * frac
        }

        var bestLag = lagMin.toDouble()
        var bestScore = -1.0
        var lagF = lagMin.toDouble()
        while (lagF <= lagMax) {
            val bpm = 60.0 * fps / lagF
            val prior = exp(-0.5 * (log2(bpm / 120.0) / 1.4).let { it * it })
            val comb = (acfAt(lagF) + 0.8 * acfAt(2 * lagF) + 0.6 * acfAt(3 * lagF) + 0.4 * acfAt(4 * lagF)) / 2.8
            val sc = comb * prior
            if (sc > bestScore) {
                bestScore = sc
                bestLag = lagF
            }
            lagF += 0.25
        }

        // Octave disambiguation
        val bpmRaw = 60.0 * fps / bestLag
        var finalLag = bestLag
        if (bpmRaw * 2.0 <= 210.0 && acfAt(bestLag * 0.5) >= 0.78 * acfAt(bestLag)) {
            finalLag = bestLag * 0.5
        } else if (bpmRaw * 0.5 >= 50.0 && acfAt(bestLag) < 0.55 * acfAt(bestLag * 2.0)) {
            finalLag = bestLag * 2.0
        }

        val bpm = ((60.0 * fps / finalLag) * 10.0).roundToInt() / 10.0
        val conf = acfAt(finalLag).coerceIn(0.0, 1.0)

        // Find strongest beat phase in first bar
        val periodFrames = finalLag
        var bestPhase = 0
        var bestPhaseSum = -1.0
        val maxPhase = periodFrames.roundToInt().coerceAtLeast(1)
        for (p in 0 until maxPhase) {
            var s = 0.0
            var pos = p.toDouble()
            while (pos < frames) {
                s += env[pos.toInt()]
                pos += periodFrames
            }
            if (s > bestPhaseSum) {
                bestPhaseSum = s
                bestPhase = p
            }
        }
        val firstBeatSec = (bestPhase * hop) / sampleRate.toDouble()
        val barSec = (periodFrames * 4.0 * hop) / sampleRate.toDouble()
        val soundEndSec = lastSoundSample.toDouble() / sampleRate.toDouble()
        val barsFit = ((soundEndSec - firstBeatSec) / barSec).toInt().coerceAtLeast(0)
        val lastPhrase = firstBeatSec + max(0, barsFit - 8) * barSec

        return BeatGridAnalysis(
            bpm = bpm,
            confidence = conf,
            firstDownbeatSec = firstBeatSec,
            lastPhraseDownbeatSec = lastPhrase,
            soundEndSec = soundEndSec,
        )
    }
}

/**
 * Reusable in-place radix-2 Cooley-Tukey FFT (used by AutoMix, Visualizer, Tempo, Key, and Shazam).
 */
object Radix2Fft {
    fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n ushr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit ushr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wLenRe = cos(ang)
            val wLenIm = sin(ang)
            val half = len ushr 1
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextRe
                }
                i += len
            }
            len = len shl 1
        }
    }
}
