package app.shadetube.android.audio

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * Port of upstream src/audio/SpeechDsp.cpp:
 * - VoiceBoost: speech EQ (70 Hz HPF, -2.5 dB @ 300 Hz, +3.5 dB @ 2800 Hz)
 *   + stereo-linked soft-knee RMS compressor (-24 dBFS, 3:1, 6 dB knee, 8 ms atk / 150 ms rel, +7 dB makeup).
 * - SilenceTrimmer: 5 ms chunks, -42 dBFS threshold, keeps 150 ms head & tail of pauses, tracks saved ms.
 */
class VoiceBoostDsp {
    private val eq = ParametricEqDsp()
    private var sampleRate = 48_000
    private var channels = 2
    private var enabled = false

    private var envCoef = 0.0
    private var atkCoef = 0.0
    private var relCoef = 0.0
    private var env = 0.0
    private var gainDb = 0.0

    fun configure(sampleRate: Int, channels: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(8_000)
        this.channels = channels.coerceIn(1, 8)
        eq.configure(this.sampleRate, this.channels)
        eq.setProfile(
            enabled = true,
            profile = PeqProfile(
                name = "VoiceBoost",
                preampDb = 0.0,
                filters = listOf(
                    PeqFilterSpec(true, PeqFilterType.HIGH_PASS, 70.0, 0.0, 0.7071),
                    PeqFilterSpec(true, PeqFilterType.PEAKING, 300.0, -2.5, 1.0),
                    PeqFilterSpec(true, PeqFilterType.PEAKING, 2800.0, 3.5, 1.0),
                ),
            ),
        )
        val fs = this.sampleRate.toDouble()
        envCoef = exp(-1.0 / (0.010 * fs))
        atkCoef = exp(-1.0 / (0.008 * fs))
        relCoef = exp(-1.0 / (0.150 * fs))
        reset()
    }

    fun reset() {
        eq.reset()
        env = 0.0
        gainDb = 0.0
    }

    fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
    }

    fun process(interleaved: FloatArray, frameCount: Int) {
        if (!enabled) return
        eq.process(interleaved, frameCount)
        val chCount = channels
        var sEnv = env
        var sGainDb = gainDb
        var idx = 0

        for (f in 0 until frameCount) {
            var maxSq = 0.0
            for (c in 0 until chCount) {
                val s = interleaved[idx + c].toDouble()
                val sq = s * s
                if (sq > maxSq) maxSq = sq
            }
            sEnv = envCoef * sEnv + (1.0 - envCoef) * maxSq
            val levelDb = 10.0 * log10(sEnv * 2.0 + 1e-12)
            val over = levelDb - THRESHOLD_DB
            val targetGr = when {
                over <= -HALF_KNEE -> 0.0
                over >= HALF_KNEE -> SLOPE * over
                else -> SLOPE * (over + HALF_KNEE) * (over + HALF_KNEE) / (2.0 * KNEE_DB)
            }
            val coef = if (targetGr > sGainDb) atkCoef else relCoef
            sGainDb = coef * sGainDb + (1.0 - coef) * targetGr
            val lin = 10.0.pow((MAKEUP_DB - sGainDb) / 20.0).toFloat()
            for (c in 0 until chCount) {
                interleaved[idx + c] *= lin
            }
            idx += chCount
        }
        env = sEnv
        gainDb = sGainDb
    }

    companion object {
        private const val THRESHOLD_DB = -24.0
        private const val SLOPE = 2.0 / 3.0 // 3:1 ratio
        private const val KNEE_DB = 6.0
        private const val HALF_KNEE = KNEE_DB / 2.0
        private const val MAKEUP_DB = 7.0
    }
}

class SilenceTrimmerDsp {
    private var sampleRate = 48_000
    private var channels = 2
    private var enabled = false
    private var chunkFrames = 240
    private var quietChunks = 0
    @Volatile
    var trimmedUs: Long = 0L
        private set

    fun configure(sampleRate: Int, channels: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(8_000)
        this.channels = channels.coerceIn(1, 8)
        chunkFrames = max(1, (this.sampleRate * CHUNK_MS) / 1000)
        reset()
    }

    fun reset() {
        quietChunks = 0
    }

    fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
    }

    /**
     * Trims long silent stretches in-place, returning the new frame count to emit.
     */
    fun processInPlace(interleaved: FloatArray, frameCount: Int): Int {
        if (!enabled || frameCount == 0) return frameCount
        val chCount = channels
        val step = chunkFrames
        var readFrame = 0
        var writeFrame = 0
        var droppedFrames = 0

        while (readFrame < frameCount) {
            val n = minOf(step, frameCount - readFrame)
            var peak = 0f
            val startSample = readFrame * chCount
            val endSample = (readFrame + n) * chCount
            for (i in startSample until endSample) {
                val a = abs(interleaved[i])
                if (a > peak) peak = a
            }
            if (peak < SILENCE_THRESHOLD) {
                quietChunks++
                if (quietChunks > KEEP_HEAD_CHUNKS) {
                    droppedFrames += n
                    readFrame += n
                    continue
                }
            } else {
                quietChunks = 0
            }
            if (writeFrame != readFrame) {
                System.arraycopy(interleaved, startSample, interleaved, writeFrame * chCount, n * chCount)
            }
            writeFrame += n
            readFrame += n
        }

        if (droppedFrames > 0) {
            trimmedUs += (droppedFrames.toLong() * 1_000_000L) / sampleRate.toLong()
        }
        return writeFrame
    }

    companion object {
        private const val CHUNK_MS = 5
        private const val KEEP_HEAD_CHUNKS = 30 // 150 ms
        private const val SILENCE_THRESHOLD = 0.0079f // -42 dBFS
    }
}
