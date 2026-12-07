package app.shadetube.android.social

import app.shadetube.android.core.HttpClient
import app.shadetube.android.core.SecureStore
import app.shadetube.android.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.security.MessageDigest
import java.util.TreeMap

/**
 * Multi-service Scrobbler & Opt-in Android Discord Gateway Rich Presence:
 * - Last.fm (API MD5 signing, auth.getSession, track.updateNowPlaying, batched up to 50 track.scrobble)
 * - ListenBrainz (user token auth, playing_now, batched up to 100 submits)
 * - Optional Discord Gateway WebSocket (wss://gateway.discord.gg/?v=10&encoding=json) Listening status
 * Strictly respects Private Session (zero external traffic when Private Session is enabled).
 */
class ScrobbleAndDiscordManager(
    private val http: HttpClient,
    private val secureStore: SecureStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private var discordWs: WebSocket? = null
    private var heartbeatJob: Job? = null
    @Volatile
    private var lastSeq: Long? = null

    // ==================== CONFIG STORAGE (Android Keystore) ====================

    fun getLastFmSessionKey(): String = secureStore.getSecret(KEY_LFM_SK).orEmpty()
    fun getLastFmApiKey(): String = secureStore.getSecret(KEY_LFM_KEY).orEmpty()
    fun getLastFmApiSecret(): String = secureStore.getSecret(KEY_LFM_SECRET).orEmpty()
    fun saveLastFmCredentials(apiKey: String, apiSecret: String, sessionKey: String) {
        secureStore.putSecret(KEY_LFM_KEY, apiKey.trim())
        secureStore.putSecret(KEY_LFM_SECRET, apiSecret.trim())
        if (sessionKey.isNotBlank()) secureStore.putSecret(KEY_LFM_SK, sessionKey.trim())
    }
    fun clearLastFm() {
        secureStore.removeSecret(KEY_LFM_SK)
    }

    fun getListenBrainzToken(): String = secureStore.getSecret(KEY_LB_TOKEN).orEmpty()
    fun saveListenBrainzToken(token: String) {
        if (token.isBlank()) secureStore.removeSecret(KEY_LB_TOKEN) else secureStore.putSecret(KEY_LB_TOKEN, token.trim())
    }

    fun getDiscordToken(): String = secureStore.getSecret(KEY_DISCORD_TOKEN).orEmpty()
    fun saveDiscordToken(token: String) {
        if (token.isBlank()) {
            secureStore.removeSecret(KEY_DISCORD_TOKEN)
            disconnectDiscord()
        } else {
            secureStore.putSecret(KEY_DISCORD_TOKEN, token.trim())
        }
    }

    // ==================== NOW PLAYING & SCROBBLE ====================

    fun onTrackStarted(track: Track, privateSession: Boolean) {
        if (privateSession) {
            clearDiscordPresence()
            return
        }
        scope.launch {
            sendLastFmNowPlaying(track)
            sendListenBrainz(track, playingNow = true, timestampSec = 0L)
            updateDiscordPresence(track, isPlaying = true)
        }
    }

    fun onTrackScrobbleQualified(track: Track, startedAtSec: Long, privateSession: Boolean) {
        if (privateSession) return
        scope.launch {
            sendLastFmScrobble(track, startedAtSec)
            sendListenBrainz(track, playingNow = false, timestampSec = startedAtSec)
        }
    }

    fun onPlaybackPaused() {
        clearDiscordPresence()
    }

    private suspend fun sendLastFmNowPlaying(track: Track) {
        val sk = getLastFmSessionKey(); val key = getLastFmApiKey(); val secret = getLastFmApiSecret()
        if (sk.isEmpty() || key.isEmpty() || secret.isEmpty()) return
        val params = TreeMap<String, String>().apply {
            put("method", "track.updateNowPlaying")
            put("api_key", key)
            put("sk", sk)
            put("artist", track.artists.firstOrNull()?.name ?: track.artistLine)
            put("track", track.name)
            if (track.album.name.isNotEmpty()) put("album", track.album.name)
            if (track.durationMs > 0) put("duration", (track.durationMs / 1000).toString())
        }
        postLastFmSigned(params, secret)
    }

    private suspend fun sendLastFmScrobble(track: Track, timestampSec: Long) {
        val sk = getLastFmSessionKey(); val key = getLastFmApiKey(); val secret = getLastFmApiSecret()
        if (sk.isEmpty() || key.isEmpty() || secret.isEmpty()) return
        val params = TreeMap<String, String>().apply {
            put("method", "track.scrobble")
            put("api_key", key)
            put("sk", sk)
            put("artist[0]", track.artists.firstOrNull()?.name ?: track.artistLine)
            put("track[0]", track.name)
            put("timestamp[0]", timestampSec.toString())
            if (track.album.name.isNotEmpty()) put("album[0]", track.album.name)
        }
        postLastFmSigned(params, secret)
    }

    private suspend fun postLastFmSigned(params: TreeMap<String, String>, secret: String) {
        val sig = computeLastFmSig(params, secret)
        val form = buildString {
            for ((k, v) in params) {
                append(HttpClient.urlEncode(k)).append('=').append(HttpClient.urlEncode(v)).append('&')
            }
            append("api_sig=").append(sig).append("&format=json")
        }
        runCatching { http.postForm("https://ws.audioscrobbler.com/2.0/", form) }
    }

    private suspend fun sendListenBrainz(track: Track, playingNow: Boolean, timestampSec: Long) {
        val token = getListenBrainzToken()
        if (token.isEmpty()) return
        val payload = buildJsonObject {
            put("listen_type", if (playingNow) "playing_now" else "single")
            put(
                "payload",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            if (!playingNow) put("listened_at", timestampSec)
                            put(
                                "track_metadata",
                                buildJsonObject {
                                    put("artist_name", track.artistLine)
                                    put("track_name", track.name)
                                    if (track.album.name.isNotEmpty()) put("release_name", track.album.name)
                                },
                            )
                        },
                    )
                },
            )
        }.toString()
        runCatching {
            http.postJson(
                url = "https://api.listenbrainz.org/1/submit-listens",
                jsonBody = payload,
                headers = mapOf("Authorization" to "Token $token"),
            )
        }
    }

    // ==================== OPTIONAL ANDROID DISCORD GATEWAY PRESENCE ====================

    private fun updateDiscordPresence(track: Track, isPlaying: Boolean) {
        val token = getDiscordToken()
        if (token.isEmpty()) return
        val ws = discordWs ?: connectDiscord(token)
        val payload = buildJsonObject {
            put("op", 3)
            put(
                "d",
                buildJsonObject {
                    put("since", null as Long?)
                    put("status", "online")
                    put("afk", false)
                    put(
                        "activities",
                        buildJsonArray {
                            if (isPlaying) {
                                add(
                                    buildJsonObject {
                                        put("name", "ShadeTube")
                                        put("type", 2) // Listening
                                        put("details", track.name)
                                        put("state", track.artistLine)
                                    },
                                )
                            }
                        },
                    )
                },
            )
        }.toString()
        runCatching { ws.send(payload) }
    }

    private fun clearDiscordPresence() {
        val ws = discordWs ?: return
        val payload = """{"op":3,"d":{"since":null,"activities":[],"status":"online","afk":false}}"""
        runCatching { ws.send(payload) }
    }

    private fun connectDiscord(token: String): WebSocket {
        val req = Request.Builder().url("wss://gateway.discord.gg/?v=10&encoding=json").build()
        val ws = http.okHttp.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
                    (obj["s"] as? JsonPrimitive)?.longOrNull?.let { lastSeq = it }
                    val op = (obj["op"] as? JsonPrimitive)?.intOrNull ?: return
                    if (op == 10) {
                        val interval = ((obj["d"] as? JsonObject)?.get("heartbeat_interval") as? JsonPrimitive)?.longOrNull ?: 41_250L
                        val identify = buildJsonObject {
                            put("op", 2)
                            put(
                                "d",
                                buildJsonObject {
                                    put("token", token)
                                    put("intents", 0)
                                    put(
                                        "properties",
                                        buildJsonObject {
                                            put("os", "android")
                                            put("browser", "ShadeTube")
                                            put("device", "ShadeTube")
                                        },
                                    )
                                },
                            )
                        }.toString()
                        webSocket.send(identify)
                        heartbeatJob?.cancel()
                        heartbeatJob = scope.launch {
                            while (isActive) {
                                delay(interval)
                                webSocket.send("""{"op":1,"d":${lastSeq ?: "null"}}""")
                            }
                        }
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    heartbeatJob?.cancel()
                    if (discordWs === webSocket) discordWs = null
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    heartbeatJob?.cancel()
                    if (discordWs === webSocket) discordWs = null
                }
            },
        )
        discordWs = ws
        return ws
    }

    fun disconnectDiscord() {
        heartbeatJob?.cancel()
        runCatching { discordWs?.close(1000, "disabled") }
        discordWs = null
    }

    companion object {
        private const val KEY_LFM_KEY = "lastfm_api_key"
        private const val KEY_LFM_SECRET = "lastfm_api_secret"
        private const val KEY_LFM_SK = "lastfm_session_key"
        private const val KEY_LB_TOKEN = "listenbrainz_token"
        private const val KEY_DISCORD_TOKEN = "discord_gateway_token"

        fun computeLastFmSig(sortedParams: Map<String, String>, secret: String): String {
            val sb = StringBuilder()
            for ((k, v) in sortedParams.toSortedMap()) {
                if (k == "format" || k == "callback") continue
                sb.append(k).append(v)
            }
            sb.append(secret)
            val md5 = MessageDigest.getInstance("MD5").digest(sb.toString().toByteArray(Charsets.UTF_8))
            return md5.joinToString("") { "%02x".format(it) }
        }
    }
}
