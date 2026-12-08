package app.shadetube.android.youtube

import android.util.Base64
import app.shadetube.android.core.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale

data class VideoSearchItem(
    val videoId: String,
    val title: String,
    val channelTitle: String,
    val channelId: String = "",
    val durationSec: Int? = null,
    val thumbnailUrl: String = "",
)

data class InnerTubeStream(
    val itag: Int,
    val url: String,
    val contentLength: Long,
    val bitrateBps: Long,
    val mimeType: String,
    val container: String,
    val audioCodec: String,
    val isAudioOnly: Boolean,
    val isMuxed: Boolean,
    val loudnessDb: Double?,
    val isDrc: Boolean,
    val isAudioLanguageDefault: Boolean?,
)

class YouTubeException(message: String, val status: Int = 0) : Exception(message)
class RateLimitException(message: String) : Exception(message)
class VideoUnplayableException(message: String) : Exception(message)

class InnerTubeClient(private val http: HttpClient) {
    private val json = Json { ignoreUnknownKeys = true }
    private val cookieLock = Any()
    private val visitorMutex = Mutex()
    private val musicVisitorMutex = Mutex()

    private data class StoredCookie(
        val name: String,
        val value: String,
        val domain: String,
        val hostOnly: Boolean,
        val path: String,
    )

    private val cookies = mutableListOf(
        StoredCookie("SOCS", CONSENT_COOKIE, "youtube.com", false, "/"),
    )
    private var visitorData: String? = null
    private var visitorDataResolved = false
    private var musicVisitorData: String? = null

    fun resetSession() {
        synchronized(cookieLock) {
            cookies.clear()
            cookies.add(StoredCookie("SOCS", CONSENT_COOKIE, "youtube.com", false, "/"))
        }
        visitorData = null
        visitorDataResolved = false
        musicVisitorData = null
    }

    suspend fun getMusicVisitorData(): String? = musicVisitorMutex.withLock { musicVisitorData }

    suspend fun setMusicVisitorData(value: String) = musicVisitorMutex.withLock {
        if (musicVisitorData == null && value.isNotEmpty()) {
            musicVisitorData = value
        }
    }

    suspend fun getVisitorData(): String? = visitorMutex.withLock {
        if (visitorDataResolved) return@withLock visitorData
        var resolved: String? = null
        try {
            val resp = http.get(
                "https://www.youtube.com/sw.js_data",
                mapOf(
                    "Accept" to "application/json",
                    "User-Agent" to "com.google.android.youtube/20.10.38 (Linux; U; ANDROID 11) gzip",
                ),
            )
            if (resp.isSuccess) {
                var raw = resp.body
                if (raw.startsWith(")]}'")) raw = raw.substring(4)
                val arr = runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull()
                val v = arr?.getOrNull(0)?.asArr()?.getOrNull(2)?.asArr()?.getOrNull(0)?.asArr()
                    ?.getOrNull(0)?.asArr()?.getOrNull(13)?.asStr()
                if (!v.isNullOrBlank()) resolved = v
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }

        if (resolved.isNullOrBlank()) {
            try {
                val body = """{"context":{"client":{"clientName":"WEB","clientVersion":"2.20210408.08.00","hl":"en","gl":"US"}}}"""
                val raw = postYoutube("https://www.youtube.com/youtubei/v1/visitor_id", body)
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val v = obj?.asObj("responseContext")?.asStr("visitorData")
                if (!v.isNullOrBlank()) resolved = v
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        visitorData = resolved?.takeIf { it.isNotBlank() }
        visitorDataResolved = true
        visitorData
    }

    suspend fun postYoutube(
        url: String,
        bodyJson: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String {
        val uri = URI(url)
        val host = uri.host.orEmpty().lowercase(Locale.ROOT)
        val path = uri.rawPath.orEmpty()
        val origin = "${uri.scheme}://$host"
        val finalUrl = if (isYoutubeHost(host) && path.startsWith("/youtubei/") && !url.contains("key=")) {
            val sep = if ('?' in url) '&' else '?'
            "$url${sep}key=$INNERTUBE_API_KEY"
        } else {
            url
        }

        val headers = linkedMapOf<String, String>()
        headers.putAll(extraHeaders)
        if (isYoutubeHost(host)) {
            headers.putIfAbsent("Origin", origin)
            headers.putIfAbsent("Content-Type", "application/json")
            authorizationFor(origin)?.let { headers.putIfAbsent("Authorization", it) }
        }
        headers.putIfAbsent("User-Agent", DEFAULT_USER_AGENT)
        val cookieHeader = cookieHeaderFor(host, path)
        if (cookieHeader.isNotEmpty()) {
            headers.putIfAbsent("Cookie", cookieHeader)
        }

        for (retry in 0..3) {
            val resp = http.postJson(finalUrl, bodyJson, headers)
            if (resp.statusCode == 429) {
                throw RateLimitException("YouTube rate limit exceeded (429)")
            }
            for (sc in resp.headerValues("Set-Cookie")) {
                storeCookie(sc, host)
            }
            if (resp.statusCode >= 500 && retry < 3) continue
            if (!resp.isSuccess) {
                throw YouTubeException("YouTube HTTP ${resp.statusCode}", resp.statusCode)
            }
            return resp.body
        }
        throw YouTubeException("YouTube request failed", 500)
    }

    suspend fun searchVideos(query: String, maxResults: Int = 15): List<VideoSearchItem> {
        val body = buildJsonObject {
            put("query", query)
            put("params", "EgIQAQ%3D%3D")
            put(
                "context",
                buildJsonObject {
                    put(
                        "client",
                        buildJsonObject {
                            put("clientName", "WEB")
                            put("clientVersion", "2.20210408.08.00")
                            put("hl", "en")
                            put("gl", "US")
                            put("utcOffsetMinutes", 0)
                        },
                    )
                },
            )
        }
        val raw = postYoutube("https://www.youtube.com/youtubei/v1/search", body.toString())
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
        val searchRoot = root["contents"] ?: root["onResponseReceivedCommands"] ?: return emptyList()
        val renderers = mutableListOf<JsonObject>()
        collectDescendants(searchRoot, "videoRenderer", renderers)

        val out = mutableListOf<VideoSearchItem>()
        for (v in renderers) {
            if (out.size >= maxResults) break
            val vid = v.asStr("videoId")
            if (vid.isEmpty()) continue
            val title = extractText(v["title"])
            val byline = v.asObj("longBylineText")?.asArr("runs")?.firstOrNull()?.asObj()
                ?: v.asObj("shortBylineText")?.asArr("runs")?.firstOrNull()?.asObj()
            val author = byline?.asStr("text").orEmpty()
            val channelId = byline?.asObj("navigationEndpoint")?.asObj("browseEndpoint")?.asStr("browseId").orEmpty()
            val durSec = parseClockSeconds(extractText(v["lengthText"]))
            val thumb = v.asObj("thumbnail")?.asArr("thumbnails")?.lastOrNull()?.asObj()?.asStr("url")
                ?: "https://i.ytimg.com/vi/$vid/hqdefault.jpg"
            out.add(
                VideoSearchItem(
                    videoId = vid,
                    title = title,
                    channelTitle = author,
                    channelId = channelId,
                    durationSec = durSec,
                    thumbnailUrl = if (thumb.startsWith("//")) "https:$thumb" else thumb,
                ),
            )
        }
        return out
    }

    suspend fun getVideoDetails(videoId: String): VideoSearchItem? {
        val visitor = getVisitorData()
        val body = buildJsonObject {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put(
                "context",
                buildJsonObject {
                    put("client", visionOsClientJson(visitor))
                },
            )
        }
        val raw = postYoutube(PLAYER_ENDPOINT, body.toString(), buildPlayerHeaders(VISIONOS_USER_AGENT, visitor))
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val vd = root.asObj("videoDetails") ?: return null
        val title = vd.asStr("title")
        if (title.isEmpty()) return null
        return VideoSearchItem(
            videoId = vd.asStr("videoId").ifEmpty { videoId },
            title = title,
            channelTitle = vd.asStr("author"),
            channelId = vd.asStr("channelId"),
            durationSec = vd.asStr("lengthSeconds").toIntOrNull(),
            thumbnailUrl = vd.asObj("thumbnail")?.asArr("thumbnails")?.lastOrNull()?.asObj()?.asStr("url")
                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
        )
    }

    suspend fun playerRawJson(videoId: String): String {
        val visitor = getVisitorData()
        val body = buildJsonObject {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", buildJsonObject { put("client", androidClientJson(visitor)) })
        }
        return postYoutube(PLAYER_ENDPOINT, body.toString(), buildPlayerHeaders(ANDROID_USER_AGENT, visitor))
    }

    suspend fun getPlayerStreams(videoId: String): List<InnerTubeStream> {
        val visitor = getVisitorData()
        val clients = listOf(
            Triple(visionOsClientJson(visitor), VISIONOS_USER_AGENT, false),
            Triple(androidClientJson(visitor), ANDROID_USER_AGENT, false),
            Triple(tvEmbeddedClientJson(visitor), DEFAULT_USER_AGENT, true),
            Triple(iosClientJson(visitor), IOS_USER_AGENT, false),
        )
        var lastError: Exception? = null
        for ((clientJson, ua, includeThirdParty) in clients) {
            try {
                val streams = requestPlayerStreams(
                    videoId = videoId,
                    client = clientJson,
                    userAgent = ua,
                    visitorData = visitor,
                    includeThirdPartyEmbed = includeThirdParty,
                )
                if (streams.any { it.isAudioOnly || it.isMuxed }) {
                    return streams
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RateLimitException) {
                throw e
            } catch (e: VideoUnplayableException) {
                if (lastError == null || lastError !is VideoUnplayableException) {
                    lastError = e
                }
            } catch (e: Exception) {
                if (lastError == null) lastError = e
            }
        }
        if (lastError != null) throw lastError
        return emptyList()
    }

    private suspend fun requestPlayerStreams(
        videoId: String,
        client: JsonObject,
        userAgent: String,
        visitorData: String?,
        includeThirdPartyEmbed: Boolean = false,
    ): List<InnerTubeStream> {
        val body = buildJsonObject {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put(
                "context",
                buildJsonObject {
                    put("client", client)
                    if (includeThirdPartyEmbed) {
                        put(
                            "thirdParty",
                            buildJsonObject {
                                put("embedUrl", "https://www.youtube.com/")
                            },
                        )
                    }
                },
            )
        }
        val raw = postYoutube(PLAYER_ENDPOINT, body.toString(), buildPlayerHeaders(userAgent, visitorData))
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: throw YouTubeException("Invalid player JSON for $videoId")

        val playability = root.asObj("playabilityStatus")
        val status = playability?.asStr("status").orEmpty()
        val reason = playability?.asStr("reason").orEmpty()
            .ifEmpty {
                playability?.asObj("errorScreen")?.asObj("playerErrorMessageRenderer")
                    ?.let { extractText(it["reason"]) }.orEmpty()
            }

        if (status == "ERROR" || status == "LOGIN_REQUIRED") {
            throw VideoUnplayableException("Video '$videoId' unavailable ($status: $reason)")
        }
        if (!status.equals("OK", ignoreCase = true) && status.isNotEmpty()) {
            throw VideoUnplayableException("Video '$videoId' unplayable ($status: $reason)")
        }

        val defaultLoudness = root.asObj("playerConfig")?.asObj("audioConfig")?.asDouble("loudnessDb")
        val streamingData = root.asObj("streamingData") ?: return emptyList()
        val out = mutableListOf<InnerTubeStream>()

        for ((key, isMuxed) in listOf("formats" to true, "adaptiveFormats" to false)) {
            val arr = streamingData.asArr(key) ?: continue
            for (el in arr) {
                val f = el.asObj() ?: continue
                parseStreamData(f, isMuxed, defaultLoudness)?.let(out::add)
            }
        }
        return out
    }

    private fun parseStreamData(
        f: JsonObject,
        isMuxed: Boolean,
        defaultLoudness: Double?,
    ): InnerTubeStream? {
        val itag = f.asInt("itag") ?: return null
        val cipher = f.asStr("signatureCipher").ifEmpty { f.asStr("cipher") }
        var url = f.asStr("url")
        if (url.isEmpty() && cipher.isNotEmpty()) {
            val params = parseQueryParams(cipher)
            url = params["url"].orEmpty()
            // Note: VISIONOS returns plain URLs; if ciphered with no 's' param it's playable, if 's' exists skip
            if (!params["s"].isNullOrEmpty()) return null
        }
        if (url.isEmpty()) return null

        val mimeTypeFull = f.asStr("mimeType")
        val mimeBase = mimeTypeFull.substringBefore(';').trim().lowercase(Locale.ROOT)
        val isAudioOnly = mimeBase.startsWith("audio/")
        if (!isAudioOnly && !isMuxed) return null // video-only adaptive stream

        val container = mimeBase.substringAfter('/', "")
        val codecsRaw = mimeTypeFull.substringAfter("codecs=\"", "").substringBefore('"')
        val audioCodec = if (isAudioOnly) {
            codecsRaw
        } else {
            codecsRaw.substringAfter(',', "").trim()
        }

        val clen = f.asStr("contentLength").toLongOrNull()
            ?: f.asLong("contentLength")
            ?: extractQueryParam(url, "clen")?.toLongOrNull()
            ?: 0L
        val bitrate = f.asLong("bitrate") ?: 0L
        val loudness = f.asDouble("loudnessDb") ?: defaultLoudness
        var isDrc = f.asBool("isDrc") ?: false
        val xtags = f.asStr("xtags")
        if (xtags.isNotEmpty() && !isDrc) {
            runCatching {
                val decoded = String(Base64.decode(xtags, Base64.DEFAULT), Charsets.UTF_8)
                if (decoded.contains("drc")) isDrc = true
            }
        }
        val audioIsDefault = f.asObj("audioTrack")?.asBool("audioIsDefault")

        return InnerTubeStream(
            itag = itag,
            url = url,
            contentLength = clen,
            bitrateBps = bitrate,
            mimeType = if (container == "webm") "audio/webm" else "audio/mp4",
            container = container,
            audioCodec = audioCodec.ifEmpty { if (container == "webm") "opus" else "mp4a.40.2" },
            isAudioOnly = isAudioOnly,
            isMuxed = isMuxed,
            loudnessDb = loudness,
            isDrc = isDrc,
            isAudioLanguageDefault = audioIsDefault,
        )
    }

    private fun visionOsClientJson(visitorData: String?): JsonObject = buildJsonObject {
        put("hl", "en")
        put("gl", "US")
        put("utcOffsetMinutes", 0)
        if (!visitorData.isNullOrEmpty()) put("visitorData", visitorData)
        put("clientName", "VISIONOS")
        put("clientVersion", "1.02")
        put("deviceMake", "Apple")
        put("deviceModel", "RealityDevice17,1")
        put("osName", "visionOS")
        put("osVersion", "26.5.23O471")
    }

    private fun androidClientJson(visitorData: String?): JsonObject = buildJsonObject {
        put("hl", "en")
        put("gl", "US")
        put("utcOffsetMinutes", 0)
        if (!visitorData.isNullOrEmpty()) put("visitorData", visitorData)
        put("clientName", "ANDROID")
        put("clientVersion", ANDROID_VERSION)
        put("androidSdkVersion", 30)
        put("osName", "Android")
        put("osVersion", "11")
    }

    private fun tvEmbeddedClientJson(visitorData: String?): JsonObject = buildJsonObject {
        put("hl", "en")
        put("gl", "US")
        put("utcOffsetMinutes", 0)
        if (!visitorData.isNullOrEmpty()) put("visitorData", visitorData)
        put("clientName", "TVHTML5_SIMPLY_EMBEDDED_PLAYER")
        put("clientVersion", "2.0")
    }

    private fun iosClientJson(visitorData: String?): JsonObject = buildJsonObject {
        put("hl", "en")
        put("gl", "US")
        put("utcOffsetMinutes", 0)
        if (!visitorData.isNullOrEmpty()) put("visitorData", visitorData)
        put("clientName", "IOS")
        put("clientVersion", IOS_VERSION)
        put("deviceMake", "Apple")
        put("deviceModel", "iPhone16,2")
        put("osName", "iPhone")
        put("osVersion", "18.3.1.22D72")
    }

    private fun buildPlayerHeaders(userAgent: String, visitorData: String?): Map<String, String> =
        buildMap {
            put("User-Agent", userAgent)
            if (!visitorData.isNullOrEmpty()) put("X-Goog-Visitor-Id", visitorData)
        }

    private fun isYoutubeHost(host: String): Boolean =
        host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be"

    private fun domainMatches(host: String, domain: String, hostOnly: Boolean): Boolean =
        if (hostOnly) host == domain else host == domain || host.endsWith(".$domain")

    private fun cookieHeaderFor(host: String, path: String): String = synchronized(cookieLock) {
        cookies.filter { domainMatches(host, it.domain, it.hostOnly) && path.startsWith(it.path) }
            .joinToString("; ") { "${it.name}=${it.value}" }
    }

    private fun authorizationFor(origin: String): String? {
        val sessionId = synchronized(cookieLock) {
            cookies.lastOrNull { it.name == "__Secure-3PAPISID" }?.value
                ?: cookies.lastOrNull { it.name == "SAPISID" }?.value
        } ?: return null
        val ts = System.currentTimeMillis() / 1000L
        val digest = MessageDigest.getInstance("SHA-1")
            .digest("$ts $sessionId $origin".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${ts}_$digest"
    }

    private fun storeCookie(setCookie: String, requestHost: String) {
        val attrs = setCookie.split(';')
        val first = attrs.firstOrNull() ?: return
        val eq = first.indexOf('=')
        if (eq <= 0) return
        val name = first.substring(0, eq).trim()
        val value = first.substring(eq + 1).trim()
        var domain = requestHost
        var hostOnly = true
        var path = "/"
        var expired = false
        for (i in 1 until attrs.size) {
            val attr = attrs[i].trim()
            val aeq = attr.indexOf('=')
            val k = (if (aeq >= 0) attr.substring(0, aeq) else attr).trim().lowercase(Locale.ROOT)
            val v = if (aeq >= 0) attr.substring(aeq + 1).trim() else ""
            when (k) {
                "domain" -> if (v.isNotEmpty()) {
                    val d = v.lowercase(Locale.ROOT).trimStart('.')
                    if (!domainMatches(requestHost, d, false)) return
                    domain = d
                    hostOnly = false
                }
                "path" -> if (v.isNotEmpty()) path = v
                "max-age" -> if ((v.toLongOrNull() ?: 1L) <= 0L) expired = true
            }
        }
        synchronized(cookieLock) {
            cookies.removeAll { it.name == name && it.domain == domain && it.path == path }
            if (!expired) cookies.add(StoredCookie(name, value, domain, hostOnly, path))
        }
    }

    private fun collectDescendants(node: JsonElement, targetKey: String, out: MutableList<JsonObject>, depth: Int = 0) {
        if (depth > 80) return
        when (node) {
            is JsonObject -> {
                for ((k, v) in node) {
                    if (k == targetKey && v is JsonObject) {
                        out.add(v)
                    } else if (v is JsonObject || v is JsonArray) {
                        collectDescendants(v, targetKey, out, depth + 1)
                    }
                }
            }
            is JsonArray -> {
                for (el in node) {
                    if (el is JsonObject || el is JsonArray) {
                        collectDescendants(el, targetKey, out, depth + 1)
                    }
                }
            }
            else -> {}
        }
    }

    private fun extractText(el: JsonElement?): String {
        val obj = el as? JsonObject ?: return (el as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        obj.asArr("runs")?.let { runs ->
            return runs.joinToString("") { it.asObj()?.asStr("text").orEmpty() }
        }
        return obj.asStr("simpleText").ifEmpty { obj.asStr("content") }
    }

    private fun parseClockSeconds(text: String): Int? {
        val parts = text.trim().split(':').mapNotNull { it.toIntOrNull() }
        if (parts.isEmpty() || parts.size > 3) return null
        var sec = 0
        for (p in parts) sec = sec * 60 + p
        return sec
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (part in query.split('&')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(part.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun extractQueryParam(url: String, key: String): String? {
        val q = url.substringAfter('?', "")
        if (q.isEmpty()) return null
        return parseQueryParams(q)[key]
    }

    companion object {
        const val VISIONOS_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        private const val ANDROID_VERSION = "21.26.364"
        private const val ANDROID_USER_AGENT = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip"
        private const val IOS_VERSION = "20.10.4"
        private const val IOS_USER_AGENT = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_1 like Mac OS X;)"
        private const val INNERTUBE_API_KEY = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w"
        private const val CONSENT_COOKIE = "CAISEwgDEgk4MTM4MzYzNTIaAmVuIAEaBgiApPzGBg"
        private const val PLAYER_ENDPOINT = "https://www.youtube.com/youtubei/v1/player"
    }
}

private fun JsonElement.asObj(): JsonObject? = this as? JsonObject
private fun JsonElement.asArr(): JsonArray? = this as? JsonArray
private fun JsonElement.asStr(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.asObj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.asArr(key: String): JsonArray? = this[key] as? JsonArray
private fun JsonObject.asStr(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
private fun JsonObject.asInt(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
private fun JsonObject.asLong(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
private fun JsonObject.asDouble(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
private fun JsonObject.asBool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
