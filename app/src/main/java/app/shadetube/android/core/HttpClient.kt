package app.shadetube.android.core

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class HttpResult(
    val statusCode: Int,
    val body: String,
    val headers: Map<String, List<String>> = emptyMap(),
) {
    val isSuccess: Boolean get() = statusCode in 200..299

    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    fun headerValues(name: String): List<String> =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()
}

data class HttpBinaryResult(
    val statusCode: Int,
    val bytes: ByteArray,
    val headers: Map<String, List<String>> = emptyMap(),
) {
    val isSuccess: Boolean get() = statusCode in 200..299

    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

class HttpClient(initialProxy: ProxyConfig = ProxyConfig()) {
    @Volatile
    var proxyConfig: ProxyConfig = initialProxy
        private set

    private val generationCounter = AtomicLong(1L)
    val generation: Long get() = generationCounter.get()

    @Volatile
    var okHttp: OkHttpClient = buildClient(initialProxy)
        private set

    /**
     * Dynamic Call.Factory so Coil and Media3 automatically pick up live proxy changes.
     */
    val callFactory: Call.Factory = Call.Factory { request -> okHttp.newCall(request) }

    fun applyProxy(config: ProxyConfig) {
        if (config == proxyConfig) return
        val prev = okHttp
        proxyConfig = config
        okHttp = buildClient(config)
        generationCounter.incrementAndGet()
        runCatching { prev.connectionPool.evictAll() }
    }

    private fun buildClient(config: ProxyConfig): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
        return ProxySupport.configureClient(builder, config).build()
    }

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResult =
        execute(buildRequest("GET", url, headers, null), maxBytes = Long.MAX_VALUE)

    suspend fun head(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 8_000L,
        followRedirects: Boolean = true,
    ): HttpResult {
        val client = okHttp.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .build()
        return execute(buildRequest("HEAD", url, headers, null), maxBytes = 0L, client = client)
    }

    suspend fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = execute(
        buildRequest("POST", url, headers, jsonBody.toRequestBody(JSON_MEDIA)),
        maxBytes = Long.MAX_VALUE,
    )

    suspend fun postBytes(
        url: String,
        bytes: ByteArray,
        contentType: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = execute(
        buildRequest("POST", url, headers, bytes.toRequestBody(contentType.toMediaType())),
        maxBytes = Long.MAX_VALUE,
    )

    suspend fun postForm(
        url: String,
        formBody: String,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = execute(
        buildRequest("POST", url, headers, formBody.toRequestBody(FORM_MEDIA)),
        maxBytes = Long.MAX_VALUE,
    )

    suspend fun getLimited(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 64 * 1024,
        timeoutMs: Long = 6_000L,
        followRedirects: Boolean = true,
    ): HttpResult {
        val client = okHttp.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .build()
        return execute(buildRequest("GET", url, headers, null), maxBytes.toLong(), client)
    }

    suspend fun getBytesLimited(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 64 * 1024,
        timeoutMs: Long = 8_000L,
        followRedirects: Boolean = true,
    ): HttpBinaryResult {
        val client = okHttp.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .build()
        return executeBytes(buildRequest("GET", url, headers, null), maxBytes.toLong(), client)
    }

    private fun buildRequest(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: okhttp3.RequestBody?,
    ): Request {
        val builder = Request.Builder().url(url).method(method, body)
        for ((k, v) in headers) {
            builder.header(k, v)
        }
        return builder.build()
    }

    private suspend fun execute(
        request: Request,
        maxBytes: Long,
        client: OkHttpClient = okHttp,
    ): HttpResult = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isCancelled) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    val bodyStr = when {
                        maxBytes == 0L -> ""
                        maxBytes == Long.MAX_VALUE -> resp.body.string()
                        else -> String(readUpToBytes(resp.body.byteStream(), maxBytes), Charsets.UTF_8)
                    }
                    if (!cont.isCancelled) {
                        cont.resume(
                            HttpResult(
                                statusCode = resp.code,
                                body = bodyStr,
                                headers = resp.headers.toMultimap(),
                            ),
                        )
                    }
                }
            }
        })
    }

    private suspend fun executeBytes(
        request: Request,
        maxBytes: Long,
        client: OkHttpClient = okHttp,
    ): HttpBinaryResult = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isCancelled) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    val data = if (maxBytes == Long.MAX_VALUE) {
                        resp.body.bytes()
                    } else {
                        readUpToBytes(resp.body.byteStream(), maxBytes)
                    }
                    if (!cont.isCancelled) {
                        cont.resume(
                            HttpBinaryResult(
                                statusCode = resp.code,
                                bytes = data,
                                headers = resp.headers.toMultimap(),
                            ),
                        )
                    }
                }
            }
        })
    }

    private fun readUpToBytes(stream: java.io.InputStream?, maxBytes: Long): ByteArray {
        if (stream == null || maxBytes <= 0L) return ByteArray(0)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var remaining = maxBytes
        while (remaining > 0) {
            val read = stream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (read <= 0) break
            out.write(buf, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val FORM_MEDIA = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()

        fun urlEncode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
