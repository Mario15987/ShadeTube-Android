package app.shadetube.android.smart

import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.Track
import app.shadetube.android.recognize.ShazamRecognizer
import app.shadetube.android.social.BlendEngine
import app.shadetube.android.social.BlendTasteProfile
import app.shadetube.android.social.CastEngine
import app.shadetube.android.social.JamCrypto
import app.shadetube.android.social.ListenTogetherManager
import app.shadetube.android.social.Mqtt311Codec
import app.shadetube.android.social.ScrobbleAndDiscordManager
import app.shadetube.android.stats.ListeningStatsRepository
import app.shadetube.android.stats.WorldMapAtlas
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.sin

class Phase5SmartSocialTest {

    @Test
    fun ruleListEvaluator2LevelAndSmartReorderCamelotLis() {
        val t1 = Track("1", "Midnight Rush", listOf(ArtistRef("a1", "Alpha")), durationMs = 200_000)
        val t2 = Track("2", "Calm Ocean", listOf(ArtistRef("a2", "Beta")), durationMs = 240_000, explicit = true)
        val t3 = Track("3", "Midnight Groove", listOf(ArtistRef("a1", "Alpha")), durationMs = 190_000)

        val pool = listOf(
            TrackEvalContext(t1, genre = "synthwave", bpm = 120.0, keyIndex = 0, energy = 0.7, playCount = 15, liked = true),
            TrackEvalContext(t2, genre = "ambient", bpm = 80.0, keyIndex = 6, energy = 0.2, playCount = 3, liked = true),
            TrackEvalContext(t3, genre = "synthwave", bpm = 122.0, keyIndex = 7, energy = 0.75, playCount = 9, liked = false),
        )

        val def = RuleListDefinition(
            id = "r1",
            name = "Harmonic Synth",
            groups = listOf(
                RuleGroup(
                    matchAll = true,
                    clauses = listOf(
                        RuleClause(RuleField.BPM, RuleOp.BETWEEN, "115", "128"),
                        RuleClause(RuleField.CAMELOT, RuleOp.CAMELOT_COMPATIBLE, "8B"), // C major = 8B, G major = 9B (compatible!)
                    ),
                ),
            ),
            sortKey = RuleSortKey.PLAYS_DESC,
        )
        val res = RuleListEvaluator.evaluate(def, pool)
        assertEquals(listOf("1", "3"), res.map { it.id })

        // Camelot wheel + LIS minimal playlist moves
        assertEquals("8B", CamelotWheel.toCamelot(0)) // C major
        assertEquals("8A", CamelotWheel.toCamelot(21)) // A minor
        assertTrue(CamelotWheel.harmonicDistance(0, 21) <= 0.12) // relative major/minor

        val current = listOf("A", "B", "C", "D", "E")
        val desired = listOf("A", "D", "B", "C", "E") // only "D" needs to move!
        val ops = SmartReorderEngine.minimalMoveOps(current, desired)
        assertEquals(1, ops.size)
        assertEquals("D", ops[0].trackId)
    }

    @Test
    fun jamCryptoAesGcmEcdhMqttAndBlend() {
        val key = JamCrypto.randomKey32()
        val topic = "shadetube/jam/v1/abc12345"
        val plain = """{"type":"state","pos":12345}""".toByteArray()
        val env = JamCrypto.encryptEnvelope(key, topic, plain)
        assertEquals('J'.code.toByte(), env[0])
        assertEquals(1.toByte(), env[1])
        assertArrayEquals(plain, JamCrypto.decryptEnvelope(key, topic, env))
        // Wrong AAD topic must fail authentication
        assertNull(JamCrypto.decryptEnvelope(key, "wrong/topic", env))

        // ECDH P-256 shared key symmetry
        val kpA = JamCrypto.generateEcdhP256KeyPair()
        val kpB = JamCrypto.generateEcdhP256KeyPair()
        val salt = "room-salt".toByteArray()
        val secA = JamCrypto.deriveEcdhRoomKey(kpA, kpB.public.encoded, salt)
        val secB = JamCrypto.deriveEcdhRoomKey(kpB, kpA.public.encoded, salt)
        assertArrayEquals(secA, secB)

        // MQTT PUBLISH encode/decode round-trip
        val pkt = Mqtt311Codec.encodePublish(topic, env)
        val decoded = Mqtt311Codec.decodePackets(pkt)
        assertEquals(1, decoded.size)
        assertEquals(topic, decoded[0].topic)
        assertArrayEquals(env, decoded[0].payload)

        // NTP 4-timestamp offset
        assertEquals(50L, ListenTogetherManager.computeNtpClockOffset(1000L, 1070L, 1070L, 1040L))

        // Blend score & alternating merge
        val p1 = BlendTasteProfile("Alice", listOf("Daft Punk", "M83"), listOf(Track("1", "One More Time", listOf(ArtistRef(name = "Daft Punk")))))
        val p2 = BlendTasteProfile("Bob", listOf("Daft Punk", "Justice"), listOf(Track("2", "D.A.N.C.E.", listOf(ArtistRef(name = "Justice")))))
        val merged = BlendEngine.mergeProfiles(p1, p2)
        assertTrue("Match score ${merged.matchScorePercent} should be > 35", merged.matchScorePercent > 35)
        assertEquals(listOf("Daft Punk"), merged.sharedArtists)
        assertEquals(2, merged.mergedTracks.size)
    }

    @Test
    fun shazamSignatureHeaderCrcCastFrameAndPlaylistIO() {
        val sr = ShazamRecognizer.SAMPLE_RATE
        val pcm = ShortArray(sr * 3) { i -> (sin(2.0 * PI * 440.0 * i / sr) * 16000.0).toInt().toShort() }
        val sig = ShazamRecognizer.buildSignatureBytes(pcm)
        assertTrue(sig.size >= 48)
        val bb = ByteBuffer.wrap(sig).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(ShazamRecognizer.SHAZAM_MAGIC, bb.int)
        val storedCrc = bb.int
        val computedCrc = CRC32().apply { update(sig, 8, sig.size - 8) }.value.toInt()
        assertEquals(computedCrc, storedCrc)

        // CASTV2 length-prefixed protobuf frame
        val frame = CastEngine.encodeCastV2Frame("urn:x-cast:com.google.cast.tp.connection", "sender-0", "receiver-0", """{"type":"CONNECT"}""")
        val len = ByteBuffer.wrap(frame, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        assertEquals(frame.size - 4, len)

        // Playlist Import/Export round-trip (M3U8, CSV, XSPF, JSON)
        val tracks = listOf(
            Track("t1", "Instant Crush", listOf(ArtistRef(name = "Daft Punk")), durationMs = 337_000),
            Track("t2", "Resonance", listOf(ArtistRef(name = "HOME")), durationMs = 212_000),
        )
        val m3uParsed = PlaylistImportExport.importText(PlaylistImportExport.exportM3u8("Mix", tracks))
        assertEquals("Mix", m3uParsed.name)
        assertEquals(2, m3uParsed.tracks.size)
        assertEquals("Instant Crush", m3uParsed.tracks[0].title)

        val csvParsed = PlaylistImportExport.importText(PlaylistImportExport.exportCsv(tracks))
        assertEquals(2, csvParsed.tracks.size)
        assertEquals("HOME", csvParsed.tracks[1].artist)

        val xspfParsed = PlaylistImportExport.importText(PlaylistImportExport.exportXspf("XspfMix", tracks))
        assertEquals("XspfMix", xspfParsed.name)
        assertEquals(2, xspfParsed.tracks.size)

        // Last.fm MD5 signature determinism + Genre token parser + Spotify history parser
        assertEquals(32, ScrobbleAndDiscordManager.computeLastFmSig(mapOf("method" to "track.scrobble", "api_key" to "k"), "s").length)
        val (genre, rest) = ContentFilterManager.extractGenreFilterToken("daft punk genre:electronic")
        assertEquals("electronic", genre)
        assertEquals("daft punk", rest)

        val spHist = """[{"ts":"2026-01-15T18:30:00Z","ms_played":180000,"master_metadata_track_name":"Starboy","master_metadata_album_artist_name":"The Weeknd","master_metadata_album_album_name":"Starboy","spotify_track_uri":"spotify:track:123"}]"""
        val parsedPlays = ListeningStatsRepository.parseHistoryPayload("acc", "Streaming_History_Audio_2026.json", spHist)
        assertEquals(1, parsedPlays.size)
        assertEquals("Starboy", parsedPlays[0].title)
    }

    @Test
    fun bundledWorldBinAndCountriesTsvParseCleanly() {
        val binFile = File("src/main/assets/maps/world.bin")
        val tsvFile = File("src/main/assets/maps/countries.tsv")
        assertTrue("world.bin should exist in assets", binFile.exists())
        val atlas = WorldMapAtlas.parse(binFile.readBytes(), tsvFile.readText())
        assertNotNull(atlas)
        assertTrue("Expected >150 countries in world.bin, got ${atlas!!.countries.size}", atlas.countries.size > 150)
        assertTrue(atlas.countryName("US", "en").contains("United States", ignoreCase = true))
    }
}
