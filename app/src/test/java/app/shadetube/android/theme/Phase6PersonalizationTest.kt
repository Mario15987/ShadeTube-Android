package app.shadetube.android.theme

import app.shadetube.android.core.AppLanguage
import app.shadetube.android.core.CldrPlurals
import app.shadetube.android.core.HomeLayout
import app.shadetube.android.core.HomeLayoutLogic
import app.shadetube.android.core.HomePin
import app.shadetube.android.core.I18nCatalog
import app.shadetube.android.core.I18nManager
import app.shadetube.android.core.UpdaterProtocol
import app.shadetube.android.ui.theme.ThemeColorMath
import app.shadetube.android.ui.theme.ThemeJsonCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class Phase6PersonalizationTest {

    private fun assetsRoot(): File {
        val candidates = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/assets from ${File(".").absolutePath}")
    }

    @Test
    fun allEightUpstreamThemePresetsLoadWithHighContrast() {
        val root = assetsRoot()
        val files = listOf(
            Triple("amoled", "themes/amoled.json", false),
            Triple("dark", "tokens/tokens.dark.json", false),
            Triple("nord", "themes/nord.json", false),
            Triple("sepia", "themes/sepia.json", false),
            Triple("graphite", "themes/graphite.json", false),
            Triple("light", "tokens/tokens.light.json", true),
            Triple("pastel", "themes/pastel.json", true),
            Triple("snow", "themes/snow.json", true),
        )
        for ((id, rel, expectedLight) in files) {
            val file = File(root, rel)
            assertTrue("Missing bundled theme asset: $rel", file.isFile)
            val spec = ThemeJsonCodec.parseThemeJson(id, file.readText(Charsets.UTF_8))
            assertEquals("Light flag mismatch for $id", expectedLight, spec.isLight)
            val ratio = ThemeColorMath.contrastRatio(spec.textPrimary, spec.background)
            assertTrue("Expected high WCAG contrast (>= 7.0) for $id, got $ratio", ratio >= 7.0)
        }
    }

    @Test
    fun themeJsonExportImportRoundTripAndWcagAdaptAccent() {
        val custom = ThemeJsonCodec.buildFromKeys(
            id = "user:cyber-oled",
            name = "Cyber OLED",
            isLight = false,
            background = 0xFF05050AL,
            surface = 0xFF10101CL,
            textPrimary = 0xFFF2F4FFL,
            outline = 0xFF8A94B8L,
            accent = 0xFF00F5D4L,
            isCustom = true,
        )
        val json = ThemeJsonCodec.exportThemeJson(custom)
        assertTrue(json.contains("\"shadetube-theme/1\""))
        val reparsed = ThemeJsonCodec.parseThemeJson(custom.id, json, isCustom = true)
        assertEquals("Cyber OLED", reparsed.name)
        assertFalse(reparsed.isLight)
        assertEquals(custom.background, reparsed.background)
        assertEquals(custom.surface, reparsed.surface)
        assertEquals(custom.textPrimary, reparsed.textPrimary)
        assertEquals(custom.accent, reparsed.accent)

        // Too-bright yellow on white light background must be darkened to reach >= 3.0:1 WCAG contrast
        val adaptedLight = ThemeColorMath.adaptAccent(0xFFDDFF47L, 0xFFFFFFFFL, isLight = true)
        assertTrue(ThemeColorMath.contrastRatio(adaptedLight, 0xFFFFFFFFL) >= 3.0)

        // Too-dark blue on black dark background must be lightened to reach >= 3.0:1 WCAG contrast
        val adaptedDark = ThemeColorMath.adaptAccent(0xFF101840L, 0xFF000000L, isLight = false)
        assertTrue(ThemeColorMath.contrastRatio(adaptedDark, 0xFF000000L) >= 3.0)

        assertEquals(21.0, ThemeColorMath.contrastRatio(0xFFFFFFFFL, 0xFF000000L), 0.05)
        assertEquals("AAA", ThemeColorMath.wcagGrade(12.0))
        assertEquals("AA", ThemeColorMath.wcagGrade(5.0))
        assertEquals("Low", ThemeColorMath.wcagGrade(2.1))
    }

    @Test
    fun homeLayoutArrangeMoveHidePinAndReset() {
        val natural = listOf("pinned", "recent", "daily", "discover")
        var layout = HomeLayout()

        // Move "discover" to top (index 0)
        layout = HomeLayoutLogic.move(layout, natural, "discover", 0)
        assertEquals(listOf("discover", "pinned", "recent", "daily"), HomeLayoutLogic.arrange(natural, layout))

        // Newly introduced shelf "concerts" right after "recent" in natural order stays after "recent"
        val expandedNatural = listOf("pinned", "recent", "concerts", "daily", "discover")
        val arranged = HomeLayoutLogic.arrange(expandedNatural, layout)
        assertEquals(arranged.indexOf("recent") + 1, arranged.indexOf("concerts"))

        // Hide shelf
        layout = HomeLayoutLogic.setHidden(layout, "daily", true)
        assertTrue(layout.isHidden("daily"))

        // Pin up to 48 items; 49th is ignored
        for (i in 1..50) {
            layout = HomeLayoutLogic.pin(layout, HomePin(kind = "album", id = "al:$i", name = "Album $i"))
        }
        assertEquals(HomeLayoutLogic.MAX_PINS, layout.pins.size)
        assertEquals("al:48", layout.pins.first().id)

        // Reset restores order & hidden, keeps pins
        layout = HomeLayoutLogic.reset(layout)
        assertTrue(layout.order.isEmpty())
        assertTrue(layout.hidden.isEmpty())
        assertEquals(HomeLayoutLogic.MAX_PINS, layout.pins.size)

        // Unpin & JSON round-trip
        layout = HomeLayoutLogic.unpin(layout, "album", "al:48")
        assertEquals(47, layout.pins.size)
        val restored = HomeLayoutLogic.fromJson(HomeLayoutLogic.toJson(layout))
        assertEquals(47, restored.pins.size)
    }

    @Test
    fun allElevenLanguagesLoadAndApplyCldrPlurals() {
        val root = assetsRoot()
        assertEquals(11, I18nManager.SUPPORTED_LANGUAGES.size)

        val fileCodes = listOf("de", "en", "es", "fr", "id", "ja", "ko", "pt", "ru", "uk")
        for (code in fileCodes) {
            val f = File(root, "i18n/$code.json")
            assertTrue("Missing i18n asset for $code", f.isFile)
            val catalog = I18nCatalog.parse(code, f.readText(Charsets.UTF_8))
            assertTrue("Catalog $code unexpectedly small: ${catalog.size}", catalog.size > 500)
        }

        // Verify Russian & Ukrainian CLDR Slavic plurals
        assertEquals("one", CldrPlurals.category("ru", 1))
        assertEquals("few", CldrPlurals.category("ru", 2))
        assertEquals("many", CldrPlurals.category("ru", 5))
        assertEquals("many", CldrPlurals.category("ru", 11))
        assertEquals("one", CldrPlurals.category("ru", 21))
        assertEquals("few", CldrPlurals.category("uk", 24))
        assertEquals("one", CldrPlurals.category("fr", 0))
        assertEquals("other", CldrPlurals.category("en", 0))
        assertEquals("one", CldrPlurals.category("en", 1))

        val ruCatalog = I18nCatalog.parse("ru", File(root, "i18n/ru.json").readText(Charsets.UTF_8))
        val formatted = ruCatalog.format("{} — {}", "ShadeTube", "0.16.0")
        assertEquals("ShadeTube — 0.16.0", formatted)

        // Verify Indonesian ("id" / legacy "in") maps cleanly to "id"
        assertEquals("id", I18nManager.resolveCode(AppLanguage.SYSTEM, Locale.forLanguageTag("in-ID")))
        assertEquals("id", I18nManager.resolveCode(AppLanguage.SYSTEM, Locale.forLanguageTag("id-ID")))
        assertEquals("ru", I18nManager.resolveCode(AppLanguage.RU))
        assertEquals("tr", I18nManager.resolveCode(AppLanguage.TR))
    }

    @Test
    fun githubUpdaterSemVerReleaseParsingAndSha256() {
        assertTrue(UpdaterProtocol.compareVersions("0.16.0", "0.17.0") < 0)
        assertTrue(UpdaterProtocol.compareVersions("v0.17.0-beta.1", "0.17.0") < 0)
        assertTrue(UpdaterProtocol.compareVersions("0.17.0-beta.2", "0.17.0-beta.1") > 0)
        assertEquals(0, UpdaterProtocol.compareVersions("v0.16.0+build.9", "0.16.0"))
        assertEquals("0.16.0", UpdaterProtocol.normalizeVersion("v0.16"))

        val fakeHash = "a".repeat(64)
        val releaseJson = """
            {
              "tag_name": "v0.17.0",
              "name": "ShadeTube 0.17.0",
              "body": "Release notes\nsha256: $fakeHash\nEnjoy!",
              "html_url": "https://github.com/shadesofdeath/ShadeTube/releases/tag/v0.17.0",
              "published_at": "2026-12-08T12:00:00Z",
              "assets": [
                {"name": "ShadeTube-0.17.0-win64.zip", "browser_download_url": "https://example.com/win.zip", "size": 1000},
                {"name": "ShadeTube-0.17.0-android-debug.apk", "browser_download_url": "https://example.com/dbg.apk", "size": 2000},
                {"name": "ShadeTube-0.17.0-arm64-v8a.apk", "browser_download_url": "https://example.com/arm64.apk", "size": 3000, "digest": "sha256:$fakeHash"}
              ]
            }
        """.trimIndent()
        val rel = UpdaterProtocol.parseRelease(releaseJson)
        assertEquals("0.17.0", rel.version)
        assertEquals(listOf(fakeHash), rel.notesSha256)
        val apk = UpdaterProtocol.pickAndroidApkAsset(rel)
        assertNotNull(apk)
        assertEquals("ShadeTube-0.17.0-arm64-v8a.apk", apk!!.name)
        assertEquals(fakeHash, apk.sha256)

        val tmp = File.createTempFile("st_upd_test", ".bin")
        try {
            tmp.writeText("shadetube-release", Charsets.UTF_8)
            val digest = UpdaterProtocol.sha256File(tmp)
            assertEquals(64, digest.length)
            assertEquals(digest, UpdaterProtocol.sha256File(tmp))
        } finally {
            tmp.delete()
        }
    }
}
