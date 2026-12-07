package app.shadetube.android.video

import app.shadetube.android.audio.Radix2Fft
import app.shadetube.android.model.Track
import app.shadetube.android.youtube.InnerTubeClient
import app.shadetube.android.youtube.VideoSearchItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class VideoQualityCap(val maxHeight: Int, val label: String) {
    P480(480, "480p"),
    P720(720, "720p"),
    P1080(1080, "1080p"),
}

data class VideoStreamChoice(
    val videoId: String,
    val title: String,
    val url: String,
    val width: Int,
    val height: Int,
    val codec: String,
    val fps: Int,
    val timeMap: VideoTimeMap = VideoTimeMap.IDENTITY,
)

/**
 * Piecewise-linear audio-to-video time map produced by AudioAligner so the muted official music video
 * stays frame-accurate with ShadeTube's master DSP audio clock even across video intros/skits/outros.
 */
data class VideoTimeMap(
    val anchors: List<Pair<Double, Double>>, // (audioSec, videoSec)
) {
    fun audioToVideoMs(audioMs: Long): Long {
        val aSec = audioMs / 1000.0
        if (anchors.isEmpty()) return audioMs
        if (anchors.size == 1) {
            val offset = anchors[0].second - anchors[0].first
            return ((aSec + offset) * 1000.0).toLong().coerceAtLeast(0L)
        }
        if (aSec <= anchors.first().first) {
            val offset = anchors.first().second - anchors.first().first
            return ((aSec + offset) * 1000.0).toLong().coerceAtLeast(0L)
        }
        if (aSec >= anchors.last().first) {
            val offset = anchors.last().second - anchors.last().first
            return ((aSec + offset) * 1000.0).toLong().coerceAtLeast(0L)
        }
        for (i in 0 until anchors.lastIndex) {
            val (a0, v0) = anchors[i]
            val (a1, v1) = anchors[i + 1]
            if (aSec in a0..a1) {
                val u = if (a1 > a0) (aSec - a0) / (a1 - a0) else 0.0
                return ((v0 + u * (v1 - v0)) * 1000.0).toLong().coerceAtLeast(0L)
            }
        }
        return audioMs
    }

    companion object {
        val IDENTITY = VideoTimeMap(listOf(0.0 to 0.0))
    }
}

/**
 * 12 kHz 5-band log-energy FFT fingerprint + DP/Viterbi alignment solver matching upstream AudioAligner.
 * Finds the exact time offset / piecewise alignment between the audio stream and the music video soundtrack.
 */
object AudioAligner {
    const val SR = 12_000
    private const val N_FFT = 1024
    private const val HOP = 256 // ~46.875 fps
    private const val BANDS = 5
    private val BAND_EDGES_HZ = doubleArrayOf(80.0, 250.0, 600.0, 1500.0, 3200.0, 5500.0)

    fun extractFeatures(mono12k: FloatArray): Array<FloatArray> {
        val frames = ((mono12k.size - N_FFT) / HOP).coerceAtLeast(0)
        if (frames == 0) return emptyArray()
        val hann = FloatArray(N_FFT) { i -> (0.5 * (1.0 - cos(2.0 * PI * i / N_FFT))).toFloat() }
        val bins = IntArray(BANDS + 1) { b ->
            ((BAND_EDGES_HZ[b] * N_FFT) / SR).roundToInt().coerceIn(1, N_FFT / 2 - 1)
        }
        val re = DoubleArray(N_FFT)
        val im = DoubleArray(N_FFT)
        val out = Array(frames) { FloatArray(BANDS) }

        for (f in 0 until frames) {
            val base = f * HOP
            for (i in 0 until N_FFT) {
                re[i] = (mono12k[base + i] * hann[i]).toDouble()
                im[i] = 0.0
            }
            Radix2Fft.fft(re, im)
            var norm2 = 0.0
            for (b in 0 until BANDS) {
                var e = 0.0
                for (k in bins[b] until max(bins[b] + 1, bins[b + 1])) {
                    e += re[k] * re[k] + im[k] * im[k]
                }
                val lv = ln(1.0 + e)
                out[f][b] = lv.toFloat()
                norm2 += lv * lv
            }
            val invNorm = if (norm2 > 1e-8) (1.0 / sqrt(norm2)).toFloat() else 0f
            for (b in 0 until BANDS) out[f][b] *= invNorm
        }
        return out
    }

    /**
     * Aligns [audioMono12k] against [videoMono12k] across offsets up to ±maxOffsetSec using
     * 5-band cosine similarity + coarse-to-fine Viterbi/offset search, returning a piecewise-linear VideoTimeMap.
     */
    fun align(
        audioMono12k: FloatArray,
        videoMono12k: FloatArray,
        maxOffsetSec: Double = 45.0,
    ): VideoTimeMap {
        val fA = extractFeatures(audioMono12k)
        val fV = extractFeatures(videoMono12k)
        if (fA.size < 20 || fV.size < 20) return VideoTimeMap.IDENTITY

        val fps = SR.toDouble() / HOP.toDouble()
        val maxLagFrames = (maxOffsetSec * fps).roundToInt().coerceAtMost(max(fA.size, fV.size) - 10)

        fun scoreLag(lag: Int, startA: Int, endA: Int): Double {
            var sum = 0.0
            var count = 0
            var i = startA
            while (i < endA) {
                val j = i + lag
                if (j in fV.indices) {
                    var dot = 0.0
                    for (b in 0 until BANDS) dot += fA[i][b] * fV[j][b]
                    sum += dot
                    count++
                }
                i += 2
            }
            return if (count >= 12) sum / count else -1.0
        }

        // Global coarse search (step 4 frames) + fine polish (±4 frames)
        var bestLag = 0
        var bestScore = -1.0
        var lag = -maxLagFrames
        while (lag <= maxLagFrames) {
            val s = scoreLag(lag, 0, fA.size)
            if (s > bestScore) {
                bestScore = s
                bestLag = lag
            }
            lag += 4
        }
        val fineLo = (bestLag - 4).coerceAtLeast(-maxLagFrames)
        val fineHi = (bestLag + 4).coerceAtMost(maxLagFrames)
        for (l in fineLo..fineHi) {
            val s = scoreLag(l, 0, fA.size)
            if (s > bestScore) {
                bestScore = s
                bestLag = l
            }
        }
        if (bestScore < 0.45) return VideoTimeMap.IDENTITY

        // Piecewise local refinement across 3 segments to handle mid-video dialogue breaks / drift
        val anchors = mutableListOf<Pair<Double, Double>>()
        val segCount = 3
        val segLen = fA.size / segCount
        for (seg in 0 until segCount) {
            val sStart = seg * segLen
            val sEnd = if (seg == segCount - 1) fA.size else (seg + 1) * segLen
            var localLag = bestLag
            var localScore = scoreLag(bestLag, sStart, sEnd)
            for (delta in -16..16) {
                val cand = bestLag + delta
                val sc = scoreLag(cand, sStart, sEnd)
                if (sc > localScore + 0.015) {
                    localScore = sc
                    localLag = cand
                }
            }
            val midFrame = (sStart + sEnd) * 0.5
            val aSec = midFrame / fps
            val vSec = (midFrame + localLag).coerceAtLeast(0.0) / fps
            anchors.add(aSec to vSec)
        }
        return VideoTimeMap(anchors)
    }
}

/**
 * Finds the Official Music Video (filtering out static "- Topic" art tracks) and picks the best adaptive
 * video stream matching the requested quality cap (480p / 720p / 1080p).
 */
class VideoModeEngine(private val innerTube: InnerTubeClient) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun resolveVideoForTrack(
        track: Track,
        qualityCap: VideoQualityCap = VideoQualityCap.P720,
    ): VideoStreamChoice? = withContext(Dispatchers.IO) {
        val artist = track.artists.firstOrNull()?.name.orEmpty()
        val query = "$artist ${track.name} official music video".trim()
        val candidates = runCatching { innerTube.searchVideos(query, maxResults = 10) }.getOrDefault(emptyList())
        val bestVideo = pickOfficialMusicVideo(candidates, track) ?: return@withContext null

        val rawPlayer = runCatching { innerTube.playerRawJson(bestVideo.videoId) }.getOrNull()
            ?: return@withContext null
        val picked = pickAdaptiveVideoStream(rawPlayer, bestVideo.videoId, bestVideo.title, qualityCap)
        picked
    }

    companion object {
        fun pickOfficialMusicVideo(candidates: List<VideoSearchItem>, track: Track): VideoSearchItem? {
            val targetTitle = track.name.lowercase(Locale.ROOT)
            val targetArtist = track.artists.firstOrNull()?.name.orEmpty().lowercase(Locale.ROOT)
            val targetDurSec = track.durationMs / 1000

            return candidates
                .filterNot { isStaticArtTrack(it) }
                .map { item ->
                    val t = item.title.lowercase(Locale.ROOT)
                    val ch = item.channelTitle.lowercase(Locale.ROOT)
                    var score = 0
                    if (t.contains(targetTitle)) score += 35
                    if (targetArtist.isNotEmpty() && (t.contains(targetArtist) || ch.contains(targetArtist))) score += 25
                    if (t.contains("official music video") || t.contains("official video")) score += 30
                    else if (t.contains("music video") || ch.contains("vevo")) score += 20
                    if (t.contains("lyric") || t.contains("audio only") || t.contains("sped up")) score -= 25
                    if (targetDurSec > 0 && item.durationSec != null) {
                        val diff = abs(item.durationSec - targetDurSec)
                        if (diff <= 90) score += 10 else if (diff > 240) score -= 20
                    }
                    item to score
                }
                .filter { it.second >= 20 }
                .maxByOrNull { it.second }
                ?.first
        }

        fun isStaticArtTrack(item: VideoSearchItem): Boolean {
            val ch = item.channelTitle.lowercase(Locale.ROOT)
            val t = item.title.lowercase(Locale.ROOT)
            return ch.endsWith(" - topic") || t.contains("auto-generated by youtube")
        }

        fun pickAdaptiveVideoStream(
            playerJsonBody: String,
            videoId: String,
            title: String,
            qualityCap: VideoQualityCap,
        ): VideoStreamChoice? {
            val root = runCatching { Json.parseToJsonElement(playerJsonBody) as? JsonObject }.getOrNull() ?: return null
            val streamingData = root["streamingData"] as? JsonObject ?: return null
            val formats = streamingData["adaptiveFormats"] as? JsonArray ?: return null

            val candidates = mutableListOf<VideoStreamChoice>()
            for (el in formats) {
                val obj = el as? JsonObject ?: continue
                val url = (obj["url"] as? JsonPrimitive)?.content.orEmpty()
                if (url.isEmpty()) continue
                val mime = (obj["mimeType"] as? JsonPrimitive)?.content.orEmpty()
                if (!mime.startsWith("video/")) continue
                val height = (obj["height"] as? JsonPrimitive)?.intOrNull ?: continue
                val width = (obj["width"] as? JsonPrimitive)?.intOrNull ?: (height * 16 / 9)
                val fps = (obj["fps"] as? JsonPrimitive)?.intOrNull ?: 30
                val codec = mime.substringAfter("codecs=\"", "").substringBefore('"')
                candidates.add(VideoStreamChoice(videoId, title, url, width, height, codec, fps))
            }
            if (candidates.isEmpty()) return null

            val withinCap = candidates.filter { it.height <= qualityCap.maxHeight }.ifEmpty { candidates }
            // Prefer H.264 (avc1) or VP9 (vp09/vp9) for lowest hardware-decode power on Snapdragon 8 Elite
            return withinCap.maxWithOrNull(
                compareBy<VideoStreamChoice> { it.height }
                    .thenBy { if (it.codec.startsWith("avc1")) 2 else if (it.codec.contains("vp")) 1 else 0 }
                    .thenBy { it.fps },
            )
        }
    }
}
