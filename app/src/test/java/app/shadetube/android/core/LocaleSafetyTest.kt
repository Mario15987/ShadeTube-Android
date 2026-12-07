package app.shadetube.android.core

import app.shadetube.android.lyrics.LrcParser
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.Track
import app.shadetube.android.model.formatDurationMs
import app.shadetube.android.offline.TagContainer
import app.shadetube.android.offline.TagWriter
import app.shadetube.android.social.BlendEngine
import app.shadetube.android.social.BlendTasteProfile
import app.shadetube.android.ui.theme.ThemeColorMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class LocaleSafetyTest {

    private fun resRoot(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/res from ${File(".").absolutePath}")
    }

    @Test
    fun allLanguagesResolveUsableLocalesAndCodes() {
        for (lang in AppLanguage.entries) {
            assertTrue("Expected supported language: $lang", LocaleSafety.isLanguageSupported(lang))
            val locale = LocaleSafety.resolveTargetLocale(lang, Locale.US)
            assertTrue("Resolved locale must be usable for $lang, got $locale", LocaleSafety.isUsableLocale(locale))
            val code = I18nManager.resolveCode(lang, Locale.US)
            assertTrue("Resolved code must be 2 letters for $lang, got '$code'", code.length == 2)
        }

        // Unsupported system locales fall back cleanly to English
        assertEquals("en", I18nManager.resolveCode(AppLanguage.SYSTEM, Locale.forLanguageTag("zh-CN")))
        assertEquals("en", I18nManager.resolveCode(AppLanguage.SYSTEM, Locale.forLanguageTag("ar-SA")))
        assertEquals("id", I18nManager.resolveCode(AppLanguage.SYSTEM, Locale.forLanguageTag("in-ID")))
        assertEquals("ru", I18nManager.resolveCode(AppLanguage.SYSTEM, Locale.forLanguageTag("ru-RU")))
    }

    @Test
    fun parseStoredLanguageHandlesValidAliasesAndCorruptedInputs() {
        // Null means unset -> SYSTEM without corruption flag
        val unset = LocaleSafety.parseStoredLanguage(null)
        assertEquals(AppLanguage.SYSTEM, unset.language)
        assertFalse(unset.wasCorrupted)

        // Exact names and case/whitespace variations
        assertEquals(AppLanguage.RU, LocaleSafety.parseStoredLanguage("RU").language)
        assertFalse(LocaleSafety.parseStoredLanguage("RU").wasCorrupted)
        assertEquals(AppLanguage.DE, LocaleSafety.parseStoredLanguage("  de  ").language)
        assertEquals(AppLanguage.PT, LocaleSafety.parseStoredLanguage("pt_BR").language)
        assertEquals(AppLanguage.ID, LocaleSafety.parseStoredLanguage("in-ID").language)
        assertEquals(AppLanguage.ID, LocaleSafety.parseStoredLanguage("id").language)
        assertEquals(AppLanguage.SYSTEM, LocaleSafety.parseStoredLanguage("system").language)

        // Corrupted/unsupported strings safely fall back to SYSTEM and report corruption
        val corruptedInputs = listOf("", "   ", "xx-INVALID", "zz", "broken_locale_123", "null")
        for (raw in corruptedInputs) {
            val res = LocaleSafety.parseStoredLanguage(raw)
            assertEquals("Expected SYSTEM fallback for '$raw'", AppLanguage.SYSTEM, res.language)
            assertTrue("Expected wasCorrupted=true for '$raw'", res.wasCorrupted)
            assertEquals(raw, res.rawValue)
        }
    }

    @Test
    fun safeFormatNeverThrowsOnMalformedTemplates() {
        assertEquals("Added to Roadtrip", SafeFormat.format("Added to %1\$s", "Roadtrip", locale = Locale.US))
        assertEquals("Radio: Jazz (20)", SafeFormat.format("Radio: %1\$s (%2\$s)", "Jazz", "20", locale = Locale.US))

        // Mismatched specifier (%d with String) and invalid syntax (%) must not throw
        val badType = SafeFormat.format("Count: %d", "not-a-number", locale = Locale.US)
        assertTrue(badType.contains("not-a-number"))

        val badIndex = SafeFormat.format("Missing %5\$s", "only-one", locale = Locale.US)
        assertTrue(badIndex.contains("only-one"))

        val danglingPct = SafeFormat.format("100% done %", "ok", locale = Locale.US)
        assertTrue(danglingPct.isNotEmpty())
    }

    @Test
    fun i18nCatalogMalformedJsonAndMissingKeyFallbackToEnglish() {
        val enFallback = I18nCatalog.parse(
            code = "en",
            jsonText = """{"Ayarlar":"Settings","Şarkılar":{"one":"{} song","other":"{} songs"}}""",
        )

        // Malformed JSON must never crash and must fall back cleanly to English catalog
        val broken = I18nCatalog.parse("de", "{this is not valid json", fallback = enFallback)
        assertEquals(0, broken.size)
        assertEquals("Settings", broken.tr("Ayarlar"))
        assertEquals("1 song", broken.plural("Şarkılar", 1))
        assertEquals("5 songs", broken.plural("Şarkılar", 5))

        // Partial catalog falls back to English for missing keys, preserves translated keys
        val partialDe = I18nCatalog.parse(
            code = "de",
            jsonText = """{"Ayarlar":"Einstellungen"}""",
            fallback = enFallback,
        )
        assertEquals("Einstellungen", partialDe.tr("Ayarlar"))
        assertEquals("3 songs", partialDe.plural("Şarkılar", 3))
        assertEquals("UnknownKey", partialDe.tr("UnknownKey"))
    }

    @Test
    fun turkishLocaleDoesNotBreakParsingFormattingOrEnumLookup() {
        val prev = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))

            // Dotted/dotless 'I'/'i' regression check for stored language parsing
            assertEquals(AppLanguage.ID, LocaleSafety.parseStoredLanguage("id").language)
            assertEquals(AppLanguage.ID, LocaleSafety.parseStoredLanguage("ID").language)
            assertEquals(AppLanguage.ID, LocaleSafety.parseStoredLanguage("in").language)
            assertEquals(AppLanguage.ID, LocaleSafety.parseStoredLanguage("IN").language)

            // LRC offset tag ("OFFSET" -> lowercase with Locale.ROOT must stay "offset", not break)
            val lrc = LrcParser.parseLrc("[TI:Intro]\n[OFFSET:250]\n[00:01.00]Hello")
            assertTrue(lrc.synced)
            assertEquals(1, lrc.lines.size)
            assertEquals(750, lrc.lines[0].timeMs)
            assertEquals("[00:00.75] Hello", LrcParser.formatLrc(lrc.lines))

            // Duration & color formatting must remain ASCII/dot-decimal
            assertEquals("1:05", formatDurationMs(65_000))
            assertEquals("1:01:05", formatDurationMs(3_665_000))
            assertEquals("#DDFF47", ThemeColorMath.toHexRgb(0xFFDDFF47L))
            assertEquals("rgba(221,255,71,0.50)", ThemeColorMath.toRgbaString(0xFFDDFF47L, 0.5f))

            // Tag container detection must handle uppercase ASCII extensions under tr-TR
            assertEquals(TagContainer.FLAC, TagWriter.detectContainer(ByteArray(0), "track.FLAC"))
            assertEquals(TagContainer.MP3, TagWriter.detectContainer(ByteArray(0), "track.MP3"))

            // Blend matching with 'I'/'i' artist names must match deterministically under tr-TR
            val trackA = Track(id = "t1", name = "In The End", artists = listOf(ArtistRef("a1", "Indila")))
            val trackB = Track(id = "t2", name = "in the end", artists = listOf(ArtistRef("a1", "INDILA")))
            val blend = BlendEngine.mergeProfiles(
                BlendTasteProfile("A", listOf("Indila"), listOf(trackA)),
                BlendTasteProfile("B", listOf("INDILA"), listOf(trackB)),
            )
            assertEquals(listOf("Indila"), blend.sharedArtists)
            assertEquals(1, blend.mergedTracks.size)
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test
    fun allAndroidStringsXmlFilesParseAndMatchBaseFormatSpecifiers() {
        val root = resRoot()
        val baseFile = File(root, "values/strings.xml")
        assertTrue("Missing base strings.xml", baseFile.isFile)

        val specRegex = Regex("""%(\d+\$)?([sdfxXeEgGcbBhH])""")
        fun parseStringsXml(file: File): Map<String, String> {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            val out = LinkedHashMap<String, String>(nodes.length)
            for (i in 0 until nodes.length) {
                val item = nodes.item(i)
                val name = item.attributes?.getNamedItem("name")?.nodeValue
                assertNotNull("String node missing name in ${file.path}", name)
                out[name!!] = item.textContent ?: ""
            }
            return out
        }

        val baseStrings = parseStringsXml(baseFile)
        assertTrue("Expected >350 base strings, got ${baseStrings.size}", baseStrings.size > 350)

        val baseSpecTypes = baseStrings.mapValues { (_, text) ->
            specRegex.findAll(text).map { it.value }.toList()
        }

        val localeDirs = root.listFiles { f -> f.isDirectory && f.name.startsWith("values") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("Expected at least 11 values directories, got ${localeDirs.size}", localeDirs.size >= 11)

        val dirToLocale = mapOf(
            "values" to Locale.US,
            "values-ru" to Locale.forLanguageTag("ru-RU"),
            "values-tr" to Locale.forLanguageTag("tr-TR"),
            "values-uk" to Locale.forLanguageTag("uk-UA"),
            "values-de" to Locale.forLanguageTag("de-DE"),
            "values-es" to Locale.forLanguageTag("es-ES"),
            "values-fr" to Locale.forLanguageTag("fr-FR"),
            "values-pt" to Locale.forLanguageTag("pt-BR"),
            "values-in" to Locale.forLanguageTag("id-ID"),
            "values-ja" to Locale.forLanguageTag("ja-JP"),
            "values-ko" to Locale.forLanguageTag("ko-KR"),
        )

        for (dir in localeDirs) {
            val xmlFile = File(dir, "strings.xml")
            if (!xmlFile.isFile) continue
            val entries = parseStringsXml(xmlFile)
            val targetLocale = dirToLocale[dir.name] ?: Locale.US
            for ((key, value) in entries) {
                val expectedSpecs = baseSpecTypes[key] ?: continue
                val actualSpecs = specRegex.findAll(value).map { it.value }.toList()
                assertEquals(
                    "Format placeholder mismatch for '$key' in ${dir.name}/strings.xml",
                    expectedSpecs,
                    actualSpecs,
                )
                if (actualSpecs.isNotEmpty()) {
                    val dummyArgs: Array<Any> = Array(actualSpecs.size) { idx ->
                        when (actualSpecs[idx].last()) {
                            'd' -> 42
                            'f', 'e', 'E', 'g', 'G' -> 1.5
                            else -> "sample"
                        }
                    }
                    val formatted = String.format(targetLocale, value, *dummyArgs)
                    assertTrue("Formatted string empty for '$key' in ${dir.name}", formatted.isNotEmpty())
                }
            }
        }
    }
}
