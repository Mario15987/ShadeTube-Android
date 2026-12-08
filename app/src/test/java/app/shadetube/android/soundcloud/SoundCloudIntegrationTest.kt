package app.shadetube.android.soundcloud

import app.shadetube.android.core.LinkParser
import app.shadetube.android.core.ParsedLink
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.Track
import app.shadetube.android.smart.AiDjPolicy
import app.shadetube.android.smart.AiFilterMode
import app.shadetube.android.smart.ContentFilterEvaluator
import app.shadetube.android.smart.DjSourceMode
import app.shadetube.android.smart.RadioPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundCloudIntegrationTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun linkParserRecognizesSoundCloudUrlsAndCanonicalUris() {
        assertEquals(
            ParsedLink.SoundCloudUrl("https://soundcloud.com/lofi-girl/midnight-walk"),
            LinkParser.parse("Listen: https://soundcloud.com/lofi-girl/midnight-walk"),
        )
        assertEquals(
            ParsedLink.SoundCloudUrl("https://m.soundcloud.com/dj/sets/summer-house-mix"),
            LinkParser.parse("https://m.soundcloud.com/dj/sets/summer-house-mix"),
        )
        assertEquals(
            ParsedLink.SoundCloudUrl("https://on.soundcloud.com/AbCdEf123"),
            LinkParser.parse("https://on.soundcloud.com/AbCdEf123"),
        )
        assertEquals(
            ParsedLink.SoundCloudUrl("https://snd.sc/xyz789"),
            LinkParser.parse("https://snd.sc/xyz789"),
        )
        assertEquals(
            ParsedLink.SoundCloudTrack("sc:track:123456789"),
            LinkParser.parse("sc:track:123456789"),
        )
        assertEquals(
            ParsedLink.SoundCloudPlaylist("sc:playlist:987654"),
            LinkParser.parse("sc:playlist:987654"),
        )
        assertEquals(
            ParsedLink.SoundCloudAlbum("sc:album:555666"),
            LinkParser.parse("sc:album:555666"),
        )
        assertEquals(
            ParsedLink.SoundCloudArtist("sc:artist:4242"),
            LinkParser.parse("sc:artist:4242"),
        )
        // Utility pages should not be hijacked as music entities
        assertNull(LinkParser.parse("https://soundcloud.com/discover"))
        assertNull(LinkParser.parse("https://soundcloud.com/settings"))
    }

    @Test
    fun parserHandlesFullPreviewGeoBlockedAndUnavailableTracks() {
        val fullJson = """
            {
              "id": 1001,
              "title": "Neon Skyline",
              "duration": 215000,
              "full_duration": 215000,
              "policy": "ALLOW",
              "state": "finished",
              "streamable": true,
              "genre": "Synthwave",
              "tag_list": "retro chillwave 80s",
              "artwork_url": "https://i1.sndcdn.com/artworks-abc-large.jpg",
              "publisher_metadata": {"explicit": true, "album_title": "Night Drive"},
              "user": {"id": 501, "username": "WaveRider", "avatar_url": "https://i1.sndcdn.com/avatars-1-large.jpg"},
              "media": {
                "transcodings": [
                  {
                    "url": "https://api-v2.soundcloud.com/media/sc:tracks:1001/stream/hls",
                    "snipped": false,
                    "quality": "sq",
                    "format": {"protocol": "hls", "mime_type": "audio/mpeg"}
                  },
                  {
                    "url": "https://api-v2.soundcloud.com/media/sc:tracks:1001/stream/progressive",
                    "snipped": false,
                    "quality": "sq",
                    "format": {"protocol": "progressive", "mime_type": "audio/mpeg"}
                  }
                ]
              }
            }
        """.trimIndent()

        val fullObj = json.parseToJsonElement(fullJson).jsonObject
        assertEquals(SoundCloudAvailability.FULL, SoundCloudParser.evaluateAvailability(fullObj))
        val trans = SoundCloudParser.pickBestProgressiveTranscoding(fullObj, allowSnipped = false)
        assertNotNull(trans)
        assertEquals("mp3", trans!!.codec)
        assertFalse(trans.snipped)

        val track = SoundCloudParser.parseTrack(fullObj)
        assertNotNull(track)
        assertEquals("sc:track:1001", track!!.id)
        assertEquals("Neon Skyline", track.name)
        assertEquals("WaveRider", track.artistLine)
        assertEquals("sc:artist:501", track.artists.first().id)
        assertEquals("soundcloud", track.effectiveSource)
        assertTrue(track.isSoundCloud)
        assertTrue(track.explicit)
        assertTrue(track.playable)
        assertFalse(track.isPreview)
        assertTrue(track.genre.contains("Synthwave"))
        assertTrue(track.album.images.any { it.url.endsWith("-t500x500.jpg") })

        // Go+ 30-second snipped preview track
        val snipJson = """
            {
              "id": 1002,
              "title": "Go+ Exclusive",
              "duration": 30000,
              "full_duration": 240000,
              "policy": "SNIP",
              "state": "finished",
              "streamable": true,
              "user": {"id": 502, "username": "MajorLabel"},
              "media": {
                "transcodings": [
                  {
                    "url": "https://api-v2.soundcloud.com/media/sc:tracks:1002/preview/progressive",
                    "snipped": true,
                    "quality": "sq",
                    "format": {"protocol": "progressive", "mime_type": "audio/mpeg"}
                  }
                ]
              }
            }
        """.trimIndent()
        val snipObj = json.parseToJsonElement(snipJson).jsonObject
        assertEquals(SoundCloudAvailability.PREVIEW_ONLY, SoundCloudParser.evaluateAvailability(snipObj))
        assertNull(SoundCloudParser.pickBestProgressiveTranscoding(snipObj, allowSnipped = false))
        val snipTrans = SoundCloudParser.pickBestProgressiveTranscoding(snipObj, allowSnipped = true)
        assertNotNull(snipTrans)
        assertTrue(snipTrans!!.snipped)
        val snipTrack = SoundCloudParser.parseTrack(snipObj)!!
        assertTrue(snipTrack.isPreview)
        assertEquals(30_000, snipTrack.durationMs)
        assertEquals("preview_only", snipTrack.availabilityNote)

        // Geo-blocked track
        val geoJson = """
            {
              "id": 1003,
              "title": "Region Locked Song",
              "duration": 180000,
              "policy": "BLOCK",
              "state": "finished",
              "streamable": false,
              "user": {"id": 503, "username": "LockedArtist"},
              "media": {"transcodings": []}
            }
        """.trimIndent()
        val geoObj = json.parseToJsonElement(geoJson).jsonObject
        assertEquals(SoundCloudAvailability.GEO_BLOCKED, SoundCloudParser.evaluateAvailability(geoObj))
        val geoTrack = SoundCloudParser.parseTrack(geoObj)!!
        assertFalse(geoTrack.playable)
        assertEquals("geo_blocked", geoTrack.availabilityNote)
    }

    @Test
    fun parserHandlesSetsAlbumsDurationAndStubTrackHydrationIds() {
        val setJson = """
            {
              "id": 9001,
              "title": "Deep House Sunset Set",
              "description": "Live rooftop DJ mix",
              "is_album": false,
              "set_type": "",
              "duration": 3660000,
              "track_count": 3,
              "user": {"id": 77, "username": "DJ Sunset", "avatar_url": "https://i1.sndcdn.com/avatars-77-large.jpg"},
              "tracks": [
                {
                  "id": 2001,
                  "title": "Intro Groove",
                  "duration": 180000,
                  "policy": "ALLOW",
                  "state": "finished",
                  "user": {"id": 77, "username": "DJ Sunset"},
                  "media": {"transcodings": [{"url":"https://x","snipped":false,"format":{"protocol":"progressive","mime_type":"audio/mpeg"}}]}
                },
                {"id": 2002},
                {"id": 2003}
              ]
            }
        """.trimIndent()
        val col = SoundCloudParser.parseCollection(json.parseToJsonElement(setJson).jsonObject)
        assertNotNull(col)
        assertFalse(col!!.isAlbum)
        assertEquals("sc:playlist:9001", col.id)
        assertEquals(3_660_000L, col.playlist.durationMs)
        assertEquals(3, col.playlist.totalTracks)
        assertEquals(1, col.tracks.size)
        assertEquals(listOf(2002L, 2003L), col.missingTrackIds)
        assertEquals(listOf(2001L, 2002L, 2003L), col.orderedTrackIds)

        val albumJson = """
            {
              "id": 9002,
              "title": "Midnight LP",
              "is_album": true,
              "set_type": "album",
              "release_date": "2026-05-01T00:00:00Z",
              "track_count": 10,
              "user": {"id": 78, "username": "IndieBand"}
            }
        """.trimIndent()
        val albumCol = SoundCloudParser.parseCollection(json.parseToJsonElement(albumJson).jsonObject)!!
        assertTrue(albumCol.isAlbum)
        assertEquals("sc:album:9002", albumCol.id)
        assertEquals("2026-05-01", albumCol.album.releaseDate)
        assertEquals("Album", albumCol.album.primaryType)
    }

    @Test
    fun soundCloudTracksWorkWithRadioAutoplayAiDjAndAllContentFilters() {
        assertTrue(RadioPolicy.isSoundCloudSeed("sc:track:1001"))
        assertTrue(RadioPolicy.isSoundCloudSeed("sc:artist:501"))
        assertTrue(RadioPolicy.isSoundCloudSeed("sc:playlist:9001"))
        assertTrue(RadioPolicy.isSoundCloudSeed("sc:album:9002"))
        assertEquals("sc:track:1001", RadioPolicy.normalizeRadioSeed("sc:track:1001"))
        assertTrue(RadioPolicy.isEligibleTrackForAutoplay("sc:track:1001"))

        val scTrack = Track(
            id = "sc:track:1001",
            name = "Night Drive",
            artists = listOf(ArtistRef("sc:artist:501", "WaveRider")),
            durationMs = 200_000,
            explicit = true,
            playable = true,
            source = "soundcloud",
            genre = "Synthwave, Hyperpop",
        )

        // Blacklist by track ID
        assertTrue(
            ContentFilterEvaluator.isTrackBlocked(
                track = scTrack,
                skipExplicit = false,
                aiFilterMode = AiFilterMode.OFF,
                aiArtistsLower = emptySet(),
                blacklistedTrackIds = setOf("sc:track:1001"),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = emptySet(),
            ),
        )
        // Blacklist by SoundCloud artist ID
        assertTrue(
            ContentFilterEvaluator.isTrackBlocked(
                track = scTrack,
                skipExplicit = false,
                aiFilterMode = AiFilterMode.OFF,
                aiArtistsLower = emptySet(),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = setOf("sc:artist:501"),
                snoozedTrackIds = emptySet(),
            ),
        )
        // 30-day Snooze
        assertTrue(
            ContentFilterEvaluator.isTrackBlocked(
                track = scTrack,
                skipExplicit = false,
                aiFilterMode = AiFilterMode.OFF,
                aiArtistsLower = emptySet(),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = setOf("sc:track:1001"),
            ),
        )
        // Skip explicit
        assertTrue(
            ContentFilterEvaluator.isTrackBlocked(
                track = scTrack,
                skipExplicit = true,
                aiFilterMode = AiFilterMode.OFF,
                aiArtistsLower = emptySet(),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = emptySet(),
            ),
        )
        // AI Music Filter
        assertTrue(
            ContentFilterEvaluator.isTrackBlocked(
                track = scTrack,
                skipExplicit = false,
                aiFilterMode = AiFilterMode.HIDE,
                aiArtistsLower = setOf("waverider"),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = emptySet(),
            ),
        )
        // Blocked Genre from SoundCloud track.genre
        assertTrue(
            ContentFilterEvaluator.isTrackBlocked(
                track = scTrack,
                skipExplicit = false,
                aiFilterMode = AiFilterMode.OFF,
                aiArtistsLower = emptySet(),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = emptySet(),
                blockedGenresLower = setOf("hyperpop"),
            ),
        )
        // Clean unblocked SoundCloud track passes
        assertFalse(
            ContentFilterEvaluator.isTrackBlocked(
                track = scTrack.copy(explicit = false),
                skipExplicit = true,
                aiFilterMode = AiFilterMode.HIDE,
                aiArtistsLower = emptySet(),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = emptySet(),
                blockedGenresLower = setOf("metal"),
            ),
        )

        // AI DJ source mode & blending
        assertEquals(DjSourceMode.PRIMARY_ONLY, AiDjPolicy.resolveSourceMode(DjSourceMode.SOUNDCLOUD_ONLY, soundCloudEnabled = false))
        assertEquals(DjSourceMode.ALL_ENABLED, AiDjPolicy.resolveSourceMode(DjSourceMode.ALL_ENABLED, soundCloudEnabled = true))

        val spTrack = Track(id = "spotify:track:abc", name = "Mainstream", artists = listOf(ArtistRef("spotify:artist:1", "A")))
        val blended = AiDjPolicy.blendAndOrder(listOf(spTrack), listOf(scTrack), DjSourceMode.ALL_ENABLED, limit = 10)
        assertEquals(2, blended.size)
        assertTrue(blended.any { it.isSoundCloud })
        assertTrue(blended.any { it.id == "spotify:track:abc" })

        val scOnly = AiDjPolicy.blendAndOrder(listOf(spTrack), listOf(scTrack), DjSourceMode.SOUNDCLOUD_ONLY, limit = 10)
        assertEquals(listOf(scTrack), scOnly)
    }
}
