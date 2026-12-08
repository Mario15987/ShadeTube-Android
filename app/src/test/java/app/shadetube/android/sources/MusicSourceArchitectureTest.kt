package app.shadetube.android.sources

import app.shadetube.android.core.LinkParser
import app.shadetube.android.core.ParsedLink
import app.shadetube.android.model.Album
import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.Page
import app.shadetube.android.model.PlaybackVariant
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Track
import app.shadetube.android.smart.AiFilterMode
import app.shadetube.android.smart.ContentFilterEvaluator
import app.shadetube.android.smart.PlaybackRadioSeed
import app.shadetube.android.smart.RadioPolicy
import app.shadetube.android.youtube.YouTubeWebParser
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicSourceArchitectureTest {

    @Test
    fun musicSourcePolicyHandlesPriorityOrderingCsvAndEnablementGuards() {
        val def = MusicSourcePolicy.DEFAULT_PRIORITY
        assertEquals(
            listOf(
                MusicSourceId.SPOTIFY,
                MusicSourceId.YTMUSIC,
                MusicSourceId.YOUTUBE,
                MusicSourceId.SOUNDCLOUD,
                MusicSourceId.LOCAL,
            ),
            def,
        )

        // Move YouTube above YT Music
        val moved = MusicSourcePolicy.moveSource(def, MusicSourceId.YOUTUBE, -1)
        assertEquals(MusicSourceId.YOUTUBE, moved[1])
        assertEquals(MusicSourceId.YTMUSIC, moved[2])

        // CSV round-trip preserves custom order and appends any missing entries
        val csv = MusicSourcePolicy.formatPriorityCsv(moved)
        assertEquals(moved, MusicSourcePolicy.parsePriorityCsv(csv))
        val partial = MusicSourcePolicy.parsePriorityCsv("soundcloud,youtube")
        assertEquals(MusicSourceId.SOUNDCLOUD, partial[0])
        assertEquals(MusicSourceId.YOUTUBE, partial[1])
        assertEquals(5, partial.size)

        // Per-source enable/disable toggle cannot leave zero sources enabled
        var enabled = MusicSourcePolicy.DEFAULT_ENABLED
        enabled = MusicSourcePolicy.toggleSource(enabled, MusicSourceId.SPOTIFY, false)
        enabled = MusicSourcePolicy.toggleSource(enabled, MusicSourceId.LOCAL, false)
        enabled = MusicSourcePolicy.toggleSource(enabled, MusicSourceId.SOUNDCLOUD, false)
        enabled = MusicSourcePolicy.toggleSource(enabled, MusicSourceId.YOUTUBE, false)
        assertEquals(setOf(MusicSourceId.YTMUSIC), enabled)
        // Attempt to disable the final remaining source is ignored
        enabled = MusicSourcePolicy.toggleSource(enabled, MusicSourceId.YTMUSIC, false)
        assertEquals(setOf(MusicSourceId.YTMUSIC), enabled)

        // Availability filtering respects priority order
        val ordered = MusicSourcePolicy.orderedEnabled(
            priority = partial,
            enabled = setOf(MusicSourceId.SPOTIFY, MusicSourceId.SOUNDCLOUD, MusicSourceId.YOUTUBE),
            availabilityCheck = { it != MusicSourceId.SPOTIFY },
        )
        assertEquals(listOf(MusicSourceId.SOUNDCLOUD, MusicSourceId.YOUTUBE), ordered)
    }

    @Test
    fun linkParserCleanlySeparatesRegularYouTubeFromYouTubeMusic() {
        val regVideo = LinkParser.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        assertEquals(ParsedLink.YouTubeVideo("dQw4w9WgXcQ", isMusic = false), regVideo)

        val ytmVideo = LinkParser.parse("https://music.youtube.com/watch?v=dQw4w9WgXcQ")
        assertEquals(ParsedLink.YouTubeVideo("dQw4w9WgXcQ", isMusic = true), ytmVideo)

        val liveVideo = LinkParser.parse("https://www.youtube.com/live/dQw4w9WgXcQ")
        assertEquals(ParsedLink.YouTubeVideo("dQw4w9WgXcQ", isMusic = false), liveVideo)

        val regPlaylist = LinkParser.parse("https://www.youtube.com/playlist?list=PLabcdef123")
        assertEquals(ParsedLink.YouTubePlaylist("PLabcdef123", isMusic = false), regPlaylist)

        val ytmPlaylist = LinkParser.parse("https://music.youtube.com/playlist?list=PLabcdef123")
        assertEquals(ParsedLink.YouTubePlaylist("PLabcdef123", isMusic = true), ytmPlaylist)

        val regChannel = LinkParser.parse("https://www.youtube.com/channel/UC1234567890")
        assertEquals(ParsedLink.YouTubeArtist("UC1234567890", isMusic = false), regChannel)

        val ytmChannel = LinkParser.parse("https://music.youtube.com/channel/UC1234567890")
        assertEquals(ParsedLink.YouTubeArtist("UC1234567890", isMusic = true), ytmChannel)

        val handle = LinkParser.parse("https://www.youtube.com/@BoilerRoom")
        assertEquals(ParsedLink.YouTubeHandle("https://www.youtube.com/@BoilerRoom"), handle)
    }

    @Test
    fun youTubeWebParserBuildsDistinctRegularYouTubeEntities() {
        val searchJson = """
            {
              "contents": {
                "twoColumnSearchResultsRenderer": {
                  "primaryContents": {
                    "sectionListRenderer": {
                      "contents": [
                        {
                          "videoRenderer": {
                            "videoId": "dQw4w9WgXcQ",
                            "title": {"runs": [{"text": "Boiler Room Live Set"}]},
                            "longBylineText": {
                              "runs": [
                                {
                                  "text": "Boiler Room",
                                  "navigationEndpoint": {"browseEndpoint": {"browseId": "UCBoilerRoom1"}}
                                }
                              ]
                            },
                            "lengthText": {"simpleText": "58:12"},
                            "thumbnail": {"thumbnails": [{"url": "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", "width": 480, "height": 360}]}
                          }
                        },
                        {
                          "channelRenderer": {
                            "channelId": "UCBoilerRoom1",
                            "title": {"simpleText": "Boiler Room"},
                            "subscriberCountText": {"simpleText": "4.2M subscribers"},
                            "thumbnail": {"thumbnails": [{"url": "//yt3.ggpht.com/avatar.jpg", "width": 176, "height": 176}]}
                          }
                        },
                        {
                          "playlistRenderer": {
                            "playlistId": "PLLiveSets99",
                            "title": {"simpleText": "Best Rooftop Sets"},
                            "videoCount": "24",
                            "longBylineText": {"runs": [{"text": "Boiler Room"}]},
                            "thumbnails": [{"thumbnails": [{"url": "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"}]}]
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val tracks = YouTubeWebParser.parseVideoRenderers(searchJson)
        assertEquals(1, tracks.size)
        val t = tracks.first()
        assertEquals("ytv:track:dQw4w9WgXcQ", t.id)
        assertEquals("dQw4w9WgXcQ", t.videoId)
        assertEquals("youtube", t.effectiveSource)
        assertTrue(t.isRegularYouTube)
        assertEquals("ytv:artist:UCBoilerRoom1", t.artists.first().id)
        assertEquals((58 * 60 + 12) * 1000, t.durationMs)

        val channels = YouTubeWebParser.parseChannelRenderers(searchJson)
        assertEquals(1, channels.size)
        assertEquals("ytv:artist:UCBoilerRoom1", channels.first().id)
        assertEquals(4_200_000L, channels.first().listenCount)
        assertTrue(channels.first().images.first().url.startsWith("https://"))

        val playlists = YouTubeWebParser.parsePlaylistRenderers(searchJson)
        assertEquals(1, playlists.size)
        assertEquals("ytv:playlist:PLLiveSets99", playlists.first().id)
        assertEquals(24, playlists.first().totalTracks)
    }

    @Test
    fun trackVariantsRadioFiltersAndModularProviderContractWorkTogether() = runBlocking {
        val ytTrack = Track(
            id = "ytv:track:dQw4w9WgXcQ",
            name = "Live Club Mix",
            artists = listOf(ArtistRef("ytv:artist:UCBoilerRoom1", "Boiler Room")),
            durationMs = 300_000,
            videoId = "dQw4w9WgXcQ",
            source = "youtube",
            genre = "House, Techno",
            variants = listOf(
                PlaybackVariant("youtube", "dQw4w9WgXcQ", "Live Club Mix", "Boiler Room", 300, 98.0),
                PlaybackVariant("soundcloud", "sc:track:777", "Live Club Mix (SC)", "Boiler Room", 300, 92.0),
                PlaybackVariant("local", "local:abcd1234", "Live Club Mix.flac", "Local", 300, 95.0),
            ),
        )
        val jsonCodec = Json { ignoreUnknownKeys = true }
        val encoded = jsonCodec.encodeToString(ytTrack)
        val decoded = jsonCodec.decodeFromString<Track>(encoded)
        assertEquals(3, decoded.variants.size)
        assertEquals("soundcloud", decoded.variants[1].sourceId)
        assertEquals("local", decoded.variants[2].sourceId)

        // RadioPolicy accepts Regular YouTube & Local seeds cleanly
        assertTrue(RadioPolicy.isRegularYouTubeSeed("ytv:track:dQw4w9WgXcQ"))
        assertTrue(RadioPolicy.isLocalSeed("local:abcd1234"))
        assertEquals("ytv:track:dQw4w9WgXcQ", RadioPolicy.normalizeRadioSeed("ytv:track:dQw4w9WgXcQ"))
        assertEquals("local:abcd1234", RadioPolicy.normalizeRadioSeed("local:abcd1234"))

        // Content filters enforce uniformly on Regular YouTube and Local tracks
        assertTrue(
            ContentFilterEvaluator.isTrackBlocked(
                track = ytTrack,
                skipExplicit = false,
                aiFilterMode = AiFilterMode.OFF,
                aiArtistsLower = emptySet(),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = setOf("ytv:artist:ucboilerroom1"),
                snoozedTrackIds = emptySet(),
            ),
        )
        assertTrue(
            ContentFilterEvaluator.isTrackBlocked(
                track = ytTrack,
                skipExplicit = false,
                aiFilterMode = AiFilterMode.OFF,
                aiArtistsLower = emptySet(),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = emptySet(),
                blockedGenresLower = setOf("techno"),
            ),
        )
        assertFalse(
            ContentFilterEvaluator.isTrackBlocked(
                track = ytTrack,
                skipExplicit = true,
                aiFilterMode = AiFilterMode.HIDE,
                aiArtistsLower = emptySet(),
                blacklistedTrackIds = emptySet(),
                blacklistedArtistsLower = emptySet(),
                snoozedTrackIds = emptySet(),
                blockedGenresLower = setOf("metal"),
            ),
        )

        // Custom modular MusicSource provider contract test
        val customProvider = object : MusicSource {
            override val id = MusicSourceId.YOUTUBE
            override fun ownsEntityId(uri: String) = YouTubeWebParser.isYouTubeId(uri)
            override suspend fun search(query: String, limit: Int) = SearchResults(tracks = listOf(ytTrack))
            override suspend fun playlistTracks(uri: String, offset: Int, limit: Int) =
                Page(listOf(ytTrack)) to Playlist(uri, "Custom")
            override suspend fun album(uri: String) = Album(uri, "Custom")
            override suspend fun artistPage(uri: String) = ArtistPageData(app.shadetube.android.model.Artist(uri, "Boiler Room"))
            override suspend fun radio(seed: PlaybackRadioSeed, limit: Int) = listOf(ytTrack)
            override suspend fun findVariants(track: Track, manualQuery: String, limit: Int) = ytTrack.variants
        }
        assertTrue(customProvider.ownsEntityId(ytTrack.id))
        assertEquals(1, customProvider.search("boiler").tracks.size)
        assertEquals(3, customProvider.findVariants(ytTrack).size)
    }
}
