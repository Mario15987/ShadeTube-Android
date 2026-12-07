package app.shadetube.android.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessorChain
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

data class DspSettingsSnapshot(
    val eqEnabled: Boolean = false,
    val eqPreampDb: Float = 0f,
    val eqBandsDb: FloatArray = FloatArray(GraphicEqDsp.BAND_COUNT),
    val peqEnabled: Boolean = false,
    val peqProfile: PeqProfile = PeqProfile(),
    val crossfeedMode: CrossfeedMode = CrossfeedMode.OFF,
    val loudnessMode: LoudnessMode = LoudnessMode.NORMAL,
    val voiceBoostEnabled: Boolean = false,
    val silenceTrimEnabled: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DspSettingsSnapshot) return false
        return eqEnabled == other.eqEnabled &&
            eqPreampDb == other.eqPreampDb &&
            eqBandsDb.contentEquals(other.eqBandsDb) &&
            peqEnabled == other.peqEnabled &&
            peqProfile == other.peqProfile &&
            crossfeedMode == other.crossfeedMode &&
            loudnessMode == other.loudnessMode &&
            voiceBoostEnabled == other.voiceBoostEnabled &&
            silenceTrimEnabled == other.silenceTrimEnabled
    }

    override fun hashCode(): Int {
        var r = eqEnabled.hashCode()
        r = 31 * r + eqPreampDb.hashCode()
        r = 31 * r + eqBandsDb.contentHashCode()
        r = 31 * r + peqEnabled.hashCode()
        r = 31 * r + peqProfile.hashCode()
        r = 31 * r + crossfeedMode.hashCode()
        r = 31 * r + loudnessMode.hashCode()
        r = 31 * r + voiceBoostEnabled.hashCode()
        r = 31 * r + silenceTrimEnabled.hashCode()
        return r
    }
}

/**
 * Shared live control hub feeding ShadeTubeAudioProcessor instances on ExoPlayer's audio thread.
 */
class AudioDspHub {
    val spectrumTap = SpectrumTap()

    @Volatile
    var settings: DspSettingsSnapshot = DspSettingsSnapshot()
        private set

    @Volatile
    var loudnessGain: Float = 1.0f

    @Volatile
    var isPodcastMode: Boolean = false

    @Volatile
    var trimmedSilenceUs: Long = 0L

    @Volatile
    var currentPeakAbs: Float = 0f

    @Volatile
    var configVersion: Long = 1L
        private set

    fun updateSettings(next: DspSettingsSnapshot) {
        settings = next
        configVersion++
    }
}

/**
 * Media3 BaseAudioProcessor implementing ShadeTube's exact float32/double64 DSP chain:
 * SilenceTrimmer (podcast) -> VoiceBoost (podcast) -> 10-Band Graphic EQ ->
 * 20-Band Per-Device AutoEq Parametric EQ -> SpectrumTap -> Loudness Normalization ->
 * Optional LR4 160 Hz Bass-Swap Crossover -> Bauer Crossfeed -> 5 ms Look-Ahead Limiter.
 */
@OptIn(UnstableApi::class)
class ShadeTubeAudioProcessor(
    private val hub: AudioDspHub,
    private val enableSpectrumTap: Boolean = true,
) : BaseAudioProcessor() {
    private val graphicEq = GraphicEqDsp()
    private val parametricEq = ParametricEqDsp()
    private val crossfeed = CrossfeedDsp()
    private val limiter = LimiterDsp()
    private val voiceBoost = VoiceBoostDsp()
    private val silenceTrimmer = SilenceTrimmerDsp()
    private val crossover = Lr4CrossoverDsp()

    private var scratch = FloatArray(4096)
    private var appliedVersion = -1L

    @Volatile
    var crossoverActive: Boolean = false
    @Volatile
    var crossoverLowGain: Float = 1f
    @Volatile
    var crossoverHighGain: Float = 1f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val enc = inputAudioFormat.encoding
        val sr = inputAudioFormat.sampleRate
        val ch = inputAudioFormat.channelCount
        if (sr <= 0 || ch <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (enc != C.ENCODING_PCM_16BIT &&
            enc != C.ENCODING_PCM_24BIT &&
            enc != C.ENCODING_PCM_32BIT &&
            enc != C.ENCODING_PCM_FLOAT
        ) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        graphicEq.configure(sr, ch)
        parametricEq.configure(sr, ch)
        crossfeed.configure(sr)
        limiter.configure(sr, ch)
        voiceBoost.configure(sr, ch)
        silenceTrimmer.configure(sr, ch)
        crossover.configure(sr, ch)
        if (enableSpectrumTap) hub.spectrumTap.setSampleRate(sr)
        appliedVersion = -1L
        return AudioProcessor.AudioFormat(sr, ch, C.ENCODING_PCM_FLOAT)
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        graphicEq.reset()
        parametricEq.reset()
        crossfeed.reset()
        limiter.reset()
        voiceBoost.reset()
        silenceTrimmer.reset()
        crossover.reset()
        if (enableSpectrumTap) hub.spectrumTap.clear()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        syncSettingsIfNeeded()
        val chCount = inputAudioFormat.channelCount
        val enc = inputAudioFormat.encoding
        val bytesPerSample = when (enc) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        var frameCount = remaining / (bytesPerSample * chCount)
        if (frameCount <= 0) return
        val totalSamples = frameCount * chCount

        if (scratch.size < totalSamples) {
            scratch = FloatArray(totalSamples)
        }
        val buf = scratch
        val ordered = inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        when (enc) {
            C.ENCODING_PCM_FLOAT -> {
                val fb = ordered.asFloatBuffer()
                fb.get(buf, 0, totalSamples)
                inputBuffer.position(inputBuffer.position() + totalSamples * 4)
            }
            C.ENCODING_PCM_16BIT -> {
                val inv16 = 1.0f / 32768.0f
                for (i in 0 until totalSamples) {
                    buf[i] = ordered.short.toFloat() * inv16
                }
            }
            C.ENCODING_PCM_24BIT -> {
                val inv24 = 1.0f / 8388608.0f
                for (i in 0 until totalSamples) {
                    val b0 = ordered.get().toInt() and 0xFF
                    val b1 = ordered.get().toInt() and 0xFF
                    val b2 = ordered.get().toInt() // signed high byte
                    val sample24 = (b2 shl 16) or (b1 shl 8) or b0
                    buf[i] = sample24.toFloat() * inv24
                }
            }
            C.ENCODING_PCM_32BIT -> {
                val inv32 = 1.0f / 2147483648.0f
                for (i in 0 until totalSamples) {
                    buf[i] = ordered.int.toFloat() * inv32
                }
            }
        }

        // 1. Podcast Speech DSP (SilenceTrimmer + VoiceBoost)
        if (hub.isPodcastMode) {
            frameCount = silenceTrimmer.processInPlace(buf, frameCount)
            hub.trimmedSilenceUs = silenceTrimmer.trimmedUs
            if (frameCount <= 0) return
            voiceBoost.process(buf, frameCount)
        }

        // 2. 10-band Graphic EQ
        graphicEq.process(buf, frameCount)

        // 3. Per-device Parametric EQ (AutoEq / Equalizer APO)
        parametricEq.process(buf, frameCount)

        // 4. Pre-volume Spectrum Tap for Visualizer
        if (enableSpectrumTap) {
            hub.spectrumTap.pushInterleaved(buf, frameCount, chCount)
        }

        // 5. Loudness normalization + peak tracking (for Smart Crossfade silence detection)
        val loudGain = hub.loudnessGain
        val outSamples = frameCount * chCount
        var peak = 0f
        if (abs(loudGain - 1f) > 1e-4f) {
            for (i in 0 until outSamples) {
                val v = buf[i] * loudGain
                buf[i] = v
                val a = abs(v)
                if (a > peak) peak = a
            }
        } else {
            for (i in 0 until outSamples) {
                val a = abs(buf[i])
                if (a > peak) peak = a
            }
        }
        hub.currentPeakAbs = peak

        // 6. AutoMix LR4 160 Hz bass-swap crossover (when transitioning)
        if (crossoverActive) {
            crossover.process(buf, frameCount, crossoverLowGain, crossoverHighGain)
        }

        // 7. Bauer Headphone Crossfeed (stereo only)
        if (chCount == 2) {
            crossfeed.processStereo(buf, frameCount)
        }

        // 8. 5 ms Look-Ahead Peak Limiter (-0.3 dBFS)
        limiter.process(buf, frameCount)

        val outBuf = replaceOutputBuffer(outSamples * 4)
        outBuf.order(ByteOrder.LITTLE_ENDIAN)
        outBuf.asFloatBuffer().put(buf, 0, outSamples)
        outBuf.position(outSamples * 4)
        outBuf.flip()
    }

    private fun syncSettingsIfNeeded() {
        val ver = hub.configVersion
        if (ver == appliedVersion) return
        appliedVersion = ver
        val s = hub.settings
        graphicEq.setParams(s.eqEnabled, s.eqPreampDb, s.eqBandsDb)
        parametricEq.setProfile(s.peqEnabled, s.peqProfile)
        crossfeed.setMode(s.crossfeedMode)
        voiceBoost.setEnabled(s.voiceBoostEnabled)
        silenceTrimmer.setEnabled(s.silenceTrimEnabled)
    }
}

/**
 * Custom Media3 [AudioProcessorChain] placing [SilenceSkippingAudioProcessor] and
 * [SonicAudioProcessor] (which require PCM_16BIT input) BEFORE [ShadeTubeAudioProcessor].
 * This matches upstream ShadeTube's exact DSP order (TimeStretch -> EQ -> AutoEq ->
 * SpectrumTap -> Loudness -> Crossover -> Crossfeed -> Limiter) and outputs pristine
 * float32 PCM directly to Android's AudioTrack without downstream format mismatches.
 */
@OptIn(UnstableApi::class)
class ShadeTubeAudioProcessorChain(
    dspProcessor: ShadeTubeAudioProcessor,
) : AudioProcessorChain {
    private val silenceSkippingAudioProcessor = SilenceSkippingAudioProcessor()
    private val sonicAudioProcessor = SonicAudioProcessor()
    private val processors: Array<AudioProcessor> = arrayOf(
        silenceSkippingAudioProcessor,
        sonicAudioProcessor,
        dspProcessor,
    )

    override fun getAudioProcessors(): Array<AudioProcessor> = processors

    override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters {
        sonicAudioProcessor.setSpeed(playbackParameters.speed)
        sonicAudioProcessor.setPitch(playbackParameters.pitch)
        return playbackParameters
    }

    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean {
        silenceSkippingAudioProcessor.setEnabled(skipSilenceEnabled)
        return skipSilenceEnabled
    }

    override fun getMediaDuration(playoutDuration: Long): Long {
        return if (sonicAudioProcessor.isActive()) {
            sonicAudioProcessor.getMediaDuration(playoutDuration)
        } else {
            playoutDuration
        }
    }

    override fun getSkippedOutputFrameCount(): Long = silenceSkippingAudioProcessor.skippedFrames
}
