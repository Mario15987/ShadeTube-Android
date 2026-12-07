package app.shadetube.android.core

import app.shadetube.android.model.Playlist
import app.shadetube.android.spotify.LibraryTreeRow
import app.shadetube.android.spotify.PlaylistTreeParser
import app.shadetube.android.youtube.AltSourceClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase1CoreTest {
    @Test
    fun proxyLocalNameDetection() {
        assertTrue(ProxySupport.isLocalName("localhost"))
        assertTrue(ProxySupport.isLocalName("mybox.local"))
        assertTrue(ProxySupport.isLocalName("router.lan"))
        assertTrue(ProxySupport.isLocalName("intranet"))
        assertTrue(ProxySupport.isLocalName("127.0.0.1"))
        assertTrue(ProxySupport.isLocalName("192.168.1.42"))
        assertTrue(ProxySupport.isLocalName("10.20.30.40"))
        assertTrue(ProxySupport.isLocalName("100.64.12.1"))
        assertTrue(ProxySupport.isLocalName("::1"))
        assertTrue(ProxySupport.isLocalName("::ffff:192.168.0.5"))

        assertFalse(ProxySupport.isLocalName("open.spotify.com"))
        assertFalse(ProxySupport.isLocalName("music.youtube.com"))
        assertFalse(ProxySupport.isLocalName("8.8.8.8"))
    }

    @Test
    fun proxyConfigValidation() {
        assertTrue(ProxyConfig(ProxyMode.SOCKS5, "127.0.0.1", 1080).isValidForNamed())
        assertFalse(ProxyConfig(ProxyMode.SOCKS5, "", 1080).isValidForNamed())
        assertFalse(ProxyConfig(ProxyMode.HTTP, "proxy.example.com", 0).isValidForNamed())
        assertFalse(ProxyConfig(ProxyMode.HTTP, "bad host", 8080).isValidForNamed())
        assertTrue(ProxyConfig(ProxyMode.SYSTEM).isValidForNamed())
    }

    @Test
    fun linkParserHandlesAllSources() {
        assertEquals(
            ParsedLink.SpotifyTrack("spotify:track:4cOdK2wGLETKBW3PvgPWqT"),
            LinkParser.parse("Check this: https://open.spotify.com/intl-ru/track/4cOdK2wGLETKBW3PvgPWqT?si=abc"),
        )
        assertEquals(
            ParsedLink.SpotifyPlaylist("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M"),
            LinkParser.parse("spotify:user:spotify:playlist:37i9dQZF1DXcBWIGoYBM5M"),
        )
        assertEquals(
            ParsedLink.YouTubeVideo("dQw4w9WgXcQ"),
            LinkParser.parse("https://youtu.be/dQw4w9WgXcQ?t=42"),
        )
        assertEquals(
            ParsedLink.YouTubeAlbum("MPREb_abc123"),
            LinkParser.parse("https://music.youtube.com/browse/MPREb_abc123"),
        )
        assertEquals(
            ParsedLink.MusicBrainzRecording("b1a9c0e9-d987-4042-ae91-78d6a3267d69"),
            LinkParser.parse("https://musicbrainz.org/recording/b1a9c0e9-d987-4042-ae91-78d6a3267d69"),
        )
        assertTrue(LinkParser.parse("shadetube://jam/AbCdEf123") is ParsedLink.ShadeTubeJam)
        assertTrue(LinkParser.parse("shadetube://blend/XyZ987") is ParsedLink.ShadeTubeBlend)
    }

    @Test
    fun playlistTreeParsesNestedFoldersAndUtf8Names() {
        val uris = listOf(
            "spotify:playlist:root1",
            "spotify:start-group:g1:My+Rock+%26+Roll",
            "spotify:playlist:p1",
            "spotify:start-group:g2:%D0%9C%D1%83%D0%B7%D1%8B%D0%BA%D0%B0",
            "spotify:playlist:p2",
            "spotify:end-group:g2",
            "spotify:end-group:g1",
        )
        val tree = PlaylistTreeParser.parse(uris)
        assertEquals(2, tree.folders.size)
        assertEquals("My Rock & Roll", tree.folders[0].name)
        assertEquals(2, tree.folders[0].playlistCount)
        assertEquals("Музыка", tree.folders[1].name)
        assertEquals("g1", tree.folders[1].parentId)
        assertEquals(1, tree.folders[1].playlistCount)
        assertEquals("g1", tree.folderOf["spotify:playlist:p1"])
        assertEquals("g2", tree.folderOf["spotify:playlist:p2"])

        val playlists = listOf(
            Playlist("spotify:playlist:root1", "Root"),
            Playlist("spotify:playlist:p1", "P1"),
            Playlist("spotify:playlist:p2", "P2"),
        )
        val rootRows = PlaylistTreeParser.rowsForFolder(playlists, tree, "")
        assertEquals(2, rootRows.size)
        assertTrue(rootRows[0] is LibraryTreeRow.PlaylistRow)
        assertTrue(rootRows[1] is LibraryTreeRow.FolderRow)
    }

    @Test
    fun altSourceContainerMagicSniffing() {
        val mp4 = byteArrayOf(0, 0, 0, 24, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
        val webm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01)
        val mp3Id3 = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 0x03)
        val mp3Sync = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte())
        val html = "<html>403</html>".toByteArray()

        assertEquals("mp4", AltSourceClient.sniffContainer(mp4))
        assertEquals("webm", AltSourceClient.sniffContainer(webm))
        assertEquals("mp3", AltSourceClient.sniffContainer(mp3Id3))
        assertEquals("mp3", AltSourceClient.sniffContainer(mp3Sync))
        assertEquals("", AltSourceClient.sniffContainer(html))
    }
}
