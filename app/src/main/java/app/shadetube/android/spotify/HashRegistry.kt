package app.shadetube.android.spotify

import android.content.Context
import app.shadetube.android.core.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

data class PersistedOp(val name: String, val kind: String, val hash: String)
data class ChunkRef(val name: String, val url: String)

enum class QueryFailure { Other, HashRejected, VariableError }

data class Discovery(
    val bundle: String = "",
    val ops: Map<String, PersistedOp> = emptyMap(),
    val chunksScanned: Int = 0,
    val complete: Boolean = false,
)

class HashRegistry(
    private val context: Context,
    private val http: HttpClient,
) {
    private val storeFile = File(context.filesDir, "spotify-hashes.json")
    private val lock = Any()
    private val healMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    private var loaded = false
    private val adopted = mutableMapOf<String, String>()
    private val replaced = mutableMapOf<String, String>()
    private val discovered = mutableMapOf<String, String>()
    private val searched = mutableSetOf<String>()
    private var bundle = ""
    private var fetchedAtSec = 0L
    private val lastAttemptMs = mutableMapOf<String, Long>()

    @Serializable
    private data class StorePayload(
        val bundle: String = "",
        val fetchedAt: Long = 0L,
        val hashes: Map<String, String> = emptyMap(),
        val replaced: Map<String, String> = emptyMap(),
        val discovered: Map<String, String> = emptyMap(),
        val searched: List<String> = emptyList(),
    )

    fun hash(op: String): String = synchronized(lock) {
        ensureLoaded()
        adopted[op] ?: BUILTINS[op] ?: discovered[op] ?: ""
    }

    suspend fun heal(op: String, rejectedHash: String): String = healMutex.withLock {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L

        val (current, attemptAgoMs, cachedDiscovered, scanAgeSec, alreadySearched) = synchronized(lock) {
            ensureLoaded()
            val cur = adopted[op] ?: BUILTINS[op] ?: discovered[op] ?: ""
            val attempt = lastAttemptMs[op]?.let { nowMs - it } ?: Long.MAX_VALUE
            val disc = discovered[op].orEmpty()
            val age = if (fetchedAtSec > 0L) nowSec - fetchedAtSec else Long.MAX_VALUE
            val searchedOp = searched.contains(op)
            HealSnapshot(cur, attempt, disc, age, searchedOp)
        }

        if (current.isNotEmpty() && current != rejectedHash) return@withLock current
        if (attemptAgoMs < REFRESH_INTERVAL_MS) return@withLock ""
        if (cachedDiscovered.isNotEmpty() && cachedDiscovered != rejectedHash && scanAgeSec < REFRESH_INTERVAL_SEC) {
            synchronized(lock) {
                adoptLocked(op, cachedDiscovered)
                saveLocked()
            }
            return@withLock cachedDiscovered
        }
        if (alreadySearched && scanAgeSec < REFRESH_INTERVAL_SEC) return@withLock ""

        synchronized(lock) { lastAttemptMs[op] = nowMs }

        val wanted = buildList {
            add(op)
            for (k in BUILTINS.keys) {
                if (k != op) add(k)
            }
        }

        val discovery = try {
            discoverHashes(wanted)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (cachedDiscovered.isNotEmpty() && cachedDiscovered != rejectedHash) {
                synchronized(lock) {
                    adoptLocked(op, cachedDiscovered)
                    saveLocked()
                }
                return@withLock cachedDiscovered
            }
            return@withLock ""
        }

        synchronized(lock) {
            if (discovery.bundle.isNotEmpty()) {
                if (discovery.bundle != bundle) {
                    discovered.clear()
                    searched.clear()
                    bundle = discovery.bundle
                }
                fetchedAtSec = nowSec
                for ((name, pOp) in discovery.ops) {
                    discovered[name] = pOp.hash
                    searched.add(name)
                }
                if (discovery.complete) {
                    searched.addAll(wanted)
                }
                saveLocked()
            }

            val found = discovery.ops[op]?.hash.orEmpty()
            if (found.isNotEmpty() && found != rejectedHash) {
                adoptLocked(op, found)
                saveLocked()
                return@withLock found
            }
        }
        ""
    }

    private data class HealSnapshot(
        val current: String,
        val attemptAgoMs: Long,
        val cachedDiscovered: String,
        val scanAgeSec: Long,
        val alreadySearched: Boolean,
    )

    private fun adoptLocked(op: String, hash: String) {
        val prev = BUILTINS[op]
        if (prev != null && prev != hash) {
            replaced[op] = prev
        }
        adopted[op] = hash
    }

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!storeFile.exists()) return
        runCatching {
            val payload = json.decodeFromString<StorePayload>(storeFile.readText())
            bundle = payload.bundle
            fetchedAtSec = payload.fetchedAt
            adopted.putAll(payload.hashes.filter { isHex64(it.value) })
            replaced.putAll(payload.replaced)
            discovered.putAll(payload.discovered.filter { isHex64(it.value) })
            searched.addAll(payload.searched)
        }
    }

    private fun saveLocked() {
        runCatching {
            val payload = StorePayload(
                bundle = bundle,
                fetchedAt = fetchedAtSec,
                hashes = adopted.toMap(),
                replaced = replaced.toMap(),
                discovered = discovered.toMap(),
                searched = searched.toList(),
            )
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            tmp.writeText(json.encodeToString(payload))
            if (!tmp.renameTo(storeFile)) {
                storeFile.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    private suspend fun discoverHashes(wanted: List<String>, maxChunks: Int = 40): Discovery {
        val ops = linkedMapOf<String, PersistedOp>()
        var bundleName = ""
        var chunksScanned = 0
        var complete = false
        var reachable = true
        val deadlineMs = System.currentTimeMillis() + CHUNK_BUDGET_MS

        try {
            val pageResp = http.get(WEB_PLAYER_URL, mapOf("User-Agent" to SpotifyAuth.USER_AGENT, "Accept" to "*/*"))
            if (!pageResp.isSuccess) throw IllegalStateException("HTTP ${pageResp.statusCode}")
            val bundles = findBundleUrls(pageResp.body)
            if (bundles.isEmpty()) throw IllegalStateException("No web-player bundle found")

            var mainJs = ""
            var mainUrl = ""
            for (u in bundles) {
                val r = http.get(u, mapOf("User-Agent" to SpotifyAuth.USER_AGENT, "Accept" to "*/*"))
                if (r.isSuccess) {
                    mainJs = r.body
                    mainUrl = u
                    bundleName = u.substringAfterLast('/')
                    break
                }
            }
            if (mainJs.isEmpty()) throw IllegalStateException("No readable web-player bundle")

            for (pOp in extractPersistedOps(mainJs)) {
                ops.putIfAbsent(pOp.name, pOp)
            }

            val missingOps = wanted.filter { it !in ops }
            if (missingOps.isEmpty()) {
                complete = true
            } else {
                val baseDir = mainUrl.substringBeforeLast('/') + "/"
                val chunks = findChunkUrls(mainJs, baseDir)
                val words = missingOps.flatMap(::nameWords).distinct()
                val sortedChunks = chunks.sortedByDescending { chunkScore(it.name, words) }

                for (chunk in sortedChunks) {
                    if (chunksScanned >= maxChunks) break
                    if (System.currentTimeMillis() >= deadlineMs) {
                        reachable = false
                        break
                    }
                    if (wanted.all { it in ops }) break
                    if (!allowedHost(chunk.url)) continue
                    chunksScanned++
                    try {
                        val cr = http.get(chunk.url, mapOf("User-Agent" to SpotifyAuth.USER_AGENT, "Accept" to "*/*"))
                        if (cr.isSuccess) {
                            for (pOp in extractPersistedOps(cr.body)) {
                                ops.putIfAbsent(pOp.name, pOp)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Skip single chunk error
                    }
                }
                if (reachable && (wanted.all { it in ops } || chunksScanned < maxChunks)) {
                    complete = true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            reachable = false
        }

        // Fallback to community registry for any still-missing wanted op
        val stillMissing = wanted.filter { it !in ops }
        if (stillMissing.isNotEmpty()) {
            try {
                val regResp = http.getLimited(
                    COMMUNITY_REGISTRY_URL,
                    mapOf("User-Agent" to SpotifyAuth.USER_AGENT, "Accept" to "application/json"),
                    maxBytes = 1 shl 20,
                    timeoutMs = 10_000L,
                )
                if (regResp.isSuccess) {
                    val root = json.parseToJsonElement(regResp.body).jsonObject
                    val operations = root["operations"]?.jsonObject
                    if (operations != null) {
                        for (opName in stillMissing) {
                            val entry = operations[opName]?.jsonObject ?: continue
                            val h = entry["hash"]?.jsonPrimitive?.content.orEmpty()
                            val kind = entry["type"]?.jsonPrimitive?.content ?: "query"
                            if (isHex64(h)) {
                                ops[opName] = PersistedOp(opName, kind, h)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        if (ops.isEmpty()) throw IllegalStateException("Hash discovery yielded 0 ops")
        return Discovery(bundle = bundleName, ops = ops, chunksScanned = chunksScanned, complete = complete)
    }

    companion object {
        private const val WEB_PLAYER_URL = "https://open.spotify.com/"
        private const val CDN_HOST = "https://open.spotifycdn.com"
        private const val BUILD_DIR = "/cdn/build/web-player/"
        private const val COMMUNITY_REGISTRY_URL =
            "https://raw.githubusercontent.com/Jigen-Ohtsusuki/spotify-gql-registry/main/hashes.json"
        private const val CHUNK_BUDGET_MS = 45_000L
        private const val REFRESH_INTERVAL_MS = 10 * 60 * 1000L
        private const val REFRESH_INTERVAL_SEC = 10 * 60L

        val BUILTINS: Map<String, String> = mapOf(
            "profileAttributes" to "08ffb4730af3746e04a8301396f20875dbbce10c75243803091a9274eacc8ac0",
            "libraryV3" to "390c78e5b951029bad359785e69b07b536a509c581cbcd0aded5e5067f187455",
            "fetchPlaylist" to "243c0ba2736f16da721e3a227004bbcdb8df6c846f198bd478172e00aa1faf42",
            "fetchLibraryTracks" to "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240",
            "getAlbum" to "6a74b456cd1735c9193d9e8ec8cc5184cad7ce13572210315229db3975964361",
            "queryArtistDiscographyAlbums" to "5e07d323febb57b4a56a42abbf781490e58764aa45feb6e3dc0591564fc56599",
            "queryArtistDiscographySingles" to "5e07d323febb57b4a56a42abbf781490e58764aa45feb6e3dc0591564fc56599",
            "queryArtistDiscographyCompilations" to "5e07d323febb57b4a56a42abbf781490e58764aa45feb6e3dc0591564fc56599",
            "queryArtistAppearsOn" to "9a4bb7a20d6720fe52d7b47bc001cfa91940ddf5e7113761460b4a288d18a4c1",
            "queryArtistOverview" to "7f86ff63e38c24973a2842b672abe44c910c1973978dc8a4a0cb648edef34527",
            "searchDesktop" to "d9f785900f0710b31c07818d617f4f7600c1e21217e80f5b043d1e78d74e6026",
            "home" to "76243c78b0e20ecdbe41b794dec8cbe73f75e585b0a7201b8d2e84578412847a",
            "areEntitiesInLibrary" to "134337999233cc6fdd6b1e6dbf94841409f04a946c5c7b744b09ba0dfe5a85ed",
            "addToLibrary" to "1ad0d40b3c09660d818b9e770eb1e84745dfbe941df159a64f8772b6fa2bfc3a",
            "removeFromLibrary" to "1ad0d40b3c09660d818b9e770eb1e84745dfbe941df159a64f8772b6fa2bfc3a",
            "addToPlaylist" to "47b2a1234b17748d332dd0431534f22450e9ecbb3d5ddcdacbd83368636a0990",
            "removeFromPlaylist" to "47b2a1234b17748d332dd0431534f22450e9ecbb3d5ddcdacbd83368636a0990",
            "queryWhatsNewFeed" to "d889c8c936ab192af8ced595427f5ba2acdf63478fdc0a181c8d477f8322630e",
            "moveItemsInPlaylist" to "47b2a1234b17748d332dd0431534f22450e9ecbb3d5ddcdacbd83368636a0990",
            "queryTrackCreditsGroupedModal" to "5c109593bca8ea4cb28104e178820ff035418fb4694d34d10c89cc755fe64694",
            "searchTracks" to "b02683192a98dde7966b5e6655a79eeb62713eab703eda9902c932818dd52751",
            "searchAlbums" to "202cb3305e31e5a0767ba7925f28bd728cf8f8b0217e6da43909056071cd70e9",
            "searchArtists" to "7bf95d754fdbe32c8b161fbbe54d1ae50974900df4dce4c8f1afcbcad153224d",
            "searchPlaylists" to "d520014e748f9ea44f7707d8df1819867ac1205e8b7f3e28f22fe5fc858921b1",
            "searchPodcasts" to "0195d9f61b43606d490bca64c3456e3593528cea6cc05c7e822c7c42beed0f4e",
            "searchUsers" to "8f358dd82e62f61dd4ceaa9f8cd0889e644c9b707f1b724fbfb356a757cb7e5a",
            "queryShowMetadataV2" to "b475447846f37cc426add800b995a7859c169c53c72b62de6338c0c40a5dacea",
            "ArtistConcerts" to "ef53c43b865496b9890b7167eab1dc614a8949ef9451b3c41184ea888de8bd2b",
            "concert" to "c871eb145f1d4a00b660d54a8bb6e9b8fe866825fdb46bc127fca95580716fd1",
        )

        fun isHex64(s: String): Boolean =
            s.length == 64 && s.all { (it in '0'..'9') || (it in 'a'..'f') }

        private fun isIdentChar(c: Char): Boolean =
            (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_'

        private fun isFileChar(c: Char): Boolean =
            isIdentChar(c) || c == '.' || c == '-' || c == '~'

        private fun allowedHost(url: String): Boolean =
            url.startsWith("https://open.spotifycdn.com/") || url.startsWith("https://open.spotify.com/")

        fun extractPersistedOps(js: String): List<PersistedOp> {
            val found = mutableListOf<Pair<Int, PersistedOp>>()
            for (kind in listOf("query", "mutation")) {
                val needle = "\",\"$kind\",\""
                var p = js.indexOf(needle)
                while (p >= 0) {
                    var s = p
                    while (s > 0 && isIdentChar(js[s - 1])) s--
                    if (s < p && s > 0 && js[s - 1] == '"') {
                        val h = p + needle.length
                        if (h + 65 <= js.length && js[h + 64] == '"') {
                            val hash = js.substring(h, h + 64)
                            if (isHex64(hash)) {
                                found.add(s to PersistedOp(js.substring(s, p), kind, hash))
                            }
                        }
                    }
                    p = js.indexOf(needle, p + 1)
                }
            }
            found.sortBy { it.first }
            val seen = HashSet<String>()
            return found.mapNotNull { (_, op) -> if (seen.add(op.name)) op else null }
        }

        fun findBundleUrls(html: String): List<String> {
            val out = mutableListOf<String>()
            var p = html.indexOf(BUILD_DIR)
            while (p >= 0) {
                var e = p + BUILD_DIR.length
                while (e < html.length && isFileChar(html[e])) e++
                val file = html.substring(p + BUILD_DIR.length, e)
                if (file.startsWith("web-player.") && file.endsWith(".js")) {
                    var s = p
                    while (s > 0 && html[s - 1] !in charArrayOf('"', '\'', '=', ' ', '(')) s--
                    val origin = html.substring(s, p)
                    val url = (origin.ifEmpty { CDN_HOST }) + BUILD_DIR + file
                    if (allowedHost(url) && url !in out) {
                        out.add(url)
                    }
                }
                p = html.indexOf(BUILD_DIR, p + 1)
            }
            return out
        }

        fun findChunkUrls(js: String, baseUrl: String): List<ChunkRef> {
            var base = baseUrl
            val pp = ".p=\"https://"
            var p = js.indexOf(pp)
            while (p >= 0) {
                val s = p + 4
                val e = js.indexOf('"', s)
                if (e > s && e - s < 200 && js[e - 1] == '/') {
                    val candidate = js.substring(s, e)
                    if (allowedHost(candidate)) {
                        base = candidate
                        break
                    }
                }
                p = js.indexOf(pp, p + 1)
            }
            if (base.isNotEmpty() && !base.endsWith('/')) base += "/"

            val join = "+\".\"+({"
            p = js.indexOf(join)
            while (p >= 0) {
                val hs = p + join.length
                val he = js.indexOf('}', hs)
                if (he < 0) break
                val tail = js.substring(he, minOf(js.length, he + 24))
                if (tail.contains("+\".js\"")) {
                    val hashes = parseFlatMap(js.substring(hs, he))
                    if (hashes.isNotEmpty()) {
                        var names: List<Pair<String, String>> = emptyList()
                        val ne = js.lastIndexOf("})[", p)
                        if (ne >= 0 && p - ne < 32 && js.substring(ne, p).contains("]||")) {
                            val ns = js.lastIndexOf("({", ne)
                            if (ns >= 0) {
                                names = parseFlatMap(js.substring(ns + 2, ne))
                            }
                        }
                        val nameMap = names.toMap()
                        return hashes.map { (id, hash) ->
                            val name = nameMap[id] ?: id
                            ChunkRef(name, "$base$name.$hash.js")
                        }
                    }
                }
                p = js.indexOf(join, p + 1)
            }
            return emptyList()
        }

        private fun parseFlatMap(s: String): List<Pair<String, String>> {
            val out = mutableListOf<Pair<String, String>>()
            var i = 0
            fun readQuoted(): String? {
                if (i >= s.length || s[i] != '"') return null
                val end = s.indexOf('"', i + 1)
                if (end < 0) return null
                val v = s.substring(i + 1, end)
                i = end + 1
                return v
            }
            while (i < s.length) {
                val key = if (s[i] == '"') {
                    readQuoted() ?: return emptyList()
                } else {
                    val k = i
                    while (i < s.length && isIdentChar(s[i])) i++
                    s.substring(k, i)
                }
                if (key.isEmpty() || i >= s.length || s[i++] != ':') return emptyList()
                val value = readQuoted() ?: return emptyList()
                out.add(key to value)
                if (i < s.length && s[i++] != ',') return emptyList()
            }
            return out
        }

        fun classifyFailure(status: Int, body: String): QueryFailure {
            if (status == 412 ||
                body.contains("invalid query hash", ignoreCase = true) ||
                body.contains("PersistedQueryNotFound", ignoreCase = true) ||
                body.contains("persisted query not found", ignoreCase = true)
            ) {
                return QueryFailure.HashRejected
            }
            if (status == 400 || status in 200..299) {
                var hasVar = false
                var d = body.indexOf('$')
                while (d >= 0) {
                    var e = d + 1
                    while (e < body.length && isIdentChar(body[e])) e++
                    if (e > d + 1 && body[d + 1] !in '0'..'9') {
                        hasVar = true
                        break
                    }
                    d = body.indexOf('$', d + 1)
                }
                if (hasVar || body.contains("variable", ignoreCase = true) || body.contains("VALIDATION_")) {
                    return QueryFailure.VariableError
                }
            }
            return QueryFailure.Other
        }

        private fun nameWords(op: String): List<String> {
            val words = mutableListOf<String>()
            val w = StringBuilder()
            fun flush() {
                if (w.length >= 4) words.add(w.toString())
                w.clear()
            }
            for (c in op) {
                if (c in 'A'..'Z') flush()
                if (isIdentChar(c)) w.append(c.lowercaseChar()) else flush()
            }
            flush()
            return words
        }

        private fun chunkScore(name: String, words: List<String>): Int {
            if (name.all { it in '0'..'9' }) return -1000
            var score = 0
            for (seg in name.split('-', '~', '_', '.')) {
                if (seg.isEmpty() || seg == "xpui" || seg == "dwp" || seg == "root") continue
                if (seg == "routes") {
                    score++
                    continue
                }
                var best = -1
                for (w in words) {
                    if (seg == w) best = 3
                    else if (w == "modal" && (seg == "dialogs" || seg == "dialog")) best = 3
                    else if (best < 1 && seg.length >= 4 && (seg.contains(w) || w.contains(seg))) best = 1
                }
                score += best
            }
            return score
        }
    }
}
