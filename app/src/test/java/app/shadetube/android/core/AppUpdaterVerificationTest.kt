package app.shadetube.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AppUpdaterVerificationTest {

    @Test
    fun pickAndroidApkAssetNeverSelectsUnsignedAndMatchesBuildType() {
        val debugHash = "1".repeat(64)
        val unsignedHash = "2".repeat(64)
        val releaseV164 = GithubRelease(
            tag = "v0.16.4",
            version = "0.16.4",
            name = "ShadeTube Android v0.16.4",
            body = """
                | Файл | Размер | SHA-256 |
                | --- | ---: | --- |
                | `ShadeTube-0.16.4-debug.apk` | 88.70 MB | `$debugHash` |
                | `ShadeTube-0.16.4-arm64-v8a-release-unsigned.apk` | 12.94 MB | `$unsignedHash` |
            """.trimIndent(),
            htmlUrl = "https://github.com/Mario15987/ShadeTube-Android/releases/tag/v0.16.4",
            publishedAt = "2026-12-08T19:00:00Z",
            assets = listOf(
                ReleaseAsset("ShadeTube-0.16.4-arm64-v8a-release-unsigned.apk", "https://example.invalid/unsigned.apk", 13_000_000L),
                ReleaseAsset("ShadeTube-0.16.4-debug.apk", "https://example.invalid/debug.apk", 93_000_000L),
            ),
            notesSha256 = listOf(debugHash, unsignedHash),
        )

        // Running debug build: picks signed debug APK, NEVER unsigned release APK
        val pickedForDebug = UpdaterProtocol.pickAndroidApkAsset(releaseV164, preferDebug = true, supportedAbis = listOf("arm64-v8a"))
        assertNotNull(pickedForDebug)
        assertEquals("ShadeTube-0.16.4-debug.apk", pickedForDebug!!.name)
        assertEquals(debugHash, UpdaterProtocol.expectedSha256ForAsset(releaseV164, pickedForDebug))

        // Running release build when only unsigned release APK exists: refuses unsigned APK
        val pickedForReleaseOnlyUnsigned = UpdaterProtocol.pickAndroidApkAsset(releaseV164, preferDebug = false, supportedAbis = listOf("arm64-v8a"))
        assertNull(pickedForReleaseOnlyUnsigned)

        // When a signed arm64 release APK exists alongside debug: each build picks its matching APK
        val signedReleaseAsset = ReleaseAsset("ShadeTube-0.16.5-arm64-v8a-release.apk", "https://example.invalid/rel.apk", 13_000_000L, sha256 = "3".repeat(64))
        val releaseWithSigned = releaseV164.copy(assets = releaseV164.assets + signedReleaseAsset)
        assertEquals(
            "ShadeTube-0.16.5-arm64-v8a-release.apk",
            UpdaterProtocol.pickAndroidApkAsset(releaseWithSigned, preferDebug = false, supportedAbis = listOf("arm64-v8a"))?.name,
        )
        assertEquals(
            "ShadeTube-0.16.4-debug.apk",
            UpdaterProtocol.pickAndroidApkAsset(releaseWithSigned, preferDebug = true, supportedAbis = listOf("arm64-v8a"))?.name,
        )
    }

    @Test
    fun downloadCompletenessRejectsTruncatedAndEmptyFiles() {
        assertFalse(UpdaterProtocol.validateDownloadCompleteness(0L, 1000L, 1000L).ok)
        assertEquals(
            UpdateFailureKind.INCOMPLETE_DOWNLOAD,
            UpdaterProtocol.validateDownloadCompleteness(512L, 1000L, 1000L).failureKind,
        )
        assertEquals(
            UpdateFailureKind.INCOMPLETE_DOWNLOAD,
            UpdaterProtocol.validateDownloadCompleteness(1000L, -1L, 1200L).failureKind,
        )
        assertTrue(UpdaterProtocol.validateDownloadCompleteness(1200L, 1200L, 1200L).ok)
    }

    @Test
    fun inspectApkZipValidatesManifestAndExtractsAbis() {
        val validApk = File.createTempFile("st_valid_apk", ".apk")
        val htmlPage = File.createTempFile("st_bad_apk", ".apk")
        try {
            ZipOutputStream(FileOutputStream(validApk)).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(byteArrayOf(0x03, 0x00, 0x08, 0x00))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("lib/arm64-v8a/libnative.so"))
                zos.write(byteArrayOf(0x7F, 0x45, 0x4C, 0x46))
                zos.closeEntry()
            }
            val good = UpdaterProtocol.inspectApkZip(validApk)
            assertTrue(good.validZip)
            assertTrue(good.hasManifest)
            assertEquals(setOf("arm64-v8a"), good.nativeAbis)

            htmlPage.writeText("<html><body>502 Bad Gateway</body></html>")
            val bad = UpdaterProtocol.inspectApkZip(htmlPage)
            assertFalse(bad.validZip)
            assertFalse(bad.hasManifest)
        } finally {
            validApk.delete()
            htmlPage.delete()
        }
    }

    @Test
    fun validateApkPackageMetadataCatchesSignatureDowngradePackageAndAbiConflicts() {
        val installedKey = setOf("a".repeat(64))
        val otherKey = setOf("b".repeat(64))

        // Valid in-place upgrade
        assertTrue(
            UpdaterProtocol.validateApkPackageMetadata(
                expectedPackageName = "app.shadetube.android",
                installedVersionCode = 163L,
                installedCertDigests = installedKey,
                apkPackageName = "app.shadetube.android",
                apkVersionCode = 164L,
                apkCertDigests = installedKey,
                apkNativeAbis = setOf("arm64-v8a", "x86_64"),
                deviceSupportedAbis = listOf("arm64-v8a"),
            ).ok,
        )

        // Unsigned APK
        assertEquals(
            UpdateFailureKind.UNSIGNED_APK,
            UpdaterProtocol.validateApkPackageMetadata(
                expectedPackageName = "app.shadetube.android",
                installedVersionCode = 163L,
                installedCertDigests = installedKey,
                apkPackageName = "app.shadetube.android",
                apkVersionCode = 164L,
                apkCertDigests = emptySet(),
                apkNativeAbis = setOf("arm64-v8a"),
                deviceSupportedAbis = listOf("arm64-v8a"),
            ).failureKind,
        )

        // Signing key mismatch (e.g. release vs debug)
        assertEquals(
            UpdateFailureKind.SIGNATURE_MISMATCH,
            UpdaterProtocol.validateApkPackageMetadata(
                expectedPackageName = "app.shadetube.android",
                installedVersionCode = 163L,
                installedCertDigests = installedKey,
                apkPackageName = "app.shadetube.android",
                apkVersionCode = 164L,
                apkCertDigests = otherKey,
                apkNativeAbis = setOf("arm64-v8a"),
                deviceSupportedAbis = listOf("arm64-v8a"),
            ).failureKind,
        )

        // Downgrade blocked
        assertEquals(
            UpdateFailureKind.VERSION_DOWNGRADE,
            UpdaterProtocol.validateApkPackageMetadata(
                expectedPackageName = "app.shadetube.android",
                installedVersionCode = 164L,
                installedCertDigests = installedKey,
                apkPackageName = "app.shadetube.android",
                apkVersionCode = 163L,
                apkCertDigests = installedKey,
                apkNativeAbis = setOf("arm64-v8a"),
                deviceSupportedAbis = listOf("arm64-v8a"),
            ).failureKind,
        )

        // Wrong applicationId
        assertEquals(
            UpdateFailureKind.PACKAGE_MISMATCH,
            UpdaterProtocol.validateApkPackageMetadata(
                expectedPackageName = "app.shadetube.android",
                installedVersionCode = 163L,
                installedCertDigests = installedKey,
                apkPackageName = "app.shadetube.other",
                apkVersionCode = 164L,
                apkCertDigests = installedKey,
                apkNativeAbis = setOf("arm64-v8a"),
                deviceSupportedAbis = listOf("arm64-v8a"),
            ).failureKind,
        )

        // Incompatible ABI
        assertEquals(
            UpdateFailureKind.ABI_INCOMPATIBLE,
            UpdaterProtocol.validateApkPackageMetadata(
                expectedPackageName = "app.shadetube.android",
                installedVersionCode = 163L,
                installedCertDigests = installedKey,
                apkPackageName = "app.shadetube.android",
                apkVersionCode = 164L,
                apkCertDigests = installedKey,
                apkNativeAbis = setOf("x86_64"),
                deviceSupportedAbis = listOf("arm64-v8a"),
            ).failureKind,
        )
    }
}
