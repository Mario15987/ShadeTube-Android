package app.shadetube.android.social

import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.Track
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Upstream-compatible E2EE cryptographic primitives for Listen Together & Blend:
 * - AES-256-GCM wire envelope: 'J' | 0x01 | nonce(12) | ciphertext | tag(16), AAD = "STJ1|" + topic
 * - ECDH P-256 ephemeral key exchange + HKDF-SHA256 room key derivation/rotation
 * - Pure MQTT 3.1.1 packet encoder/decoder over WebSocket binary frames
 */
object JamCrypto {
    private val rng = SecureRandom()

    fun randomKey32(): ByteArray = ByteArray(32).also { rng.nextBytes(it) }

    fun randomRoomCode(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return buildString(8) { repeat(8) { append(alphabet[rng.nextInt(alphabet.length)]) } }
    }

    fun encodeBase64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decodeBase64Url(str: String): ByteArray =
        Base64.getUrlDecoder().decode(str)

    fun encryptEnvelope(key32: ByteArray, topic: String, plaintext: ByteArray): ByteArray {
        val nonce = ByteArray(12).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("STJ1|$topic".toByteArray(Charsets.UTF_8))
        val ctAndTag = cipher.doFinal(plaintext)
        val out = ByteArray(2 + 12 + ctAndTag.size)
        out[0] = 'J'.code.toByte()
        out[1] = 0x01
        nonce.copyInto(out, 2)
        ctAndTag.copyInto(out, 14)
        return out
    }

    fun decryptEnvelope(key32: ByteArray, topic: String, envelope: ByteArray): ByteArray? {
        if (envelope.size < 2 + 12 + 16) return null
        if (envelope[0] != 'J'.code.toByte() || envelope[1] != 0x01.toByte()) return null
        val nonce = envelope.copyOfRange(2, 14)
        val ctAndTag = envelope.copyOfRange(14, envelope.size)
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD("STJ1|$topic".toByteArray(Charsets.UTF_8))
            cipher.doFinal(ctAndTag)
        }.getOrNull()
    }

    fun generateEcdhP256KeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), rng)
        return kpg.generateKeyPair()
    }

    fun deriveEcdhRoomKey(localKeyPair: KeyPair, remotePublicKeyX509: ByteArray, salt: ByteArray): ByteArray {
        val kf = KeyFactory.getInstance("EC")
        val remotePub = kf.generatePublic(X509EncodedKeySpec(remotePublicKeyX509))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(localKeyPair.private)
        ka.doPhase(remotePub, true)
        val shared = ka.generateSecret()
        // HKDF-SHA256 Extract + Expand (32 bytes)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(shared)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update("ShadeTube-Jam-Key-v1".toByteArray(Charsets.UTF_8))
        mac.update(1.toByte())
        return mac.doFinal()
    }
}

object Mqtt311Codec {
    fun encodeConnect(clientId: String, keepAliveSec: Int = 30): ByteArray {
        val varHeader = ByteArrayOutputStream().apply {
            writeUtf8("MQTT")
            write(4) // 3.1.1
            write(0x02) // Clean Session
            write((keepAliveSec ushr 8) and 0xFF)
            write(keepAliveSec and 0xFF)
            writeUtf8(clientId)
        }.toByteArray()
        return wrapPacket(0x10, varHeader)
    }

    fun encodeSubscribe(packetId: Int, topic: String): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            write((packetId ushr 8) and 0xFF)
            write(packetId and 0xFF)
            writeUtf8(topic)
            write(0) // QoS 0
        }.toByteArray()
        return wrapPacket(0x82, payload)
    }

    fun encodePublish(topic: String, body: ByteArray): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            writeUtf8(topic)
            write(body)
        }.toByteArray()
        return wrapPacket(0x30, payload)
    }

    fun encodePingReq(): ByteArray = byteArrayOf(0xC0.toByte(), 0x00)

    data class MqttPublishMessage(val topic: String, val payload: ByteArray)

    fun decodePackets(bytes: ByteArray): List<MqttPublishMessage> {
        val out = mutableListOf<MqttPublishMessage>()
        var pos = 0
        while (pos + 2 <= bytes.size) {
            val type = (bytes[pos].toInt() and 0xF0) ushr 4
            val qos = (bytes[pos].toInt() and 0x06) ushr 1
            pos++
            var remLen = 0
            var mult = 1
            while (pos < bytes.size) {
                val b = bytes[pos++].toInt() and 0xFF
                remLen += (b and 0x7F) * mult
                mult *= 128
                if ((b and 0x80) == 0) break
            }
            if (pos + remLen > bytes.size) break
            if (type == 3 && remLen >= 2) { // PUBLISH
                val tLen = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
                val tStart = pos + 2
                val pStart = tStart + tLen + (if (qos > 0) 2 else 0)
                if (pStart <= pos + remLen) {
                    val topic = String(bytes, tStart, tLen, Charsets.UTF_8)
                    val payload = bytes.copyOfRange(pStart, pos + remLen)
                    out.add(MqttPublishMessage(topic, payload))
                }
            }
            pos += remLen
        }
        return out
    }

    private fun wrapPacket(firstByte: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(5 + body.size)
        out.write(firstByte)
        var x = body.size
        do {
            var b = x and 0x7F
            x = x ushr 7
            if (x > 0) b = b or 0x80
            out.write(b)
        } while (x > 0)
        out.write(body)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeUtf8(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        write((b.size ushr 8) and 0xFF)
        write(b.size and 0xFF)
        write(b)
    }
}

@Serializable
data class JamSyncMessage(
    val type: String, // state | ping | pong | join | chat | blend_offer
    val senderId: String,
    val senderName: String = "",
    val track: Track? = null,
    val positionMs: Long = 0L,
    val isPlaying: Boolean = false,
    val speed: Float = 1f,
    val wallTimeMs: Long = 0L,
    val t0: Long = 0L,
    val t1: Long = 0L,
    val t2: Long = 0L,
    val allowGuestControl: Boolean = false,
    val blendProfile: BlendTasteProfile? = null,
)

data class JamSessionUiState(
    val connected: Boolean = false,
    val isHost: Boolean = false,
    val roomCode: String = "",
    val inviteLink: String = "",
    val peerCount: Int = 0,
    val peers: List<String> = emptyList(),
    val clockOffsetMs: Long = 0L,
    val allowGuestControl: Boolean = false,
    val statusMessage: String = "",
)

/**
 * Serverless E2EE Listen Together & Blend manager over MQTT 3.1.1 / WSS.
 */
class ListenTogetherManager(private val http: HttpClient) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val localSenderId = "st_${JamCrypto.randomRoomCode()}"

    private val _state = MutableStateFlow(JamSessionUiState())
    val state: StateFlow<JamSessionUiState> = _state.asStateFlow()

    private val _pendingBlendOffer = MutableStateFlow<BlendTasteProfile?>(null)
    val pendingBlendOffer: StateFlow<BlendTasteProfile?> = _pendingBlendOffer.asStateFlow()

    private var ws: WebSocket? = null
    private var pingJob: Job? = null
    private var roomKey: ByteArray = ByteArray(0)
    private var roomTopic: String = ""
    private var localDisplayName: String = "Listener"
    private val knownPeers = linkedMapOf<String, String>()

    var onRemotePlaybackSync: ((track: Track?, positionMs: Long, isPlaying: Boolean, speed: Float) -> Unit)? = null

    fun createRoom(displayName: String, isBlend: Boolean = false, allowGuestControl: Boolean = false): String {
        leaveRoom()
        localDisplayName = displayName.ifBlank { "Host" }
        val code = JamCrypto.randomRoomCode()
        val key = JamCrypto.randomKey32()
        val schemePath = if (isBlend) "blend" else "jam"
        val link = "shadetube://$schemePath/$code#k=${JamCrypto.encodeBase64Url(key)}"
        connectInternal(code, key, link, isHost = true, allowGuestControl = allowGuestControl, isBlend = isBlend)
        return link
    }

    fun joinRoomByLink(inviteLink: String, displayName: String): Boolean {
        val m = Regex("""shadetube://(jam|blend)/([A-Za-z0-9_-]+)#k=([A-Za-z0-9_-]+)""").find(inviteLink.trim())
            ?: return false
        val isBlend = m.groupValues[1] == "blend"
        val code = m.groupValues[2]
        val key = runCatching { JamCrypto.decodeBase64Url(m.groupValues[3]) }.getOrNull()
            ?.takeIf { it.size == 32 } ?: return false
        leaveRoom()
        localDisplayName = displayName.ifBlank { "Guest" }
        connectInternal(code, key, inviteLink.trim(), isHost = false, allowGuestControl = false, isBlend = isBlend)
        return true
    }

    fun broadcastPlaybackState(track: Track?, positionMs: Long, isPlaying: Boolean, speed: Float) {
        val s = _state.value
        if (!s.connected) return
        if (!s.isHost && !s.allowGuestControl) return
        publishMessage(
            JamSyncMessage(
                type = "state",
                senderId = localSenderId,
                senderName = localDisplayName,
                track = track,
                positionMs = positionMs,
                isPlaying = isPlaying,
                speed = speed,
                wallTimeMs = System.currentTimeMillis() + s.clockOffsetMs,
                allowGuestControl = s.allowGuestControl,
            ),
        )
    }

    fun sendBlendProfile(profile: BlendTasteProfile) {
        if (!_state.value.connected) return
        publishMessage(
            JamSyncMessage(
                type = "blend_offer",
                senderId = localSenderId,
                senderName = profile.displayName,
                blendProfile = profile,
            ),
        )
    }

    fun setAllowGuestControl(allow: Boolean) {
        if (!_state.value.isHost) return
        _state.value = _state.value.copy(allowGuestControl = allow)
    }

    fun dismissBlendOffer() {
        _pendingBlendOffer.value = null
    }

    fun leaveRoom() {
        pingJob?.cancel()
        pingJob = null
        runCatching { ws?.close(1000, "leave") }
        ws = null
        knownPeers.clear()
        _state.value = JamSessionUiState()
    }

    private fun connectInternal(
        code: String,
        key: ByteArray,
        inviteLink: String,
        isHost: Boolean,
        allowGuestControl: Boolean,
        isBlend: Boolean,
    ) {
        roomKey = key
        val prefix = if (isBlend) "shadetube/blend/v1" else "shadetube/jam/v1"
        val topicHash = MessageDigest.getInstance("SHA-256").digest("$code|${JamCrypto.encodeBase64Url(key)}".toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
        roomTopic = "$prefix/$topicHash"
        _state.value = JamSessionUiState(
            connected = false,
            isHost = isHost,
            roomCode = code,
            inviteLink = inviteLink,
            allowGuestControl = allowGuestControl,
            statusMessage = "Connecting to broker…",
        )
        connectBroker(0)
    }

    private fun connectBroker(brokerIdx: Int) {
        val url = BROKERS[brokerIdx % BROKERS.size]
        val req = Request.Builder()
            .url(url)
            .header("Sec-WebSocket-Protocol", "mqtt")
            .build()
        ws = http.okHttp.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(Mqtt311Codec.encodeConnect(localSenderId).toByteString())
                    webSocket.send(Mqtt311Codec.encodeSubscribe(1, roomTopic).toByteString())
                    _state.value = _state.value.copy(connected = true, statusMessage = "Encrypted room active (AES-256-GCM)")
                    publishMessage(JamSyncMessage(type = "join", senderId = localSenderId, senderName = localDisplayName))
                    if (!_state.value.isHost) {
                        publishMessage(JamSyncMessage(type = "ping", senderId = localSenderId, t0 = System.currentTimeMillis()))
                    }
                    pingJob?.cancel()
                    pingJob = scope.launch {
                        while (isActive) {
                            delay(22_000L)
                            webSocket.send(Mqtt311Codec.encodePingReq().toByteString())
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val msgs = Mqtt311Codec.decodePackets(bytes.toByteArray())
                    for (m in msgs) {
                        val plain = JamCrypto.decryptEnvelope(roomKey, roomTopic, m.payload) ?: continue
                        val sync = runCatching { json.decodeFromString<JamSyncMessage>(plain.toString(Charsets.UTF_8)) }.getOrNull()
                            ?: continue
                        if (sync.senderId == localSenderId) continue
                        handleIncoming(sync)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (ws !== webSocket) return
                    if (brokerIdx + 1 < BROKERS.size) {
                        connectBroker(brokerIdx + 1)
                    } else {
                        _state.value = _state.value.copy(connected = false, statusMessage = t.message ?: "Disconnected")
                    }
                }
            },
        )
    }

    private fun handleIncoming(msg: JamSyncMessage) {
        if (msg.senderName.isNotEmpty()) {
            knownPeers[msg.senderId] = msg.senderName
            _state.value = _state.value.copy(peerCount = knownPeers.size, peers = knownPeers.values.toList())
        }
        when (msg.type) {
            "ping" -> {
                val now = System.currentTimeMillis()
                publishMessage(JamSyncMessage(type = "pong", senderId = localSenderId, senderName = localDisplayName, t0 = msg.t0, t1 = now, t2 = now))
            }
            "pong" -> {
                val t3 = System.currentTimeMillis()
                val offset = computeNtpClockOffset(msg.t0, msg.t1, msg.t2, t3)
                _state.value = _state.value.copy(clockOffsetMs = offset)
            }
            "state" -> {
                val elapsed = if (msg.isPlaying && msg.wallTimeMs > 0L) {
                    ((System.currentTimeMillis() + _state.value.clockOffsetMs) - msg.wallTimeMs).coerceIn(0L, 15_000L)
                } else 0L
                val targetPos = msg.positionMs + (elapsed * msg.speed).toLong()
                _state.value = _state.value.copy(allowGuestControl = msg.allowGuestControl)
                onRemotePlaybackSync?.invoke(msg.track, targetPos, msg.isPlaying, msg.speed)
            }
            "blend_offer" -> {
                msg.blendProfile?.let { _pendingBlendOffer.value = it }
            }
        }
    }

    private fun publishMessage(msg: JamSyncMessage) {
        val sock = ws ?: return
        if (roomKey.size != 32 || roomTopic.isEmpty()) return
        val plaintext = json.encodeToString(msg).toByteArray(Charsets.UTF_8)
        val env = JamCrypto.encryptEnvelope(roomKey, roomTopic, plaintext)
        sock.send(Mqtt311Codec.encodePublish(roomTopic, env).toByteString())
    }

    companion object {
        private val BROKERS = listOf(
            "wss://broker.emqx.io:8084/mqtt",
            "wss://test.mosquitto.org:8081/mqtt",
            "wss://broker.hivemq.com:8884/mqtt",
        )

        fun computeNtpClockOffset(t0: Long, t1: Long, t2: Long, t3: Long): Long =
            ((t1 - t0) + (t2 - t3)) / 2L
    }
}

// ==================== SERVERLESS BLEND ====================

@Serializable
data class BlendTasteProfile(
    val displayName: String,
    val topArtists: List<String>,
    val topTracks: List<Track>,
)

data class BlendResult(
    val title: String,
    val matchScorePercent: Int,
    val sharedArtists: List<String>,
    val mergedTracks: List<Track>,
)

object BlendEngine {
    /**
     * Deterministic taste-match score (0..100%) and alternating interleaved track merge between two peers.
     */
    fun mergeProfiles(a: BlendTasteProfile, b: BlendTasteProfile): BlendResult {
        val artistsA = a.topArtists.map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
        val artistsB = b.topArtists.map { it.trim().lowercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
        val sharedArtistsLower = artistsA.intersect(artistsB)
        val unionArtists = artistsA.union(artistsB)

        val tracksA = a.topTracks.map { "${it.artistLine.lowercase(java.util.Locale.ROOT)}|${it.name.lowercase(java.util.Locale.ROOT)}" }.toSet()
        val tracksB = b.topTracks.map { "${it.artistLine.lowercase(java.util.Locale.ROOT)}|${it.name.lowercase(java.util.Locale.ROOT)}" }.toSet()
        val sharedTracks = tracksA.intersect(tracksB)
        val unionTracks = tracksA.union(tracksB)

        val artistJaccard = if (unionArtists.isEmpty()) 0.0 else sharedArtistsLower.size.toDouble() / unionArtists.size
        val trackJaccard = if (unionTracks.isEmpty()) 0.0 else sharedTracks.size.toDouble() / unionTracks.size
        // Friendly calibrated curve matching Blend scores (25% baseline + weighted overlap up to 100%)
        val score = ((0.25 + artistJaccard * 0.55 + trackJaccard * 0.45) * 100.0).toInt().coerceIn(0, 100)

        val sharedDisplay = a.topArtists.filter { it.trim().lowercase(java.util.Locale.ROOT) in sharedArtistsLower }.distinct()
        val merged = mutableListOf<Track>()
        val seen = HashSet<String>()
        val maxLen = maxOf(a.topTracks.size, b.topTracks.size)
        for (i in 0 until maxLen) {
            a.topTracks.getOrNull(i)?.let { t ->
                val k = "${t.artistLine.lowercase(java.util.Locale.ROOT)}|${t.name.lowercase(java.util.Locale.ROOT)}"
                if (seen.add(k)) merged.add(t)
            }
            b.topTracks.getOrNull(i)?.let { t ->
                val k = "${t.artistLine.lowercase(java.util.Locale.ROOT)}|${t.name.lowercase(java.util.Locale.ROOT)}"
                if (seen.add(k)) merged.add(t)
            }
        }
        return BlendResult(
            title = "${a.displayName} + ${b.displayName}",
            matchScorePercent = score,
            sharedArtists = sharedDisplay,
            mergedTracks = merged.take(50),
        )
    }
}
