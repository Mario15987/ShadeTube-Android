package app.shadetube.android.audio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Port of upstream src/audio/Limiter.cpp:
 * O(1)/frame 5 ms look-ahead peak limiter with -0.3 dBFS (0.966) ceiling,
 * monotonic deque sliding minimum, 150 ms linear release, and L-frame boxcar smoother.
 */
class LimiterDsp {
    private var sampleRate = 48_000
    private var channels = 2
    private var lookahead = 240
    private var releaseStep = 1.0f / 7200.0f

    private var delayBuf = FloatArray(240 * 2)
    private var delayWritePos = 0

    // Monotonic deque storing (frameIndex, gain)
    private var dqIndex = LongArray(512)
    private var dqVal = FloatArray(512)
    private var dqHead = 0
    private var dqTail = 0
    private var dqMask = 511

    // Boxcar moving average over lookahead frames
    private var boxBuf = FloatArray(240) { 1f }
    private var boxPos = 0
    private var boxSum = 240.0

    private var releaseGain = 1.0f
    private var frameCounter = 0L

    fun configure(sampleRate: Int, channels: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(8_000)
        this.channels = channels.coerceIn(1, 8)
        lookahead = max(1, (this.sampleRate * LOOKAHEAD_MS / 1000.0).toInt())
        releaseStep = (1.0 / (this.sampleRate * RELEASE_MS / 1000.0)).toFloat()

        delayBuf = FloatArray(lookahead * this.channels)
        boxBuf = FloatArray(lookahead) { 1f }

        var cap = 16
        while (cap < lookahead + 4) cap = cap shl 1
        dqIndex = LongArray(cap)
        dqVal = FloatArray(cap)
        dqMask = cap - 1
        reset()
    }

    fun reset() {
        delayBuf.fill(0f)
        delayWritePos = 0
        dqHead = 0
        dqTail = 0
        boxBuf.fill(1f)
        boxPos = 0
        boxSum = lookahead.toDouble()
        releaseGain = 1.0f
        frameCounter = 0L
    }

    fun process(interleaved: FloatArray, frameCount: Int) {
        val chCount = channels
        val la = lookahead
        var sampleIdx = 0

        for (f in 0 until frameCount) {
            var peak = 0f
            for (c in 0 until chCount) {
                val a = abs(interleaved[sampleIdx + c])
                if (a > peak) peak = a
            }
            val need = if (peak > CEILING) CEILING / peak else 1.0f

            // Monotonic deque push
            val curFrame = frameCounter++
            while (dqHead != dqTail) {
                val back = (dqTail - 1) and dqMask
                if (dqVal[back] >= need) {
                    dqTail = back
                } else {
                    break
                }
            }
            dqIndex[dqTail] = curFrame
            dqVal[dqTail] = need
            dqTail = (dqTail + 1) and dqMask

            val expireBefore = curFrame - la.toLong()
            while (dqHead != dqTail && dqIndex[dqHead] < expireBefore) {
                dqHead = (dqHead + 1) and dqMask
            }
            val minGain = dqVal[dqHead]

            // Linear release slew
            releaseGain = min(minGain, min(1.0f, releaseGain + releaseStep))

            // Boxcar moving average over lookahead frames
            boxSum -= boxBuf[boxPos].toDouble()
            boxBuf[boxPos] = releaseGain
            boxSum += releaseGain.toDouble()
            boxPos++
            if (boxPos >= la) boxPos = 0
            val smoothGain = (boxSum / la.toDouble()).toFloat().coerceIn(0f, 1f)

            // Read delayed frame, store current frame, output limited delayed frame
            val delayOffset = delayWritePos * chCount
            for (c in 0 until chCount) {
                val delayed = delayBuf[delayOffset + c]
                delayBuf[delayOffset + c] = interleaved[sampleIdx + c]
                interleaved[sampleIdx + c] = (delayed * smoothGain).coerceIn(-1.0f, 1.0f)
            }
            delayWritePos++
            if (delayWritePos >= la) delayWritePos = 0
            sampleIdx += chCount
        }
    }

    companion object {
        const val CEILING = 0.966f // -0.3 dBFS
        private const val LOOKAHEAD_MS = 5.0
        private const val RELEASE_MS = 150.0
    }
}
