package app.shadetube.android.lyrics

import app.shadetube.android.core.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/**
 * Offline algorithmic Romanizer (Korean Revised Romanization, Japanese Hepburn Hiragana/Katakana,
 * Ukrainian & Russian Cyrillic auto-detection) + Google Translate fallback for lyrics.
 */
object Romanizer {
    private val KO_INITIAL = arrayOf(
        "g", "kk", "n", "d", "tt", "r", "m", "b", "pp", "s",
        "ss", "", "j", "jj", "ch", "k", "t", "p", "h",
    )
    private val KO_MEDIAL = arrayOf(
        "a", "ae", "ya", "yae", "eo", "e", "yeo", "ye", "o", "wa", "wae",
        "oe", "yo", "u", "wo", "we", "wi", "yu", "eu", "ui", "i",
    )
    private val KO_FINAL = arrayOf(
        "", "k", "k", "k", "n", "n", "n", "t", "l", "k", "m", "p", "l", "l",
        "p", "l", "m", "p", "p", "t", "t", "ng", "t", "t", "k", "t", "p", "t",
    )

    private val HIRAGANA_DIGRAPHS = mapOf(
        "きゃ" to "kya", "きゅ" to "kyu", "きょ" to "kyo",
        "しゃ" to "sha", "しゅ" to "shu", "しょ" to "sho",
        "ちゃ" to "cha", "ちゅ" to "chu", "ちょ" to "cho",
        "にゃ" to "nya", "にゅ" to "nyu", "にょ" to "nyo",
        "ひゃ" to "hya", "ひゅ" to "hyu", "ひょ" to "hyo",
        "みゃ" to "mya", "みゅ" to "myu", "みょ" to "myo",
        "りゃ" to "rya", "りゅ" to "ryu", "りょ" to "ryo",
        "ぎゃ" to "gya", "ぎゅ" to "gyu", "ぎょ" to "gyo",
        "じゃ" to "ja", "じゅ" to "ju", "じょ" to "jo",
        "びゃ" to "bya", "びゅ" to "byu", "びょ" to "byo",
        "ぴゃ" to "pya", "ぴゅ" to "pyu", "ぴょ" to "pyo",
        "ふぁ" to "fa", "ふぃ" to "fi", "ふぇ" to "fe", "ふぉ" to "fo",
        "てぃ" to "ti", "でぃ" to "di", "ゔぁ" to "va", "ゔぃ" to "vi", "ゔぇ" to "ve", "ゔぉ" to "vo",
    )

    private val HIRAGANA_SINGLE = mapOf(
        'あ' to "a", 'い' to "i", 'う' to "u", 'え' to "e", 'お' to "o",
        'か' to "ka", 'き' to "ki", 'く' to "ku", 'け' to "ke", 'こ' to "ko",
        'さ' to "sa", 'し' to "shi", 'す' to "su", 'せ' to "se", 'そ' to "so",
        'た' to "ta", 'ち' to "chi", 'つ' to "tsu", 'て' to "te", 'と' to "to",
        'な' to "na", 'に' to "ni", 'ぬ' to "nu", 'ね' to "ne", 'の' to "no",
        'は' to "ha", 'ひ' to "hi", 'ふ' to "fu", 'へ' to "he", 'ほ' to "ho",
        'ま' to "ma", 'み' to "mi", 'む' to "mu", 'め' to "me", 'も' to "mo",
        'や' to "ya", 'ゆ' to "yu", 'よ' to "yo",
        'ら' to "ra", 'り' to "ri", 'る' to "ru", 'れ' to "re", 'ろ' to "ro",
        'わ' to "wa", 'ゐ' to "wi", 'ゑ' to "we", 'を' to "o", 'ん' to "n",
        'が' to "ga", 'ぎ' to "gi", 'ぐ' to "gu", 'げ' to "ge", 'ご' to "go",
        'ざ' to "za", 'じ' to "ji", 'ず' to "zu", 'ぜ' to "ze", 'ぞ' to "zo",
        'だ' to "da", 'ぢ' to "ji", 'づ' to "zu", 'で' to "de", 'ど' to "do",
        'ば' to "ba", 'び' to "bi", 'ぶ' to "bu", 'べ' to "be", 'ぼ' to "bo",
        'ぱ' to "pa", 'ぴ' to "pi", 'ぷ' to "pu", 'ぺ' to "pe", 'ぽ' to "po",
        'ぁ' to "a", 'ぃ' to "i", 'ぅ' to "u", 'ぇ' to "e", 'ぉ' to "o",
        'ゃ' to "ya", 'ゅ' to "yu", 'ょ' to "yo", 'ゔ' to "vu",
    )

    private val RU_MAP = mapOf(
        'а' to "a", 'б' to "b", 'в' to "v", 'г' to "g", 'д' to "d", 'е' to "e", 'ё' to "yo",
        'ж' to "zh", 'з' to "z", 'и' to "i", 'й' to "y", 'к' to "k", 'л' to "l", 'м' to "m",
        'н' to "n", 'о' to "o", 'п' to "p", 'р' to "r", 'с' to "s", 'т' to "t", 'у' to "u",
        'ф' to "f", 'х' to "kh", 'ц' to "ts", 'ч' to "ch", 'ш' to "sh", 'щ' to "shch",
        'ъ' to "", 'ы' to "y", 'ь' to "", 'э' to "e", 'ю' to "yu", 'я' to "ya",
    )

    private val UK_MAP = RU_MAP + mapOf(
        'г' to "h", 'ґ' to "g", 'є' to "ye", 'и' to "y", 'і' to "i", 'ї' to "yi", 'щ' to "shch",
    )

    fun needsRomanization(text: String): Boolean = text.any { ch ->
        val c = ch.code
        (c in 0xAC00..0xD7A3) || // Hangul
            (c in 0x3040..0x30FF) || // Hiragana/Katakana
            (c in 0x0400..0x04FF) // Cyrillic
    }

    fun romanize(text: String): String {
        if (!needsRomanization(text)) return text
        val isUkrainian = text.any { it in "єіїґЄІЇҐ" }
        val cyrMap = if (isUkrainian) UK_MAP else RU_MAP

        // Normalize Katakana (0x30A1..0x30F6) -> Hiragana (0x3041..0x3096) for unified Hepburn rules
        val norm = buildString(text.length) {
            for (ch in text) {
                val code = ch.code
                if (code in 0x30A1..0x30F6) append((code - 0x60).toChar()) else append(ch)
            }
        }

        val out = StringBuilder(norm.length * 2)
        var i = 0
        while (i < norm.length) {
            val ch = norm[i]
            val code = ch.code
            when {
                // Korean Hangul syllable
                code in 0xAC00..0xD7A3 -> {
                    val s = code - 0xAC00
                    val ini = s / (21 * 28)
                    val med = (s % (21 * 28)) / 28
                    val fin = s % 28
                    out.append(KO_INITIAL[ini]).append(KO_MEDIAL[med]).append(KO_FINAL[fin])
                    i++
                }
                // Japanese small tsu gemination
                ch == 'っ' && i + 1 < norm.length -> {
                    val nextPair = if (i + 2 < norm.length) norm.substring(i + 1, i + 3) else ""
                    val nextRom = HIRAGANA_DIGRAPHS[nextPair] ?: HIRAGANA_SINGLE[norm[i + 1]]
                    if (nextRom != null && nextRom.isNotEmpty()) {
                        out.append(if (nextRom.startsWith("ch")) 't' else nextRom[0])
                    }
                    i++
                }
                // Japanese long vowel bar
                ch == 'ー' -> {
                    val last = out.lastOrNull()
                    if (last != null && last in "aeiou") out.append(last)
                    i++
                }
                // Japanese digraph
                i + 1 < norm.length && HIRAGANA_DIGRAPHS.containsKey(norm.substring(i, i + 2)) -> {
                    out.append(HIRAGANA_DIGRAPHS[norm.substring(i, i + 2)])
                    i += 2
                }
                // Japanese single kana
                HIRAGANA_SINGLE.containsKey(ch) -> {
                    out.append(HIRAGANA_SINGLE[ch])
                    i++
                }
                // Cyrillic
                code in 0x0400..0x04FF -> {
                    val lower = ch.lowercaseChar()
                    val wordInitial = i == 0 || !norm[i - 1].isLetter()
                    val mapped = if (isUkrainian && !wordInitial) {
                        when (lower) {
                            'ї' -> "i"
                            'є' -> "ie"
                            else -> cyrMap[lower]
                        }
                    } else {
                        cyrMap[lower]
                    }
                    if (mapped != null) {
                        if (ch.isUpperCase() && mapped.isNotEmpty()) {
                            out.append(mapped.replaceFirstChar { it.uppercase(Locale.ROOT) })
                        } else {
                            out.append(mapped)
                        }
                    } else {
                        out.append(ch)
                    }
                    i++
                }
                else -> {
                    out.append(ch)
                    i++
                }
            }
        }
        return out.toString()
    }
}

class LyricsTranslator(private val http: HttpClient) {
    suspend fun translateLines(lines: List<String>, targetLang: String): List<String> = withContext(Dispatchers.IO) {
        if (lines.isEmpty()) return@withContext emptyList()
        val tl = targetLang.lowercase(Locale.ROOT).take(2).ifEmpty { "en" }
        // Batch in chunks of ~30 lines joined by newline separator
        val result = MutableList(lines.size) { "" }
        var idx = 0
        while (idx < lines.size) {
            val end = minOf(lines.size, idx + 25)
            val slice = lines.subList(idx, end)
            val payload = slice.joinToString("\n")
            if (payload.isNotBlank()) {
                val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$tl&dt=t&q=${HttpClient.urlEncode(payload)}"
                val resp = runCatching { http.get(url) }.getOrNull()
                if (resp != null && resp.isSuccess) {
                    val translated = parseGoogleTranslateResponse(resp.body)
                    val split = translated.lines()
                    for (j in slice.indices) {
                        result[idx + j] = split.getOrElse(j) { "" }.trim()
                    }
                }
            }
            idx = end
        }
        result
    }

    companion object {
        fun parseGoogleTranslateResponse(jsonBody: String): String {
            val root = runCatching { Json.parseToJsonElement(jsonBody) as? JsonArray }.getOrNull() ?: return ""
            val sentences = root.firstOrNull() as? JsonArray ?: return ""
            return buildString {
                for (s in sentences) {
                    val seg = (s as? JsonArray)?.firstOrNull() as? JsonPrimitive ?: continue
                    append(seg.content)
                }
            }
        }
    }
}
