package app.shadetube.android.youtube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackMatcherTest {
    @Test
    fun unicodeNormalizationMatchesTurkishAndGerman() {
        assertEquals("yalnizlik senfonisi", TrackMatcher.normalize("YALNIZLIK SENFONİSİ"))
        assertEquals("strasse", TrackMatcher.normalize("Straße"))
        assertEquals("around the world", TrackMatcher.normalize("Around the World™"))
    }

    @Test
    fun coreTitleStripsDecorations() {
        assertEquals(
            "Around the World",
            TrackMatcher.coreTitle("Around the World (feat. Someone) [Remastered] - Radio Edit"),
        )
    }

    @Test
    fun rankingPrefersOfficialTopicOverLiveOrSpedUp() {
        val matcher = TrackMatcher()
        val query = TrackQuery(title = "Instant Crush", artists = listOf("Daft Punk"), durationMs = 337_000)
        val candidates = listOf(
            VideoSearchItem("v1", "Instant Crush (Sped Up)", "Nightcore Channel", durationSec = 280),
            VideoSearchItem("v2", "Instant Crush (Live at Concert)", "Random Fan", durationSec = 340),
            VideoSearchItem("v3", "Instant Crush", "Daft Punk - Topic", durationSec = 337),
        )
        val ranked = matcher.rank(query, candidates)
        assertEquals("v3", ranked.first().video.videoId)
        assertTrue(ranked.first().score > 60.0)
    }
}
