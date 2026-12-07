package app.shadetube.android.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LrcParserTest {
    @Test
    fun parsesSyncedAndEnhancedWordTimestamps() {
        val lrc = """
            [ar:Test Artist]
            [offset:-500]
            [00:10.50]<00:10.50>Hello <00:11.00>world<00:11.80>
            [00:15.00][00:30.00]Repeated chorus line
        """.trimIndent()
        val parsed = LrcParser.parseLrc(lrc)
        assertTrue(parsed.synced)
        assertEquals(3, parsed.lines.size)
        // 10500 - (-500) = 11000
        assertEquals(11000, parsed.lines[0].timeMs)
        assertEquals("Hello world", parsed.lines[0].text)
        assertEquals(2, parsed.lines[0].words.size)
        assertEquals(15500, parsed.lines[1].timeMs)
        assertEquals(30500, parsed.lines[2].timeMs)
        assertTrue(parsed.lines[2].words.isEmpty())
    }

    @Test
    fun fallsBackToPlainLyricsWhenNoTimestamps() {
        val plain = "Line one\n\nLine two"
        val parsed = LrcParser.parseLrc(plain)
        assertFalse(parsed.synced)
        assertEquals(3, parsed.lines.size)
        assertTrue(LrcParser.plausible(parsed))
    }
}
