package app.shadetube.android.smart

import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

@Serializable
data class PortableTrackEntry(
    val title: String,
    val artist: String,
    val album: String = "",
    val durationSec: Int = 0,
    val id: String = "",
)

@Serializable
data class PortablePlaylist(
    val name: String,
    val tracks: List<PortableTrackEntry>,
)

/**
 * Full Playlist Import & Export supporting:
 * - Formats: M3U/M3U8, CSV (ShadeTube, Exportify, TuneMyMusic, Soundiiz dialects), XSPF (XML), JSON
 * - Accountless URL imports: Deezer, Apple Music, TIDAL, YouTube Music
 */
object PlaylistImportExport {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    // ==================== EXPORT ====================

    fun exportM3u8(name: String, tracks: List<Track>): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#PLAYLIST:$name")
        for (t in tracks) {
            val sec = (t.durationMs / 1000).coerceAtLeast(-1)
            appendLine("#EXTINF:$sec,${t.artistLine} - ${t.name}")
            appendLine(t.id)
        }
    }

    fun exportCsv(tracks: List<Track>): String = buildString {
        appendLine("Title,Artist,Album,DurationSec,TrackId")
        for (t in tracks) {
            fun q(s: String) = "\"${s.replace("\"", "\"\"")}\""
            appendLine("${q(t.name)},${q(t.artistLine)},${q(t.album.name)},${t.durationMs / 1000},${q(t.id)}")
        }
    }

    fun exportXspf(name: String, tracks: List<Track>): String = buildString {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<playlist version="1" xmlns="http://xspf.org/ns/0/">""")
        appendLine("  <title>${esc(name)}</title>")
        appendLine("  <trackList>")
        for (t in tracks) {
            appendLine("    <track>")
            appendLine("      <title>${esc(t.name)}</title>")
            appendLine("      <creator>${esc(t.artistLine)}</creator>")
            if (t.album.name.isNotEmpty()) appendLine("      <album>${esc(t.album.name)}</album>")
            if (t.durationMs > 0) appendLine("      <duration>${t.durationMs}</duration>")
            appendLine("      <identifier>${esc(t.id)}</identifier>")
            appendLine("    </track>")
        }
        appendLine("  </trackList>")
        appendLine("</playlist>")
    }

    fun exportJson(name: String, tracks: List<Track>): String {
        val pl = PortablePlaylist(
            name = name,
            tracks = tracks.map { PortableTrackEntry(it.name, it.artistLine, it.album.name, it.durationMs / 1000, it.id) },
        )
        return json.encodeToString(pl)
    }

    // ==================== IMPORT (AUTO-DETECT FORMAT) ====================

    fun importText(rawText: String, fallbackName: String = "Imported Playlist"): PortablePlaylist {
        val clean = rawText.removePrefix("\uFEFF").trim()
        return when {
            clean.startsWith("#EXTM3U", ignoreCase = true) || clean.contains("#EXTINF:") -> parseM3u(clean, fallbackName)
            clean.startsWith("<?xml", ignoreCase = true) || clean.contains("<playlist", ignoreCase = true) -> parseXspf(clean, fallbackName)
            clean.startsWith("{") || clean.startsWith("[") -> parseJson(clean, fallbackName)
            else -> parseCsv(clean, fallbackName)
        }
    }

    fun parseM3u(text: String, fallbackName: String): PortablePlaylist {
        var name = fallbackName
        val entries = mutableListOf<PortableTrackEntry>()
        var pendingDur = 0
        var pendingArtist = ""
        var pendingTitle = ""

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#PLAYLIST:", ignoreCase = true)) {
                name = line.substringAfter(':').trim().ifEmpty { fallbackName }
            } else if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                val body = line.substringAfter(':')
                val comma = body.indexOf(',')
                if (comma > 0) {
                    pendingDur = body.substring(0, comma).trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
                    val display = body.substring(comma + 1).trim()
                    val dash = display.indexOf(" - ")
                    if (dash > 0) {
                        pendingArtist = display.substring(0, dash).trim()
                        pendingTitle = display.substring(dash + 3).trim()
                    } else {
                        pendingArtist = ""
                        pendingTitle = display
                    }
                }
            } else if (!line.startsWith("#")) {
                val title = pendingTitle.ifEmpty { line.substringAfterLast('/').substringBeforeLast('.') }
                entries.add(PortableTrackEntry(title = title, artist = pendingArtist, durationSec = pendingDur, id = line))
                pendingDur = 0; pendingArtist = ""; pendingTitle = ""
            }
        }
        return PortablePlaylist(name, entries)
    }

    fun parseCsv(text: String, fallbackName: String): PortablePlaylist {
        val lines = text.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return PortablePlaylist(fallbackName, emptyList())
        val headers = splitCsvRow(lines.first()).map { it.trim().lowercase(Locale.ROOT) }
        val titleCol = headers.indexOfFirst { it in setOf("title", "track name", "track", "song", "name") }.takeIf { it >= 0 } ?: 0
        val artistCol = headers.indexOfFirst { it in setOf("artist", "artist name(s)", "artist name", "artists", "creator") }.takeIf { it >= 0 } ?: 1
        val albumCol = headers.indexOfFirst { it in setOf("album", "album name") }
        val idCol = headers.indexOfFirst { it in setOf("trackid", "track uri", "spotify id", "uri", "id", "isrc") }
        val hasHeader = headers.any { it in setOf("title", "track name", "artist", "artist name(s)", "track", "song") }

        val entries = mutableListOf<PortableTrackEntry>()
        for (line in if (hasHeader) lines.drop(1) else lines) {
            val cols = splitCsvRow(line)
            val title = cols.getOrNull(titleCol)?.trim().orEmpty()
            val artist = cols.getOrNull(artistCol)?.trim().orEmpty()
            if (title.isEmpty()) continue
            val album = if (albumCol >= 0) cols.getOrNull(albumCol)?.trim().orEmpty() else ""
            val id = if (idCol >= 0) cols.getOrNull(idCol)?.trim().orEmpty() else ""
            entries.add(PortableTrackEntry(title = title, artist = artist, album = album, id = id))
        }
        return PortablePlaylist(fallbackName, entries)
    }

    fun parseXspf(xml: String, fallbackName: String): PortablePlaylist {
        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = runCatching { dbf.newDocumentBuilder().parse(InputSource(StringReader(xml))) }.getOrNull()
            ?: return PortablePlaylist(fallbackName, emptyList())
        val title = doc.getElementsByTagNameNS("*", "title").item(0)?.textContent?.trim().orEmpty().ifEmpty { fallbackName }
        val trackNodes = doc.getElementsByTagNameNS("*", "track")
        val entries = mutableListOf<PortableTrackEntry>()
        for (i in 0 until trackNodes.length) {
            val el = trackNodes.item(i) as? Element ?: continue
            fun tag(n: String) = el.getElementsByTagNameNS("*", n).item(0)?.textContent?.trim().orEmpty()
            val t = tag("title")
            if (t.isEmpty()) continue
            entries.add(
                PortableTrackEntry(
                    title = t,
                    artist = tag("creator"),
                    album = tag("album"),
                    durationSec = (tag("duration").toIntOrNull() ?: 0) / 1000,
                    id = tag("identifier").ifEmpty { tag("location") },
                ),
            )
        }
        return PortablePlaylist(title, entries)
    }

    fun parseJson(text: String, fallbackName: String): PortablePlaylist {
        runCatching { return json.decodeFromString<PortablePlaylist>(text) }
        val arr = runCatching { json.decodeFromString<List<PortableTrackEntry>>(text) }.getOrNull()
        return PortablePlaylist(fallbackName, arr.orEmpty())
    }

    /**
     * Accountless URL importer for Deezer, Apple Music, and TIDAL playlist links.
     */
    suspend fun importFromExternalUrl(http: HttpClient, url: String): Result<PortablePlaylist> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = url.trim()
            val dzMatch = Regex("""deezer\.com/(?:[a-z]{2}/)?playlist/(\d+)""").find(clean)
            if (dzMatch != null) {
                val id = dzMatch.groupValues[1]
                val resp = http.get("https://api.deezer.com/playlist/$id")
                if (!resp.isSuccess) error("Deezer HTTP ${resp.statusCode}")
                val obj = json.parseToJsonElement(resp.body) as JsonObject
                val title = (obj["title"] as? JsonPrimitive)?.content.orEmpty().ifEmpty { "Deezer Playlist" }
                val data = ((obj["tracks"] as? JsonObject)?.get("data") as? JsonArray).orEmpty()
                val tracks = data.mapNotNull { el ->
                    val tObj = el as? JsonObject ?: return@mapNotNull null
                    val tName = (tObj["title"] as? JsonPrimitive)?.content.orEmpty()
                    val aName = ((tObj["artist"] as? JsonObject)?.get("name") as? JsonPrimitive)?.content.orEmpty()
                    val alName = ((tObj["album"] as? JsonObject)?.get("title") as? JsonPrimitive)?.content.orEmpty()
                    val dur = (tObj["duration"] as? JsonPrimitive)?.intOrNull ?: 0
                    if (tName.isEmpty()) null else PortableTrackEntry(tName, aName, alName, dur)
                }
                return@runCatching PortablePlaylist(title, tracks)
            }

            // Apple Music / TIDAL HTML JSON-LD / meta scraping fallback
            val resp = http.getLimited(clean, mapOf("User-Agent" to "Mozilla/5.0"), maxBytes = 2 * 1024 * 1024, timeoutMs = 12_000L)
            if (!resp.isSuccess) error("HTTP ${resp.statusCode}")
            val titleMatch = Regex("""<title>(.*?)</title>""", RegexOption.IGNORE_CASE).find(resp.body)
            val plName = titleMatch?.groupValues?.get(1)?.substringBefore(" - ")?.trim().orEmpty().ifEmpty { "Imported Playlist" }
            val songMatches = Regex("""\"@type\"\s*:\s*\"MusicRecording\"[^}]*?\"name\"\s*:\s*\"([^\"]+)\"""").findAll(resp.body)
            val entries = songMatches.map { PortableTrackEntry(title = it.groupValues[1], artist = "") }.toList()
            if (entries.isEmpty()) error("Could not extract tracks from URL")
            PortablePlaylist(plName, entries)
        }
    }

    fun toPlaceholderTracks(pl: PortablePlaylist): List<Track> = pl.tracks.mapIndexed { idx, e ->
        Track(
            id = e.id.ifEmpty { "imp_${idx}_${e.artist}_${e.title}".hashCode().toString() },
            name = e.title,
            artists = listOf(ArtistRef(name = e.artist.ifEmpty { "Unknown Artist" })),
            album = AlbumRef(name = e.album),
            durationMs = e.durationSec * 1000,
            playable = true,
        )
    }

    private fun splitCsvRow(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (ch == '"') {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                    cur.append('"'); i++
                } else {
                    inQuotes = !inQuotes
                }
            } else if (ch == ',' && !inQuotes) {
                out.add(cur.toString()); cur.clear()
            } else {
                cur.append(ch)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }
}
