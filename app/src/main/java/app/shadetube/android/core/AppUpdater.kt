package app.shadetube.android.core

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

private const val TAG = "AppUpdater"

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

enum class UpdateFailureKind {
    NETWORK,
    INCOMPLETE_DOWNLOAD,
    CHECKSUM_MISMATCH,
    CORRUPT_APK,
    UNSIGNED_APK,
    PACKAGE_MISMATCH,
    VERSION_DOWNGRADE,
    SIGNATURE_MISMATCH,
    ABI_INCOMPATIBLE,
    INSTALL_LAUNCH_FAILED,
    UNKNOWN,
}

data class ApkZipInspection(
    val validZip: Boolean,
    val hasManifest: Boolean,
    val nativeAbis: Set<String>,
)

data class ApkVerificationOutcome(
    val ok: Boolean,
    val failureKind: UpdateFailureKind? = null,
    val detail: String = "",
)

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class UpToDate(val currentVersion: String, val latestVersion: String) : UpdateUiState
    data class NoReleases(val currentVersion: String) : UpdateUiState
    data class Available(val release: GithubRelease, val apkAsset: ReleaseAsset?) : UpdateUiState
    data class Downloading(val release: GithubRelease, val downloadedBytes: Long, val totalBytes: Long) : UpdateUiState
    data class Verifying(val release: GithubRelease) : UpdateUiState
    data class ReadyToInstall(
        val release: GithubRelease,
        val apkFile: File,
        val sha256Hex: String,
        val fileSizeBytes: Long = apkFile.length(),
        val assetName: String = apkFile.name,
        val sha256VerifiedAgainstSource: Boolean = false,
        val signatureVerified: Boolean = false,
        val targetVersionCode: Long = 0L,
        val statusNotice: String? = null,
    ) : UpdateUiState

    data class Error(
        val message: String,
        val kind: UpdateFailureKind = UpdateFailureKind.UNKNOWN,
        val hint: String = "",
        val release: GithubRelease? = null,
        val failedAsset: ReleaseAsset? = null,
    ) : UpdateUiState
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
            val mentionsHashOrApk = line.contains("sha256", ignoreCase = true) ||
                line.contains("sha-256", ignoreCase = true) ||
                line.contains(".apk", ignoreCase = true)
            if (!mentionsHashOrApk) continue
            hex64Regex.findAll(line).forEach { m ->
                out.add(m.groupValues[1].lowercase(Locale.US))
            }
        }
        return out.toList()
    }

    /**
     * Resolves the expected SHA-256 for a specific [asset] from GitHub's asset digest or release notes.
     */
    fun expectedSha256ForAsset(release: GithubRelease, asset: ReleaseAsset): String? {
        val direct = asset.sha256.trim().lowercase(Locale.US)
        if (direct.length == 64 && direct.all { it in '0'..'9' || it in 'a'..'f' }) {
            return direct
        }
        for (line in release.body.lines()) {
            if (line.contains(asset.name, ignoreCase = true)) {
                val match = hex64Regex.find(line)?.groupValues?.get(1)?.lowercase(Locale.US)
                if (match != null) return match
            }
        }
        if (release.notesSha256.size == 1) {
            return release.notesSha256.first().lowercase(Locale.US)
        }
        return null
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
     * Picks the best installable signed Android APK asset for this build & device ABI.
     *
     * Rules:
     * - Never selects `*-unsigned.apk` (Android always rejects unsigned packages with "App not installed").
     * - When running a debug-signed build ([preferDebug] = true), prefers a debug APK signed with the same
     *   debug key before falling back to signed release APKs.
     * - When running a release build ([preferDebug] = false), prefers signed release APKs matching the
     *   device ABI (`arm64-v8a` / `universal`).
     */
    fun pickAndroidApkAsset(
        release: GithubRelease,
        preferDebug: Boolean = false,
        supportedAbis: List<String> = listOf("arm64-v8a"),
    ): ReleaseAsset? {
        val installableApks = release.assets.filter { asset ->
            val lower = asset.name.lowercase(Locale.US)
            lower.endsWith(".apk") && !lower.contains("unsigned")
        }
        if (installableApks.isEmpty()) return null

        val debugApks = installableApks.filter { it.name.contains("debug", ignoreCase = true) }
        val releaseApks = installableApks.filter { !it.name.contains("debug", ignoreCase = true) }

        fun selectBestAbi(candidates: List<ReleaseAsset>): ReleaseAsset? {
            if (candidates.isEmpty()) return null
            for (abi in supportedAbis) {
                val abiLower = abi.lowercase(Locale.US)
                val shortToken = if (abiLower.startsWith("arm64")) "arm64" else abiLower
                candidates.firstOrNull {
                    val lower = it.name.lowercase(Locale.US)
                    lower.contains(abiLower) || lower.contains(shortToken)
                }?.let { return it }
            }
            candidates.firstOrNull { it.name.contains("universal", ignoreCase = true) }?.let { return it }
            val abiNeutral = candidates.firstOrNull { asset ->
                val lower = asset.name.lowercase(Locale.US)
                !lower.contains("x86") && !lower.contains("armeabi") && !lower.contains("arm32")
            }
            return abiNeutral ?: candidates.first()
        }

        return if (preferDebug) {
            selectBestAbi(debugApks) ?: selectBestAbi(releaseApks)
        } else {
            selectBestAbi(releaseApks)
        }
    }

    fun hasValidApkZipHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        return runCatching {
            val header = ByteArray(4)
            FileInputStream(file).use { input ->
                val read = input.read(header)
                read == 4 &&
                    header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            }
        }.getOrDefault(false)
    }

    fun inspectApkZip(file: File): ApkZipInspection {
        if (!hasValidApkZipHeader(file)) {
            return ApkZipInspection(validZip = false, hasManifest = false, nativeAbis = emptySet())
        }
        return runCatching {
            ZipFile(file).use { zip ->
                var hasManifest = false
                val abis = LinkedHashSet<String>()
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (name == "AndroidManifest.xml") {
                        hasManifest = true
                    } else if (name.startsWith("lib/") && name.endsWith(".so")) {
                        val parts = name.split('/')
                        if (parts.size >= 3 && parts[1].isNotBlank()) {
                            abis.add(parts[1])
                        }
                    }
                }
                ApkZipInspection(validZip = true, hasManifest = hasManifest, nativeAbis = abis)
            }
        }.getOrDefault(ApkZipInspection(validZip = false, hasManifest = false, nativeAbis = emptySet()))
    }

    fun isAbiCompatible(apkNativeAbis: Set<String>, deviceSupportedAbis: List<String>): Boolean {
        if (apkNativeAbis.isEmpty() || deviceSupportedAbis.isEmpty()) return true
        return apkNativeAbis.any { abi ->
            deviceSupportedAbis.any { supported -> supported.equals(abi, ignoreCase = true) }
        }
    }

    fun areSigningDigestsCompatible(installedCertDigests: Set<String>, apkCertDigests: Set<String>): Boolean {
        if (apkCertDigests.isEmpty()) return false
        if (installedCertDigests.isEmpty()) return true
        return installedCertDigests.any { it in apkCertDigests }
    }

    fun validateDownloadCompleteness(
        actualBytes: Long,
        contentLengthHeader: Long,
        assetSizeBytes: Long,
    ): ApkVerificationOutcome {
        if (actualBytes <= 0L) {
            return ApkVerificationOutcome(false, UpdateFailureKind.INCOMPLETE_DOWNLOAD, "0 bytes received")
        }
        if (contentLengthHeader > 0L && actualBytes != contentLengthHeader) {
            return ApkVerificationOutcome(
                ok = false,
                failureKind = UpdateFailureKind.INCOMPLETE_DOWNLOAD,
                detail = "received $actualBytes of $contentLengthHeader bytes",
            )
        }
        if (assetSizeBytes > 0L && actualBytes != assetSizeBytes) {
            return ApkVerificationOutcome(
                ok = false,
                failureKind = UpdateFailureKind.INCOMPLETE_DOWNLOAD,
                detail = "received $actualBytes of expected $assetSizeBytes bytes",
            )
        }
        return ApkVerificationOutcome(ok = true)
    }

    fun validateApkPackageMetadata(
        expectedPackageName: String,
        installedVersionCode: Long,
        installedCertDigests: Set<String>,
        apkPackageName: String?,
        apkVersionCode: Long,
        apkCertDigests: Set<String>,
        apkNativeAbis: Set<String>,
        deviceSupportedAbis: List<String>,
    ): ApkVerificationOutcome {
        if (apkPackageName.isNullOrBlank()) {
            return ApkVerificationOutcome(false, UpdateFailureKind.CORRUPT_APK, "Archive cannot be parsed")
        }
        if (apkPackageName != expectedPackageName) {
            return ApkVerificationOutcome(
                ok = false,
                failureKind = UpdateFailureKind.PACKAGE_MISMATCH,
                detail = "$apkPackageName != $expectedPackageName",
            )
        }
        if (apkVersionCode < installedVersionCode) {
            return ApkVerificationOutcome(
                ok = false,
                failureKind = UpdateFailureKind.VERSION_DOWNGRADE,
                detail = "$apkVersionCode < $installedVersionCode",
            )
        }
        if (apkCertDigests.isEmpty()) {
            return ApkVerificationOutcome(false, UpdateFailureKind.UNSIGNED_APK, "APK has no signing certificate")
        }
        if (!areSigningDigestsCompatible(installedCertDigests, apkCertDigests)) {
            return ApkVerificationOutcome(
                ok = false,
                failureKind = UpdateFailureKind.SIGNATURE_MISMATCH,
                detail = "Signing key mismatch",
            )
        }
        if (!isAbiCompatible(apkNativeAbis, deviceSupportedAbis)) {
            return ApkVerificationOutcome(
                ok = false,
                failureKind = UpdateFailureKind.ABI_INCOMPATIBLE,
                detail = "APK ABIs=${apkNativeAbis.joinToString()}, device=${deviceSupportedAbis.joinToString()}",
            )
        }
        return ApkVerificationOutcome(ok = true)
    }

    fun sha256Bytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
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

    private fun isRussianLocale(): Boolean =
        Locale.getDefault().language.equals("ru", ignoreCase = true)

    private fun updatesDirectory(): File = File(context.filesDir, "updates").apply { mkdirs() }

    private fun cleanupOldUpdateFiles() {
        runCatching {
            updatesDirectory().listFiles()?.forEach { if (it.isFile) it.delete() }
            File(context.cacheDir, "updates").listFiles()?.forEach { if (it.isFile) it.delete() }
        }
    }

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
            "User-Agent" to "ShadeTube-Android/$runningVersion (+https://github.com/Mario15987/ShadeTube-Android)",
        )
        val result = runCatching { http.get(UpdaterProtocol.DEFAULT_LATEST_URL, headers) }
            .getOrElse { err ->
                val ru = isRussianLocale()
                val st = UpdateUiState.Error(
                    message = if (ru) "Ошибка сети при проверке обновлений: ${err.message ?: "нет соединения"}"
                    else "Network error while checking updates: ${err.message ?: "connection failed"}",
                    kind = UpdateFailureKind.NETWORK,
                    hint = if (ru) "Проверьте подключение к интернету или настройки прокси и повторите попытку."
                    else "Check your internet connection or proxy settings and try again.",
                )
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
            val ru = isRussianLocale()
            val st = UpdateUiState.Error(
                message = if (ru) "Сервер GitHub вернул ошибку HTTP ${result.statusCode}"
                else "GitHub API returned HTTP ${result.statusCode}",
                kind = UpdateFailureKind.NETWORK,
                hint = if (ru) "Попробуйте позже или проверьте лимит запросов GitHub."
                else "Try again later or open the release page directly.",
            )
            _state.value = st
            return@withContext st
        }

        val release = runCatching { UpdaterProtocol.parseRelease(result.body) }
            .getOrElse { err ->
                val st = UpdateUiState.Error(
                    message = err.message ?: "Invalid release metadata",
                    kind = UpdateFailureKind.UNKNOWN,
                )
                _state.value = st
                return@withContext st
            }

        val cmp = UpdaterProtocol.compareVersions(release.version, runningVersion)
        val skipped = settings.settings.value.skippedUpdateVersion
        val next = if (cmp > 0 && (force || skipped != release.version)) {
            val pickedAsset = UpdaterProtocol.pickAndroidApkAsset(
                release = release,
                preferDebug = BuildConfig.DEBUG,
                supportedAbis = Build.SUPPORTED_ABIS.toList(),
            )
            UpdateUiState.Available(release, pickedAsset)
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
            cleanupOldUpdateFiles()
            val updatesDir = updatesDirectory()
            val safeName = "ShadeTube-${release.version.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.apk"
            val partFile = File(updatesDir, "$safeName.part")
            val outFile = File(updatesDir, safeName)
            val ru = isRussianLocale()

            fun fail(kind: UpdateFailureKind, message: String, hint: String): UpdateUiState.Error {
                Log.w(TAG, "APK update failed [$kind]: $message ($hint)")
                partFile.delete()
                outFile.delete()
                return UpdateUiState.Error(
                    message = message,
                    kind = kind,
                    hint = hint,
                    release = release,
                    failedAsset = asset,
                )
            }

            val res: UpdateUiState = try {
                val downloadClient = http.okHttp.newBuilder()
                    .connectTimeout(20, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .writeTimeout(30, TimeUnit.SECONDS)
                    .callTimeout(0, TimeUnit.MILLISECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build()

                val req = Request.Builder()
                    .url(asset.downloadUrl)
                    .header("User-Agent", "ShadeTube-Android/${BuildConfig.VERSION_NAME}")
                    .header("Accept", "application/octet-stream")
                    .build()

                var headerContentLength = -1L
                var downloadedBytes = 0L

                downloadClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext fail(
                            kind = UpdateFailureKind.NETWORK,
                            message = if (ru) "Не удалось скачать APK (HTTP ${resp.code})"
                            else "Failed to download APK (HTTP ${resp.code})",
                            hint = if (ru) "Проверьте подключение к сети или откройте страницу релиза на GitHub."
                            else "Check your network connection or open the release page on GitHub.",
                        ).also { _state.value = it }
                    }
                    val body = resp.body
                    headerContentLength = body.contentLength()
                    val total = headerContentLength.takeIf { it > 0L } ?: asset.sizeBytes
                    _state.value = UpdateUiState.Downloading(release, 0L, total)
                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(32_768)
                            var lastEmit = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n == -1) break
                                if (n > 0) {
                                    output.write(buf, 0, n)
                                    downloadedBytes += n
                                    val now = System.currentTimeMillis()
                                    if (now - lastEmit >= 120L) {
                                        lastEmit = now
                                        _state.value = UpdateUiState.Downloading(release, downloadedBytes, total)
                                    }
                                }
                            }
                            output.flush()
                            runCatching { output.fd.sync() }
                        }
                    }
                    _state.value = UpdateUiState.Downloading(release, downloadedBytes, total.coerceAtLeast(downloadedBytes))
                }

                _state.value = UpdateUiState.Verifying(release)

                // 1. Check complete download size
                val diskLength = partFile.length()
                val sizeCheck = UpdaterProtocol.validateDownloadCompleteness(
                    actualBytes = diskLength,
                    contentLengthHeader = headerContentLength,
                    assetSizeBytes = asset.sizeBytes,
                )
                if (!sizeCheck.ok) {
                    return@withContext fail(
                        kind = UpdateFailureKind.INCOMPLETE_DOWNLOAD,
                        message = if (ru) "APK скачался не полностью (${sizeCheck.detail})"
                        else "APK download was incomplete (${sizeCheck.detail})",
                        hint = if (ru) "Соединение оборвалось до окончания загрузки. Нажмите «Повторить»."
                        else "Connection dropped before finishing download. Tap Retry to download again.",
                    ).also { _state.value = it }
                }

                // 2. Check SHA-256 against GitHub asset digest or release notes
                val actualSha = UpdaterProtocol.sha256File(partFile)
                val expectedSha = UpdaterProtocol.expectedSha256ForAsset(release, asset)
                if (expectedSha != null && !actualSha.equals(expectedSha, ignoreCase = true)) {
                    return@withContext fail(
                        kind = UpdateFailureKind.CHECKSUM_MISMATCH,
                        message = if (ru) "Ошибка контрольной суммы SHA-256: ожидалось ${expectedSha.take(12)}…, получено ${actualSha.take(12)}…"
                        else "SHA-256 checksum mismatch: expected ${expectedSha.take(12)}…, got ${actualSha.take(12)}…",
                        hint = if (ru) "Файл повредился при передаче или был изменён. Повторите загрузку."
                        else "The file was corrupted in transit. Retry the download.",
                    ).also { _state.value = it }
                }

                // 3. Verify ZIP / APK structure & native ABIs
                val zipInfo = UpdaterProtocol.inspectApkZip(partFile)
                if (!zipInfo.validZip || !zipInfo.hasManifest) {
                    return@withContext fail(
                        kind = UpdateFailureKind.CORRUPT_APK,
                        message = if (ru) "Скачанный файл не является корректным APK-архивом"
                        else "Downloaded file is not a valid APK archive",
                        hint = if (ru) "Возможно, прокси или сеть вернули страницу ошибки вместо APK. Повторите загрузку или скачайте вручную с GitHub."
                        else "A proxy or network error may have returned an invalid file. Retry or download directly from GitHub.",
                    ).also { _state.value = it }
                }

                // 4. Atomically finalize APK filename before PackageManager inspection
                if (outFile.exists()) outFile.delete()
                if (!partFile.renameTo(outFile)) {
                    partFile.copyTo(outFile, overwrite = true)
                    partFile.delete()
                }

                // 5. Inspect APK packageId, versionCode, signature compatibility & ABI via PackageManager
                val archiveInfo = getArchivePackageInfo(outFile)
                val installedInfo = getInstalledPackageInfo()
                val installedVersionCode = installedInfo?.longVersionCode ?: BuildConfig.VERSION_CODE.toLong()
                val installedCerts = extractCertDigests(installedInfo?.signingInfo)
                val apkCerts = extractCertDigests(archiveInfo?.signingInfo)
                val apkVersionCode = archiveInfo?.longVersionCode ?: -1L

                val metaCheck = UpdaterProtocol.validateApkPackageMetadata(
                    expectedPackageName = context.packageName,
                    installedVersionCode = installedVersionCode,
                    installedCertDigests = installedCerts,
                    apkPackageName = archiveInfo?.packageName,
                    apkVersionCode = apkVersionCode,
                    apkCertDigests = apkCerts,
                    apkNativeAbis = zipInfo.nativeAbis,
                    deviceSupportedAbis = Build.SUPPORTED_ABIS.toList(),
                )
                if (!metaCheck.ok) {
                    val (msg, hint) = describeValidationFailure(metaCheck, ru)
                    return@withContext fail(metaCheck.failureKind ?: UpdateFailureKind.CORRUPT_APK, msg, hint)
                        .also { _state.value = it }
                }

                UpdateUiState.ReadyToInstall(
                    release = release,
                    apkFile = outFile,
                    sha256Hex = actualSha,
                    fileSizeBytes = outFile.length(),
                    assetName = asset.name,
                    sha256VerifiedAgainstSource = expectedSha != null,
                    signatureVerified = installedCerts.isNotEmpty() && apkCerts.isNotEmpty(),
                    targetVersionCode = apkVersionCode,
                )
            } catch (io: IOException) {
                fail(
                    kind = UpdateFailureKind.NETWORK,
                    message = if (ru) "Сбой сети при скачивании APK: ${io.message ?: "разрыв соединения"}"
                    else "Network error while downloading APK: ${io.message ?: "connection interrupted"}",
                    hint = if (ru) "Проверьте стабильность интернета или VPN/прокси и попробуйте снова."
                    else "Check your network/proxy stability and retry the download.",
                )
            } catch (t: Throwable) {
                fail(
                    kind = UpdateFailureKind.UNKNOWN,
                    message = t.message ?: if (ru) "Ошибка при подготовке обновления" else "Update preparation failed",
                    hint = if (ru) "Попробуйте повторить загрузку или скачать APK вручную на странице релиза."
                    else "Retry the download or open the GitHub release page directly.",
                )
            }

            _state.value = res
            res
        }

    fun createInstallIntent(apkFile: File): Intent {
        require(apkFile.exists() && apkFile.length() > 0L) {
            "APK file is missing or empty: ${apkFile.absolutePath}"
        }
        val authority = "${context.packageName}.fileprovider"
        val uri: Uri = FileProvider.getUriForFile(context, authority, apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri(apkFile.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Launches the Android system package installer with preflight file & permission checks,
     * converting any launch/FileProvider failure into a clear [UpdateUiState.Error].
     */
    fun launchInstall(activityContext: Context, ready: UpdateUiState.ReadyToInstall) {
        val ru = isRussianLocale()
        val apkFile = ready.apkFile
        if (!apkFile.exists() || apkFile.length() <= 0L || (ready.fileSizeBytes > 0L && apkFile.length() != ready.fileSizeBytes)) {
            _state.value = UpdateUiState.Error(
                message = if (ru) "Файл APK был удалён или повреждён до запуска установки"
                else "Downloaded APK file is missing or corrupted",
                kind = UpdateFailureKind.INCOMPLETE_DOWNLOAD,
                hint = if (ru) "Нажмите «Повторить загрузку», чтобы скачать файл заново."
                else "Tap Retry Download to fetch the APK again.",
                release = ready.release,
            )
            return
        }

        if (!context.packageManager.canRequestPackageInstalls()) {
            val opened = runCatching {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                activityContext.startActivity(permIntent)
            }.isSuccess
            _state.value = if (opened) {
                ready.copy(
                    statusNotice = if (ru) "Включите «Разрешить установку из этого источника» для ShadeTube и затем снова нажмите «Установить APK»."
                    else "Enable 'Allow from this source' for ShadeTube, then tap Install APK again.",
                )
            } else {
                UpdateUiState.Error(
                    message = if (ru) "Нет разрешения на установку APK из неизвестных источников"
                    else "Permission to install unknown apps is not granted",
                    kind = UpdateFailureKind.INSTALL_LAUNCH_FAILED,
                    hint = if (ru) "Откройте Настройки Android → Приложения → ShadeTube → Установка неизвестных приложений."
                    else "Open Android Settings → Apps → ShadeTube → Install unknown apps.",
                    release = ready.release,
                )
            }
            return
        }

        val launchResult = runCatching {
            val installIntent = createInstallIntent(apkFile)
            activityContext.startActivity(installIntent)
        }

        launchResult.onSuccess {
            if (ready.statusNotice != null) {
                _state.value = ready.copy(statusNotice = null)
            }
        }.onFailure { err ->
            Log.e(TAG, "Failed to start APK installer", err)
            _state.value = UpdateUiState.Error(
                message = if (ru) "Не удалось открыть установщик Android: ${err.message ?: err.javaClass.simpleName}"
                else "Failed to launch Android installer: ${err.message ?: err.javaClass.simpleName}",
                kind = UpdateFailureKind.INSTALL_LAUNCH_FAILED,
                hint = if (ru) "Попробуйте скачать APK повторно или установите его вручную со страницы релиза GitHub."
                else "Try downloading the APK again or install it manually from the GitHub release page.",
                release = ready.release,
            )
        }
    }

    private fun describeValidationFailure(outcome: ApkVerificationOutcome, ru: Boolean): Pair<String, String> =
        when (outcome.failureKind) {
            UpdateFailureKind.UNSIGNED_APK -> if (ru) {
                "APK-файл не подписан — Android отклонит установку («Приложение не установлено»)." to
                    "Скачайте подписанную сборку со страницы релиза GitHub."
            } else {
                "APK is unsigned — Android will reject installation ('App not installed')." to
                    "Download a signed build from the GitHub release page."
            }
            UpdateFailureKind.SIGNATURE_MISMATCH -> if (ru) {
                "Конфликт подписи APK: обновление подписано другим ключом (например, release вместо debug)." to
                    "Android не позволяет обновлять приложение поверх сборки с другой подписью. Установите APK с той же подписью либо удалите текущую версию перед установкой."
            } else {
                "APK signing conflict: this update is signed with a different certificate (e.g. release vs debug)." to
                    "Android blocks in-place updates across different signing keys. Install a build with the same signature or uninstall the current app first."
            }
            UpdateFailureKind.VERSION_DOWNGRADE -> if (ru) {
                "Конфликт версии: скачанный APK имеет более низкий versionCode (${outcome.detail})." to
                    "Android запрещает установку старой версии поверх новой."
            } else {
                "Version downgrade blocked: downloaded APK has a lower versionCode (${outcome.detail})." to
                    "Android does not allow installing an older version over a newer one."
            }
            UpdateFailureKind.PACKAGE_MISMATCH -> if (ru) {
                "Несовпадающий идентификатор пакета APK (${outcome.detail})." to
                    "Этот файл относится к другому приложению и не может обновить ShadeTube."
            } else {
                "APK package ID mismatch (${outcome.detail})." to
                    "This APK belongs to a different applicationId and cannot update ShadeTube."
            }
            UpdateFailureKind.ABI_INCOMPATIBLE -> if (ru) {
                "Несовместимая архитектура процессора (${outcome.detail})." to
                    "Нужна сборка с поддержкой arm64-v8a для этого устройства."
            } else {
                "Incompatible CPU architecture (${outcome.detail})." to
                    "This device requires a compatible ABI such as arm64-v8a."
            }
            else -> if (ru) {
                "APK повреждён или несовместим с вашей версией Android (${outcome.detail})." to
                    "Повторите загрузку или скачайте APK вручную на GitHub."
            } else {
                "APK is corrupted or incompatible with this Android version (${outcome.detail})." to
                    "Retry the download or grab the APK directly from GitHub."
            }
        }

    @Suppress("DEPRECATION")
    private fun getArchivePackageInfo(apkFile: File): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            context.packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun getInstalledPackageInfo(): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
        }
    }.getOrNull()

    private fun extractCertDigests(signingInfo: SigningInfo?): Set<String> {
        if (signingInfo == null) return emptySet()
        val signatures = buildList {
            signingInfo.apkContentsSigners?.let { addAll(it) }
            if (!signingInfo.hasMultipleSigners()) {
                signingInfo.signingCertificateHistory?.let { addAll(it) }
            }
        }
        return signatures.mapTo(LinkedHashSet()) { sig ->
            UpdaterProtocol.sha256Bytes(sig.toByteArray())
        }
    }
}
