package app.shadetube.android.lyrics

import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * LRCLIB community lyrics publisher with multi-threaded SHA-256 Proof-of-Work challenge solver:
 * 1. POST https://lrclib.net/api/request-challenge -> {prefix, target}
 * 2. Parallel coroutine workers find nonce where SHA-256("$prefix$nonce") <= target
 * 3. POST https://lrclib.net/api/publish with header X-Publish-Token: "$prefix:$nonce"
 */
class LrclibPublisher(private val http: HttpClient) {

    suspend fun publishSyncedLyrics(
        track: Track,
        syncedLrc: String,
        plainLyrics: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val chResp = http.postJson(
                url = "https://lrclib.net/api/request-challenge",
                jsonBody = "{}",
                headers = mapOf("User-Agent" to USER_AGENT),
            )
            if (!chResp.isSuccess) error("LRCLIB challenge HTTP ${chResp.statusCode}")
            val chObj = Json.parseToJsonElement(chResp.body) as JsonObject
            val prefix = (chObj["prefix"] as? JsonPrimitive)?.content.orEmpty()
            val targetHex = (chObj["target"] as? JsonPrimitive)?.content.orEmpty()
            require(prefix.isNotEmpty() && targetHex.length == 64) { "Invalid LRCLIB challenge" }

            val nonce = solveChallengeParallel(prefix, targetHex)
                ?: error("PoW solver interrupted")

            val payload = buildJsonObject {
                put("trackName", track.name)
                put("artistName", track.artists.firstOrNull()?.name.orEmpty())
                put("albumName", track.album.name)
                put("duration", (track.durationMs / 1000.0))
                put("plainLyrics", plainLyrics)
                put("syncedLyrics", syncedLrc)
            }.toString()

            val pubResp = http.postJson(
                url = "https://lrclib.net/api/publish",
                jsonBody = payload,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "X-Publish-Token" to "$prefix:$nonce",
                ),
            )
            if (!pubResp.isSuccess) error("LRCLIB publish HTTP ${pubResp.statusCode}: ${pubResp.body.take(120)}")
        }
    }

    companion object {
        private const val USER_AGENT = "ShadeTube/0.16.0 (https://github.com/shadesofdeath)"

        fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        fun hashSatisfiesTarget(digest: ByteArray, target: ByteArray): Boolean {
            for (i in 0 until minOf(digest.size, target.size)) {
                val d = digest[i].toInt() and 0xFF
                val t = target[i].toInt() and 0xFF
                if (d < t) return true
                if (d > t) return false
            }
            return true
        }

        suspend fun solveChallengeParallel(
            prefix: String,
            targetHex: String,
            workers: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 6),
        ): Long? = coroutineScope {
            val target = hexToBytes(targetHex)
            val prefixBytes = prefix.toByteArray(Charsets.UTF_8)
            val found = AtomicLong(-1L)

            val jobs = (0 until workers).map { workerIdx ->
                async(Dispatchers.Default) {
                    val md = MessageDigest.getInstance("SHA-256")
                    var nonce = workerIdx.toLong()
                    while (isActive && found.get() < 0L) {
                        md.reset()
                        md.update(prefixBytes)
                        md.update(nonce.toString().toByteArray(Charsets.US_ASCII))
                        val digest = md.digest()
                        if (hashSatisfiesTarget(digest, target)) {
                            found.compareAndSet(-1L, nonce)
                            break
                        }
                        nonce += workers
                    }
                }
            }
            jobs.awaitAll()
            found.get().takeIf { it >= 0L }
        }
    }
}
