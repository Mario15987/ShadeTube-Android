package app.shadetube.android.spotify

import app.shadetube.android.core.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

data class Nuance(val version: Int, val secret: String)

data class TokenBundle(
    val accessToken: String,
    val expiresAtMs: Long,
    val anonymous: Boolean,
)

class AuthException(
    message: String,
    val refused: Boolean = false,
    val status: Int = 0,
) : Exception(message)

class SpotifyAuth(private val http: HttpClient) {
    private val nuanceMutex = Mutex()
    private var cachedNuance: Nuance? = null
    private val json = Json { ignoreUnknownKeys = true }

    private fun browserHeaders(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "application/json",
        "Referer" to "https://open.spotify.com/",
        "App-Platform" to "WebPlayer",
    )

    suspend fun fetchNuance(bustCache: Boolean = false): Nuance {
        if (!bustCache) {
            nuanceMutex.withLock {
                cachedNuance?.let { return it }
            }
        }
        var best = Nuance(FALLBACK_NUANCE_VERSION, FALLBACK_NUANCE_SECRET)
        try {
            val url = if (bustCache) "$NUANCE_GIST_URL?t=${System.currentTimeMillis()}" else NUANCE_GIST_URL
            val resp = http.get(url, mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json"))
            if (resp.isSuccess) {
                val arr = json.parseToJsonElement(resp.body).jsonArray
                var bestV = -1
                for (el in arr) {
                    val obj = el.jsonObject
                    val v = obj["v"]?.jsonPrimitive?.intOrNull ?: -1
                    val s = obj["s"]?.jsonPrimitive?.content.orEmpty()
                    if (v > bestV && s.isNotEmpty()) {
                        bestV = v
                        best = Nuance(v, s)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Fall back to baked-in secret
        }
        nuanceMutex.withLock { cachedNuance = best }
        return best
    }

    suspend fun fetchServerTimeSeconds(): Long {
        try {
            val resp = http.get(SERVER_TIME_URL, browserHeaders())
            if (resp.isSuccess) {
                val obj = json.parseToJsonElement(resp.body).jsonObject
                obj["serverTime"]?.jsonPrimitive?.longOrNull?.let { return it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Fall back to local clock
        }
        return System.currentTimeMillis() / 1000L
    }

    suspend fun requestToken(spDc: String, nuance: Nuance): TokenBundle {
        val serverTime = fetchServerTimeSeconds()
        val code = Totp.generate(nuance.secret, serverTime)

        val reason = if (spDc.isEmpty()) "init" else "transport"
        val url = "$TOKEN_URL?reason=$reason&productType=web-player&totp=$code&totpServer=$code&totpVer=${nuance.version}"
        val headers = browserHeaders().toMutableMap()
        if (spDc.isNotEmpty()) {
            headers["Cookie"] = "sp_dc=$spDc;"
        }

        val resp = try {
            http.get(url, headers)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AuthException("Token request failed: ${e.message}", refused = false, status = 0)
        }

        if (!resp.isSuccess) {
            throw AuthException("Token endpoint HTTP ${resp.statusCode}", refused = false, status = resp.statusCode)
        }

        val obj = runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
            ?: throw AuthException("Token response invalid JSON", refused = false, status = resp.statusCode)
        val accessToken = obj["accessToken"]?.jsonPrimitive?.content.orEmpty()
        if (accessToken.isEmpty()) {
            throw AuthException("Token response missing accessToken", refused = false, status = resp.statusCode)
        }
        return TokenBundle(
            accessToken = accessToken,
            expiresAtMs = obj["accessTokenExpirationTimestampMs"]?.jsonPrimitive?.longOrNull ?: 0L,
            anonymous = obj["isAnonymous"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    suspend fun fetchAnonymousToken(): TokenBundle {
        return try {
            requestToken("", fetchNuance(bustCache = false))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            requestToken("", fetchNuance(bustCache = true))
        }
    }

    suspend fun fetchAccessToken(spDc: String): TokenBundle {
        if (spDc.isEmpty()) throw AuthException("sp_dc cookie is empty", refused = true)

        val first = fetchNuance(bustCache = false)
        var why = "anonymous token"
        var status = 200
        try {
            val t = requestToken(spDc, first)
            if (!t.anonymous) return t
        } catch (e: AuthException) {
            if (e.status == 0 || e.status == 408 || e.status == 429 || e.status >= 500) throw e
            why = e.message ?: "error"
            status = e.status
        }

        val fresh = fetchNuance(bustCache = true)
        if (fresh == first) {
            if (status == 200 || status == 401) {
                throw AuthException("sp_dc rejected or expired ($why), sign in again", refused = true, status = status)
            }
            throw AuthException(why, refused = false, status = status)
        }

        return try {
            val t = requestToken(spDc, fresh)
            if (t.anonymous) {
                throw AuthException("sp_dc rejected or expired (anonymous token), sign in again", refused = true, status = 200)
            }
            t
        } catch (e: AuthException) {
            if (e.refused || e.status != 401) throw e
            throw AuthException("sp_dc rejected or expired (${e.message}), sign in again", refused = true, status = 401)
        }
    }

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        private const val FALLBACK_NUANCE_VERSION = 61
        private const val FALLBACK_NUANCE_SECRET =
            "GM3TMMJTGYZTQNZVGM4DINJZHA4TGOBYGMZTCMRTGEYDSMJRHE4TEOBUG4YTCMRUGQ4DQOJUGQYTAMRRGA2TCMJSHE3TCMBY"
        private const val NUANCE_GIST_URL =
            "https://gist.githubusercontent.com/raw/22ed9c6ba463899e933427f7de1f0eef/nuances.json"
        private const val SERVER_TIME_URL = "https://open.spotify.com/api/server-time"
        private const val TOKEN_URL = "https://open.spotify.com/api/token"

        private val SP_DC_TOKEN_REGEX =
            Regex("""(?:^|[\s;,:"'])sp_dc\s*[=:\s]\s*["']?([^\s"',;\\]+)""")

        /**
         * Strictly extracts a named cookie from a semicolon-separated HTTP Cookie header
         * (such as Android CookieManager.getCookie()). Never falls back to other cookies.
         */
        fun extractCookie(cookieHeader: String, name: String = "sp_dc"): String {
            if (cookieHeader.isBlank()) return ""
            for (part in cookieHeader.split(';')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val key = part.substring(0, eq).trim()
                if (key == name) {
                    val value = part.substring(eq + 1)
                        .trim { it <= ' ' || it == '"' || it == '\'' }
                    return validateSpDcValue(value)
                }
            }
            return ""
        }

        /**
         * Parses a user-pasted sp_dc value (raw token, Cookie header, or cookies.txt row).
         * Rejects other key=value cookie pairs such as sp_t=<uuid> or sp_landing=...
         */
        fun parseSpDc(raw: String): String {
            val fromHeader = extractCookie(raw, "sp_dc")
            if (fromHeader.isNotEmpty()) return fromHeader

            var v = raw.trim { it <= ' ' || it == '"' || it == '\'' }
            v = v.trimEnd { it <= ' ' || it == '"' || it == '\'' || it == ';' }

            val tokenMatch = SP_DC_TOKEN_REGEX.find(v)
            if (tokenMatch != null) {
                return validateSpDcValue(tokenMatch.groupValues[1])
            }

            // Reject non-sp_dc key=value pairs (allow trailing base64 '=' padding only)
            val eqIdx = v.indexOf('=')
            if (eqIdx in 0 until (v.length - 2)) return ""
            return validateSpDcValue(v)
        }

        private fun validateSpDcValue(v: String): String {
            if (v.length < 40) return ""
            for (c in v) {
                if (c.code <= 0x20 || c.code >= 0x7F || c == '"' || c == '\'' || c == ',' || c == ';' || c == '\\') {
                    return ""
                }
            }
            return v
        }
    }
}
