package app.shadetube.android.audio

import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import com.google.common.collect.ImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class Phase2AudioDspTest {

    @Test
    fun graphicEqPeakingAndHeadroom() {
        val eq = GraphicEqDsp()
        eq.configure(48_000, 2)
        val bands = FloatArray(10)
        bands[5] = 6.0f // 1000 Hz +6 dB
        eq.setParams(enabled = true, preampDb = 0f, bandsDb = bands)

        val mag1k = eq.magnitudeDbAt(1000.0)
        assertEquals(6.0, mag1k, 0.2)
        assertTrue("Headroom should track +6 dB peak", eq.currentHeadroomDb() >= 5.8)

        // Flat EQ leaves audio untouched
        eq.setParams(enabled = true, preampDb = 0f, bandsDb = FloatArray(10))
        val buf = floatArrayOf(0.5f, -0.5f, 0.25f, -0.25f)
        val copy = buf.copyOf()
        eq.process(buf, 2)
        for (i in buf.indices) assertEquals(copy[i], buf[i], 1e-5f)
    }

    @Test
    fun parametricEqApoParserAndAutoEqIndex() {
        val apoText = """
            Preamp: -6.4 dB
            Filter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.70
            Filter 2: ON PK Fc 1000 Hz Gain -3.2 dB Q 1.80
            Filter 3: ON PK Fc 4500 Hz Gain 2.4 dB BW Oct 0.50
            Filter 4: OFF PK Fc 8000 Hz Gain 4.0 dB Q 2.00
            Filter 5: ON HSC Fc 10000 Hz Gain -1.5 dB Q 0.71
        """.trimIndent()

        val res = ParametricEqDsp.parseApoText(apoText, name = "Galaxy Buds3 Pro", source = "oratory1990")
        assertEquals(-6.4, res.profile.preampDb, 1e-3)
        assertEquals(5, res.profile.filters.size)
        assertEquals(4, res.profile.filters.count { it.enabled })
        assertEquals(PeqFilterType.LOW_SHELF, res.profile.filters[0].type)
        assertEquals(PeqFilterType.PEAKING, res.profile.filters[1].type)
        assertEquals(false, res.profile.filters[3].enabled)
        assertEquals(PeqFilterType.HIGH_SHELF, res.profile.filters[4].type)
        // BW Oct 0.5 -> Q ≈ 2.87
        assertTrue("BW Oct 0.5 should convert to Q ~2.87", res.profile.filters[2].q in 2.7..3.0)

        val indexMd = """
            # Results
            - [Samsung Galaxy Buds3 Pro](./oratory1990/in-ear/Samsung%20Galaxy%20Buds3%20Pro) by oratory1990 on Harman in-ear
            - [Sennheiser HD 650](./crinacle/over-ear/Sennheiser%20HD%20650) by crinacle
        """.trimIndent()
        val entries = AutoEqRepository.parseIndex(indexMd)
        assertEquals(2, entries.size)
        assertEquals("Samsung Galaxy Buds3 Pro", entries[0].model)
        assertEquals("oratory1990", entries[0].source)
        assertEquals("Harman in-ear", entries[0].rig)
        assertEquals("./oratory1990/in-ear/Samsung Galaxy Buds3 Pro", entries[0].path)
    }

    @Test
    fun crossfeedPreservesMonoSum() {
        for (mode in listOf(CrossfeedMode.LIGHT, CrossfeedMode.MEDIUM, CrossfeedMode.STRONG)) {
            val cf = CrossfeedDsp()
            cf.configure(48_000)
            cf.setMode(mode)

            val frames = 2048
            val buf = FloatArray(frames * 2)
            val originalSums = FloatArray(frames)
            for (f in 0 until frames) {
                val l = sin(2.0 * PI * 440.0 * f / 48_000.0).toFloat() * 0.5f
                val r = sin(2.0 * PI * 990.0 * f / 48_000.0).toFloat() * 0.3f
                buf[f * 2] = l
                buf[f * 2 + 1] = r
                originalSums[f] = l + r
            }
            cf.processStereo(buf, frames)
            for (f in 0 until frames) {
                val sum = buf[f * 2] + buf[f * 2 + 1]
                assertEquals("Mode $mode frame $f sum mismatch", originalSums[f], sum, 1e-4f)
            }
        }
    }

    @Test
    fun lookAheadLimiterEnforcesCeiling() {
        val lim = LimiterDsp()
        lim.configure(48_000, 2)
        val frames = 2048
        val buf = FloatArray(frames * 2)
        // Burst at +6 dBFS (2.0 linear) in the middle
        for (f in 400 until 1400) {
            val v = (sin(2.0 * PI * 1000.0 * f / 48_000.0) * 2.0).toFloat()
            buf[f * 2] = v
            buf[f * 2 + 1] = v
        }
        lim.process(buf, frames)
        var maxPeak = 0f
        for (s in buf) {
            val a = abs(s)
            if (a > maxPeak) maxPeak = a
        }
        assertTrue("Peak $maxPeak exceeded -0.3 dBFS ceiling", maxPeak <= 0.975f)
        assertTrue("Limiter should still pass strong signal", maxPeak >= 0.85f)
    }

    @Test
    fun replayGainId3AndFlacParsing() {
        // ID3v2.4 with TXXX REPLAYGAIN_TRACK_GAIN = -7.25 dB
        val txxxPayload = byteArrayOf(3) + "REPLAYGAIN_TRACK_GAIN\u0000-7.25 dB".toByteArray(Charsets.UTF_8)
        val frameSize = txxxPayload.size
        val tagSize = 10 + frameSize
        val id3 = ByteBuffer.allocate(10 + tagSize)
            .put("ID3".toByteArray())
            .put(4).put(0).put(0)
            .put(0).put(0).put((tagSize shr 7).toByte()).put((tagSize and 0x7F).toByte())
            .put("TXXX".toByteArray())
            .put(0).put(0).put((frameSize shr 7).toByte()).put((frameSize and 0x7F).toByte())
            .put(0).put(0)
            .put(txxxPayload)
            .array()
        assertEquals(-7.25, LoudnessCalculator.parseFromHeaderBytes(id3)!!, 1e-3)

        // FLAC VORBIS_COMMENT with R128_TRACK_GAIN = -512 (-2.0 dB relative to -23 LUFS -> +3.0 dB at -18 LUFS)
        val comment = "R128_TRACK_GAIN=-512".toByteArray(Charsets.UTF_8)
        val vcBlock = ByteBuffer.allocate(4 + 4 + 4 + comment.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0) // vendor len
            .putInt(1) // comment count
            .putInt(comment.size)
            .put(comment)
            .array()
        val flac = ByteBuffer.allocate(4 + 4 + vcBlock.size)
            .put("fLaC".toByteArray())
            .put((0x80 or 4).toByte()) // last block + VORBIS_COMMENT
            .put(0).put(((vcBlock.size shr 8) and 0xFF).toByte()).put((vcBlock.size and 0xFF).toByte())
            .put(vcBlock)
            .array()
        assertEquals(3.0, LoudnessCalculator.parseFromHeaderBytes(flac)!!, 1e-3)

        // YouTube loudnessDb normalization
        val gain = LoudnessCalculator.linearGainForYoutube(LoudnessMode.NORMAL, 6.0)
        assertEquals(0.501f, gain, 0.02f)
    }

    @Test
    fun silenceTrimmerAndVoiceBoost() {
        val trimmer = SilenceTrimmerDsp()
        trimmer.configure(48_000, 1)
        trimmer.setEnabled(true)

        // 0.2s tone + 1.0s digital silence + 0.2s tone
        val totalFrames = 48_000 * 14 / 10
        val buf = FloatArray(totalFrames)
        for (i in 0 until 9_600) buf[i] = sin(2.0 * PI * 400.0 * i / 48_000.0).toFloat() * 0.4f
        for (i in (totalFrames - 9_600) until totalFrames) buf[i] = sin(2.0 * PI * 400.0 * i / 48_000.0).toFloat() * 0.4f

        val outFrames = trimmer.processInPlace(buf, totalFrames)
        assertTrue("Silence trimmer should shorten 1s silence ($outFrames < $totalFrames)", outFrames < totalFrames - 20_000)
        assertTrue("Trimmed duration should be tracked", trimmer.trimmedUs > 400_000L)

        val vb = VoiceBoostDsp()
        vb.configure(48_000, 1)
        vb.setEnabled(true)
        vb.process(buf, outFrames)
        for (i in 0 until outFrames) assertTrue(buf[i].isFinite())
    }

    @Test
    fun autoMixLr4CrossoverAndTransitionPlan() {
        val xover = Lr4CrossoverDsp()
        xover.configure(48_000, 2)
        val frames = 2048
        val buf = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val s = (sin(2.0 * PI * 80.0 * f / 48_000.0) + sin(2.0 * PI * 1000.0 * f / 48_000.0)).toFloat() * 0.3f
            buf[f * 2] = s
            buf[f * 2 + 1] = s
        }
        val beforeRms = sqrt(buf.map { (it * it).toDouble() }.average())
        xover.process(buf, frames, lowGain = 1.0f, highGain = 1.0f)
        val afterRms = sqrt(buf.drop(200).map { (it * it).toDouble() }.average())
        assertEquals(beforeRms, afterRms, 0.05)

        val outGrid = BeatGridAnalysis(bpm = 124.0, confidence = 0.8, firstDownbeatSec = 0.5, lastPhraseDownbeatSec = 160.0, soundEndSec = 180.0)
        val inGrid = BeatGridAnalysis(bpm = 120.0, confidence = 0.8, firstDownbeatSec = 1.0, lastPhraseDownbeatSec = 170.0, soundEndSec = 190.0)
        val plan = AutoMixPlanner.planTransition(outGrid, inGrid, 182.0, 192.0)
        assertNotNull("124 BPM -> 120 BPM (+3.3%) should produce AutoMixPlan", plan)
        assertEquals(124.0 / 120.0, plan!!.incomingSpeed.toDouble(), 0.01)

        // Gain curves at start, mid bass swap, and end
        val startGains = AutoMixPlanner.mixGainsAt(plan, 0.0)
        assertEquals(1.0f, startGains[0], 0.01f)
        assertEquals(0.0f, startGains[2], 0.01f)
        val endGains = AutoMixPlanner.mixGainsAt(plan, plan.overlapSec)
        assertEquals(0.0f, endGains[0], 0.01f)
        assertEquals(1.0f, endGains[2], 0.01f)

        // Incompatible tempo (100 BPM vs 130 BPM = 30% > 8%) should return null
        val badPlan = AutoMixPlanner.planTransition(
            outGrid.copy(bpm = 100.0),
            inGrid.copy(bpm = 130.0),
            182.0,
            192.0,
        )
        assertNull("30% BPM mismatch should not AutoMix", badPlan)

        // Synthetic 120 BPM impulse train (0.5 s period) beat grid estimation
        val sr = 11_025
        val mono = FloatArray(sr * 12)
        var beatSample = sr / 2
        while (beatSample + 200 < mono.size) {
            for (k in 0 until 200) {
                val env = (1.0 - k / 200.0)
                mono[beatSample + k] = (sin(2.0 * PI * 120.0 * k / sr) * env * 0.8).toFloat()
            }
            beatSample += sr / 2 // 120 BPM
        }
        val estimated = AutoMixPlanner.estimateBeatGrid(mono, sr)
        assertTrue("Estimated BPM ${estimated.bpm} should be near 120 (or 60/240 octave)", abs(estimated.bpm - 120.0) < 3.0)
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun media3AudioProcessingPipelineAcceptsPcm16AndSpeedWithFloatDspOutput() {
        val hub = AudioDspHub()
        val dsp = ShadeTubeAudioProcessor(hub, enableSpectrumTap = true)
        val chain = ShadeTubeAudioProcessorChain(dsp)
        chain.applyPlaybackParameters(PlaybackParameters(1.25f, 1.0f))

        val pipeline = AudioProcessingPipeline(ImmutableList.copyOf(chain.audioProcessors))
        val outFmt = pipeline.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        assertEquals(48_000, outFmt.sampleRate)
        assertEquals(2, outFmt.channelCount)
        assertEquals(C.ENCODING_PCM_FLOAT, outFmt.encoding)

        pipeline.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val frames = 1024
        val pcmIn = ByteBuffer.allocateDirect(frames * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            val s = (sin(2.0 * PI * 440.0 * f / 48_000.0) * 16000.0).toInt().toShort()
            pcmIn.putShort(s)
            pcmIn.putShort(s)
        }
        pcmIn.flip()
        pipeline.queueInput(pcmIn)
        pipeline.queueEndOfStream()

        var outFloats = 0
        var maxAbs = 0f
        while (!pipeline.isEnded) {
            val out = pipeline.output
            if (!out.hasRemaining()) break
            val fb = out.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            while (fb.hasRemaining()) {
                val a = abs(fb.get())
                if (a > maxAbs) maxAbs = a
                outFloats++
            }
            out.position(out.limit())
        }
        assertTrue("Expected processed float32 samples from Media3 pipeline", outFloats > 0)
        assertTrue("Expected non-silent audio output", maxAbs > 0.05f)
        pipeline.reset()
    }
}
