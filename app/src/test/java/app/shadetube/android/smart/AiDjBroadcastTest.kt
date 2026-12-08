package app.shadetube.android.smart

import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiDjBroadcastTest {

    private fun track(
        id: String,
        name: String,
        artist: String = "Artist",
        genre: String = "",
        explicit: Boolean = false,
    ): Track = Track(
        id = id,
        name = name,
        artists = listOf(ArtistRef("a_$artist", artist)),
        album = AlbumRef("al_$id", "Album"),
        durationMs = 210_000,
        explicit = explicit,
        playable = true,
        genre = genre,
    )

    @Test
    fun promptParserExtractsBpmInstrumentalMoodAndEra() {
        val ruSpec = DjPromptParser.parse("поставь что-нибудь мрачное 125 BPM без вокала")
        assertEquals(125, ruSpec.targetBpm)
        assertTrue(ruSpec.instrumentalOnly)
        assertTrue("dark" in ruSpec.moodTags)
        assertTrue(ruSpec.searchQueries.isNotEmpty())
        assertTrue(ruSpec.searchQueries.any { "instrumental" in it.lowercase() })

        val enSpec = DjPromptParser.parse("90s energetic rave workout 140 bpm")
        assertEquals(140, enSpec.targetBpm)
        assertFalse(enSpec.instrumentalOnly)
        assertEquals("90s", enSpec.eraTag)
        assertTrue("energetic" in enSpec.moodTags)
        assertEquals(SmartReorderArc.PEAK, enSpec.recommendedArc)

        val chillSpec = DjPromptParser.parse("спокойный чилл на ночь")
        assertTrue("chill" in chillSpec.moodTags)
        assertTrue((chillSpec.energyBias ?: 0.0) < 0.0)
        assertEquals(SmartReorderArc.COOLDOWN, chillSpec.recommendedArc)
    }

    @Test
    fun blockPlannerRotatesDiverseThemesAndSteersEnergy() {
        val history = mutableListOf<DjBlockTheme>()
        var energy = 0.55

        for (step in 1..5) {
            val theme = AiDjBlockPlanner.nextTheme(
                history = history,
                hourOfDay = 20,
                energyLevel = energy,
                steerAction = null,
                hasFavorites = true,
                hasPrompt = false,
            )
            if (history.isNotEmpty()) {
                assertNotEquals("Consecutive blocks should not repeat theme", history.last(), theme)
            }
            history.add(theme)
        }
        assertTrue("Expected at least 3 distinct block themes in 5 blocks", history.distinct().size >= 3)

        val higher = AiDjBlockPlanner.adjustEnergy(0.55, DjSteerAction.ENERGY_UP, null)
        assertTrue(higher > 0.70)
        assertEquals(
            DjBlockTheme.ENERGY_PEAK,
            AiDjBlockPlanner.nextTheme(history, 20, higher, DjSteerAction.ENERGY_UP, hasFavorites = true, hasPrompt = false),
        )

        val lower = AiDjBlockPlanner.adjustEnergy(higher, DjSteerAction.ENERGY_DOWN, null)
        assertTrue(lower < higher)
        assertEquals(
            DjBlockTheme.CHILL_COOLDOWN,
            AiDjBlockPlanner.nextTheme(history, 20, lower, DjSteerAction.ENERGY_DOWN, hasFavorites = true, hasPrompt = false),
        )
    }

    @Test
    fun localHostCommentarySupportsRussianEnglishAndPrivateSession() {
        val sample = listOf(track("t1", "Midnight Pulse", "Gesaffelstein"))
        val spec = DjPromptParser.parse("мрачное 125 BPM без вокала")

        val ruCustom = AiDjBlockPlanner.buildLocalIntro(
            blockIndex = 1,
            theme = DjBlockTheme.CUSTOM_REQUEST,
            isRussian = true,
            hourOfDay = 21,
            tracks = sample,
            steerAction = DjSteerAction.CUSTOM_PROMPT,
            promptSpec = spec,
            energyLevel = 0.65,
            privateSession = false,
        )
        assertTrue(ruCustom.contains("125 BPM"))
        assertTrue(ruCustom.contains("без вокала"))
        assertTrue(ruCustom.contains("Gesaffelstein"))

        val enVibe = AiDjBlockPlanner.buildLocalIntro(
            blockIndex = 2,
            theme = DjBlockTheme.VIBE_SHIFT,
            isRussian = false,
            hourOfDay = 15,
            tracks = sample,
            steerAction = DjSteerAction.NEXT_VIBE,
            promptSpec = null,
            energyLevel = 0.6,
            privateSession = true,
        )
        assertTrue(enVibe.contains("Midnight Pulse"))

        // Private session opening must not claim to use personal listening history
        val ruPrivate = AiDjBlockPlanner.buildLocalIntro(
            blockIndex = 1,
            theme = DjBlockTheme.FAVORITES_ROTATION,
            isRussian = true,
            hourOfDay = 10,
            tracks = sample,
            steerAction = null,
            promptSpec = null,
            energyLevel = 0.55,
            privateSession = true,
        )
        assertFalse(ruPrivate.contains("любишь переслушивать"))
    }

    @Test
    fun curationPrioritizesTargetBpmAndInstrumentalTracks() {
        val spec = DjPromptParser.parse("dark 125 BPM instrumental")
        val tMatch = track("t_match", "Shadow Pulse (Instrumental)", "DarkSynth", genre = "techno")
        val tVocalSlow = track("t_vocal", "Ballad feat. Singer (Vocal Mix)", "PopStar", genre = "pop")
        val tMid = track("t_mid", "Night Drive Dub", "ClubAct", genre = "electronic")
        val tExtra = track("t_extra", "Deep Minimal Beat", "Minimalist", genre = "techno")

        val features = mapOf(
            "t_match" to MusicalFeatures("t_match", bpm = 125.0, keyIndex = 12, energy = 0.62),
            "t_vocal" to MusicalFeatures("t_vocal", bpm = 78.0, keyIndex = 0, energy = 0.20),
            "t_mid" to MusicalFeatures("t_mid", bpm = 124.0, keyIndex = 13, energy = 0.60),
            "t_extra" to MusicalFeatures("t_extra", bpm = 126.0, keyIndex = 12, energy = 0.64),
        )

        val block = AiDjBlockPlanner.curateAndOrderBlock(
            candidates = listOf(tVocalSlow, tMid, tMatch, tExtra),
            featuresById = features,
            targetEnergy = 0.62,
            promptSpec = spec,
            arc = SmartReorderArc.FLOW,
            limit = 3,
        )
        assertEquals(3, block.size)
        val ids = block.map { it.id }.toSet()
        assertTrue("t_match" in ids)
        assertFalse("Slow vocal mismatch should be excluded when 3 better 125 BPM instrumentals exist", "t_vocal" in ids)
    }

    @Test
    fun contentFiltersEnforceBlacklistExplicitSnoozeAndAiArtists() {
        val explicitTrack = track("t_exp", "Explicit Song", "ArtistA", explicit = true)
        val aiTrack = track("t_ai", "Synthetic Loop", "AI Bot Band")
        val cleanTrack = track("t_ok", "Clean Groove", "Real Artist")

        assertTrue(
            ContentFilterEvaluator.isTrackBlocked(
                track = explicitTrack,
                skipExplicit = true,
                aiFilterMode = AiFilterMode.HIDE,
                aiArtistsLower = setOf("ai bot band"),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = emptySet(),
            ),
        )
        assertTrue(
            ContentFilterEvaluator.isTrackBlocked(
                track = aiTrack,
                skipExplicit = false,
                aiFilterMode = AiFilterMode.HIDE,
                aiArtistsLower = setOf("ai bot band"),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = emptySet(),
            ),
        )
        assertFalse(
            ContentFilterEvaluator.isTrackBlocked(
                track = cleanTrack,
                skipExplicit = true,
                aiFilterMode = AiFilterMode.HIDE,
                aiArtistsLower = setOf("ai bot band"),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = emptySet(),
            ),
        )
    }
}
