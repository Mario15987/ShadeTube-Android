package app.shadetube.android.youtube

import app.shadetube.android.core.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

data class SponsorSegment(
    val startMs: Long,
    val endMs: Long,
    val category: String,
    val videoDurationMs: Long = 0L,
)

class SponsorBlockClient(private val http: HttpClient) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val cache = object : LinkedHashMap<String, List<SponsorSegment>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SponsorSegment>>?): Boolean =
            size > 32
    }

    suspend fun fetchSegments(
        videoId: String,
        categories: List<String> = DEFAULT_CATEGORIES,
    ): List<SponsorSegment> {
        if (videoId.isEmpty() || categories.isEmpty()) return emptyList()
        val key = "$videoId\n${categories.joinToString(",")}"
        synchronized(lock) { cache[key]?.let { return it } }

        val catsJson = categories.joinToString(prefix = "[\"", separator = "\",\"", postfix = "\"]")
        val query = "categories=${HttpClient.urlEncode(catsJson)}&actionTypes=${HttpClient.urlEncode("""["skip"]""")}"
        val prefix = sha256Hex(videoId).take(4)
        val url = "$API_URL/$prefix?$query"

        val resp = try {
            http.get(url, mapOf("Accept" to "application/json"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }

        if (resp.statusCode == 404) {
            synchronized(lock) { cache[key] = emptyList() }
            return emptyList()
        }
        if (!resp.isSuccess) return emptyList()

        val parsed = runCatching { parseResponse(resp.body, videoId) }.getOrDefault(emptyList())
            .filter { it.category in categories }
        synchronized(lock) { cache[key] = parsed }
        return parsed
    }

    companion object {
        private const val API_URL = "https://sponsor.ajay.app/api/skipSegments"
        val DEFAULT_CATEGORIES = listOf("music_offtopic", "sponsor", "selfpromo", "interaction")

        private const val MIN_SEGMENT_MS = 1000L
        private const val MERGE_GAP_MS = 500L
        private const val DURATION_TOLERANCE_MS = 3000L

        fun sha256Hex(data: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun parseResponse(jsonBody: String, videoId: String): List<SponsorSegment> {
            val arr = Json.parseToJsonElement(jsonBody) as? JsonArray ?: return emptyList()
            val out = mutableListOf<SponsorSegment>()
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val vidEl = obj["videoID"] as? JsonPrimitive
                if (vidEl != null) {
                    if (vidEl.content != videoId) continue
                    val segs = obj["segments"] as? JsonArray ?: continue
                    for (s in segs) {
                        (s as? JsonObject)?.let { parseSegment(it, out) }
                    }
                } else {
                    parseSegment(obj, out)
                }
            }
            return out
        }

        private fun parseSegment(obj: JsonObject, out: MutableList<SponsorSegment>) {
            val action = (obj["actionType"] as? JsonPrimitive)?.content
            if (action != null && action != "skip") return
            val seg = obj["segment"] as? JsonArray ?: return
            if (seg.size < 2) return
            val startSec = (seg[0] as? JsonPrimitive)?.doubleOrNull ?: return
            val endSec = (seg[1] as? JsonPrimitive)?.doubleOrNull ?: return
            val category = (obj["category"] as? JsonPrimitive)?.content.orEmpty()
            val vDurSec = (obj["videoDuration"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            out.add(
                SponsorSegment(
                    startMs = (startSec * 1000.0).roundToLong(),
                    endMs = (endSec * 1000.0).roundToLong(),
                    category = category,
                    videoDurationMs = if (vDurSec > 0.0) (vDurSec * 1000.0).roundToLong() else 0L,
                ),
            )
        }

        fun normalize(segments: List<SponsorSegment>, videoDurationMs: Long): List<SponsorSegment> {
            val valid = segments.mapNotNull { seg ->
                val start = max(0L, seg.startMs)
                if (seg.endMs <= start) return@mapNotNull null
                if (videoDurationMs > 0L && seg.videoDurationMs > 0L &&
                    abs(seg.videoDurationMs - videoDurationMs) > DURATION_TOLERANCE_MS
                ) {
                    return@mapNotNull null
                }
                seg.copy(startMs = start)
            }.sortedWith(compareBy<SponsorSegment> { it.startMs }.thenByDescending { it.endMs })

            val merged = mutableListOf<SponsorSegment>()
            for (s in valid) {
                val prev = merged.lastOrNull()
                if (prev != null && s.startMs <= prev.endMs + MERGE_GAP_MS) {
                    merged[merged.lastIndex] = prev.copy(
                        endMs = max(prev.endMs, s.endMs),
                        videoDurationMs = if (prev.videoDurationMs == 0L) s.videoDurationMs else prev.videoDurationMs,
                    )
                } else {
                    merged.add(s)
                }
            }
            return merged.filter { it.endMs - it.startMs >= MIN_SEGMENT_MS }
        }
    }
}

class SponsorBlockTracker {
    private var videoId = ""
    private var segments: List<SponsorSegment> = emptyList()
    private var armed: BooleanArray = BooleanArray(0)
    private var lastPosMs = -1L
    var lastSkippedCategory: String? = null
        private set

    fun setVideo(videoId: String, rawSegments: List<SponsorSegment>, videoDurationMs: Long) {
        this.videoId = videoId
        this.segments = SponsorBlockClient.normalize(rawSegments, videoDurationMs)
        this.armed = BooleanArray(this.segments.size) { true }
        this.lastPosMs = -1L
        this.lastSkippedCategory = null
    }

    fun clear() {
        videoId = ""
        segments = emptyList()
        armed = BooleanArray(0)
        lastPosMs = -1L
        lastSkippedCategory = null
    }

    fun check(positionMs: Long): Long? {
        val last = lastPosMs
        lastPosMs = positionMs
        if (segments.isEmpty()) return null

        val jumpedBack = last >= 0L && positionMs < last - BACK_JUMP_MS
        for (i in segments.indices) {
            if (armed[i]) continue
            val s = segments[i]
            if (positionMs < s.startMs - REARM_LEAD_MS || (jumpedBack && positionMs <= s.startMs + RESTART_WINDOW_MS)) {
                armed[i] = true
            }
        }
        if (positionMs <= 0L) return null

        for (i in segments.indices) {
            val s = segments[i]
            if (positionMs < s.startMs) break
            if (positionMs >= s.endMs || !armed[i]) continue
            armed[i] = false
            if (s.endMs - positionMs < MIN_REMAINING_MS) return null
            lastSkippedCategory = s.category
            return s.endMs
        }
        return null
    }

    companion object {
        private const val REARM_LEAD_MS = 250L
        private const val RESTART_WINDOW_MS = 1000L
        private const val BACK_JUMP_MS = 1500L
        private const val MIN_REMAINING_MS = 500L
    }
}
