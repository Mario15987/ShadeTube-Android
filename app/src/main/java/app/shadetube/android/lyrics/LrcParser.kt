package app.shadetube.android.lyrics

import kotlinx.serialization.Serializable

@Serializable
enum class LyricVoice { DEFAULT, ONE, TWO, BOTH }

@Serializable
data class LyricWord(
    val timeMs: Int,
    val text: String,
    val endMs: Int = -1,
)

@Serializable
data class LyricLine(
    val timeMs: Int,
    val text: String,
    val words: List<LyricWord> = emptyList(),
    val endMs: Int = -1,
    val voice: LyricVoice = LyricVoice.DEFAULT,
    val background: Boolean = false,
    val translation: String = "",
)

@Serializable
data class LyricsData(
    val synced: Boolean = false,
    val wordSynced: Boolean = false,
    val instrumental: Boolean = false,
    val source: String = "lrclib",
    val lines: List<LyricLine> = emptyList(),
    val variantLabel: String = "",
)

object LrcParser {

    fun parseTimestamp(tag: String): Int {
        var i = 0
        var minutes = 0
        var seconds = 0
        var frac = 0
        var digits = 0

        while (i < tag.length && tag[i] in '0'..'9' && digits < 4) {
            minutes = minutes * 10 + (tag[i++] - '0')
            digits++
        }
        if (digits == 0 || i >= tag.length || tag[i] != ':') return -1
        i++

        digits = 0
        while (i < tag.length && tag[i] in '0'..'9' && digits < 2) {
            seconds = seconds * 10 + (tag[i++] - '0')
            digits++
        }
        if (digits == 0 || seconds > 59) return -1

        if (i < tag.length && (tag[i] == '.' || tag[i] == ':')) {
            i++
            digits = 0
            while (i < tag.length && tag[i] in '0'..'9') {
                if (digits < 3) {
                    frac = frac * 10 + (tag[i] - '0')
                    digits++
                }
                i++
            }
            if (digits == 0) return -1
            when (digits) {
                1 -> frac *= 100
                2 -> frac *= 10
            }
        }
        if (i != tag.length) return -1
        return (minutes * 60 + seconds) * 1000 + frac
    }

    private data class Piece(var timeMs: Int, var text: String, var endMs: Int = -1)

    fun parseWords(s: String, lineMs: Int): Pair<String, List<LyricWord>> {
        val pieces = mutableListOf(Piece(lineMs, ""))
        var timed = false
        var i = 0
        while (i < s.length) {
            if (s[i] == '<') {
                val close = s.indexOf('>', i + 1)
                if (close >= 0) {
                    val t = parseTimestamp(s.substring(i + 1, close))
                    if (t >= 0) {
                        timed = true
                        pieces.add(Piece(t, ""))
                        i = close + 1
                        continue
                    }
                }
            }
            pieces[pieces.lastIndex].text += s[i]
            i++
        }

        if (timed) {
            for (idx in 1 until pieces.size) {
                if (pieces[idx].text.trim().isNotEmpty()) continue
                var j = idx
                while (j > 0 && pieces[j - 1].text.trim().isEmpty()) j--
                if (j == 0) continue
                val prev = pieces[j - 1]
                if (prev.endMs < 0 && pieces[idx].timeMs >= prev.timeMs) {
                    prev.endMs = pieces[idx].timeMs
                }
                if (idx + 1 < pieces.size) {
                    prev.text += pieces[idx].text
                    pieces[idx].text = ""
                }
            }
        }

        while (pieces.isNotEmpty() && pieces.first().text.trim().isEmpty()) pieces.removeAt(0)
        while (pieces.isNotEmpty() && pieces.last().text.trim().isEmpty()) pieces.removeAt(pieces.lastIndex)
        if (pieces.isNotEmpty()) {
            pieces[0].text = pieces[0].text.trimStart(' ', '\t')
            pieces[pieces.lastIndex].text = pieces[pieces.lastIndex].text.trimEnd(' ', '\t', '\r')
        }
        pieces.removeAll { it.text.isEmpty() }

        val fullText = pieces.joinToString("") { it.text }
        val words = if (timed && pieces.size > 1) {
            pieces.map { LyricWord(it.timeMs, it.text, it.endMs) }
        } else {
            emptyList()
        }
        return fullText to words
    }

    fun plainToLyrics(text: String): LyricsData {
        val clean = text.removePrefix("\uFEFF")
        val lines = clean.lines().map { LyricLine(-1, it.trim()) }.toMutableList()
        while (lines.isNotEmpty() && lines.last().text.isEmpty()) lines.removeAt(lines.lastIndex)
        while (lines.isNotEmpty() && lines.first().text.isEmpty()) lines.removeAt(0)
        return LyricsData(synced = false, wordSynced = false, instrumental = false, lines = lines)
    }

    fun parseLrc(lrcIn: String): LyricsData {
        val lrc = lrcIn.removePrefix("\uFEFF")
        val outLines = mutableListOf<LyricLine>()
        val untimed = mutableListOf<String>()
        var offsetMs = 0

        for (raw in lrc.lines()) {
            var line = raw.trim()
            val times = mutableListOf<Int>()
            var metadata = false

            while (line.startsWith('[')) {
                val close = line.indexOf(']')
                if (close < 0) break
                val tag = line.substring(1, close)
                val t = parseTimestamp(tag.trim())
                if (t >= 0) {
                    times.add(t)
                } else if (times.isEmpty()) {
                    val colon = tag.indexOf(':')
                    if (colon < 0) break
                    val key = tag.substring(0, colon).trim().lowercase(java.util.Locale.ROOT)
                    if (key == "offset") {
                        offsetMs = tag.substring(colon + 1).trim().toIntOrNull() ?: 0
                    }
                    metadata = true
                } else {
                    break
                }
                line = line.substring(close + 1)
            }

            if (times.isNotEmpty()) {
                val (text, words) = parseWords(line, times.first())
                for ((idx, ms) in times.withIndex()) {
                    outLines.add(LyricLine(ms, text, if (idx == 0) words else emptyList()))
                }
            } else if (!metadata) {
                untimed.add(line)
            }
        }

        if (outLines.isEmpty()) {
            return plainToLyrics(untimed.joinToString("\n"))
        }

        val adjusted = outLines.map { line ->
            val shifted = maxOf(0, line.timeMs - offsetMs)
            val shiftedWords = line.words.map { w ->
                w.copy(
                    timeMs = maxOf(0, w.timeMs - offsetMs),
                    endMs = if (w.endMs >= 0) maxOf(0, w.endMs - offsetMs) else -1,
                )
            }
            line.copy(timeMs = shifted, words = shiftedWords)
        }.sortedBy { it.timeMs }

        return LyricsData(
            synced = true,
            wordSynced = adjusted.any { it.words.isNotEmpty() },
            instrumental = false,
            lines = adjusted,
        )
    }

    fun formatLrc(lines: List<LyricLine>): String = lines
        .filter { it.timeMs >= 0 && it.text.isNotBlank() }
        .sortedBy { it.timeMs }
        .joinToString("\n") { line ->
            val mm = line.timeMs / 60_000
            val ss = (line.timeMs % 60_000) / 1000
            val cs = (line.timeMs % 1000) / 10
            "[%02d:%02d.%02d] %s".format(java.util.Locale.US, mm, ss, cs, line.text)
        }

    fun plausible(l: LyricsData): Boolean {
        var nonBlankLines = 0
        var chars = 0
        for (x in l.lines) {
            val t = x.text.trim()
            if (t.isEmpty()) continue
            nonBlankLines++
            chars += t.length
        }
        return nonBlankLines >= 2 || chars >= 24
    }
}
