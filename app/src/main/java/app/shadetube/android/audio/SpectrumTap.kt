package app.shadetube.android.audio

import java.util.concurrent.atomic.AtomicInteger

/**
 * Lock-free 4096-sample pre-volume mono ring buffer tapped directly inside
 * ShadeTubeAudioProcessor for real-time 120 Hz visualizers (zero RECORD_AUDIO permission).
 */
class SpectrumTap {
    private val ring = FloatArray(RING_SIZE)
    private val writeCursor = AtomicInteger(0)
    @Volatile
    var sampleRate: Int = 48_000
        private set

    fun setSampleRate(sr: Int) {
        if (sr > 0) sampleRate = sr
    }

    fun pushInterleaved(interleaved: FloatArray, frameCount: Int, channels: Int) {
        if (frameCount <= 0 || channels <= 0) return
        val invCh = 1.0f / channels.toFloat()
        var w = writeCursor.get()
        var idx = 0
        for (f in 0 until frameCount) {
            var sum = 0f
            for (c in 0 until channels) sum += interleaved[idx + c]
            ring[w and MASK] = sum * invCh
            w++
            idx += channels
        }
        writeCursor.lazySet(w)
    }

    fun copyLatest(out: FloatArray): Int {
        val n = minOf(out.size, RING_SIZE)
        val end = writeCursor.get()
        val start = end - n
        for (i in 0 until n) {
            out[i] = ring[(start + i) and MASK]
        }
        return n
    }

    fun clear() {
        ring.fill(0f)
    }

    companion object {
        const val RING_SIZE = 4096
        private const val MASK = RING_SIZE - 1
    }
}
