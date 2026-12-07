package app.shadetube.android.smart

import androidx.media3.common.Player
import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.LIKED_SONGS_URI
import app.shadetube.android.model.Track
import app.shadetube.android.offline.PodcastRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioAndAutoplayTest {

    private fun track(
        id: String,
        name: String,
        artist: String,
        artistId: String = "spotify:artist:a1",
        album: String = "Album",
        explicit: Boolean = false,
        playable: Boolean = true,
    ) = Track(
        id = id,
        name = name,
        artists = listOf(ArtistRef(artistId, artist)),
        album = AlbumRef("spotify:album:al1", album),
        durationMs = 200_000,
        explicit = explicit,
        playable = playable,
    )

    @Test
    fun radioSeedValidationSupportsSpotifyYtmAndLikedSongs() {
        assertEquals("spotify:track:4uLU6hMCjMI75M1A2tKUQC", RadioPolicy.normalizeRadioSeed("spotify:track:4uLU6hMCjMI75M1A2tKUQC"))
        assertEquals("spotify:artist:1dfeR4HaWDbWqFHLkxsg1d", RadioPolicy.normalizeRadioSeed("spotify:artist:1dfeR4HaWDbWqFHLkxsg1d"))
        assertEquals("spotify:album:6i6folBtxKV28WX3msQ4FE", RadioPolicy.normalizeRadioSeed("spotify:album:6i6folBtxKV28WX3msQ4FE"))
        assertEquals("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M", RadioPolicy.normalizeRadioSeed("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M"))
        assertEquals(LIKED_SONGS_URI, RadioPolicy.normalizeRadioSeed(LIKED_SONGS_URI))
        assertEquals("yt:dQw4w9WgXcQ", RadioPolicy.normalizeRadioSeed("yt:dQw4w9WgXcQ"))
        assertEquals("ytm:artist:UC12345", RadioPolicy.normalizeRadioSeed("ytm:artist:UC12345"))
        assertNull(RadioPolicy.normalizeRadioSeed("spotify:track:bad!id"))
        assertNull(RadioPolicy.normalizeRadioSeed("unknown:123"))
    }

    @Test
    fun autoplayTriggerHonorsRemainingCountRepeatModeAndContentType() {
        // Trigger when 1 track remains (queueSize=5, currentIndex=3 -> remaining=1)
        assertTrue(
            RadioPolicy.shouldTriggerAutoplay(
                autoplayEnabled = true,
                repeatMode = Player.REPEAT_MODE_OFF,
                queueSize = 5,
                currentIndex = 3,
                currentTrackId = "spotify:track:t4",
                inFlight = false,
                triedSeedsCount = 0,
            ),
        )
        // Trigger on last track (remaining=0)
        assertTrue(
            RadioPolicy.shouldTriggerAutoplay(
                autoplayEnabled = true,
                repeatMode = Player.REPEAT_MODE_OFF,
                queueSize = 1,
                currentIndex = 0,
                currentTrackId = "spotify:track:t1",
                inFlight = false,
                triedSeedsCount = 0,
            ),
        )
        // Do NOT trigger when >= 2 tracks remain
        assertFalse(
            RadioPolicy.shouldTriggerAutoplay(
                autoplayEnabled = true,
                repeatMode = Player.REPEAT_MODE_OFF,
                queueSize = 5,
                currentIndex = 2,
                currentTrackId = "spotify:track:t3",
                inFlight = false,
                triedSeedsCount = 0,
            ),
        )
        // Do NOT trigger when disabled in Settings
        assertFalse(
            RadioPolicy.shouldTriggerAutoplay(
                autoplayEnabled = false,
                repeatMode = Player.REPEAT_MODE_OFF,
                queueSize = 1,
                currentIndex = 0,
                currentTrackId = "spotify:track:t1",
                inFlight = false,
                triedSeedsCount = 0,
            ),
        )
        // Do NOT trigger when repeat ALL or ONE is active
        assertFalse(
            RadioPolicy.shouldTriggerAutoplay(
                autoplayEnabled = true,
                repeatMode = Player.REPEAT_MODE_ALL,
                queueSize = 1,
                currentIndex = 0,
                currentTrackId = "spotify:track:t1",
                inFlight = false,
                triedSeedsCount = 0,
            ),
        )
        // Never append songs after a podcast episode or live internet radio stream
        assertFalse(
            RadioPolicy.shouldTriggerAutoplay(
                autoplayEnabled = true,
                repeatMode = Player.REPEAT_MODE_OFF,
                queueSize = 1,
                currentIndex = 0,
                currentTrackId = "${PodcastRepository.PODCAST_TRACK_PREFIX}ep1",
                inFlight = false,
                triedSeedsCount = 0,
            ),
        )
        assertFalse(
            RadioPolicy.shouldTriggerAutoplay(
                autoplayEnabled = true,
                repeatMode = Player.REPEAT_MODE_OFF,
                queueSize = 1,
                currentIndex = 0,
                currentTrackId = "${RadioAndStationsRepository.RADIO_TRACK_PREFIX}station1",
                inFlight = false,
                triedSeedsCount = 0,
            ),
        )
        // Trigger on STATE_ENDED even if index wasn't at end
        assertTrue(
            RadioPolicy.shouldTriggerAutoplay(
                autoplayEnabled = true,
                repeatMode = Player.REPEAT_MODE_OFF,
                queueSize = 4,
                currentIndex = 1,
                currentTrackId = "spotify:track:t2",
                inFlight = false,
                triedSeedsCount = 2,
                playbackEnded = true,
            ),
        )
        // Respect per-queue seed cap
        assertFalse(
            RadioPolicy.shouldTriggerAutoplay(
                autoplayEnabled = true,
                repeatMode = Player.REPEAT_MODE_OFF,
                queueSize = 1,
                currentIndex = 0,
                currentTrackId = "spotify:track:t1",
                inFlight = false,
                triedSeedsCount = RadioPolicy.MAX_AUTOPLAY_SEEDS_PER_QUEUE,
            ),
        )
    }

    @Test
    fun contentFilterEvaluatorBlocksBlacklistSnoozeExplicitAiAndGenres() {
        val clean = track("t1", "Morning Light", "Golden Mist")
        val explicitTrack = track("t2", "Explicit Jam", "Artist B", explicit = true)
        val aiTrack = track("t3", "Synthetic Dream", "AI Slop Band")
        val snoozedTrack = track("t4", "Overplayed Hit", "Artist C")
        val blacklistedTrack = track("t5", "Blocked Song", "Artist D")
        val blacklistedArtist = track("t6", "Other Song", "Banned Artist", artistId = "spotify:artist:bad")
        val blockedGenreTrack = track("t7", "Dark Metal Anthem", "Band E", album = "Heavy Metal Classics")

        val all = listOf(clean, explicitTrack, aiTrack, snoozedTrack, blacklistedTrack, blacklistedArtist, blockedGenreTrack)
        val allowed = all.filterNot {
            ContentFilterEvaluator.isTrackBlocked(
                track = it,
                skipExplicit = true,
                aiFilterMode = AiFilterMode.HIDE,
                aiArtistsLower = setOf("ai slop band"),
                blacklistedTrackIds = setOf("t5"),
                blacklistedArtistsLower = setOf("spotify:artist:bad"),
                snoozedTrackIds = setOf("t4"),
                blockedGenresLower = setOf("metal"),
            )
        }
        assertEquals(listOf("t1"), allowed.map { it.id })
    }

    @Test
    fun autoplaySeedPickerSkipsBlockedAndTriedSeeds() {
        val q = listOf(
            track("t1", "Song 1", "A"),
            track("t2", "Song 2", "B"),
            track("t3", "Song 3", "C"),
        )
        // Current track t3 already tried -> picks t2; t2 blocked -> falls back to t1
        val seed = RadioPolicy.pickNextAutoplaySeed(
            queue = q,
            currentIndex = 2,
            triedSeeds = setOf("t3"),
            isBlocked = { it.id == "t2" },
        )
        assertNotNull(seed)
        assertEquals("t1", seed!!.id)

        // Interleave deduplicates and balances multiple seed lists
        val merged = RadioPolicy.interleaveLists(
            listOf(
                listOf(track("a1", "A1", "X"), track("a2", "A2", "X")),
                listOf(track("b1", "B1", "Y"), track("a1", "A1 dup", "X"), track("b2", "B2", "Y")),
            ),
            limit = 10,
        )
        assertEquals(listOf("a1", "b1", "a2", "b2"), merged.map { it.id })
    }
}
