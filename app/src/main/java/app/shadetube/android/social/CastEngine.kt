package app.shadetube.android.social

import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

enum class CastProtocol { CHROMECAST_V2, UPNP_DLNA_SONOS }

data class CastDevice(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val protocol: CastProtocol,
    val controlUrl: String = "",
)

/**
 * Pure-Kotlin LAN Cast Engine supporting:
 * - SSDP (239.255.255.250:1900) discovery for UPnP / DLNA / Sonos speakers
 * - mDNS (224.0.0.251:5353) discovery for Google Cast (_googlecast._tcp.local)
 * - CASTV2 TLS Port 8009 binary protobuf wire framing (CONNECT, LAUNCH CC1AD845, LOAD, PLAY/PAUSE/STOP)
 * - UPnP / DLNA / Sonos AVTransport:1 SOAP control (SetAVTransportURI, Play, Pause, Stop)
 */
class CastEngine(private val http: HttpClient) {
    private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
    val devices: StateFlow<List<CastDevice>> = _devices.asStateFlow()

    private val _activeDevice = MutableStateFlow<CastDevice?>(null)
    val activeDevice: StateFlow<CastDevice?> = _activeDevice.asStateFlow()

    private var castSocket: SSLSocket? = null
    private var castTransportId: String = ""

    suspend fun discoverDevices(timeoutMs: Int = 2_000): List<CastDevice> = withContext(Dispatchers.IO) {
        val found = linkedMapOf<String, CastDevice>()
        discoverSsdp(timeoutMs).forEach { found[it.id] = it }
        discoverMdnsCast(timeoutMs).forEach { found[it.id] = it }
        val list = found.values.toList()
        _devices.value = list
        list
    }

    suspend fun castStream(device: CastDevice, track: Track, streamUrl: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            disconnect()
            when (device.protocol) {
                CastProtocol.UPNP_DLNA_SONOS -> castViaUpnpSoap(device, track, streamUrl)
                CastProtocol.CHROMECAST_V2 -> castViaCastV2(device, track, streamUrl)
            }
            _activeDevice.value = device
        }
    }

    suspend fun pauseCast() = withContext(Dispatchers.IO) {
        val dev = _activeDevice.value ?: return@withContext
        when (dev.protocol) {
            CastProtocol.UPNP_DLNA_SONOS -> sendSoapAction(
                dev.controlUrl,
                "Pause",
                "<u:Pause xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID></u:Pause>",
            )
            CastProtocol.CHROMECAST_V2 -> sendCastJson(
                "urn:x-cast:com.google.cast.media",
                castTransportId.ifEmpty { "receiver-0" },
                """{"type":"PAUSE","requestId":4}""",
            )
        }
    }

    fun disconnect() {
        val dev = _activeDevice.value
        if (dev?.protocol == CastProtocol.UPNP_DLNA_SONOS && dev.controlUrl.isNotEmpty()) {
            runCatching {
                kotlinx.coroutines.runBlocking {
                    sendSoapAction(
                        dev.controlUrl,
                        "Stop",
                        "<u:Stop xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID></u:Stop>",
                    )
                }
            }
        }
        runCatching { castSocket?.close() }
        castSocket = null
        castTransportId = ""
        _activeDevice.value = null
    }

    private suspend fun discoverSsdp(timeoutMs: Int): List<CastDevice> {
        val out = mutableListOf<CastDevice>()
        val probe = buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: 239.255.255.250:1900\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            append("MX: 2\r\n")
            append("ST: urn:schemas-upnp-org:service:AVTransport:1\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)

        runCatching {
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                sock.send(DatagramPacket(probe, probe.size, InetAddress.getByName("239.255.255.250"), 1900))
                val buf = ByteArray(2048)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val resp = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val location = Regex("""(?im)^LOCATION:\s*(.+)$""").find(resp)?.groupValues?.get(1)?.trim().orEmpty()
                    if (location.isNotEmpty()) {
                        fetchUpnpDeviceInfo(location, pkt.address.hostAddress.orEmpty())?.let(out::add)
                    }
                }
            }
        }
        return out
    }

    private suspend fun fetchUpnpDeviceInfo(descUrl: String, host: String): CastDevice? {
        val resp = runCatching { http.getLimited(descUrl, maxBytes = 64 * 1024, timeoutMs = 2_000L) }.getOrNull() ?: return null
        if (!resp.isSuccess) return null
        val xml = resp.body
        val name = Regex("""<friendlyName>(.*?)</friendlyName>""").find(xml)?.groupValues?.get(1)?.trim() ?: "DLNA Speaker ($host)"
        val avSection = xml.substringAfter("AVTransport:1", "")
        val ctrlPath = Regex("""<controlURL>(.*?)</controlURL>""").find(avSection)?.groupValues?.get(1)?.trim().orEmpty()
        if (ctrlPath.isEmpty()) return null
        val uri = java.net.URI(descUrl)
        val port = if (uri.port > 0) uri.port else 80
        val controlUrl = if (ctrlPath.startsWith("http")) ctrlPath else "${uri.scheme}://${uri.host}:$port/${ctrlPath.trimStart('/')}"
        return CastDevice(id = "upnp:$host:$port", name = name, host = host, port = port, protocol = CastProtocol.UPNP_DLNA_SONOS, controlUrl = controlUrl)
    }

    private fun discoverMdnsCast(timeoutMs: Int): List<CastDevice> {
        val out = mutableListOf<CastDevice>()
        // Standard DNS PTR query for _googlecast._tcp.local
        val query = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0))
            for (label in listOf("_googlecast", "_tcp", "local")) {
                write(label.length)
                write(label.toByteArray(Charsets.US_ASCII))
            }
            write(0) // root
            write(byteArrayOf(0, 12, 0, 1)) // QTYPE=PTR, QCLASS=IN
        }.toByteArray()

        runCatching {
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                sock.send(DatagramPacket(query, query.size, InetAddress.getByName("224.0.0.251"), 5353))
                val buf = ByteArray(2048)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val raw = String(pkt.data, 0, pkt.length, Charsets.ISO_8859_1)
                    if (raw.contains("_googlecast", ignoreCase = true)) {
                        val fn = Regex("""fn=([^\u0000-\u001F]{2,48})""").find(raw)?.groupValues?.get(1)?.trim()
                        val host = pkt.address.hostAddress.orEmpty()
                        if (host.isNotEmpty()) {
                            out.add(
                                CastDevice(
                                    id = "cast:$host",
                                    name = fn ?: "Chromecast ($host)",
                                    host = host,
                                    port = 8009,
                                    protocol = CastProtocol.CHROMECAST_V2,
                                ),
                            )
                        }
                    }
                }
            }
        }
        return out
    }

    private suspend fun castViaUpnpSoap(device: CastDevice, track: Track, streamUrl: String) {
        val escUrl = streamUrl.replace("&", "&amp;").replace("<", "&lt;")
        val escTitle = track.name.replace("&", "&amp;").replace("<", "&lt;")
        val setUriBody = """
            <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
              <InstanceID>0</InstanceID>
              <CurrentURI>$escUrl</CurrentURI>
              <CurrentURIMetaData>&lt;DIDL-Lite xmlns=&quot;urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/&quot; xmlns:dc=&quot;http://purl.org/dc/elements/1.1/&quot;&gt;&lt;item id=&quot;1&quot;&gt;&lt;dc:title&gt;$escTitle&lt;/dc:title&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</CurrentURIMetaData>
            </u:SetAVTransportURI>
        """.trimIndent()
        sendSoapAction(device.controlUrl, "SetAVTransportURI", setUriBody)
        sendSoapAction(
            device.controlUrl,
            "Play",
            """<u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play>""",
        )
    }

    private suspend fun sendSoapAction(controlUrl: String, action: String, innerBody: String) {
        val envelope = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>$innerBody</s:Body></s:Envelope>"""
        http.postBytes(
            url = controlUrl,
            bytes = envelope.toByteArray(Charsets.UTF_8),
            contentType = "text/xml; charset=\"utf-8\"",
            headers = mapOf("SOAPACTION" to "\"urn:schemas-upnp-org:service:AVTransport:1#$action\""),
        )
    }

    private fun castViaCastV2(device: CastDevice, track: Track, streamUrl: String) {
        // Chromecast uses self-signed local LAN device certificates on port 8009
        val trustLocal = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            },
        )
        val ctx = SSLContext.getInstance("TLS").apply { init(null, trustLocal, SecureRandom()) }
        val sock = ctx.socketFactory.createSocket(device.host, device.port) as SSLSocket
        sock.soTimeout = 5_000
        sock.startHandshake()
        castSocket = sock

        sendCastJson("urn:x-cast:com.google.cast.tp.connection", "receiver-0", """{"type":"CONNECT"}""")
        sendCastJson("urn:x-cast:com.google.cast.receiver", "receiver-0", """{"type":"LAUNCH","appId":"CC1AD845","requestId":1}""")
        val art = track.album.images.bestUrl(512).orEmpty()
        val loadJson = """{"type":"LOAD","requestId":2,"autoplay":true,"media":{"contentId":"$streamUrl","streamType":"BUFFERED","contentType":"audio/mp4","metadata":{"metadataType":3,"title":"${track.name.replace("\"", "")}","artist":"${track.artistLine.replace("\"", "")}","images":[{"url":"$art"}]}}}"""
        sendCastJson("urn:x-cast:com.google.cast.media", "receiver-0", loadJson)
    }

    private fun sendCastJson(namespace: String, destId: String, jsonPayload: String) {
        val sock = castSocket ?: return
        val frame = encodeCastV2Frame(namespace, "sender-0", destId, jsonPayload)
        sock.outputStream.write(frame)
        sock.outputStream.flush()
    }

    companion object {
        /**
         * Encodes a length-prefixed CASTV2 protobuf CastMessage (4-byte BE length + protobuf payload).
         */
        fun encodeCastV2Frame(namespace: String, sourceId: String, destId: String, payloadUtf8: String): ByteArray {
            val pb = ByteArrayOutputStream()
            fun writeVarint(v: Int) {
                var x = v
                while ((x and 0x7F.inv()) != 0) {
                    pb.write((x and 0x7F) or 0x80)
                    x = x ushr 7
                }
                pb.write(x and 0x7F)
            }
            fun writeStr(fieldNum: Int, value: String) {
                val b = value.toByteArray(Charsets.UTF_8)
                writeVarint((fieldNum shl 3) or 2)
                writeVarint(b.size)
                pb.write(b)
            }
            // field 1: protocol_version = CASTV2_1_0 (0)
            writeVarint((1 shl 3) or 0); writeVarint(0)
            writeStr(2, sourceId)
            writeStr(3, destId)
            writeStr(4, namespace)
            // field 5: payload_type = STRING (0)
            writeVarint((5 shl 3) or 0); writeVarint(0)
            writeStr(6, payloadUtf8)

            val body = pb.toByteArray()
            return ByteBuffer.allocate(4 + body.size).order(ByteOrder.BIG_ENDIAN).putInt(body.size).put(body).array()
        }
    }
}
