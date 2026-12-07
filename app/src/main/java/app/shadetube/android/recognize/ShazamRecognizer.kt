package app.shadetube.android.recognize

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import app.shadetube.android.audio.Radix2Fft
import app.shadetube.android.core.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

data class RecognizedSong(
    val title: String,
    val artist: String,
    val album: String = "",
    val coverUrl: String = "",
    val shazamUrl: String = "",
)

/**
 * Privacy-first Shazam Song Recognition (port of upstream src/recognize/Shazam.cpp):
 * - Captures 5 seconds of 16 kHz mono audio locally (zero raw audio ever leaves the device)
 * - Computes 2048-pt Hann FFT (128-hop) spectral peak constellation across 4 frequency bands
 * - Packs binary Shazam signature (0xcafe2580 header + CRC32 + peak streams)
 * - Submits fingerprint-only payload to keyless amp.shazam.com discovery v5 endpoint
 */
class ShazamRecognizer(private val http: HttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    @SuppressLint("MissingPermission")
    suspend fun recognizeFromMicrophone(durationSec: Int = 5): Result<RecognizedSong?> = withContext(Dispatchers.IO) {
        runCatching {
            val sr = SAMPLE_RATE
            val totalSamples = sr * durationSec.coerceIn(3, 8)
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(sr)
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sr,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2,
            )
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Microphone AudioRecord failed to initialize" }
            val pcm = ShortArray(totalSamples)
            try {
                recorder.startRecording()
                var offset = 0
                while (offset < totalSamples) {
                    val read = recorder.read(pcm, offset, minOf(2048, totalSamples - offset))
                    if (read <= 0) break
                    offset += read
                }
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
            recognizePcm16k(pcm)
        }
    }

    suspend fun recognizePcm16k(pcm: ShortArray): RecognizedSong? = withContext(Dispatchers.IO) {
        val sigBytes = buildSignatureBytes(pcm)
        val sigB64 = Base64.getEncoder().encodeToString(sigBytes)
        val durationMs = (pcm.size * 1000L) / SAMPLE_RATE
        val u1 = UUID.randomUUID().toString().uppercase(java.util.Locale.ROOT)
        val u2 = UUID.randomUUID().toString().uppercase(java.util.Locale.ROOT)
        val url = "https://amp.shazam.com/discovery/v5/en-US/US/iphone/-/tag/$u1/$u2?sync=true&webv3=true&sampling=true&connected=&shazamapiversion=v3&sharehub=true&video=v3"

        val payload = buildJsonObject {
            put("geolocation", buildJsonObject { put("altitude", 300); put("latitude", 45); put("longitude", 2) })
            put(
                "signature",
                buildJsonObject {
                    put("samplems", durationMs)
                    put("timestamp", System.currentTimeMillis())
                    put("uri", "data:audio/vnd.shazam.sig;base64,$sigB64")
                },
            )
            put("timestamp", System.currentTimeMillis())
            put("timezone", "UTC")
        }.toString()

        val resp = http.postJson(
            url = url,
            jsonBody = payload,
            headers = mapOf(
                "User-Agent" to "Shazam/3685 CFNetwork/1197 Darwin/20.0.0",
                "Content-Language" to "en_US",
            ),
        )
        if (!resp.isSuccess) return@withContext null
        parseShazamResponse(resp.body)
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val SHAZAM_MAGIC = 0xCAFE2580.toInt()
        private const val N_FFT = 2048
        private const val HOP = 128

        private data class Peak(val passIdx: Int, val bin: Int, val magDb: Int)

        /**
         * Generates the binary Shazam signature (0xcafe2580 magic, CRC32 over bytes[8..end],
         * 16 kHz sample rate code = 3, band peak payloads).
         */
        fun buildSignatureBytes(pcm16k: ShortArray): ByteArray {
            val frames = ((pcm16k.size - N_FFT) / HOP).coerceAtLeast(1)
            val hann = DoubleArray(N_FFT) { i -> 0.5 * (1.0 - cos(2.0 * PI * i / N_FFT)) }
            val re = DoubleArray(N_FFT)
            val im = DoubleArray(N_FFT)

            // 4 Shazam frequency bands (band IDs 0x60030040 .. 0x60030043)
            val bandRanges = arrayOf(32..65, 65..130, 130..256, 256..512)
            val bandPeaks = Array(4) { mutableListOf<Peak>() }

            for (fr in 0 until frames step 4) {
                val base = fr * HOP
                if (base + N_FFT > pcm16k.size) break
                for (i in 0 until N_FFT) {
                    re[i] = (pcm16k[base + i].toDouble() / 32768.0) * hann[i]
                    im[i] = 0.0
                }
                Radix2Fft.fft(re, im)
                for (b in 0 until 4) {
                    var bestBin = -1
                    var bestMag = 0.0
                    for (k in bandRanges[b]) {
                        val m = re[k] * re[k] + im[k] * im[k]
                        if (m > bestMag) {
                            bestMag = m
                            bestBin = k
                        }
                    }
                    if (bestBin > 0 && bestMag > 1e-4) {
                        val db = (ln(bestMag) * 1477.3 + 6144.0).roundToInt().coerceIn(0, 65535)
                        bandPeaks[b].add(Peak(fr, bestBin * 64, db))
                    }
                }
            }

            // Encode band peak streams
            val payloadStream = ByteArrayOutputStream()
            for (b in 0 until 4) {
                val peaks = bandPeaks[b]
                if (peaks.isEmpty()) continue
                val bandBody = ByteArrayOutputStream()
                var lastPass = 0
                for (p in peaks) {
                    val diff = (p.passIdx - lastPass).coerceAtLeast(0)
                    if (diff >= 255) {
                        bandBody.write(0xFF)
                        bandBody.write(leInt(p.passIdx))
                    } else {
                        bandBody.write(diff)
                    }
                    bandBody.write(leShort(p.magDb))
                    bandBody.write(leShort(p.bin))
                    lastPass = p.passIdx
                }
                val bodyBytes = bandBody.toByteArray()
                payloadStream.write(leInt(0x60030040 + b))
                payloadStream.write(leInt(bodyBytes.size))
                payloadStream.write(bodyBytes)
                val pad = (4 - (bodyBytes.size and 3)) and 3
                repeat(pad) { payloadStream.write(0) }
            }
            val contents = payloadStream.toByteArray()

            // 48-byte Shazam signature header
            val totalAfterHeader = contents.size
            val headerAndBody = ByteBuffer.allocate(48 + totalAfterHeader).order(ByteOrder.LITTLE_ENDIAN)
            headerAndBody.putInt(SHAZAM_MAGIC)
            headerAndBody.putInt(0) // CRC32 placeholder
            headerAndBody.putInt(totalAfterHeader + 48 - 48)
            headerAndBody.putInt(0x94119C00.toInt())
            headerAndBody.putInt(0); headerAndBody.putInt(0); headerAndBody.putInt(0)
            headerAndBody.putInt(3 shl 27) // 16000 Hz sample rate code
            headerAndBody.putInt(0); headerAndBody.putInt(0)
            headerAndBody.putInt(max(1, pcm16k.size + (SAMPLE_RATE * 24 / 100)))
            headerAndBody.putInt((15 shl 19) or 0x40000)
            headerAndBody.put(contents)

            val bytes = headerAndBody.array()
            val crc = CRC32().apply { update(bytes, 8, bytes.size - 8) }.value.toInt()
            ByteBuffer.wrap(bytes, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc)
            return bytes
        }

        fun parseShazamResponse(body: String): RecognizedSong? {
            val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            val track = root["track"] as? JsonObject ?: return null
            val title = (track["title"] as? JsonPrimitive)?.content.orEmpty()
            val artist = (track["subtitle"] as? JsonPrimitive)?.content.orEmpty()
            if (title.isEmpty()) return null
            val cover = ((track["images"] as? JsonObject)?.get("coverart") as? JsonPrimitive)?.content.orEmpty()
            val url = (track["url"] as? JsonPrimitive)?.content.orEmpty()
            return RecognizedSong(title = title, artist = artist, coverUrl = cover, shazamUrl = url)
        }

        private fun leInt(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        private fun leShort(v: Int): ByteArray = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
    }
}
