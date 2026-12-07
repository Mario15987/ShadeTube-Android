package app.shadetube.android.lyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.Locale
import java.util.zip.Inflater
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToInt

/**
 * Parsers for advanced word/syllable-synced lyric formats:
 * - TTML (BetterLyrics & Apple Music / Paxsenix): word spans, duet voices (v1/v2/v1000), backing vocals (x-bg), translations
 * - KuGou KRC (XOR key decryption + zlib decompression + [start,dur]<off,dur,0>word)
 * - NetEase YRC ([start,dur](wordStart,wordDur,0)word)
 * - Spotify Color Lyrics JSON
 */
object LyricsFormatParsers {
    private val KRC_KEY = intArrayOf(64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206, 210, 110, 105)
    private val YRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)](.*)$""")
    private val YRC_WORD_REGEX = Regex("""\((\d+),(\d+),\d+\)([^(]*)""")
    private val KRC_WORD_REGEX = Regex("""<(\d+),(\d+),\d+>([^<]*)""")

    fun parseTtml(xml: String, source: String): LyricsData? {
        val clean = xml.removePrefix("\uFEFF").trim()
        if (clean.isEmpty()) return null
        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val doc = runCatching { dbf.newDocumentBuilder().parse(InputSource(StringReader(clean))) }.getOrNull()
            ?: return null

        val pNodes = doc.getElementsByTagNameNS("*", "p")
        val lines = mutableListOf<LyricLine>()
        var anyWordSynced = false

        for (i in 0 until pNodes.length) {
            val p = pNodes.item(i) as? Element ?: continue
            val beginMs = parseTtmlTimeMs(p.getAttribute("begin"))
            val endMs = parseTtmlTimeMs(p.getAttribute("end"))
            val agent = (p.getAttributeNS("http://www.w3.org/ns/ttml#metadata", "agent")
                .ifEmpty { p.getAttribute("ttm:agent") }).trim().lowercase(Locale.ROOT)
            val voice = when {
                agent == "v1" -> LyricVoice.ONE
                agent == "v2" -> LyricVoice.TWO
                agent == "v1000" || agent == "both" -> LyricVoice.BOTH
                else -> LyricVoice.DEFAULT
            }

            val mainWords = mutableListOf<LyricWord>()
            val bgWords = mutableListOf<LyricWord>()
            val mainText = StringBuilder()
            val bgText = StringBuilder()
            var translation = ""

            fun collectNode(node: Node, inBg: Boolean) {
                when (node.nodeType) {
                    Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                        val t = node.textContent.orEmpty()
                        if (inBg) bgText.append(t) else mainText.append(t)
                    }
                    Node.ELEMENT_NODE -> {
                        val el = node as Element
                        val role = (el.getAttributeNS("http://www.w3.org/ns/ttml#metadata", "role")
                            .ifEmpty { el.getAttribute("ttm:role") }).lowercase(Locale.ROOT)
                        if (role == "x-translation") {
                            translation = el.textContent.orEmpty().trim()
                            return
                        }
                        val isBg = inBg || role == "x-bg"
                        val sb = parseTtmlTimeMs(el.getAttribute("begin"))
                        val se = parseTtmlTimeMs(el.getAttribute("end"))
                        val hasChildSpan = (0 until el.childNodes.length).any { idx ->
                            val c = el.childNodes.item(idx)
                            c.nodeType == Node.ELEMENT_NODE && (c as Element).localName.equals("span", ignoreCase = true)
                        }
                        if (sb >= 0 && !hasChildSpan) {
                            val wt = el.textContent.orEmpty()
                            if (wt.isNotEmpty()) {
                                val w = LyricWord(timeMs = sb, text = wt, endMs = se)
                                if (isBg) {
                                    bgWords.add(w)
                                    bgText.append(wt)
                                } else {
                                    mainWords.add(w)
                                    mainText.append(wt)
                                }
                            }
                        } else {
                            for (c in 0 until el.childNodes.length) {
                                collectNode(el.childNodes.item(c), isBg)
                            }
                        }
                    }
                }
            }

            for (c in 0 until p.childNodes.length) {
                collectNode(p.childNodes.item(c), inBg = false)
            }

            val normalizedMain = mainText.toString().replace(Regex("\\s+"), " ").trim()
            if (normalizedMain.isNotEmpty()) {
                val wordsFinal = if (mainWords.size >= 2) {
                    anyWordSynced = true
                    mainWords
                } else emptyList()
                val lineStart = if (beginMs >= 0) beginMs else wordsFinal.firstOrNull()?.timeMs ?: -1
                lines.add(
                    LyricLine(
                        timeMs = lineStart,
                        endMs = endMs,
                        text = normalizedMain,
                        words = wordsFinal,
                        voice = voice,
                        background = false,
                        translation = translation,
                    ),
                )
            }
            val normalizedBg = bgText.toString().replace(Regex("\\s+"), " ").trim()
                .removePrefix("(").removeSuffix(")").trim()
            if (normalizedBg.isNotEmpty()) {
                val bgFinal = if (bgWords.size >= 2) {
                    anyWordSynced = true
                    bgWords
                } else emptyList()
                val bgStart = bgWords.firstOrNull()?.timeMs ?: beginMs
                lines.add(
                    LyricLine(
                        timeMs = bgStart,
                        endMs = bgWords.lastOrNull()?.endMs ?: endMs,
                        text = normalizedBg,
                        words = bgFinal,
                        voice = voice,
                        background = true,
                    ),
                )
            }
        }

        if (lines.isEmpty()) return null
        val sorted = lines.sortedBy { it.timeMs }
        val data = LyricsData(
            synced = sorted.any { it.timeMs >= 0 },
            wordSynced = anyWordSynced,
            source = source,
            lines = sorted,
        )
        return data.takeIf { LrcParser.plausible(it) }
    }

    fun parseTtmlTimeMs(raw: String): Int {
        val s = raw.trim()
        if (s.isEmpty()) return -1
        if (s.endsWith("ms")) {
            return s.removeSuffix("ms").toDoubleOrNull()?.roundToInt() ?: -1
        }
        if (s.endsWith("s")) {
            return s.removeSuffix("s").toDoubleOrNull()?.let { (it * 1000.0).roundToInt() } ?: -1
        }
        val parts = s.split(':')
        return try {
            when (parts.size) {
                3 -> ((parts[0].toLong() * 3600 + parts[1].toLong() * 60) * 1000L + (parts[2].toDouble() * 1000.0).roundToInt()).toInt()
                2 -> (parts[0].toLong() * 60_000L + (parts[1].toDouble() * 1000.0).roundToInt()).toInt()
                1 -> (parts[0].toDouble() * 1000.0).roundToInt()
                else -> -1
            }
        } catch (_: Exception) {
            -1
        }
    }

    /**
     * Decrypts KuGou KRC binary payload (4-byte "krc1" header + XOR with 16-byte key + zlib inflate)
     * and parses word-by-word karaoke timing.
     */
    fun decryptKrcBytes(raw: ByteArray): String? {
        if (raw.size <= 4) return null
        val start = if (raw[0] == 'k'.code.toByte() && raw[1] == 'r'.code.toByte() &&
            raw[2] == 'c'.code.toByte() && raw[3] == '1'.code.toByte()
        ) 4 else 0
        val xored = ByteArray(raw.size - start) { i ->
            ((raw[start + i].toInt() and 0xFF) xor KRC_KEY[i and 15]).toByte()
        }
        return runCatching {
            val inflater = Inflater()
            inflater.setInput(xored)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, n)
                }
            }
            inflater.end()
            out.toString("UTF-8")
        }.getOrNull()
    }

    fun parseKrcText(krcText: String): LyricsData? {
        val lines = mutableListOf<LyricLine>()
        var anyWord = false
        for (rawLine in krcText.removePrefix("\uFEFF").lineSequence()) {
            val m = YRC_LINE_REGEX.matchEntire(rawLine.trim()) ?: continue
            val lineStart = m.groupValues[1].toIntOrNull() ?: continue
            val lineDur = m.groupValues[2].toIntOrNull() ?: 0
            val body = m.groupValues[3]
            val words = mutableListOf<LyricWord>()
            val sb = StringBuilder()
            for (wm in KRC_WORD_REGEX.findAll(body)) {
                val off = wm.groupValues[1].toIntOrNull() ?: 0
                val dur = wm.groupValues[2].toIntOrNull() ?: 0
                val txt = wm.groupValues[3]
                if (txt.isNotEmpty()) {
                    words.add(LyricWord(timeMs = lineStart + off, text = txt, endMs = lineStart + off + dur))
                    sb.append(txt)
                }
            }
            val full = sb.toString().trim()
            if (full.isNotEmpty()) {
                if (words.size >= 2) anyWord = true
                lines.add(LyricLine(timeMs = lineStart, endMs = lineStart + lineDur, text = full, words = words))
            }
        }
        if (lines.isEmpty()) return null
        return LyricsData(synced = true, wordSynced = anyWord, source = "kugou", lines = lines.sortedBy { it.timeMs })
            .takeIf { LrcParser.plausible(it) }
    }

    fun parseYrcText(yrcText: String): LyricsData? {
        val lines = mutableListOf<LyricLine>()
        var anyWord = false
        for (rawLine in yrcText.removePrefix("\uFEFF").lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("{")) continue // JSON credit header line
            val m = YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val lineStart = m.groupValues[1].toIntOrNull() ?: continue
            val lineDur = m.groupValues[2].toIntOrNull() ?: 0
            val body = m.groupValues[3]
            val words = mutableListOf<LyricWord>()
            val sb = StringBuilder()
            for (wm in YRC_WORD_REGEX.findAll(body)) {
                val ws = wm.groupValues[1].toIntOrNull() ?: lineStart
                val wd = wm.groupValues[2].toIntOrNull() ?: 0
                val txt = wm.groupValues[3]
                if (txt.isNotEmpty()) {
                    words.add(LyricWord(timeMs = ws, text = txt, endMs = ws + wd))
                    sb.append(txt)
                }
            }
            val full = sb.toString().trim()
            if (full.isNotEmpty()) {
                if (words.size >= 2) anyWord = true
                lines.add(LyricLine(timeMs = lineStart, endMs = lineStart + lineDur, text = full, words = words))
            }
        }
        if (lines.isEmpty()) return null
        return LyricsData(synced = true, wordSynced = anyWord, source = "netease", lines = lines.sortedBy { it.timeMs })
            .takeIf { LrcParser.plausible(it) }
    }

    fun parseSpotifyColorLyricsJson(body: String): LyricsData? {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val lyr = root["lyrics"] as? JsonObject ?: return null
        val syncType = (lyr["syncType"] as? JsonPrimitive)?.content.orEmpty()
        val synced = syncType.equals("LINE_SYNCED", ignoreCase = true)
        val arr = lyr["lines"] as? JsonArray ?: return null
        val lines = mutableListOf<LyricLine>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val text = (obj["words"] as? JsonPrimitive)?.content.orEmpty().trim()
            val start = (obj["startTimeMs"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1
            val end = (obj["endTimeMs"] as? JsonPrimitive)?.content?.toIntOrNull() ?: -1
            if (text.isNotEmpty() || synced) {
                lines.add(LyricLine(timeMs = if (synced) start else -1, endMs = end, text = text))
            }
        }
        return LyricsData(synced = synced, wordSynced = false, source = "spotify", lines = lines)
            .takeIf { LrcParser.plausible(it) }
    }
}
