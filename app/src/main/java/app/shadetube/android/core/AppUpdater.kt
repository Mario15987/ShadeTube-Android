package app.shadetube.android.core

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import app.shadetube.android.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val pre: String = "",
) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        if (pre.isEmpty() && other.pre.isEmpty()) return 0
        if (pre.isEmpty()) return 1 // release > pre-release
        if (other.pre.isEmpty()) return -1
        val aParts = pre.split('.')
        val bParts = other.pre.split('.')
        for (i in 0 until maxOf(aParts.size, bParts.size)) {
            if (i >= aParts.size) return -1
            if (i >= bParts.size) return 1
            val aNum = aParts[i].toIntOrNull()
            val bNum = bParts[i].toIntOrNull()
            val cmp = when {
                aNum != null && bNum != null -> aNum.compareTo(bNum)
                aNum != null -> -1
                bNum != null -> 1
                else -> aParts[i].compareTo(bParts[i])
            }
            if (cmp != 0) return cmp
        }
        return 0
    }
}

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256: String = "",
)

data class GithubRelease(
    val tag: String,
    val version: String,
    val name: String,
    val body: String,
    val htmlUrl: String,
    val publishedAt: String,
    val assets: List<ReleaseAsset>,
    val notesSha256: List<String>,
)

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateUiState
    data class NoReleases(val currentVersion: String) : UpdateUiState
    data class Available(val release: GithubRelease, val apkAsset: ReleaseAsset?) : UpdateUiState
    data class Downloading(val release: GithubRelease, val downloadedBytes: Long, val totalBytes: Long) : UpdateUiState
    data class Verifying(val release: GithubRelease) : UpdateUiState
    data class ReadyToInstall(val release: GithubRelease, val apkFile: File, val sha256Hex: String) : UpdateUiState
    data class Error(val message: String) : UpdateUiState
}

object UpdaterProtocol {
    const val DEFAULT_LATEST_URL = "https://api.github.com/repos/Mario15987/ShadeTube-Android/releases/latest"
    const val CHECK_CADENCE_MS = 24L * 60L * 60L * 1000L

    private val json = Json { ignoreUnknownKeys = true }
    private val hex64Regex = Regex("\\b([a-fA-F0-9]{64})\\b")

    fun parseVersion(raw: String): SemVer? {
        val trimmed = raw.trim().removePrefix("v").removePrefix("V")
        if (trimmed.isEmpty()) return null
        val noBuild = trimmed.substringBefore('+')
        val dashIdx = noBuild.indexOf('-')
        val core = if (dashIdx >= 0) noBuild.substring(0, dashIdx) else noBuild
        val pre = if (dashIdx >= 0) noBuild.substring(dashIdx + 1) else ""
        val parts = core.split('.')
        if (parts.isEmpty() || parts.size > 3) return null
        val maj = parts[0].toIntOrNull() ?: return null
        val min = if (parts.size >= 2) parts[1].toIntOrNull() ?: return null else 0
        val pat = if (parts.size >= 3) parts[2].toIntOrNull() ?: return null else 0
        if (maj < 0 || min < 0 || pat < 0) return null
        return SemVer(maj, min, pat, pre)
    }

    fun compareVersions(a: String, b: String): Int {
        val va = parseVersion(a) ?: SemVer(0, 0, 0)
        val vb = parseVersion(b) ?: SemVer(0, 0, 0)
        return va.compareTo(vb)
    }

    fun normalizeVersion(tag: String): String {
        val v = parseVersion(tag)
        if (v == null) return tag.trim().removePrefix("v").removePrefix("V")
        return buildString {
            append("${v.major}.${v.minor}.${v.patch}")
            if (v.pre.isNotEmpty()) append("-${v.pre}")
        }
    }

    fun findSha256InNotes(body: String): List<String> {
        val out = LinkedHashSet<String>()
        for (line in body.lines()) {
            if (!line.contains("sha256", ignoreCase = true) && !line.contains("sha-256", ignoreCase = true)) continue
            hex64Regex.findAll(line).forEach { m ->
                out.add(m.groupValues[1].lowercase(Locale.US))
            }
        }
        return out.toList()
    }

    fun parseRelease(jsonText: String): GithubRelease {
        val root = json.parseToJsonElement(jsonText) as? JsonObject
            ?: throw IllegalArgumentException("Malformed GitHub release JSON")
        val tag = (root["tag_name"] as? JsonPrimitive)?.content.orEmpty()
        if (tag.isEmpty()) throw IllegalArgumentException("Missing tag_name in release")
        val name = (root["name"] as? JsonPrimitive)?.content.orEmpty().ifEmpty { tag }
        val body = (root["body"] as? JsonPrimitive)?.content.orEmpty()
        val htmlUrl = (root["html_url"] as? JsonPrimitive)?.content.orEmpty()
        val publishedAt = (root["published_at"] as? JsonPrimitive)?.content.orEmpty()
        val assets = (root["assets"] as? JsonArray).orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val aName = (obj["name"] as? JsonPrimitive)?.content.orEmpty()
            val url = (obj["browser_download_url"] as? JsonPrimitive)?.content.orEmpty()
            val size = (obj["size"] as? JsonPrimitive)?.longOrNull ?: 0L
            val rawDigest = (obj["digest"] as? JsonPrimitive)?.content.orEmpty()
            val digest = rawDigest.removePrefix("sha256:").lowercase(Locale.US)
                .takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }.orEmpty()
            if (aName.isEmpty() || url.isEmpty()) null else ReleaseAsset(aName, url, size, digest)
        }
        return GithubRelease(
            tag = tag,
            version = normalizeVersion(tag),
            name = name,
            body = body,
            htmlUrl = htmlUrl,
            publishedAt = publishedAt,
            assets = assets,
            notesSha256 = findSha256InNotes(body),
        )
    }

    /**
     * Picks the best Android APK asset for Galaxy S25 Ultra (`arm64-v8a` preferred, then universal `.apk`).
     */
    fun pickAndroidApkAsset(release: GithubRelease): ReleaseAsset? {
        val apks = release.assets.filter {
            val lower = it.name.lowercase(Locale.US)
            lower.endsWith(".apk") && !lower.contains("debug")
        }
        if (apks.isEmpty()) return null
        return apks.firstOrNull { it.name.contains("arm64", ignoreCase = true) }
            ?: apks.firstOrNull { it.name.contains("universal", ignoreCase = true) }
            ?: apks.first()
    }

    fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16_384)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

class AppUpdater(
    private val context: Context,
    private val http: HttpClient,
    private val settings: SettingsRepository,
) {
    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    suspend fun checkIfDue(): UpdateUiState {
        val s = settings.settings.value
        if (!s.autoCheckUpdates) return _state.value
        val now = System.currentTimeMillis()
        if (now - s.lastUpdateCheckMs < UpdaterProtocol.CHECK_CADENCE_MS) return _state.value
        return checkForUpdates(force = false)
    }

    suspend fun checkForUpdates(
        force: Boolean = true,
        runningVersion: String = BuildConfig.VERSION_NAME,
    ): UpdateUiState = withContext(Dispatchers.IO) {
        _state.value = UpdateUiState.Checking
        val headers = mapOf(
            "Accept" to "application/vnd.github+json",
            "User-Agent" to "ShadeTube-Android/$runningVersion (+https://github.com/shadesofdeath/ShadeTube)",
        )
        val result = runCatching { http.get(UpdaterProtocol.DEFAULT_LATEST_URL, headers) }
            .getOrElse { err ->
                val st = UpdateUiState.Error(err.message ?: "Network error")
                _state.value = st
                return@withContext st
            }

        settings.setLastUpdateCheckMs(System.currentTimeMillis())

        if (result.statusCode == 404) {
            val st = UpdateUiState.NoReleases(runningVersion)
            _state.value = st
            return@withContext st
        }
        if (!result.isSuccess) {
            val st = UpdateUiState.Error("HTTP ${result.statusCode}")
            _state.value = st
            return@withContext st
        }

        val release = runCatching { UpdaterProtocol.parseRelease(result.body) }
            .getOrElse { err ->
                val st = UpdateUiState.Error(err.message ?: "Invalid release metadata")
                _state.value = st
                return@withContext st
            }

        val cmp = UpdaterProtocol.compareVersions(release.version, runningVersion)
        val skipped = settings.settings.value.skippedUpdateVersion
        val next = if (cmp > 0 && (force || skipped != release.version)) {
            UpdateUiState.Available(release, UpdaterProtocol.pickAndroidApkAsset(release))
        } else {
            UpdateUiState.UpToDate(runningVersion, release.version)
        }
        _state.value = next
        next
    }

    suspend fun skipVersion(version: String) {
        settings.setSkippedUpdateVersion(version)
        _state.value = UpdateUiState.UpToDate(BuildConfig.VERSION_NAME, version)
    }

    suspend fun downloadAndVerifyApk(release: GithubRelease, asset: ReleaseAsset): UpdateUiState =
        withContext(Dispatchers.IO) {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            // Clean previous temp APKs
            updatesDir.listFiles()?.forEach { if (it.isFile) it.delete() }
            val safeName = "ShadeTube-${release.version.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.apk"
            val outFile = File(updatesDir, safeName)

            val res = runCatching {
                val req = Request.Builder()
                    .url(asset.downloadUrl)
                    .header("User-Agent", "ShadeTube-Android/${BuildConfig.VERSION_NAME}")
                    .build()
                http.okHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("Download failed: HTTP ${resp.code}")
                    val body = resp.body
                    val total = body.contentLength().takeIf { it > 0 } ?: asset.sizeBytes
                    var done = 0L
                    _state.value = UpdateUiState.Downloading(release, 0L, total)
                    body.byteStream().use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buf = ByteArray(16_384)
                            var lastEmit = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 120L) {
                                    lastEmit = now
                                    _state.value = UpdateUiState.Downloading(release, done, total)
                                }
                            }
                        }
                    }
                }
                _state.value = UpdateUiState.Verifying(release)
                val actualSha = UpdaterProtocol.sha256File(outFile)
                val expectedHashes = buildList {
                    if (asset.sha256.isNotEmpty()) add(asset.sha256.lowercase(Locale.US))
                    addAll(release.notesSha256)
                }
                if (expectedHashes.isNotEmpty() && actualSha !in expectedHashes) {
                    outFile.delete()
                    error("SHA-256 checksum mismatch! Expected ${expectedHashes.first().take(12)}…, got ${actualSha.take(12)}…")
                }
                UpdateUiState.ReadyToInstall(release, outFile, actualSha)
            }.getOrElse { err ->
                outFile.delete()
                UpdateUiState.Error(err.message ?: "Download failed")
            }
            _state.value = res
            res
        }

    fun createInstallIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
