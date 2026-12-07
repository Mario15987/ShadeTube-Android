package app.shadetube.android.lyrics

import app.shadetube.android.audio.VisualizerAnalyzer
import app.shadetube.android.catalog.MetadataContextRepository
import app.shadetube.android.video.AudioAligner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class Phase4MediaContextTest {

    @Test
    fun ttmlWordDuetBackingAndTranslationParser() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body>
                <div>
                  <p begin="00:01.000" end="00:04.000" ttm:agent="v1">
                    <span begin="00:01.000" end="00:02.000">Hello </span>
                    <span begin="00:02.000" end="00:03.500">world</span>
                    <span ttm:role="x-bg"><span begin="00:03.500" end="00:04.000">(yeah)</span></span>
                    <span ttm:role="x-translation">Привет мир</span>
                  </p>
                  <p begin="00:05.000" end="00:08.000" ttm:agent="v2">
                    <span begin="00:05.000" end="00:06.500">Second </span>
                    <span begin="00:06.500" end="00:08.000">voice</span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val parsed = LyricsFormatParsers.parseTtml(ttml, "betterlyrics")
        assertNotNull(parsed)
        assertTrue(parsed!!.wordSynced)
        assertEquals(3, parsed.lines.size)
        assertEquals(LyricVoice.ONE, parsed.lines[0].voice)
        assertEquals(2, parsed.lines[0].words.size)
        assertEquals("Привет мир", parsed.lines[0].translation)
        assertTrue(parsed.lines[1].background)
        assertEquals("yeah", parsed.lines[1].text)
        assertEquals(LyricVoice.TWO, parsed.lines[2].voice)
    }

    @Test
    fun kugouKrcDecryptAndNetEaseYrcParsers() {
        val krcPlain = "[1000,2500]<0,500,0>Shine <500,800,0>bright <1300,1200,0>tonight\n[4000,2000]<0,1000,0>Under <1000,1000,0>stars\n"
        // Compress with zlib then XOR with KuGou key and prepend "krc1"
        val def = Deflater()
        def.setInput(krcPlain.toByteArray(Charsets.UTF_8))
        def.finish()
        val comp = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!def.finished()) {
            val n = def.deflate(buf)
            comp.write(buf, 0, n)
        }
        val key = intArrayOf(64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206, 210, 110, 105)
        val compressedBytes = comp.toByteArray()
        val encrypted = ByteArray(4 + compressedBytes.size)
        "krc1".toByteArray().copyInto(encrypted, 0)
        for (i in compressedBytes.indices) {
            encrypted[4 + i] = ((compressedBytes[i].toInt() and 0xFF) xor key[i and 15]).toByte()
        }

        val decrypted = LyricsFormatParsers.decryptKrcBytes(encrypted)
        assertEquals(krcPlain, decrypted)
        val krcLyrics = LyricsFormatParsers.parseKrcText(decrypted!!)
        assertNotNull(krcLyrics)
        assertTrue(krcLyrics!!.wordSynced)
        assertEquals(1500, krcLyrics.lines[0].words[1].timeMs)

        val yrc = """
            {"t":0,"c":[{"tx":"Credit"}]}
            [1200,3000](1200,600,0)Running (1800,1200,0)up (3000,1200,0)that hill
            [5000,2000](5000,1000,0)With (6000,1000,0)no problems
        """.trimIndent()
        val yrcLyrics = LyricsFormatParsers.parseYrcText(yrc)
        assertNotNull(yrcLyrics)
        assertTrue(yrcLyrics!!.wordSynced)
        assertEquals(2, yrcLyrics.lines.size)
        assertEquals(3, yrcLyrics.lines[0].words.size)
    }

    @Test
    fun romanizerKoreanJapaneseRussianUkrainian() {
        assertEquals("annyeong", Romanizer.romanize("안녕"))
        assertEquals("sakura", Romanizer.romanize("さくら"))
        assertEquals("kitte", Romanizer.romanize("きって"))
        assertEquals("Privet", Romanizer.romanize("Привет"))
        assertEquals("Kyiv", Romanizer.romanize("Київ"))
    }

    @Test
    fun lrclibSha256PowSolver() = runBlocking {
        // Target with 1 leading zero byte (fast deterministic test: ~256 hashes)
        val targetHex = "00ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
        val prefix = "shadetube-test-"
        val nonce = LrclibPublisher.solveChallengeParallel(prefix, targetHex, workers = 2)
        assertNotNull(nonce)
        val digest = MessageDigest.getInstance("SHA-256").digest("$prefix$nonce".toByteArray(Charsets.UTF_8))
        assertTrue(LrclibPublisher.hashSatisfiesTarget(digest, LrclibPublisher.hexToBytes(targetHex)))
    }

    @Test
    fun audioAlignerDetectsSyntheticVideoIntroOffsetAndVisualizerBeat() {
        val sr = AudioAligner.SR
        val audioSec = 8
        val introSec = 2.0
        val audio = FloatArray(sr * audioSec) { i ->
            val t = i.toDouble() / sr
            val freq = if ((t * 2).toInt() % 2 == 0) 220.0 else 880.0
            (sin(2.0 * PI * freq * t) * 0.6 + sin(2.0 * PI * 2100.0 * t * (1.0 + 0.1 * sin(t))) * 0.3).toFloat()
        }
        // Video has 2.0 seconds of silent intro before the exact same song starts
        val introSamples = (introSec * sr).toInt()
        val video = FloatArray(introSamples + audio.size)
        audio.copyInto(video, introSamples)

        val timeMap = AudioAligner.align(audio, video, maxOffsetSec = 6.0)
        val mapped = timeMap.audioToVideoMs(3_000L)
        assertTrue("Expected ~5000ms mapped video pos, got $mapped", abs(mapped - 5_000L) < 250L)

        // VisualizerAnalyzer produces 96 bands, 320 wave points, and triggers beat pulse on strong bass burst
        val viz = VisualizerAnalyzer()
        val silence = FloatArray(2048)
        viz.analyzeSamples(silence, 48_000)
        val bassBurst = FloatArray(2048) { i -> (sin(2.0 * PI * 75.0 * i / 48_000.0) * 0.95).toFloat() }
        val frame = viz.analyzeSamples(bassBurst, 48_000)
        assertEquals(96, frame.bands.size)
        assertEquals(320, frame.waveform.size)
        assertTrue("Bass energy should rise on 75 Hz burst", frame.bassEnergy > 0.25f)
        assertTrue("Beat pulse should trigger", frame.beatPulse > 0.5f)

        // Countdown formatter
        assertEquals("2d 3h", MetadataContextRepository.formatCountdown(2 * 86400L + 3 * 3600L + 100L, 100L))
    }
}
