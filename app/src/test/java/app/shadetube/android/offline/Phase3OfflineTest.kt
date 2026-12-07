package app.shadetube.android.offline

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Phase3OfflineTest {

    @Test
    fun tagWriterMp3RoundTripAndPayloadHash() {
        // Minimal synthetic MP3 payload (frame sync 0xFF 0xFB + dummy audio bytes)
        val audioPayload = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00) + ByteArray(256) { (it * 7).toByte() }
        val hashBefore = TagWriter.audioPayloadSha256(audioPayload, TagContainer.MP3)

        val cover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val written = TagWriter.rewriteBytes(
            original = audioPayload,
            updates = AudioTagData(
                title = "Midnight City",
                artist = "M83",
                albumArtist = "M83",
                album = "Hurry Up, We're Dreaming",
                genre = "Synthpop",
                year = "2011",
                trackNumber = 2,
                discNumber = 1,
                bpm = 105,
                initialKey = "B",
                lyrics = "[00:12.00]Waiting in a car",
                coverJpeg = cover,
            ),
            fileNameHint = "track.mp3",
            mergeWithExisting = false,
        )

        assertEquals(hashBefore, TagWriter.audioPayloadSha256(written, TagContainer.MP3))
        val parsed = TagWriter.readTagsFromBytes(written, "track.mp3")
        assertEquals("Midnight City", parsed.title)
        assertEquals("M83", parsed.artist)
        assertEquals("Hurry Up, We're Dreaming", parsed.album)
        assertEquals("Synthpop", parsed.genre)
        assertEquals("2011", parsed.year)
        assertEquals(2, parsed.trackNumber)
        assertEquals(105, parsed.bpm)
        assertEquals("B", parsed.initialKey)
        assertEquals("[00:12.00]Waiting in a car", parsed.lyrics)
        assertArrayEquals(cover, parsed.coverJpeg)
    }

    @Test
    fun tagWriterFlacAndMp4RoundTrip() {
        // Synthetic FLAC: fLaC + last STREAMINFO (34 bytes) + audio frames
        val flacOut = ByteArrayOutputStream()
        flacOut.write("fLaC".toByteArray())
        flacOut.write(0x80) // last=1, type=0 (STREAMINFO)
        flacOut.write(byteArrayOf(0, 0, 34))
        flacOut.write(ByteArray(34) { 1 })
        flacOut.write(ByteArray(128) { (it * 13).toByte() })
        val flacOrig = flacOut.toByteArray()

        val flacTagged = TagWriter.rewriteBytes(
            flacOrig,
            AudioTagData(title = "Flac Song", artist = "Flac Artist", album = "Lossless", bpm = 128, initialKey = "8A"),
            "song.flac",
        )
        val flacRead = TagWriter.readTagsFromBytes(flacTagged, "song.flac")
        assertEquals("Flac Song", flacRead.title)
        assertEquals("Flac Artist", flacRead.artist)
        assertEquals(128, flacRead.bpm)
        assertEquals("8A", flacRead.initialKey)

        // Synthetic MP4: ftyp + moov (with mvhd) + mdat
        fun atom(type: String, payload: ByteArray): ByteArray {
            val b = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
            b.putInt(8 + payload.size).put(type.toByteArray(Charsets.ISO_8859_1)).put(payload)
            return b.array()
        }
        val ftyp = atom("ftyp", "M4A \u0000\u0000\u0000\u0000M4A ".toByteArray(Charsets.ISO_8859_1))
        val mvhd = atom("mvhd", ByteArray(32))
        val moov = atom("moov", mvhd)
        val mdat = atom("mdat", ByteArray(100) { (it + 5).toByte() })
        val mp4Orig = ftyp + moov + mdat

        val mp4Tagged = TagWriter.rewriteBytes(
            mp4Orig,
            AudioTagData(title = "M4A Song", artist = "M4A Artist", album = "AAC Album", trackNumber = 4, bpm = 122, initialKey = "4B"),
            "song.m4a",
        )
        val mp4Read = TagWriter.readTagsFromBytes(mp4Tagged, "song.m4a")
        assertEquals("M4A Song", mp4Read.title)
        assertEquals("M4A Artist", mp4Read.artist)
        assertEquals("AAC Album", mp4Read.album)
        assertEquals(4, mp4Read.trackNumber)
        assertEquals(122, mp4Read.bpm)
        assertEquals("4B", mp4Read.initialKey)
    }

    @Test
    fun podcastRssChaptersAndTranscriptParsers() {
        val rss = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" xmlns:podcast="https://podcastindex.org/namespace/1.0">
              <channel>
                <title>Audio Engineering Weekly</title>
                <itunes:author>Jane Doe</itunes:author>
                <itunes:image href="https://example.com/show.jpg"/>
                <item>
                  <guid>ep-001</guid>
                  <title>Episode 1: Biquads</title>
                  <description>&lt;p&gt;Deep dive into &lt;b&gt;DSP&lt;/b&gt;.&lt;/p&gt;</description>
                  <pubDate>Mon, 01 Jan 2026 12:00:00 +0000</pubDate>
                  <itunes:duration>01:05:30</itunes:duration>
                  <enclosure url="https://example.com/ep1.mp3" type="audio/mpeg" length="123456"/>
                  <podcast:chapters url="https://example.com/ep1.chapters.json" type="application/json+chapters"/>
                  <podcast:transcript url="https://example.com/ep1.vtt" type="text/vtt"/>
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val parsed = PodcastParsers.parseRssFeed(rss, "https://example.com/feed.xml")
        assertEquals("Audio Engineering Weekly", parsed.title)
        assertEquals("Jane Doe", parsed.author)
        assertEquals(1, parsed.episodes.size)
        val ep = parsed.episodes[0]
        assertEquals("Episode 1: Biquads", ep.title)
        assertEquals(3_930_000, ep.durationMs)
        assertEquals("Deep dive into DSP.", ep.description)
        assertEquals("https://example.com/ep1.chapters.json", ep.chaptersUrl)
        assertEquals("https://example.com/ep1.vtt", ep.transcriptUrl)

        val chaptersJson = """
            {"version":"1.2.0","chapters":[
              {"startTime":0,"title":"Intro"},
              {"startTime":125.5,"title":"Linkwitz-Riley Crossovers"}
            ]}
        """.trimIndent()
        val chapters = PodcastParsers.parsePodcast2ChaptersJson(chaptersJson)
        assertEquals(2, chapters.size)
        assertEquals(125_500L, chapters[1].startMs)
        assertEquals("Linkwitz-Riley Crossovers", chapters[1].title)

        val vtt = """
            WEBVTT

            00:00:01.000 --> 00:00:04.500
            <v Alice>Welcome to the show!</v>

            00:00:05.000 --> 00:00:09.250
            Bob: Thanks for having me.
        """.trimIndent()
        val cues = PodcastParsers.parseTranscript(vtt, "text/vtt")
        assertEquals(2, cues.size)
        assertEquals("Alice", cues[0].speaker)
        assertEquals("Welcome to the show!", cues[0].text)
        assertEquals(1000L, cues[0].startMs)
        assertEquals("Bob", cues[1].speaker)
        assertEquals("Thanks for having me.", cues[1].text)
    }

    @Test
    fun offlineSyncDiffAndShrinkGuardAndSpliceFade() {
        // Normal diff with exclusion
        val prev = listOf("t1", "t2", "t3")
        val remote = listOf("t2", "t3", "t4", "t5")
        val plan = OfflineSyncManager.computeSyncDiff(prev, remote, excludedTrackIds = setOf("t3"))
        assertFalse(plan.blockedByShrinkGuard)
        assertEquals(listOf("t2", "t4", "t5"), plan.toDownload)
        assertEquals(listOf("t1", "t3"), plan.toRemove)

        // Suspicious shrink guard (>50% drop when previous >= 10)
        val bigPrev = (1..20).map { "t$it" }
        val tinyRemote = listOf("t1", "t2")
        val guarded = OfflineSyncManager.computeSyncDiff(bigPrev, tinyRemote, emptySet())
        assertTrue(guarded.blockedByShrinkGuard)
        assertTrue(guarded.toRemove.isEmpty())

        // SponsorBlock 8ms raised-cosine splice gain
        val intervals = listOf(1000L to 2000L)
        assertEquals(1.0f, DownloadManager.spliceGainForFrame(500L, intervals, 100), 1e-4f)
        assertEquals(0.0f, DownloadManager.spliceGainForFrame(1500L, intervals, 100), 1e-4f)
        val midOut = DownloadManager.spliceGainForFrame(950L, intervals, 100)
        assertEquals(0.5f, midOut, 0.05f)
        val midIn = DownloadManager.spliceGainForFrame(2050L, intervals, 100)
        assertEquals(0.5f, midIn, 0.05f)
    }

    @Test
    fun libriVoxAndSpotifyPodcastBridgeScore() {
        val iaJson = """
            {"response":{"docs":[
              {"identifier":"pride_prejudice_librivox","title":"Pride and Prejudice","creator":"Jane Austen","language":"English","subject":["Fiction","Classics"],"runtime":"11:35:00"}
            ]}}
        """.trimIndent()
        val books = AudiobookRepository.parseArchiveSearchJson(iaJson)
        assertEquals(1, books.size)
        assertEquals("Pride and Prejudice", books[0].title)
        assertEquals("Jane Austen", books[0].author)
        assertEquals("https://archive.org/services/img/pride_prejudice_librivox", books[0].coverUrl)

        val scoreExact = PodcastRepository.scoreSpotifyShowMatch(
            "Lex Fridman Podcast", "Lex Fridman",
            "Lex Fridman Podcast", "Lex Fridman",
        )
        assertTrue("Exact match score $scoreExact should be >= 90", scoreExact >= 90)
        val scoreMismatch = PodcastRepository.scoreSpotifyShowMatch(
            "Lex Fridman Podcast", "Lex Fridman",
            "Cooking Daily", "Chef Bob",
        )
        assertTrue("Mismatch score $scoreMismatch should be < 30", scoreMismatch < 30)
    }
}
