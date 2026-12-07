package app.shadetube.android.social

import android.content.Context
import app.shadetube.android.model.bestUrl
import app.shadetube.android.playback.PlaybackController
import app.shadetube.android.playback.PlaybackUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class WebRemoteUiState(
    val running: Boolean = false,
    val url: String = "",
    val pairingUrl: String = "",
    val pairedDevicesCount: Int = 0,
)

/**
 * Pure-Kotlin LAN HTTP/1.1 + SSE Wi-Fi Web Remote server serving bundled upstream `assets/remote/`:
 * - Opens port 48484+ on LAN Wi-Fi
 * - One-time QR pairing (`/#p=<secret>`) -> `POST /api/pair` issues 32-byte Bearer token (brute-force guarded)
 * - Live SSE `/api/events`, state `/api/state`, commands `/api/cmd`, translations `/api/i18n`, `/api/unpair`
 */
class WebRemoteServer(
    private val context: Context,
    private val playback: PlaybackController,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rng = SecureRandom()
    private val json = Json { ignoreUnknownKeys = true }

    private val _state = MutableStateFlow(WebRemoteUiState())
    val state: StateFlow<WebRemoteUiState> = _state.asStateFlow()

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var pairingSecret: String = ""
    private val issuedTokens = ConcurrentHashMap.newKeySet<String>()
    private val failedAttempts = AtomicInteger(0)

    fun start(): WebRemoteUiState {
        if (_state.value.running) return _state.value
        pairingSecret = randomHex(12)
        failedAttempts.set(0)
        val sock = openServerPort() ?: return _state.value
        serverSocket = sock
        val ip = detectLanIpv4()
        val baseUrl = "http://$ip:${sock.localPort}"
        val pairUrl = "$baseUrl/#p=$pairingSecret"
        _state.value = WebRemoteUiState(running = true, url = baseUrl, pairingUrl = pairUrl, pairedDevicesCount = issuedTokens.size)

        acceptJob = scope.launch {
            while (isActive && !sock.isClosed) {
                val client = runCatching { sock.accept() }.getOrNull() ?: break
                launch { handleClient(client) }
            }
        }
        return _state.value
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        issuedTokens.clear()
        _state.value = WebRemoteUiState()
    }

    private fun openServerPort(): ServerSocket? {
        for (port in 48484..48500) {
            runCatching { return ServerSocket(port) }
        }
        return runCatching { ServerSocket(0) }.getOrNull()
    }

    private suspend fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val out = socket.getOutputStream()
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val c = line.indexOf(':')
                if (c > 0) headers[line.substring(0, c).trim().lowercase(java.util.Locale.ROOT)] = line.substring(c + 1).trim()
            }
            val contentLen = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65_536) ?: 0
            val bodyChars = CharArray(contentLen)
            var read = 0
            while (read < contentLen) {
                val n = reader.read(bodyChars, read, contentLen - read)
                if (n <= 0) break
                read += n
            }
            val body = String(bodyChars, 0, read)

            when {
                path == "/" || path == "/index.html" -> serveAsset(out, "remote/index.html", "text/html; charset=utf-8")
                path == "/app.js" -> serveAsset(out, "remote/app.js", "application/javascript; charset=utf-8")
                path == "/app.css" -> serveAsset(out, "remote/app.css", "text/css; charset=utf-8")
                path == "/api/i18n" -> writeJson(out, 200, """{"remote_title":"ShadeTube Remote","play":"Play","pause":"Pause","queue":"Queue"}""")
                path == "/api/pair" && method == "POST" -> handlePair(out, body)
                !isAuthorized(headers) -> writeJson(out, 401, """{"error":"unauthorized"}""")
                path == "/api/state" -> writeJson(out, 200, serializeState(playback.uiState.value))
                path == "/api/cmd" && method == "POST" -> {
                    handleCommand(body)
                    writeJson(out, 200, serializeState(playback.uiState.value))
                }
                path == "/api/unpair" && method == "POST" -> {
                    headers["authorization"]?.removePrefix("Bearer ")?.let { issuedTokens.remove(it) }
                    _state.value = _state.value.copy(pairedDevicesCount = issuedTokens.size)
                    writeJson(out, 200, """{"ok":true}""")
                }
                path == "/api/events" -> handleSse(socket, out)
                else -> writeJson(out, 404, """{"error":"not_found"}""")
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun handlePair(out: OutputStream, body: String) {
        if (failedAttempts.get() >= 5) {
            writeJson(out, 429, """{"error":"too_many_attempts"}""")
            return
        }
        val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val secret = (obj?.get("secret") as? JsonPrimitive)?.content
            ?: (obj?.get("code") as? JsonPrimitive)?.content.orEmpty()
        if (secret != pairingSecret || pairingSecret.isEmpty()) {
            failedAttempts.incrementAndGet()
            writeJson(out, 403, """{"error":"invalid_secret"}""")
            return
        }
        val token = randomHex(32)
        issuedTokens.add(token)
        _state.value = _state.value.copy(pairedDevicesCount = issuedTokens.size)
        writeJson(out, 200, """{"token":"$token"}""")
    }

    private fun isAuthorized(headers: Map<String, String>): Boolean {
        val auth = headers["authorization"] ?: return false
        if (!auth.startsWith("Bearer ")) return false
        return auth.removePrefix("Bearer ").trim() in issuedTokens
    }

    private fun handleCommand(body: String) {
        val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return
        when ((obj["cmd"] as? JsonPrimitive)?.content.orEmpty()) {
            "toggle", "play", "pause" -> playback.togglePlayPause()
            "next" -> playback.skipNext()
            "prev", "previous" -> playback.skipPrevious()
            "shuffle" -> playback.toggleShuffle()
            "repeat" -> playback.cycleRepeatMode()
            "seek" -> {
                val pos = (obj["positionMs"] as? JsonPrimitive)?.longOrNull
                    ?: (obj["ms"] as? JsonPrimitive)?.longOrNull ?: return
                playback.seekTo(pos)
            }
        }
    }

    private suspend fun handleSse(socket: Socket, out: OutputStream) {
        socket.soTimeout = 0
        val head = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: keep-alive\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.flush()
        while (!socket.isClosed) {
            val payload = "data: ${serializeState(playback.uiState.value)}\n\n"
            out.write(payload.toByteArray(Charsets.UTF_8))
            out.flush()
            delay(1_000L)
        }
    }

    private fun serializeState(s: PlaybackUiState): String = buildJsonObject {
        put("playing", s.isPlaying)
        put("positionMs", s.positionMs)
        put("durationMs", s.durationMs)
        put("shuffle", s.shuffleEnabled)
        put("repeat", s.repeatMode)
        s.currentTrack?.let { t ->
            put(
                "track",
                buildJsonObject {
                    put("id", t.id)
                    put("name", t.name)
                    put("artist", t.artistLine)
                    put("album", t.album.name)
                    put("cover", t.album.images.bestUrl(320).orEmpty())
                },
            )
        }
        put(
            "queue",
            buildJsonArray {
                s.queue.take(30).forEach { q ->
                    add(buildJsonObject { put("id", q.id); put("name", q.name); put("artist", q.artistLine) })
                }
            },
        )
    }.toString()

    private fun serveAsset(out: OutputStream, assetPath: String, contentType: String) {
        val bytes = runCatching { context.assets.open(assetPath).use { it.readBytes() } }.getOrNull()
        if (bytes == null) {
            writeJson(out, 404, """{"error":"asset_missing"}""")
            return
        }
        val head = "HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-cache\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun writeJson(out: OutputStream, code: Int, body: String) {
        val b = body.toByteArray(Charsets.UTF_8)
        val status = when (code) {
            200 -> "OK"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            429 -> "Too Many Requests"
            else -> "Error"
        }
        val head = "HTTP/1.1 $code $status\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${b.size}\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(b)
        out.flush()
    }

    private fun randomHex(byteCount: Int): String =
        ByteArray(byteCount).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun detectLanIpv4(): String {
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) return a.hostAddress ?: continue
                }
            }
        }
        return "127.0.0.1"
    }
}
