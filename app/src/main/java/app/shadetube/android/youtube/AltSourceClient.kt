package app.shadetube.android.youtube

import android.content.Context
import app.shadetube.android.core.AltSourceMode
import app.shadetube.android.core.HttpClient
import app.shadetube.android.core.ProxySupport
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * Port of upstream src/youtube/AltSource.cpp: Piped & Invidious backup audio & search
 * with 16-byte Range container probing, direct<->proxied route flipping, and persisted
 * instance health/exponential backoff.
 */
class AltSourceClient(
    context: Context,
    private val http: HttpClient,
) {
    private val healthFile = File(context.cacheDir, "altsource-health.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    @Serializable
    private data class HealthRecord(
        val ok: Long = 0L,
        val fail: Long = 0L,
        val streak: Int = 0,
        val err: String = "",
    )

    private val health = mutableMapOf<String, HealthRecord>()
    private val downAtMs = mutableMapOf<String, Long>()

    private data class InstanceSpec(
        val kind: AltSourceMode,
        val baseUrl: String,
        val isCustom: Boolean,
        val listIndex: Int,
    )

    init {
        loadHealth()
    }

    suspend fun stream(
        videoId: String,
        mode: AltSourceMode,
        customUrl: String,
        lowQuality: Boolean,
    ): AudioStreamInfo? {
        if (mode == AltSourceMode.OFF) return null
        val deadlineMs = System.currentTimeMillis() + WALK_BUDGET_MS
        val ordered = orderedInstances(mode, customUrl, opPrefix = "s")
        for (inst in ordered) {
            if (System.currentTimeMillis() >= deadlineMs) break
            if (!inst.isCustom && isBackedOff("s|${inst.baseUrl}")) continue
            val result = tryFetchStream(inst, videoId, lowQuality)
            when (result) {
                is FetchOutcome.Ok -> {
                    recordSuccess("s|${inst.baseUrl}")
                    return result.value
                }
                is FetchOutcome.VideoGone -> return null
                is FetchOutcome.TransportFailed -> {
                    synchronized(lock) { downAtMs["s|${inst.baseUrl}"] = System.currentTimeMillis() }
                    recordFailure("s|${inst.baseUrl}", result.reason)
                }
                is FetchOutcome.InstanceFailed -> {
                    recordFailure("s|${inst.baseUrl}", result.reason)
                }
            }
        }
        return null
    }

    suspend fun search(
        query: String,
        mode: AltSourceMode,
        customUrl: String,
        maxResults: Int = 15,
    ): List<VideoSearchItem> {
        if (mode == AltSourceMode.OFF) return emptyList()
        val deadlineMs = System.currentTimeMillis() + WALK_BUDGET_MS
        val ordered = orderedInstances(mode, customUrl, opPrefix = "q")
        for (inst in ordered) {
            if (System.currentTimeMillis() >= deadlineMs) break
            if (!inst.isCustom && isBackedOff("q|${inst.baseUrl}")) continue
            val items = runCatching { fetchSearch(inst, query, maxResults) }
                .onFailure {
                    if (it is CancellationException) throw it
                    recordFailure("q|${inst.baseUrl}", it.message.orEmpty())
                }
                .getOrNull()
            if (!items.isNullOrEmpty()) {
                recordSuccess("q|${inst.baseUrl}")
                return items
            }
        }
        return emptyList()
    }

    private sealed interface FetchOutcome<out T> {
        data class Ok<T>(val value: T) : FetchOutcome<T>
        data object VideoGone : FetchOutcome<Nothing>
        data class TransportFailed(val reason: String) : FetchOutcome<Nothing>
        data class InstanceFailed(val reason: String) : FetchOutcome<Nothing>
    }

    private suspend fun tryFetchStream(
        inst: InstanceSpec,
        videoId: String,
        lowQuality: Boolean,
    ): FetchOutcome<AudioStreamInfo> {
        val url = when (inst.kind) {
            AltSourceMode.PIPED -> "${inst.baseUrl}/streams/$videoId"
            AltSourceMode.INVIDIOUS -> "${inst.baseUrl}/api/v1/videos/$videoId?local=true"
            AltSourceMode.OFF -> return FetchOutcome.InstanceFailed("off")
        }
        val resp = try {
            http.getLimited(
                url,
                headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json"),
                maxBytes = 4 * 1024 * 1024,
                timeoutMs = REQ_TIMEOUT_MS,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return FetchOutcome.TransportFailed(e.message ?: "network error")
        }

        if (!resp.isSuccess) {
            if (isVideoGone(resp.body)) return FetchOutcome.VideoGone
            return FetchOutcome.InstanceFailed("HTTP ${resp.statusCode}")
        }
        val root = runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
            ?: return FetchOutcome.InstanceFailed("invalid JSON")
        val errMsg = root.str("error").ifEmpty { root.str("message") }
        if (errMsg.isNotEmpty() && isVideoGone(errMsg)) return FetchOutcome.VideoGone

        val proxyBase = root.str("proxyUrl")
        val candidates = when (inst.kind) {
            AltSourceMode.PIPED -> parsePipedStreams(root, lowQuality)
            AltSourceMode.INVIDIOUS -> parseInvidiousStreams(root, inst.baseUrl, lowQuality)
            AltSourceMode.OFF -> emptyList()
        }
        if (candidates.isEmpty()) return FetchOutcome.InstanceFailed("no audio streams")

        for (cand in candidates.take(4)) {
            val urlsToTry = buildRouteVariants(cand.url, inst.baseUrl, proxyBase)
            for (u in urlsToTry) {
                if (!acceptableStreamUrl(u, inst.baseUrl, proxyBase)) continue
                val probedLen = probeStream(u, cand.expectedContainer)
                if (probedLen >= 0L) {
                    val now = System.currentTimeMillis()
                    return FetchOutcome.Ok(
                        AudioStreamInfo(
                            url = u,
                            contentLength = if (probedLen > 0L) probedLen else cand.contentLength,
                            mimeType = cand.mimeType,
                            codec = cand.codec,
                            bitrateKbps = cand.bitrateKbps,
                            itag = cand.itag,
                            expiresAtMs = now + 3600_000L,
                            source = inst.kind.name.lowercase(Locale.ROOT),
                            fetchedAtMs = now,
                        ),
                    )
                }
            }
        }
        return FetchOutcome.InstanceFailed("probe failed")
    }

    private data class CandidateStream(
        val url: String,
        val mimeType: String,
        val codec: String,
        val expectedContainer: String,
        val bitrateKbps: Int,
        val contentLength: Long,
        val itag: Int,
    )

    private fun parsePipedStreams(root: JsonObject, lowQuality: Boolean): List<CandidateStream> {
        val out = mutableListOf<CandidateStream>()
        val audioArr = root["audioStreams"] as? JsonArray
        audioArr?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val u = o.str("url")
            if (u.isEmpty()) return@forEach
            val mime = o.str("mimeType").substringBefore(';').lowercase(Locale.ROOT)
            val container = containerFromMime(mime)
            val bps = o.long("bitrate")
            val kbps = (bps / 1000L).toInt()
            if (lowQuality && kbps > 140) return@forEach
            out.add(
                CandidateStream(
                    url = u,
                    mimeType = mime.ifEmpty { "audio/mp4" },
                    codec = o.str("codec").ifEmpty { if (container == "webm") "opus" else "mp4a.40.2" },
                    expectedContainer = container,
                    bitrateKbps = kbps,
                    contentLength = o.long("contentLength"),
                    itag = o.int("itag"),
                ),
            )
        }
        out.sortByDescending { it.bitrateKbps }
        if (out.isEmpty()) {
            (root["videoStreams"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                if (o.int("itag") == 18 && o.str("url").isNotEmpty()) {
                    out.add(
                        CandidateStream(
                            url = o.str("url"),
                            mimeType = "audio/mp4",
                            codec = "mp4a.40.2",
                            expectedContainer = "mp4",
                            bitrateKbps = 96,
                            contentLength = o.long("contentLength"),
                            itag = 18,
                        ),
                    )
                }
            }
        }
        return out
    }

    private fun parseInvidiousStreams(root: JsonObject, baseUrl: String, lowQuality: Boolean): List<CandidateStream> {
        val out = mutableListOf<CandidateStream>()
        (root["adaptiveFormats"] as? JsonArray)?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val typeFull = o.str("type")
            val mime = typeFull.substringBefore(';').trim().lowercase(Locale.ROOT)
            if (!mime.startsWith("audio/")) return@forEach
            val rawUrl = o.str("url")
            if (rawUrl.isEmpty()) return@forEach
            val fullUrl = if (rawUrl.startsWith("/")) "$baseUrl$rawUrl" else rawUrl
            val container = containerFromMime(mime)
            val bps = o.str("bitrate").toLongOrNull() ?: o.long("bitrate")
            val kbps = (bps / 1000L).toInt()
            if (lowQuality && kbps > 140) return@forEach
            val codec = typeFull.substringAfter("codecs=\"", "").substringBefore('"')
            out.add(
                CandidateStream(
                    url = fullUrl,
                    mimeType = mime,
                    codec = codec.ifEmpty { if (container == "webm") "opus" else "mp4a.40.2" },
                    expectedContainer = container,
                    bitrateKbps = kbps,
                    contentLength = o.str("clen").toLongOrNull() ?: 0L,
                    itag = o.str("itag").toIntOrNull() ?: o.int("itag"),
                ),
            )
        }
        out.sortByDescending { it.bitrateKbps }
        if (out.isEmpty()) {
            (root["formatStreams"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                val rawUrl = o.str("url")
                val itag = o.str("itag").toIntOrNull() ?: o.int("itag")
                if (itag == 18 && rawUrl.isNotEmpty()) {
                    val fullUrl = if (rawUrl.startsWith("/")) "$baseUrl$rawUrl" else rawUrl
                    out.add(CandidateStream(fullUrl, "audio/mp4", "mp4a.40.2", "mp4", 96, 0L, 18))
                }
            }
        }
        return out
    }

    private suspend fun fetchSearch(inst: InstanceSpec, query: String, maxResults: Int): List<VideoSearchItem> {
        val enc = HttpClient.urlEncode(query)
        val url = when (inst.kind) {
            AltSourceMode.PIPED -> "${inst.baseUrl}/search?q=$enc&filter=music_songs"
            AltSourceMode.INVIDIOUS -> "${inst.baseUrl}/api/v1/search?q=$enc&type=video"
            AltSourceMode.OFF -> return emptyList()
        }
        val resp = http.getLimited(
            url,
            headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json"),
            maxBytes = 2 * 1024 * 1024,
            timeoutMs = REQ_TIMEOUT_MS,
        )
        if (!resp.isSuccess) return emptyList()
        val out = mutableListOf<VideoSearchItem>()
        when (inst.kind) {
            AltSourceMode.PIPED -> {
                val root = runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull() ?: return emptyList()
                val arr = root["items"] as? JsonArray ?: return emptyList()
                for (el in arr) {
                    if (out.size >= maxResults) break
                    val o = el as? JsonObject ?: continue
                    val u = o.str("url")
                    val vid = MatchService.extractVideoId(u) ?: u.substringAfter("v=", "").take(11)
                    if (vid.length != 11) continue
                    out.add(
                        VideoSearchItem(
                            videoId = vid,
                            title = o.str("title"),
                            channelTitle = o.str("uploaderName"),
                            durationSec = o.int("duration").takeIf { it > 0 },
                            thumbnailUrl = o.str("thumbnail").ifEmpty { "https://i.ytimg.com/vi/$vid/hqdefault.jpg" },
                        ),
                    )
                }
            }
            AltSourceMode.INVIDIOUS -> {
                val arr = runCatching { json.parseToJsonElement(resp.body).jsonArray }.getOrNull() ?: return emptyList()
                for (el in arr) {
                    if (out.size >= maxResults) break
                    val o = el as? JsonObject ?: continue
                    val vid = o.str("videoId")
                    if (vid.length != 11) continue
                    val thumb = (o["videoThumbnails"] as? JsonArray)?.firstOrNull()?.let { (it as? JsonObject)?.str("url") }.orEmpty()
                    out.add(
                        VideoSearchItem(
                            videoId = vid,
                            title = o.str("title"),
                            channelTitle = o.str("author"),
                            durationSec = o.int("lengthSeconds").takeIf { it > 0 },
                            thumbnailUrl = thumb.ifEmpty { "https://i.ytimg.com/vi/$vid/hqdefault.jpg" },
                        ),
                    )
                }
            }
            AltSourceMode.OFF -> {}
        }
        return out
    }

    /**
     * 16-byte Range probe verifying HTTP 206 and magic-byte container signature.
     * Returns total content length (>= 0) on success, or -1L on failure.
     */
    suspend fun probeStream(url: String, expectedContainer: String = ""): Long {
        val resp = try {
            http.getBytesLimited(
                url,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Range" to "bytes=0-15",
                ),
                maxBytes = 64,
                timeoutMs = REQ_TIMEOUT_MS,
                followRedirects = true,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return -1L
        }

        if (resp.statusCode != 206 && resp.statusCode != 200) return -1L
        val sniffed = sniffContainer(resp.bytes)
        if (sniffed.isEmpty()) return -1L
        if (expectedContainer.isNotEmpty() && sniffed != expectedContainer) {
            // Allow mp4/webm/mp3 mismatch only if sniffed is still a valid audio container
            if (sniffed !in setOf("mp4", "webm", "mp3")) return -1L
        }

        val cr = resp.header("Content-Range").orEmpty()
        val totalFromRange = cr.substringAfter('/', "").trim().toLongOrNull() ?: 0L
        if (totalFromRange > 16L) return totalFromRange
        val cl = resp.header("Content-Length")?.trim()?.toLongOrNull() ?: 0L
        if (cl > 16L) return cl
        val headResp = runCatching { http.head(url, mapOf("User-Agent" to USER_AGENT), timeoutMs = 5_000L) }.getOrNull()
        return headResp?.header("Content-Length")?.trim()?.toLongOrNull() ?: 0L
    }

    private fun buildRouteVariants(url: String, instanceBase: String, proxyBase: String): List<String> {
        val list = mutableListOf(url)
        val uri = runCatching { URI(url) }.getOrNull() ?: return list
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host.endsWith(".googlevideo.com")) {
            val pb = proxyBase.trimEnd('/').ifEmpty { instanceBase.trimEnd('/') }
            if (pb.isNotEmpty() && uri.rawPath?.contains("videoplayback") == true) {
                val sep = if (uri.rawQuery.isNullOrEmpty()) "?" else "&"
                list.add("$pb${uri.rawPath}?${uri.rawQuery.orEmpty()}${sep}host=$host")
            }
        } else {
            val q = uri.rawQuery.orEmpty()
            val directHost = Regex("""(?:^|&)host=([^&]+)""").find(q)?.groupValues?.getOrNull(1)
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            if (!directHost.isNullOrBlank() && directHost.endsWith(".googlevideo.com")) {
                val strippedQuery = q.split('&').filterNot { it.startsWith("host=") }.joinToString("&")
                list.add("https://$directHost/videoplayback?$strippedQuery")
            }
        }
        return list.distinct()
    }

    private fun acceptableStreamUrl(streamUrl: String, instanceBase: String, proxyBase: String): Boolean {
        val sUri = runCatching { URI(streamUrl) }.getOrNull() ?: return false
        val iUri = runCatching { URI(instanceBase) }.getOrNull() ?: return false
        val scheme = sUri.scheme?.lowercase(Locale.ROOT) ?: return false
        val instScheme = iUri.scheme?.lowercase(Locale.ROOT) ?: "https"
        if (scheme != "https" && !(scheme == "http" && instScheme == "http")) return false

        val sHost = sUri.host?.lowercase(Locale.ROOT) ?: return false
        val iHost = iUri.host?.lowercase(Locale.ROOT) ?: return false
        if (sHost == iHost || sHost.endsWith(".googlevideo.com")) return true
        val pHost = runCatching { URI(proxyBase).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        if (pHost.isNotEmpty() && sHost == pHost) {
            return !ProxySupport.isLocalName(pHost) || ProxySupport.isLocalName(iHost)
        }
        return false
    }

    private fun orderedInstances(mode: AltSourceMode, customUrl: String, opPrefix: String): List<InstanceSpec> {
        val list = mutableListOf<InstanceSpec>()
        val cleanCustom = customUrl.trim().trimEnd('/')
        if (cleanCustom.startsWith("https://") || cleanCustom.startsWith("http://")) {
            list.add(InstanceSpec(mode, cleanCustom, isCustom = true, listIndex = -1))
        }
        val builtIns = mutableListOf<InstanceSpec>()
        val primary = if (mode == AltSourceMode.PIPED) PIPED_INSTANCES else INVIDIOUS_INSTANCES
        val secondaryKind = if (mode == AltSourceMode.PIPED) AltSourceMode.INVIDIOUS else AltSourceMode.PIPED
        val secondary = if (mode == AltSourceMode.PIPED) INVIDIOUS_INSTANCES else PIPED_INSTANCES
        primary.forEachIndexed { idx, base -> builtIns.add(InstanceSpec(mode, base, false, idx)) }
        secondary.forEachIndexed { idx, base -> builtIns.add(InstanceSpec(secondaryKind, base, false, idx + 100)) }

        val snap = synchronized(lock) { health.toMap() }
        builtIns.sortWith(
            compareBy<InstanceSpec>(
                { spec ->
                    val h = snap["$opPrefix|${spec.baseUrl}"]
                    when {
                        h == null -> 1
                        h.ok > h.fail -> 0
                        else -> 2
                    }
                },
                { spec ->
                    val h = snap["$opPrefix|${spec.baseUrl}"]
                    if (h != null && h.ok > h.fail) -h.ok else 0L
                },
                { if (it.kind == mode) 0 else 1 },
                { it.listIndex },
            ),
        )
        list.addAll(builtIns)
        return list
    }

    private fun isBackedOff(key: String): Boolean {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        synchronized(lock) {
            val down = downAtMs[key]
            if (down != null && nowMs - down < TRANSPORT_COOLDOWN_MS) return true
            val h = health[key] ?: return false
            if (h.streak < 2) return false
            val shift = (h.streak - 2).coerceAtMost(8)
            val waitSec = minOf(12L * 3600L, 600L shl shift)
            return (nowSec - h.fail) < waitSec
        }
    }

    private fun recordSuccess(key: String) {
        val nowSec = System.currentTimeMillis() / 1000L
        synchronized(lock) {
            downAtMs.remove(key)
            health[key] = HealthRecord(ok = nowSec, fail = health[key]?.fail ?: 0L, streak = 0, err = "")
        }
        saveHealth()
    }

    private fun recordFailure(key: String, err: String) {
        val nowSec = System.currentTimeMillis() / 1000L
        synchronized(lock) {
            val prev = health[key]
            health[key] = HealthRecord(
                ok = prev?.ok ?: 0L,
                fail = nowSec,
                streak = (prev?.streak ?: 0) + 1,
                err = err.take(120),
            )
        }
        saveHealth()
    }

    private fun loadHealth() {
        if (!healthFile.exists()) return
        runCatching {
            val loaded = json.decodeFromString<Map<String, HealthRecord>>(healthFile.readText())
            synchronized(lock) { health.putAll(loaded) }
        }
    }

    private fun saveHealth() {
        val snap = synchronized(lock) { health.toMap() }
        runCatching {
            val tmp = File(healthFile.parentFile, "${healthFile.name}.tmp")
            tmp.writeText(json.encodeToString(snap))
            if (!tmp.renameTo(healthFile)) {
                healthFile.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    private fun isVideoGone(body: String): Boolean {
        val lower = body.lowercase(Locale.ROOT)
        return VIDEO_GONE_PHRASES.any { it in lower }
    }

    private fun containerFromMime(mime: String): String = when {
        "webm" in mime -> "webm"
        "mpeg" in mime || "mp3" in mime -> "mp3"
        else -> "mp4"
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    private fun JsonObject.int(key: String): Int =
        (this[key] as? JsonPrimitive)?.intOrNull ?: 0

    private fun JsonObject.long(key: String): Long =
        (this[key] as? JsonPrimitive)?.longOrNull ?: 0L

    companion object {
        private const val REQ_TIMEOUT_MS = 8_000L
        private const val WALK_BUDGET_MS = 25_000L
        private const val TRANSPORT_COOLDOWN_MS = 60_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

        val PIPED_INSTANCES = listOf(
            "https://api.piped.private.coffee",
            "https://pipedapi.ducks.party",
            "https://pipedapi.kavin.rocks",
            "https://pipedapi.leptons.xyz",
            "https://pipedapi.reallyaweso.me",
            "https://pipedapi.adminforge.de",
        )

        val INVIDIOUS_INSTANCES = listOf(
            "https://invidious.ducks.party",
            "https://invidious.f5.si",
            "https://yewtu.be",
            "https://inv.vern.cc",
            "https://invidious.darkness.services",
            "https://invidious.materialio.us",
        )

        private val VIDEO_GONE_PHRASES = listOf(
            "video unavailable",
            "private video",
            "this video is not available",
            "has been removed",
            "copyright claim",
            "account associated with this video has been terminated",
        )

        /**
         * Sniffs audio container magic bytes from the first 16 bytes of a stream.
         */
        fun sniffContainer(bytes: ByteArray): String {
            if (bytes.size >= 8 &&
                bytes[4] == 'f'.code.toByte() &&
                bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() &&
                bytes[7] == 'p'.code.toByte()
            ) {
                return "mp4"
            }
            if (bytes.size >= 4 &&
                (bytes[0].toInt() and 0xFF) == 0x1A &&
                (bytes[1].toInt() and 0xFF) == 0x45 &&
                (bytes[2].toInt() and 0xFF) == 0xDF &&
                (bytes[3].toInt() and 0xFF) == 0xA3
            ) {
                return "webm"
            }
            if (bytes.size >= 3 &&
                bytes[0] == 'I'.code.toByte() &&
                bytes[1] == 'D'.code.toByte() &&
                bytes[2] == '3'.code.toByte()
            ) {
                return "mp3"
            }
            if (bytes.size >= 2 &&
                (bytes[0].toInt() and 0xFF) == 0xFF &&
                (bytes[1].toInt() and 0xE0) == 0xE0
            ) {
                return "mp3"
            }
            return ""
        }
    }
}
