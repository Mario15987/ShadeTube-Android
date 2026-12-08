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
    data class YouTubeVideo(val videoId: String, val isMusic: Boolean = false) : ParsedLink
    data class YouTubePlaylist(val playlistId: String, val isMusic: Boolean = false) : ParsedLink
    data class YouTubeAlbum(val browseId: String) : ParsedLink
    data class YouTubeArtist(val channelId: String, val isMusic: Boolean = false) : ParsedLink
    data class YouTubeHandle(val handleUrl: String) : ParsedLink
    data class MusicBrainzRecording(val mbid: String) : ParsedLink
    data class MusicBrainzReleaseGroup(val mbid: String) : ParsedLink
    data class MusicBrainzRelease(val mbid: String) : ParsedLink
    data class MusicBrainzArtist(val mbid: String) : ParsedLink
    data class ShadeTubeJam(val rawUri: String) : ParsedLink
    data class ShadeTubeBlend(val rawUri: String) : ParsedLink
    data class SoundCloudUrl(val url: String) : ParsedLink
    data class SoundCloudTrack(val uri: String) : ParsedLink
    data class SoundCloudPlaylist(val uri: String) : ParsedLink
    data class SoundCloudAlbum(val uri: String) : ParsedLink
    data class SoundCloudArtist(val uri: String) : ParsedLink
}

object LinkParser {
    private val URL_IN_TEXT = Regex("""(?:https?://|spotify:|shadetube://|sc:)[^\s<>"]+""", RegexOption.IGNORE_CASE)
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
        if (lower.startsWith("sc:")) return parseSoundCloudUri(raw)

        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val path = uri.rawPath.orEmpty()
        val segments = path.split('/').filter { it.isNotEmpty() }.map { decode(it) }
        val query = parseQuery(uri.rawQuery.orEmpty())

        return when {
            host == "open.spotify.com" || host == "play.spotify.com" -> parseSpotifyWeb(segments)
            host == "youtu.be" -> {
                val vid = segments.firstOrNull().orEmpty()
                if (YT_VIDEO_ID.matches(vid)) ParsedLink.YouTubeVideo(vid, isMusic = false) else null
            }
            host == "youtube.com" || host == "www.youtube.com" || host == "m.youtube.com" ->
                parseYouTubeWeb(raw, segments, query, isMusic = false)
            host == "music.youtube.com" ->
                parseYouTubeWeb(raw, segments, query, isMusic = true)
            host == "musicbrainz.org" || host == "www.musicbrainz.org" -> parseMusicBrainz(segments)
            host == "soundcloud.com" || host == "www.soundcloud.com" || host == "m.soundcloud.com" ||
                host == "on.soundcloud.com" || host == "snd.sc" -> parseSoundCloudWeb(raw, host, segments)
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

    private fun parseYouTubeWeb(
        rawUrl: String,
        segments: List<String>,
        query: Map<String, String>,
        isMusic: Boolean,
    ): ParsedLink? {
        val first = segments.firstOrNull()?.lowercase(Locale.ROOT).orEmpty()
        val second = segments.getOrNull(1).orEmpty()

        if (first == "watch") {
            val v = query["v"].orEmpty()
            if (YT_VIDEO_ID.matches(v)) return ParsedLink.YouTubeVideo(v, isMusic = isMusic)
            val list = query["list"].orEmpty()
            if (list.isNotEmpty()) return ParsedLink.YouTubePlaylist(list, isMusic = isMusic)
        }
        if (first == "playlist") {
            val list = query["list"].orEmpty()
            if (list.isNotEmpty()) return ParsedLink.YouTubePlaylist(list, isMusic = isMusic)
        }
        if ((first == "shorts" || first == "embed" || first == "live") && YT_VIDEO_ID.matches(second)) {
            return ParsedLink.YouTubeVideo(second, isMusic = isMusic)
        }
        if (first == "channel" && second.startsWith("UC")) {
            return ParsedLink.YouTubeArtist(second, isMusic = isMusic)
        }
        if (!isMusic && first.startsWith("@") && first.length >= 2) {
            return ParsedLink.YouTubeHandle(rawUrl)
        }
        if (first == "browse" && second.isNotEmpty()) {
            return when {
                second.startsWith("MPREb_") || second.startsWith("OLAK5uy_") -> ParsedLink.YouTubeAlbum(second)
                second.startsWith("UC") -> ParsedLink.YouTubeArtist(second, isMusic = isMusic)
                second.startsWith("VL") -> ParsedLink.YouTubePlaylist(second.removePrefix("VL"), isMusic = isMusic)
                else -> null
            }
        }
        val list = query["list"].orEmpty()
        if (list.isNotEmpty()) return ParsedLink.YouTubePlaylist(list, isMusic = isMusic)
        return null
    }

    private fun parseSoundCloudUri(raw: String): ParsedLink? {
        val parts = raw.split(':')
        if (parts.size < 3) return null
        val kind = parts[1].lowercase(Locale.ROOT)
        val id = parts[2].trim()
        if (id.isEmpty() || !id.all { it in '0'..'9' }) return null
        return when (kind) {
            "track" -> ParsedLink.SoundCloudTrack("sc:track:$id")
            "playlist" -> ParsedLink.SoundCloudPlaylist("sc:playlist:$id")
            "album" -> ParsedLink.SoundCloudAlbum("sc:album:$id")
            "artist" -> ParsedLink.SoundCloudArtist("sc:artist:$id")
            else -> null
        }
    }

    private fun parseSoundCloudWeb(rawUrl: String, host: String, segments: List<String>): ParsedLink? {
        if (segments.isEmpty()) return null
        val first = segments[0].lowercase(Locale.ROOT)
        // Ignore SoundCloud non-entity utility routes
        if (host !in setOf("on.soundcloud.com", "snd.sc") &&
            first in setOf("discover", "stream", "feed", "upload", "you", "settings", "notifications", "messages", "search", "charts", "pages", "terms-of-use", "imprint", "signin", "signup")
        ) {
            return null
        }
        return ParsedLink.SoundCloudUrl(rawUrl)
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
