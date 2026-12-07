package app.shadetube.android.audio

import android.content.Context
import app.shadetube.android.core.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

data class AutoEqEntry(
    val model: String,
    val path: String,
    val source: String,
    val rig: String,
) {
    val displayLabel: String get() = if (rig.isNotEmpty()) "$model ($source / $rig)" else "$model ($source)"
}

@Serializable
data class DeviceAutoEqBinding(
    val deviceId: String,
    val deviceName: String,
    val enabled: Boolean = true,
    val profile: PeqProfile,
)

/**
 * Port of upstream src/app/AutoEq.cpp:
 * Fetches & caches the ~8,800-headphone AutoEq index (jaakkopasanen/AutoEq), downloads
 * ParametricEQ.txt profiles on demand, imports custom APO files, and binds separate profiles
 * per audio output device (Speaker, specific Bluetooth headset, USB-C DAC).
 */
class AutoEqRepository(
    context: Context,
    private val http: HttpClient,
) {
    private val cacheDir = File(context.cacheDir, "autoeq").apply { mkdirs() }
    private val indexFile = File(cacheDir, "INDEX.md")
    private val bindingsFile = File(context.filesDir, "autoeq_devices.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val indexMutex = Mutex()
    private val lock = Any()

    @Volatile
    private var cachedIndex: List<AutoEqEntry> = emptyList()

    private val _bindings = MutableStateFlow<Map<String, DeviceAutoEqBinding>>(emptyMap())
    val bindings: StateFlow<Map<String, DeviceAutoEqBinding>> = _bindings.asStateFlow()

    init {
        loadBindings()
    }

    fun bindingForDevice(deviceId: String): DeviceAutoEqBinding? = _bindings.value[deviceId]

    fun setDeviceBinding(deviceId: String, deviceName: String, profile: PeqProfile, enabled: Boolean = true) {
        synchronized(lock) {
            val updated = _bindings.value.toMutableMap()
            updated[deviceId] = DeviceAutoEqBinding(deviceId, deviceName, enabled, profile)
            _bindings.value = updated
            saveBindings(updated)
        }
    }

    fun setDeviceEnabled(deviceId: String, enabled: Boolean) {
        synchronized(lock) {
            val cur = _bindings.value[deviceId] ?: return
            val updated = _bindings.value.toMutableMap()
            updated[deviceId] = cur.copy(enabled = enabled)
            _bindings.value = updated
            saveBindings(updated)
        }
    }

    fun removeDeviceBinding(deviceId: String) {
        synchronized(lock) {
            val updated = _bindings.value.toMutableMap()
            if (updated.remove(deviceId) != null) {
                _bindings.value = updated
                saveBindings(updated)
            }
        }
    }

    suspend fun loadIndex(forceRefresh: Boolean = false): List<AutoEqEntry> = withContext(Dispatchers.IO) {
        indexMutex.withLock {
            if (!forceRefresh && cachedIndex.isNotEmpty()) return@withLock cachedIndex
            val freshOnDisk = indexFile.exists() &&
                (System.currentTimeMillis() - indexFile.lastModified() < INDEX_TTL_MS)
            if (!forceRefresh && freshOnDisk) {
                val parsed = parseIndex(indexFile.readText())
                if (parsed.isNotEmpty()) {
                    cachedIndex = parsed
                    return@withLock parsed
                }
            }
            val fetched = runCatching {
                val resp = http.getLimited(
                    INDEX_URL,
                    headers = mapOf("User-Agent" to "ShadeTube/0.16.0"),
                    maxBytes = 8 * 1024 * 1024,
                    timeoutMs = 20_000L,
                )
                if (resp.isSuccess && resp.body.length > 10_000) {
                    indexFile.writeText(resp.body)
                    parseIndex(resp.body)
                } else {
                    emptyList()
                }
            }.getOrDefault(emptyList())

            val finalEntries = fetched.ifEmpty {
                if (indexFile.exists()) parseIndex(indexFile.readText()) else emptyList()
            }
            cachedIndex = finalEntries
            finalEntries
        }
    }

    suspend fun search(query: String, limit: Int = 40): List<AutoEqEntry> {
        val entries = loadIndex(forceRefresh = false)
        val tokens = query.trim().lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return entries.take(limit)
        return entries.filter { entry ->
            val hay = "${entry.model} ${entry.source} ${entry.rig}".lowercase(Locale.ROOT)
            tokens.all { it in hay }
        }.take(limit)
    }

    suspend fun fetchProfile(entry: AutoEqEntry): Result<PeqProfile> = withContext(Dispatchers.IO) {
        runCatching {
            val hash = fnv1a64Hex(entry.path)
            val cacheFile = File(cacheDir, "$hash.txt")
            val text = if (cacheFile.exists() && cacheFile.length() > 10L) {
                cacheFile.readText()
            } else {
                val cleanPath = entry.path.trimStart('.', '/')
                val encodedPath = cleanPath.split('/').joinToString("/") { HttpClient.urlEncode(it) }
                val lastSeg = cleanPath.substringAfterLast('/')
                val fileName = "${HttpClient.urlEncode(lastSeg)}%20ParametricEQ.txt"
                val url = "$RESULTS_BASE/$encodedPath/$fileName"
                val resp = http.getLimited(
                    url,
                    headers = mapOf("User-Agent" to "ShadeTube/0.16.0"),
                    maxBytes = 64 * 1024,
                    timeoutMs = 12_000L,
                )
                if (!resp.isSuccess) throw IllegalStateException("AutoEq HTTP ${resp.statusCode}")
                cacheFile.writeText(resp.body)
                resp.body
            }
            val parsed = ParametricEqDsp.parseApoText(text, name = entry.model, source = entry.source)
            if (parsed.profile.filters.isEmpty()) {
                throw IllegalStateException("Profile contains no supported parametric filters")
            }
            parsed.profile
        }
    }

    private fun loadBindings() {
        if (!bindingsFile.exists()) return
        runCatching {
            val loaded = json.decodeFromString<Map<String, DeviceAutoEqBinding>>(bindingsFile.readText())
            _bindings.value = loaded
        }
    }

    private fun saveBindings(map: Map<String, DeviceAutoEqBinding>) {
        runCatching {
            val tmp = File(bindingsFile.parentFile, "${bindingsFile.name}.tmp")
            tmp.writeText(json.encodeToString(map))
            if (!tmp.renameTo(bindingsFile)) {
                bindingsFile.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    private fun fnv1a64Hex(s: String): String {
        var h = -0x340d631b7bdddcdbL
        for (b in s.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xFFL)
            h *= 0x100000001b3L
        }
        return "%016x".format(h)
    }

    companion object {
        private const val RESULTS_BASE = "https://raw.githubusercontent.com/jaakkopasanen/AutoEq/master/results"
        private const val INDEX_URL = "$RESULTS_BASE/INDEX.md"
        private const val INDEX_TTL_MS = 7L * 24L * 3600L * 1000L

        private val INDEX_LINE_REGEX = Regex("""^\s*-\s*\[([^\]]+)]\(([^)]+)\)\s+by\s+(.+)$""")

        fun parseIndex(markdown: String): List<AutoEqEntry> {
            val out = ArrayList<AutoEqEntry>(9000)
            for (line in markdown.lineSequence()) {
                val m = INDEX_LINE_REGEX.matchEntire(line) ?: continue
                val model = m.groupValues[1].trim()
                val rawPath = m.groupValues[2].trim()
                val tail = m.groupValues[3].trim()
                val onIdx = tail.indexOf(" on ")
                val source = if (onIdx >= 0) tail.substring(0, onIdx).trim() else tail
                val rig = if (onIdx >= 0) tail.substring(onIdx + 4).trim() else ""
                if (model.isNotEmpty() && rawPath.isNotEmpty()) {
                    val decodedPath = runCatching { java.net.URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath)
                    out.add(AutoEqEntry(model = model, path = decodedPath, source = source, rig = rig))
                }
            }
            return out
        }
    }
}
