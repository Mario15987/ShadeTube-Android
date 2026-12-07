package app.shadetube.android.offline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToLong

data class ParsedRssShow(
    val feedUrl: String,
    val title: String,
    val author: String,
    val description: String,
    val imageUrl: String,
    val episodes: List<ParsedRssEpisode>,
)

data class ParsedRssEpisode(
    val guid: String,
    val title: String,
    val description: String,
    val audioUrl: String,
    val imageUrl: String,
    val publishedAtSec: Long,
    val durationMs: Int,
    val chaptersUrl: String,
    val transcriptUrl: String,
    val transcriptType: String,
)

data class ChapterMarker(
    val startMs: Long,
    val endMs: Long = 0L,
    val title: String,
    val imageUrl: String = "",
    val url: String = "",
)

data class TranscriptCue(
    val startMs: Long,
    val endMs: Long,
    val speaker: String = "",
    val text: String,
)

/**
 * Complete parsers for Podcast RSS 2.0 feeds, Chapters (Podcasting 2.0 JSON, MP3 ID3v2 CHAP, MP4 chpl),
 * and Synced Transcripts (WebVTT, SRT, Podcasting 2.0 JSON, HTML, plain text).
 */
object PodcastParsers {
    private val json = Json { ignoreUnknownKeys = true }

    private val RFC2822_FORMATS = listOf(
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "EEE, d MMM yyyy HH:mm:ss Z",
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        "dd MMM yyyy HH:mm:ss Z",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
    )

    fun parseRssFeed(xml: String, feedUrl: String): ParsedRssShow {
        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val doc = dbf.newDocumentBuilder().parse(InputSource(StringReader(xml.removePrefix("\uFEFF").trim())))
        val channel = findFirstElement(doc.documentElement, "channel") ?: doc.documentElement

        var showTitle = ""
        var showAuthor = ""
        var showDesc = ""
        var showImage = ""
        val episodes = mutableListOf<ParsedRssEpisode>()

        val children = channel.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i) as? Element ?: continue
            val local = (node.localName ?: node.tagName.substringAfter(':')).lowercase(Locale.ROOT)
            val ns = node.namespaceURI.orEmpty().lowercase(Locale.ROOT)
            val isItunes = ns.contains("itunes")

            when {
                local == "item" -> parseRssItem(node, showImage)?.let(episodes::add)
                local == "title" && showTitle.isEmpty() -> showTitle = node.textContent.orEmpty().trim()
                local == "author" && showAuthor.isEmpty() -> showAuthor = node.textContent.orEmpty().trim()
                (local == "description" || local == "summary") && showDesc.isEmpty() -> {
                    showDesc = stripHtml(node.textContent.orEmpty())
                }
                local == "image" -> {
                    val href = node.getAttribute("href").orEmpty().trim()
                    if (href.isNotEmpty() && (isItunes || showImage.isEmpty())) {
                        showImage = href
                    } else if (showImage.isEmpty()) {
                        findFirstElement(node, "url")?.textContent?.trim()?.takeIf { it.isNotEmpty() }?.let {
                            showImage = it
                        }
                    }
                }
            }
        }
        // Backfill missing episode artwork with showImage
        val finalEpisodes = if (showImage.isNotEmpty()) {
            episodes.map { if (it.imageUrl.isEmpty()) it.copy(imageUrl = showImage) else it }
        } else {
            episodes
        }
        return ParsedRssShow(
            feedUrl = feedUrl,
            title = showTitle.ifEmpty { "Podcast" },
            author = showAuthor,
            description = showDesc,
            imageUrl = showImage,
            episodes = finalEpisodes,
        )
    }

    private fun parseRssItem(item: Element, fallbackImage: String): ParsedRssEpisode? {
        var epGuid = ""
        var epTitle = ""
        var epDesc = ""
        var epAudio = ""
        var epImage = ""
        var epPubDate = 0L
        var epDurMs = 0
        var epChaptersUrl = ""
        var epTranscriptUrl = ""
        var epTranscriptType = ""

        val nodes = item.childNodes
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val local = (el.localName ?: el.tagName.substringAfter(':')).lowercase(Locale.ROOT)
            val text = el.textContent.orEmpty().trim()
            when (local) {
                "title" -> if (epTitle.isEmpty()) epTitle = text
                "guid" -> if (epGuid.isEmpty()) epGuid = text
                "description", "encoded", "summary" -> {
                    val clean = stripHtml(text)
                    if (clean.length > epDesc.length) epDesc = clean
                }
                "pubdate" -> epPubDate = parsePubDateSec(text)
                "duration" -> epDurMs = parseDurationMs(text)
                "enclosure" -> {
                    val u = el.getAttribute("url").orEmpty().trim()
                    val type = el.getAttribute("type").orEmpty()
                    if (u.isNotEmpty() && (epAudio.isEmpty() || type.startsWith("audio/"))) {
                        epAudio = u
                    }
                }
                "image" -> {
                    val href = el.getAttribute("href").orEmpty().trim()
                    if (href.isNotEmpty()) epImage = href
                }
                "chapters" -> {
                    val u = el.getAttribute("url").orEmpty().trim()
                    if (u.isNotEmpty()) epChaptersUrl = u
                }
                "transcript" -> {
                    val u = el.getAttribute("url").orEmpty().trim()
                    val t = el.getAttribute("type").orEmpty().trim()
                    if (u.isNotEmpty() && (epTranscriptUrl.isEmpty() || t.contains("vtt") || t.contains("json"))) {
                        epTranscriptUrl = u
                        epTranscriptType = t
                    }
                }
            }
        }
        if (epAudio.isEmpty()) return null
        return ParsedRssEpisode(
            guid = epGuid.ifEmpty { epAudio },
            title = epTitle.ifEmpty { "Episode" },
            description = epDesc,
            audioUrl = epAudio,
            imageUrl = epImage.ifEmpty { fallbackImage },
            publishedAtSec = epPubDate,
            durationMs = epDurMs,
            chaptersUrl = epChaptersUrl,
            transcriptUrl = epTranscriptUrl,
            transcriptType = epTranscriptType,
        )
    }

    private fun findFirstElement(parent: Element, localNameLower: String): Element? {
        val list = parent.childNodes
        for (i in 0 until list.length) {
            val n = list.item(i)
            if (n.nodeType == Node.ELEMENT_NODE && n is Element) {
                val local = (n.localName ?: n.tagName.substringAfter(':')).lowercase(Locale.ROOT)
                if (local == localNameLower) return n
            }
        }
        return null
    }

    fun parseDurationMs(raw: String): Int {
        val s = raw.trim()
        if (s.isEmpty()) return 0
        s.toDoubleOrNull()?.let { return (it * 1000.0).toInt().coerceAtLeast(0) }
        val parts = s.split(':').mapNotNull { it.trim().toDoubleOrNull() }
        val sec = when (parts.size) {
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            2 -> parts[0] * 60 + parts[1]
            1 -> parts[0]
            else -> 0.0
        }
        return (sec * 1000.0).toInt().coerceAtLeast(0)
    }

    fun parsePubDateSec(raw: String): Long {
        val s = raw.trim()
        if (s.isEmpty()) return 0L
        for (pattern in RFC2822_FORMATS) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).parse(s)?.time
            }.getOrNull()
            if (parsed != null) return parsed / 1000L
        }
        return 0L
    }

    fun stripHtml(raw: String): String {
        if (raw.isEmpty()) return ""
        return raw
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("</p>", RegexOption.IGNORE_CASE), "\n\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    // ==================== CHAPTERS ====================

    fun parsePodcast2ChaptersJson(jsonBody: String): List<ChapterMarker> {
        val root = runCatching { json.parseToJsonElement(jsonBody) as? JsonObject }.getOrNull() ?: return emptyList()
        val arr = root["chapters"] as? JsonArray ?: return emptyList()
        val out = mutableListOf<ChapterMarker>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val startSec = (obj["startTime"] as? JsonPrimitive)?.doubleOrNull ?: continue
            val endSec = (obj["endTime"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val title = (obj["title"] as? JsonPrimitive)?.content.orEmpty().trim()
            val img = (obj["img"] as? JsonPrimitive)?.content.orEmpty()
            val url = (obj["url"] as? JsonPrimitive)?.content.orEmpty()
            if (title.isNotEmpty() || startSec >= 0.0) {
                out.add(
                    ChapterMarker(
                        startMs = (startSec * 1000.0).roundToLong().coerceAtLeast(0L),
                        endMs = if (endSec > startSec) (endSec * 1000.0).roundToLong() else 0L,
                        title = title.ifEmpty { "Chapter ${out.size + 1}" },
                        imageUrl = img,
                        url = url,
                    ),
                )
            }
        }
        return out.sortedBy { it.startMs }
    }

    fun parseEmbeddedChapters(bytes: ByteArray): List<ChapterMarker> {
        if (bytes.size < 16) return emptyList()
        if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) {
            return parseId3ChapFrames(bytes)
        }
        if (bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
        ) {
            return parseMp4ChplChapters(bytes)
        }
        return emptyList()
    }

    private fun parseId3ChapFrames(bytes: ByteArray): List<ChapterMarker> {
        val ver = bytes[3].toInt() and 0xFF
        val tagSize = ((bytes[6].toInt() and 0x7F) shl 21) or
            ((bytes[7].toInt() and 0x7F) shl 14) or
            ((bytes[8].toInt() and 0x7F) shl 7) or
            (bytes[9].toInt() and 0x7F)
        val end = kotlin.math.min(bytes.size, 10 + tagSize)
        var pos = 10
        val out = mutableListOf<ChapterMarker>()
        while (pos + 10 <= end) {
            val id = String(bytes, pos, 4, Charsets.ISO_8859_1)
            if (id.all { it == '\u0000' }) break
            val frameSize = if (ver >= 4) {
                ((bytes[pos + 4].toInt() and 0x7F) shl 21) or
                    ((bytes[pos + 5].toInt() and 0x7F) shl 14) or
                    ((bytes[pos + 6].toInt() and 0x7F) shl 7) or
                    (bytes[pos + 7].toInt() and 0x7F)
            } else {
                ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.BIG_ENDIAN).int
            }
            if (frameSize <= 0 || pos + 10 + frameSize > end) break
            if (id == "CHAP") {
                val frameEnd = pos + 10 + frameSize
                var p = pos + 10
                while (p < frameEnd && bytes[p] != 0.toByte()) p++
                p++ // skip element ID NUL
                if (p + 16 <= frameEnd) {
                    val bb = ByteBuffer.wrap(bytes, p, 16).order(ByteOrder.BIG_ENDIAN)
                    val startMs = bb.int.toLong() and 0xFFFFFFFFL
                    val endMs = bb.int.toLong() and 0xFFFFFFFFL
                    p += 16
                    var title = ""
                    while (p + 10 <= frameEnd) {
                        val subId = String(bytes, p, 4, Charsets.ISO_8859_1)
                        val subSize = if (ver >= 4) {
                            ((bytes[p + 4].toInt() and 0x7F) shl 21) or
                                ((bytes[p + 5].toInt() and 0x7F) shl 14) or
                                ((bytes[p + 6].toInt() and 0x7F) shl 7) or
                                (bytes[p + 7].toInt() and 0x7F)
                        } else {
                            ByteBuffer.wrap(bytes, p + 4, 4).order(ByteOrder.BIG_ENDIAN).int
                        }
                        if (subSize <= 0 || p + 10 + subSize > frameEnd) break
                        if (subId == "TIT2" && subSize > 1) {
                            val enc = bytes[p + 10].toInt() and 0xFF
                            val cs = when (enc) {
                                1 -> Charsets.UTF_16
                                2 -> Charsets.UTF_16BE
                                3 -> Charsets.UTF_8
                                else -> Charsets.ISO_8859_1
                            }
                            title = String(bytes, p + 11, subSize - 1, cs).trimEnd('\u0000').trim()
                        }
                        p += 10 + subSize
                    }
                    out.add(ChapterMarker(startMs = startMs, endMs = endMs, title = title.ifEmpty { "Chapter ${out.size + 1}" }))
                }
            }
            pos += 10 + frameSize
        }
        return out.sortedBy { it.startMs }
    }

    private fun parseMp4ChplChapters(bytes: ByteArray): List<ChapterMarker> {
        // Locate 'chpl' atom anywhere inside header buffer
        val target = "chpl".toByteArray(Charsets.ISO_8859_1)
        var idx = -1
        for (i in 4 until bytes.size - 16) {
            if (bytes[i] == target[0] && bytes[i + 1] == target[1] && bytes[i + 2] == target[2] && bytes[i + 3] == target[3]) {
                idx = i - 4
                break
            }
        }
        if (idx < 0) return emptyList()
        val atomSize = ByteBuffer.wrap(bytes, idx, 4).order(ByteOrder.BIG_ENDIAN).int
        val end = kotlin.math.min(bytes.size, idx + atomSize)
        var p = idx + 8 + 4 + 4 // size+type + version/flags + reserved
        if (p >= end) return emptyList()
        val count = bytes[p].toInt() and 0xFF
        p++
        val out = mutableListOf<ChapterMarker>()
        for (i in 0 until count) {
            if (p + 9 > end) break
            val start100Ns = ByteBuffer.wrap(bytes, p, 8).order(ByteOrder.BIG_ENDIAN).long
            p += 8
            val titleLen = bytes[p].toInt() and 0xFF
            p++
            if (p + titleLen > end) break
            val title = String(bytes, p, titleLen, Charsets.UTF_8).trim()
            p += titleLen
            out.add(ChapterMarker(startMs = (start100Ns / 10_000L).coerceAtLeast(0L), title = title.ifEmpty { "Chapter ${i + 1}" }))
        }
        return out.sortedBy { it.startMs }
    }

    // ==================== TRANSCRIPTS ====================

    fun parseTranscript(body: String, mimeOrUrlHint: String = ""): List<TranscriptCue> {
        val clean = body.removePrefix("\uFEFF").trim()
        if (clean.isEmpty()) return emptyList()
        val hint = mimeOrUrlHint.lowercase(Locale.ROOT)
        return when {
            hint.contains("json") || clean.startsWith("{") || clean.startsWith("[") -> parseJsonTranscript(clean)
            hint.contains("vtt") || clean.startsWith("WEBVTT", ignoreCase = true) -> parseVttOrSrt(clean)
            hint.contains("srt") || clean.contains("-->") -> parseVttOrSrt(clean)
            else -> {
                val plain = stripHtml(clean)
                if (plain.isEmpty()) emptyList()
                else plain.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
                    .map { TranscriptCue(startMs = 0L, endMs = 0L, text = it) }
                    .toList()
            }
        }
    }

    private fun parseJsonTranscript(body: String): List<TranscriptCue> {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val arr = when (root) {
            is JsonObject -> root["segments"] as? JsonArray ?: return emptyList()
            is JsonArray -> root
            else -> return emptyList()
        }
        val out = mutableListOf<TranscriptCue>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val start = (obj["startTime"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val end = (obj["endTime"] as? JsonPrimitive)?.doubleOrNull ?: start
            val speaker = (obj["speaker"] as? JsonPrimitive)?.content.orEmpty().trim()
            val text = (obj["body"] as? JsonPrimitive)?.content.orEmpty().trim()
            if (text.isNotEmpty()) {
                out.add(
                    TranscriptCue(
                        startMs = (start * 1000.0).roundToLong().coerceAtLeast(0L),
                        endMs = (end * 1000.0).roundToLong().coerceAtLeast(0L),
                        speaker = speaker,
                        text = text,
                    ),
                )
            }
        }
        return out
    }

    private val VTT_VOICE_REGEX = Regex("""<v(?:\.[^>\s]+)?\s+([^>]+)>(.*?)(?:</v>|$)""", RegexOption.IGNORE_CASE)

    private fun parseVttOrSrt(body: String): List<TranscriptCue> {
        val blocks = body.replace("\r\n", "\n").replace('\r', '\n').split(Regex("\n{2,}"))
        val out = mutableListOf<TranscriptCue>()
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val arrowIdx = lines.indexOfFirst { "-->" in it }
            if (arrowIdx < 0) continue
            val timeLine = lines[arrowIdx]
            val parts = timeLine.split("-->")
            if (parts.size < 2) continue
            val startMs = parseTimestampMs(parts[0].trim()) ?: continue
            val endMs = parseTimestampMs(parts[1].trim().substringBefore(' ')) ?: startMs
            val rawText = lines.drop(arrowIdx + 1).joinToString(" ").trim()
            if (rawText.isEmpty()) continue

            var speaker = ""
            var text = rawText
            val vMatch = VTT_VOICE_REGEX.find(rawText)
            if (vMatch != null) {
                speaker = vMatch.groupValues[1].trim()
                text = vMatch.groupValues[2].trim()
            } else {
                // Check "Speaker Name: utterance" prefix
                val colon = rawText.indexOf(':')
                if (colon in 2..28 && !rawText.substring(0, colon).contains("http")) {
                    val candidate = rawText.substring(0, colon).trim()
                    if (candidate.all { it.isLetterOrDigit() || it == ' ' || it == '.' || it == '-' }) {
                        speaker = candidate
                        text = rawText.substring(colon + 1).trim()
                    }
                }
            }
            text = stripHtml(text)
            if (text.isNotEmpty()) {
                out.add(TranscriptCue(startMs = startMs, endMs = endMs, speaker = speaker, text = text))
            }
        }
        return out
    }

    private fun parseTimestampMs(raw: String): Long? {
        val clean = raw.trim().replace(',', '.')
        val parts = clean.split(':')
        return try {
            when (parts.size) {
                3 -> {
                    val h = parts[0].toLong()
                    val m = parts[1].toLong()
                    val s = parts[2].toDouble()
                    ((h * 3600 + m * 60) * 1000L) + (s * 1000.0).roundToLong()
                }
                2 -> {
                    val m = parts[0].toLong()
                    val s = parts[1].toDouble()
                    (m * 60_000L) + (s * 1000.0).roundToLong()
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}
