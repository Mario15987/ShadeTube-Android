package app.shadetube.android.core

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

sealed interface ParsedLink {
    data class SpotifyTrack(val uri: String) : ParsedLink
    data class SpotifyAlbum(val uri: String) : ParsedLink
    data class SpotifyArtist(val uri: String) : ParsedLink
    data class SpotifyPlaylist(val uri: String) : ParsedLink
    data class SpotifyUser(val username: String) : ParsedLink
    data class SpotifyShow(val uri: String) : ParsedLink
    data class YouTubeVideo(val videoId: String) : ParsedLink
    data class YouTubePlaylist(val playlistId: String) : ParsedLink
    data class YouTubeAlbum(val browseId: String) : ParsedLink
    data class YouTubeArtist(val channelId: String) : ParsedLink
    data class MusicBrainzRecording(val mbid: String) : ParsedLink
    data class MusicBrainzReleaseGroup(val mbid: String) : ParsedLink
    data class MusicBrainzRelease(val mbid: String) : ParsedLink
    data class MusicBrainzArtist(val mbid: String) : ParsedLink
    data class ShadeTubeJam(val rawUri: String) : ParsedLink
    data class ShadeTubeBlend(val rawUri: String) : ParsedLink
}

object LinkParser {
    private val URL_IN_TEXT = Regex("""(?:https?://|spotify:|shadetube://)[^\s<>"]+""", RegexOption.IGNORE_CASE)
    private val BASE62_ID = Regex("^[A-Za-z0-9]{22}$")
    private val YT_VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val MBID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    fun parse(input: String): ParsedLink? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        parseSingle(trimmed)?.let { return it }
        // Look for an embedded link in shared/pasted text
        val match = URL_IN_TEXT.find(trimmed)?.value?.trimEnd('.', ',', ';', ')', ']') ?: return null
        return parseSingle(match)
    }

    private fun parseSingle(raw: String): ParsedLink? {
        val lower = raw.lowercase(Locale.ROOT)
        if (lower.startsWith("shadetube://jam/")) return ParsedLink.ShadeTubeJam(raw)
        if (lower.startsWith("shadetube://blend/")) return ParsedLink.ShadeTubeBlend(raw)
        if (lower.startsWith("spotify:")) return parseSpotifyUri(raw)

        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val path = uri.rawPath.orEmpty()
        val segments = path.split('/').filter { it.isNotEmpty() }.map { decode(it) }
        val query = parseQuery(uri.rawQuery.orEmpty())

        return when {
            host == "open.spotify.com" || host == "play.spotify.com" -> parseSpotifyWeb(segments)
            host == "youtu.be" -> {
                val vid = segments.firstOrNull().orEmpty()
                if (YT_VIDEO_ID.matches(vid)) ParsedLink.YouTubeVideo(vid) else null
            }
            host == "youtube.com" || host == "www.youtube.com" || host == "m.youtube.com" || host == "music.youtube.com" ->
                parseYouTubeWeb(segments, query)
            host == "musicbrainz.org" || host == "www.musicbrainz.org" -> parseMusicBrainz(segments)
            else -> null
        }
    }

    private fun parseSpotifyUri(raw: String): ParsedLink? {
        val parts = raw.split(':')
        if (parts.size < 3) return null
        // Handle spotify:user:<name>:playlist:<id>
        if (parts.size >= 5 && parts[1] == "user" && parts[3] == "playlist" && BASE62_ID.matches(parts[4])) {
            return ParsedLink.SpotifyPlaylist("spotify:playlist:${parts[4]}")
        }
        val kind = parts[1].lowercase(Locale.ROOT)
        val id = parts[2]
        return when (kind) {
            "track" -> if (BASE62_ID.matches(id)) ParsedLink.SpotifyTrack("spotify:track:$id") else null
            "album" -> if (BASE62_ID.matches(id)) ParsedLink.SpotifyAlbum("spotify:album:$id") else null
            "artist" -> if (BASE62_ID.matches(id)) ParsedLink.SpotifyArtist("spotify:artist:$id") else null
            "playlist" -> if (BASE62_ID.matches(id)) ParsedLink.SpotifyPlaylist("spotify:playlist:$id") else null
            "show" -> if (BASE62_ID.matches(id)) ParsedLink.SpotifyShow("spotify:show:$id") else null
            "user" -> if (id.isNotBlank()) ParsedLink.SpotifyUser(id) else null
            else -> null
        }
    }

    private fun parseSpotifyWeb(rawSegments: List<String>): ParsedLink? {
        // Strip optional locale prefix like intl-tr, intl-de, etc.
        val segs = if (rawSegments.firstOrNull()?.startsWith("intl-") == true) rawSegments.drop(1) else rawSegments
        if (segs.size < 2) return null
        // /user/<username>/playlist/<id>
        if (segs.size >= 4 && segs[0] == "user" && segs[2] == "playlist" && BASE62_ID.matches(segs[3])) {
            return ParsedLink.SpotifyPlaylist("spotify:playlist:${segs[3]}")
        }
        val kind = segs[0].lowercase(Locale.ROOT)
        val id = segs[1]
        return when (kind) {
            "track" -> if (BASE62_ID.matches(id)) ParsedLink.SpotifyTrack("spotify:track:$id") else null
            "album" -> if (BASE62_ID.matches(id)) ParsedLink.SpotifyAlbum("spotify:album:$id") else null
            "artist" -> if (BASE62_ID.matches(id)) ParsedLink.SpotifyArtist("spotify:artist:$id") else null
            "playlist" -> if (BASE62_ID.matches(id)) ParsedLink.SpotifyPlaylist("spotify:playlist:$id") else null
            "show" -> if (BASE62_ID.matches(id)) ParsedLink.SpotifyShow("spotify:show:$id") else null
            "user" -> if (id.isNotBlank()) ParsedLink.SpotifyUser(id) else null
            else -> null
        }
    }

    private fun parseYouTubeWeb(segments: List<String>, query: Map<String, String>): ParsedLink? {
        val first = segments.firstOrNull()?.lowercase(Locale.ROOT).orEmpty()
        val second = segments.getOrNull(1).orEmpty()

        if (first == "watch") {
            val v = query["v"].orEmpty()
            if (YT_VIDEO_ID.matches(v)) return ParsedLink.YouTubeVideo(v)
            val list = query["list"].orEmpty()
            if (list.isNotEmpty()) return ParsedLink.YouTubePlaylist(list)
        }
        if (first == "playlist") {
            val list = query["list"].orEmpty()
            if (list.isNotEmpty()) return ParsedLink.YouTubePlaylist(list)
        }
        if ((first == "shorts" || first == "embed") && YT_VIDEO_ID.matches(second)) {
            return ParsedLink.YouTubeVideo(second)
        }
        if (first == "channel" && second.startsWith("UC")) {
            return ParsedLink.YouTubeArtist(second)
        }
        if (first == "browse" && second.isNotEmpty()) {
            return when {
                second.startsWith("MPREb_") || second.startsWith("OLAK5uy_") -> ParsedLink.YouTubeAlbum(second)
                second.startsWith("UC") -> ParsedLink.YouTubeArtist(second)
                second.startsWith("VL") -> ParsedLink.YouTubePlaylist(second.removePrefix("VL"))
                else -> null
            }
        }
        val list = query["list"].orEmpty()
        if (list.isNotEmpty()) return ParsedLink.YouTubePlaylist(list)
        return null
    }

    private fun parseMusicBrainz(segments: List<String>): ParsedLink? {
        if (segments.size < 2) return null
        val kind = segments[0].lowercase(Locale.ROOT)
        val mbid = segments[1].lowercase(Locale.ROOT)
        if (!MBID_REGEX.matches(mbid)) return null
        return when (kind) {
            "recording" -> ParsedLink.MusicBrainzRecording(mbid)
            "release-group" -> ParsedLink.MusicBrainzReleaseGroup(mbid)
            "release" -> ParsedLink.MusicBrainzRelease(mbid)
            "artist" -> ParsedLink.MusicBrainzArtist(mbid)
            else -> null
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val out = mutableMapOf<String, String>()
        for (part in q.split('&')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                out[decode(part.substring(0, eq))] = decode(part.substring(eq + 1))
            }
        }
        return out
    }

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
