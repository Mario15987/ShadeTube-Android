package app.shadetube.android.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

enum class ProxyMode { SYSTEM, OFF, HTTP, SOCKS5 }

data class ProxyConfig(
    val mode: ProxyMode = ProxyMode.SYSTEM,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String = "",
    val bypassLocal: Boolean = true,
) {
    val cleanHost: String get() = host.trim()

    fun isValidForNamed(): Boolean {
        if (mode != ProxyMode.HTTP && mode != ProxyMode.SOCKS5) return true
        val h = cleanHost
        if (h.isEmpty() || h.length > 255) return false
        if (h.any { it <= ' ' || it == '/' || it == '@' || it == '\\' }) return false
        return port in 1..65535
    }
}

data class ProxyTestResult(
    val ok: Boolean,
    val latencyMs: Long = 0L,
    val statusCode: Int = 0,
    val message: String,
)

object ProxySupport {
    private val LOCAL_SUFFIXES = listOf(
        ".localhost",
        ".local",
        ".lan",
        ".home.arpa",
        ".internal",
        ".localdomain",
        ".home",
    )

    /**
     * Zero-DNS check matching upstream core/Proxy.cpp isLocalName().
     */
    fun isLocalName(rawHost: String): Boolean {
        var host = rawHost.trim().lowercase(Locale.ROOT)
        if (host.startsWith('[') && host.endsWith(']')) {
            host = host.substring(1, host.length - 1)
        }
        val zoneIdx = host.indexOf('%')
        if (zoneIdx >= 0) host = host.substring(0, zoneIdx)
        if (host.isEmpty()) return true
        if (host == "localhost") return true
        if (isIpLiteral(host)) return isLocalIpLiteral(host)
        if ('.' !in host) return true
        return LOCAL_SUFFIXES.any { host.endsWith(it) }
    }

    fun isPublicUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host ?: return false
        return !isLocalName(host)
    }

    fun configureClient(builder: OkHttpClient.Builder, config: ProxyConfig): OkHttpClient.Builder {
        return when (config.mode) {
            ProxyMode.SYSTEM -> builder // OkHttp uses ProxySelector.getDefault()
            ProxyMode.OFF -> builder.proxy(Proxy.NO_PROXY)
            ProxyMode.HTTP -> {
                if (!config.isValidForNamed()) {
                    return builder.socketFactory(FailClosedSocketFactory("Invalid HTTP proxy configuration"))
                }
                val httpProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(config.cleanHost, config.port))
                builder.proxySelector(object : ProxySelector() {
                    override fun select(uri: URI?): List<Proxy> {
                        val h = uri?.host.orEmpty()
                        return if (config.bypassLocal && isLocalName(h)) listOf(Proxy.NO_PROXY) else listOf(httpProxy)
                    }

                    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
                })
                if (config.username.isNotEmpty() || config.password.isNotEmpty()) {
                    builder.proxyAuthenticator(object : Authenticator {
                        override fun authenticate(route: Route?, response: Response): Request? {
                            if (response.request.header("Proxy-Authorization") != null) return null
                            val cred = Credentials.basic(config.username, config.password, Charsets.UTF_8)
                            return response.request.newBuilder()
                                .header("Proxy-Authorization", cred)
                                .build()
                        }
                    })
                }
                builder
            }
            ProxyMode.SOCKS5 -> {
                if (!config.isValidForNamed()) {
                    return builder.socketFactory(FailClosedSocketFactory("Invalid SOCKS5 proxy configuration"))
                }
                builder
                    .proxy(Proxy.NO_PROXY)
                    .dns(Socks5RemoteDns(config.bypassLocal))
                    .socketFactory(Socks5SocketFactory(config))
            }
        }
    }

    suspend fun testConnection(config: ProxyConfig): ProxyTestResult = withContext(Dispatchers.IO) {
        if ((config.mode == ProxyMode.HTTP || config.mode == ProxyMode.SOCKS5) && !config.isValidForNamed()) {
            return@withContext ProxyTestResult(ok = false, message = "Invalid proxy host or port")
        }
        val started = System.currentTimeMillis()
        try {
            val client = configureClient(
                OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .callTimeout(12, TimeUnit.SECONDS),
                config,
            ).build()
            val req = Request.Builder()
                .url("https://www.youtube.com/generate_204")
                .header("User-Agent", "Mozilla/5.0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val elapsed = System.currentTimeMillis() - started
                val ok = resp.code in 200..299
                ProxyTestResult(
                    ok = ok,
                    latencyMs = elapsed,
                    statusCode = resp.code,
                    message = if (ok) "OK (${elapsed} ms)" else "HTTP ${resp.code}",
                )
            }
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - started
            ProxyTestResult(
                ok = false,
                latencyMs = elapsed,
                message = e.message ?: e.javaClass.simpleName,
            )
        }
    }

    private fun isIpLiteral(host: String): Boolean {
        if (':' in host) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.all { it in '0'..'9' } && (p.toIntOrNull() ?: -1) in 0..255 }
    }

    private fun isLocalIpLiteral(host: String): Boolean {
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) {
            return true
        }
        val b = addr.address
        if (addr is Inet4Address && b.size == 4) {
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            if (b0 == 100 && b1 in 64..127) return true // CGNAT 100.64.0.0/10
            if (b0 == 0 || b0 == 127 || b0 == 10) return true
            if (b0 == 172 && b1 in 16..31) return true
            if (b0 == 192 && b1 == 168) return true
            if (b0 == 169 && b1 == 254) return true
        } else if (addr is Inet6Address && b.size == 16) {
            val b0 = b[0].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return true // ULA fc00::/7
            // IPv4-mapped ::ffff:a.b.c.d
            val v4Mapped = (0..9).all { b[it] == 0.toByte() } && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()
            if (v4Mapped) {
                val mapped = "${b[12].toInt() and 0xFF}.${b[13].toInt() and 0xFF}.${b[14].toInt() and 0xFF}.${b[15].toInt() and 0xFF}"
                return isLocalIpLiteral(mapped)
            }
        }
        return false
    }
}

private class FailClosedSocketFactory(private val reason: String) : SocketFactory() {
    override fun createSocket(): Socket = throw IOException(reason)
    override fun createSocket(host: String?, port: Int): Socket = throw IOException(reason)
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = throw IOException(reason)
    override fun createSocket(host: InetAddress?, port: Int): Socket = throw IOException(reason)
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = throw IOException(reason)
}

/**
 * Prevents local DNS leaks when SOCKS5h is enabled by returning a synthetic InetAddress
 * that carries the original hostname intact for ATYP=0x03 remote resolution on the proxy.
 */
private class Socks5RemoteDns(private val bypassLocal: Boolean) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (bypassLocal && ProxySupport.isLocalName(hostname)) {
            return Dns.SYSTEM.lookup(hostname)
        }
        val synthetic = InetAddress.getByAddress(hostname, byteArrayOf(198.toByte(), 51, 100, 1))
        return listOf(synthetic)
    }
}

private class Socks5SocketFactory(private val config: ProxyConfig) : SocketFactory() {
    override fun createSocket(): Socket = Socks5Socket(config)

    override fun createSocket(host: String, port: Int): Socket =
        Socks5Socket(config).apply { connect(InetSocketAddress.createUnresolved(host, port), 15_000) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        createSocket(host, port)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        Socks5Socket(config).apply { connect(InetSocketAddress(host, port), 15_000) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        createSocket(address, port)
}

/**
 * RFC 1928 + RFC 1929 SOCKS5h socket with remote hostname resolution (ATYP=0x03).
 */
private class Socks5Socket(private val config: ProxyConfig) : Socket() {
    override fun connect(endpoint: SocketAddress) {
        connect(endpoint, 15_000)
    }

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val target = endpoint as? InetSocketAddress
            ?: throw IOException("Unsupported SocketAddress: $endpoint")
        val targetHost = target.hostString ?: throw IOException("Missing target host")
        val targetPort = target.port

        if (config.bypassLocal && ProxySupport.isLocalName(targetHost)) {
            super.connect(InetSocketAddress(targetHost, targetPort), timeout)
            return
        }

        val effectiveTimeout = if (timeout > 0) timeout else 15_000
        super.connect(InetSocketAddress(config.cleanHost, config.port), effectiveTimeout)
        val prevSoTimeout = soTimeout
        soTimeout = effectiveTimeout

        try {
            val out = getOutputStream()
            val inp = DataInputStream(getInputStream())

            val hasAuth = config.username.isNotEmpty() || config.password.isNotEmpty()
            if (hasAuth) {
                out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
            } else {
                out.write(byteArrayOf(0x05, 0x01, 0x00))
            }
            out.flush()

            val ver = inp.readUnsignedByte()
            val method = inp.readUnsignedByte()
            if (ver != 0x05) throw IOException("SOCKS5 protocol error (ver=$ver)")

            when (method) {
                0x00 -> {}
                0x02 -> {
                    if (!hasAuth) throw IOException("SOCKS5 proxy requires authentication")
                    val uBytes = config.username.toByteArray(Charsets.UTF_8)
                    val pBytes = config.password.toByteArray(Charsets.UTF_8)
                    if (uBytes.size > 255 || pBytes.size > 255) {
                        throw IOException("SOCKS5 credentials exceed 255 bytes")
                    }
                    val authPacket = ByteArrayOutputStream(3 + uBytes.size + pBytes.size)
                    authPacket.write(0x01)
                    authPacket.write(uBytes.size)
                    authPacket.write(uBytes)
                    authPacket.write(pBytes.size)
                    authPacket.write(pBytes)
                    out.write(authPacket.toByteArray())
                    out.flush()

                    val authVer = inp.readUnsignedByte()
                    val authStatus = inp.readUnsignedByte()
                    if (authVer != 0x01 || authStatus != 0x00) {
                        throw IOException("SOCKS5 authentication failed")
                    }
                }
                0xFF -> throw IOException("SOCKS5 proxy rejected authentication methods")
                else -> throw IOException("SOCKS5 unsupported auth method: $method")
            }

            // CONNECT request using ATYP=0x03 (domain name — remote DNS resolution)
            val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
            if (hostBytes.size > 255) throw IOException("Target hostname too long for SOCKS5")
            val req = ByteArrayOutputStream(7 + hostBytes.size)
            req.write(0x05)
            req.write(0x01) // CONNECT
            req.write(0x00) // RSV
            req.write(0x03) // DOMAINNAME
            req.write(hostBytes.size)
            req.write(hostBytes)
            req.write((targetPort ushr 8) and 0xFF)
            req.write(targetPort and 0xFF)
            out.write(req.toByteArray())
            out.flush()

            val rVer = inp.readUnsignedByte()
            val rep = inp.readUnsignedByte()
            inp.readUnsignedByte() // RSV
            val atyp = inp.readUnsignedByte()
            if (rVer != 0x05) throw IOException("SOCKS5 invalid reply version $rVer")
            if (rep != 0x00) {
                throw IOException("SOCKS5 connect failed: ${replyError(rep)}")
            }
            when (atyp) {
                0x01 -> inp.readFully(ByteArray(4))
                0x04 -> inp.readFully(ByteArray(16))
                0x03 -> {
                    val len = inp.readUnsignedByte()
                    inp.readFully(ByteArray(len))
                }
                else -> throw IOException("SOCKS5 unknown reply ATYP=$atyp")
            }
            inp.readUnsignedShort() // BND.PORT
            soTimeout = prevSoTimeout
        } catch (e: IOException) {
            runCatching { close() }
            throw e
        }
    }

    private fun replyError(rep: Int): String = when (rep) {
        0x01 -> "general SOCKS server failure"
        0x02 -> "connection not allowed by ruleset"
        0x03 -> "network unreachable"
        0x04 -> "host unreachable"
        0x05 -> "connection refused"
        0x06 -> "TTL expired"
        0x07 -> "command not supported"
        0x08 -> "address type not supported"
        else -> "error code $rep"
    }
}
