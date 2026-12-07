package app.shadetube.android.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class VisualizerMode { BARS, RING, WAVE, AURORA }

data class VisualizerFrame(
    val bands: FloatArray, // 96 normalized warped-log spectrum bands [0..1]
    val waveform: FloatArray, // 320 oscilloscope points [-1..1]
    val bassEnergy: Float,
    val midEnergy: Float,
    val highEnergy: Float,
    val beatPulse: Float, // [0..1] exponential decay pulse triggered by bass beat detector
)

/**
 * Real-time 120 Hz Visualizer DSP analyzer fed directly from AudioDspHub.spectrumTap:
 * - 2048-point Hann-windowed FFT -> 96 warped-log frequency bands (30 Hz..16 kHz)
 * - Adaptive bass-flux BeatDetector with smooth exponential decay
 * - 320-point zero-crossing-stabilized oscilloscope waveform
 */
class VisualizerAnalyzer {
    private val pcmScratch = FloatArray(N_FFT)
    private val re = DoubleArray(N_FFT)
    private val im = DoubleArray(N_FFT)
    private val hann = DoubleArray(N_FFT) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / N_FFT)) }

    private val smoothedBands = FloatArray(BAND_COUNT)
    private val waveformOut = FloatArray(WAVE_POINTS)
    private var prevBassEnergy = 0.0
    private var avgBassFlux = 0.02
    private var beatPulse = 0f

    fun analyze(tap: SpectrumTap): VisualizerFrame {
        val sr = tap.sampleRate.coerceAtLeast(8_000)
        tap.copyLatest(pcmScratch)
        return analyzeSamples(pcmScratch, sr)
    }

    fun analyzeSamples(samples: FloatArray, sampleRate: Int): VisualizerFrame {
        val n = min(samples.size, N_FFT)
        for (i in 0 until N_FFT) {
            re[i] = if (i < n) samples[i].toDouble() * hann[i] else 0.0
            im[i] = 0.0
        }
        Radix2Fft.fft(re, im)

        // Extract 96 warped-log bands from 30 Hz to 16 kHz
        val fMin = 30.0
        val fMax = min(16_000.0, sampleRate * 0.48)
        val ratio = fMax / fMin
        var bassSum = 0.0
        var midSum = 0.0
        var highSum = 0.0

        for (b in 0 until BAND_COUNT) {
            val f0 = fMin * ratio.pow(b.toDouble() / BAND_COUNT)
            val f1 = fMin * ratio.pow((b + 1).toDouble() / BAND_COUNT)
            val k0 = ((f0 * N_FFT) / sampleRate).toInt().coerceIn(1, N_FFT / 2 - 2)
            val k1 = max(k0 + 1, ((f1 * N_FFT) / sampleRate).roundToInt().coerceIn(k0 + 1, N_FFT / 2 - 1))
            var magSum = 0.0
            for (k in k0 until k1) {
                magSum += sqrt(re[k] * re[k] + im[k] * im[k])
            }
            val avgMag = magSum / (k1 - k0)
            // Log compression normalized into 0..1
            val norm = (ln(1.0 + avgMag * 0.45) / 4.2).toFloat().coerceIn(0f, 1f)
            val prev = smoothedBands[b]
            val smoothed = if (norm > prev) {
                prev + (norm - prev) * 0.55f // crisp attack
            } else {
                prev * 0.88f + norm * 0.12f // smooth 120 Hz decay
            }
            smoothedBands[b] = smoothed
            when {
                b < 18 -> bassSum += smoothed
                b < 58 -> midSum += smoothed
                else -> highSum += smoothed
            }
        }

        val bass = (bassSum / 18.0).toFloat()
        val mid = (midSum / 40.0).toFloat()
        val high = (highSum / 38.0).toFloat()

        // Adaptive bass-flux BeatDetector
        val flux = max(0.0, bass.toDouble() - prevBassEnergy)
        prevBassEnergy = bass.toDouble()
        avgBassFlux = avgBassFlux * 0.94 + flux * 0.06
        if (flux > max(0.045, avgBassFlux * 1.9) && bass > 0.25f) {
            beatPulse = 1.0f
        } else {
            beatPulse = (beatPulse * 0.89f).coerceAtLeast(0f)
        }

        // Zero-crossing stabilized 320-point oscilloscope
        var triggerIdx = 0
        val searchLimit = (n - WAVE_POINTS).coerceAtLeast(1)
        for (i in 1 until min(searchLimit, 512)) {
            if (samples[i - 1] <= 0f && samples[i] > 0f) {
                triggerIdx = i
                break
            }
        }
        for (i in 0 until WAVE_POINTS) {
            val src = triggerIdx + i
            waveformOut[i] = if (src < n) samples[src].coerceIn(-1f, 1f) else 0f
        }

        return VisualizerFrame(
            bands = smoothedBands.copyOf(),
            waveform = waveformOut.copyOf(),
            bassEnergy = bass,
            midEnergy = mid,
            highEnergy = high,
            beatPulse = beatPulse,
        )
    }

    companion object {
        const val N_FFT = 2048
        const val BAND_COUNT = 96
        const val WAVE_POINTS = 320
    }
}
