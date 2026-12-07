package app.shadetube.android.youtube

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

data class TrackQuery(
    val title: String,
    val artists: List<String>,
    val durationMs: Int? = null,
    val album: String = "",
)

data class TrackCandidate(
    val video: VideoSearchItem,
    val score: Double,
    val reasons: List<String>,
)

data class TrackMatchResult(
    val best: TrackCandidate,
    val alternatives: List<TrackCandidate>,
)

class TrackMatcher(private val innerTube: InnerTubeClient? = null) {

    fun rank(query: TrackQuery, results: List<VideoSearchItem>): List<TrackCandidate> {
        val core = coreTitle(query.title)
        val coreTokens = tokens(core)
        val fullQueryText = normalize("${query.title} ${query.album}")
        val primaryArtist = query.artists.firstOrNull().orEmpty()
        val primaryArtistTokens = tokens(primaryArtist)
        val primaryArtistCompact = compact(primaryArtist)
        val askedLanguages = SONG_LANGUAGES.filter { containsPhrase(fullQueryText, it) }

        val candidates = mutableListOf<TrackCandidate>()
        val seen = HashSet<String>()

        var index = 0
        for (video in results) {
            if (!seen.add(video.videoId)) continue
            var score = 0.0
            val reasons = mutableListOf<String>()
            fun note(reason: String, delta: Double) {
                score += delta
                reasons.add("$reason (${"%+.0f".format(Locale.US, delta)})")
            }

            val titleText = normalize(video.title)
            val channelText = normalize(video.channelTitle)
            val titleAndChannel = "$titleText $channelText"

            if (coreTokens.isNotEmpty()) {
                val matched = coreTokens.count { containsPhrase(titleText, it) }
                val ratio = matched.toDouble() / coreTokens.size.toDouble()
                note("title ${(ratio * 100).toInt()}%", 30.0 * ratio)
                if (ratio < 0.5) note("title mismatch", -40.0)
            }

            var artistMatched = false
            if (primaryArtistTokens.isNotEmpty()) {
                val matched = primaryArtistTokens.count { containsPhrase(titleAndChannel, it) }
                var ratio = matched.toDouble() / primaryArtistTokens.size.toDouble()
                if (primaryArtistCompact.isNotEmpty() && compact(video.channelTitle).contains(primaryArtistCompact)) {
                    ratio = 1.0
                }
                artistMatched = ratio >= 0.99
                note("artist ${(ratio * 100).toInt()}%", 25.0 * ratio)
            }

            var featured = 0.0
            for (i in 1 until query.artists.size) {
                if (featured >= 6.0) break
                val artist = normalize(query.artists[i])
                if (artist.isNotEmpty() && containsPhrase(titleAndChannel, artist)) {
                    featured += 3.0
                }
            }
            if (featured > 0.0) note("featured artists", featured)

            val durSec = video.durationSec
            val queryDurMs = query.durationMs
            if (durSec == null) {
                note("no duration (live stream)", -40.0)
            } else if (queryDurMs != null && queryDurMs > 0) {
                val diff = abs(durSec.toDouble() - queryDurMs / 1000.0)
                val durFactor = when {
                    diff <= 3.0 -> 1.0
                    diff <= 10.0 -> 1.0 - (diff - 3.0) / 14.0
                    diff <= 30.0 -> 0.5 * (30.0 - diff) / 20.0
                    else -> 0.0
                }
                note("duration diff ${diff.toInt()}s", 30.0 * durFactor)
                if (diff > 30.0) note("duration far off", -25.0)
            } else {
                note("duration unknown", 15.0)
            }

            val channelLower = video.channelTitle.lowercase(Locale.ROOT)
            when {
                artistMatched && channelLower.endsWith(" - topic") -> note("official Topic channel", 12.0)
                artistMatched && channelLower.contains("vevo") -> note("VEVO channel", 6.0)
                artistMatched && primaryArtistCompact.isNotEmpty() && compact(video.channelTitle) == primaryArtistCompact ->
                    note("artist's own channel", 8.0)
            }

            if (containsPhrase(titleText, "official audio")) note("official audio", 8.0)
            else if (containsPhrase(titleText, "audio")) note("audio", 3.0)
            if (containsPhrase(titleText, "official video") || containsPhrase(titleText, "official music video")) {
                note("official video", 3.0)
            }
            if (containsPhrase(titleText, "lyrics") || containsPhrase(titleText, "lyric video")) {
                note("lyrics", 2.0)
            }

            var unwanted = 0
            for (phrase in UNWANTED_PHRASES) {
                if (containsPhrase(titleText, phrase) && !containsPhrase(fullQueryText, phrase)) {
                    note("unwanted '$phrase'", if (unwanted == 0) -25.0 else -10.0)
                    unwanted++
                }
            }

            if (askedLanguages.isNotEmpty()) {
                val asked = askedLanguages.any { containsPhrase(titleAndChannel, it) }
                if (asked) {
                    note("language asked for", 5.0)
                } else {
                    for (lang in SONG_LANGUAGES) {
                        if (containsPhrase(titleAndChannel, lang)) {
                            note("other language '$lang'", -25.0)
                            break
                        }
                    }
                }
            }

            val rankBonus = max(0.0, 4.0 - 0.5 * index)
            if (rankBonus > 0.0) note("search rank #${index + 1}", rankBonus)

            index++
            candidates.add(TrackCandidate(video, score, reasons))
        }

        candidates.sortByDescending { it.score }
        return candidates
    }

    suspend fun find(
        query: TrackQuery,
        maxSearchResults: Int = 15,
        minimumScore: Double = 40.0,
    ): TrackMatchResult? {
        val client = innerTube ?: error("InnerTubeClient required for find()")
        val results = client.searchVideos(buildQuery(query), maxSearchResults).toMutableList()
        var ranked = rank(query, results)

        if (ranked.isEmpty() || ranked.first().score < minimumScore) {
            val altQuery = buildString {
                append(coreTitle(query.title))
                for (artist in query.artists) {
                    append(' ').append(artist)
                }
                append(" audio")
            }
            results.addAll(client.searchVideos(altQuery, maxSearchResults))
            ranked = rank(query, results)
        }

        if (ranked.isEmpty() || ranked.first().score < minimumScore) return null
        return TrackMatchResult(best = ranked.first(), alternatives = ranked.drop(1))
    }

    companion object {
        private val UNWANTED_PHRASES = listOf(
            "live", "live at", "concert", "cover", "remix", "karaoke", "instrumental", "sped up", "speed up",
            "slowed", "reverb", "8d", "8d audio", "nightcore", "acoustic", "reaction", "tutorial", "lesson",
            "1 hour", "10 hours", "1 saat", "loop", "bass boosted", "extended", "mashup", "piano version",
            "drum cover", "guitar cover", "parody", "teaser", "trailer", "behind the scenes", "fan made",
            "shorts", "edit audio", "mix", "megamix", "medley",
        )

        private val SONG_LANGUAGES = listOf(
            "hindi", "tamil", "telugu", "malayalam", "kannada", "bengali", "marathi", "punjabi",
            "gujarati", "bhojpuri", "odia",
        )

        fun buildQuery(query: TrackQuery): String {
            val title = coreTitle(query.title)
            val firstArtist = query.artists.firstOrNull()?.trim().orEmpty()
            return if (firstArtist.isEmpty()) title else "$firstArtist - $title"
        }

        fun coreTitle(title: String): String {
            val sb = StringBuilder(title.length)
            var depth = 0
            for (c in title) {
                when (c) {
                    '(', '[' -> depth++
                    ')', ']' -> if (depth > 0) depth--
                    else -> if (depth == 0) sb.append(c)
                }
            }
            var out = sb.toString()
            val dash = out.indexOf(" - ")
            if (dash > 0) out = out.substring(0, dash)
            val lower = out.lowercase(Locale.ROOT)
            for (marker in listOf(" feat. ", " feat ", " ft. ", " ft ", " featuring ")) {
                val pos = lower.indexOf(marker)
                if (pos >= 0) {
                    out = out.substring(0, pos)
                    break
                }
            }
            val trimmed = out.trim()
            return trimmed.ifEmpty { title.trim() }
        }

        fun normalize(text: String): String {
            if (text.isEmpty()) return ""
            val prepared = buildString(text.length) {
                for (c in text) {
                    append(if (c == '\u2122' || c == '\u2120') ' ' else c)
                }
            }
            val decomposed = Normalizer.normalize(prepared, Normalizer.Form.NFKD)
            val bare = StringBuilder(decomposed.length)
            for (c in decomposed) {
                if (isDiacritic(c)) continue
                val spelled = spelledOut(c)
                if (spelled != null) bare.append(spelled) else bare.append(c)
            }
            val lowered = bare.toString().lowercase(Locale.ROOT)
            val composed = Normalizer.normalize(lowered, Normalizer.Form.NFC)
            val out = StringBuilder(composed.length)
            var space = true
            for (c in composed) {
                if (Character.isLetterOrDigit(c)) {
                    out.append(c)
                    space = false
                } else if (!space) {
                    out.append(' ')
                    space = true
                }
            }
            if (out.isNotEmpty() && out.last() == ' ') {
                out.deleteCharAt(out.length - 1)
            }
            return out.toString()
        }

        private fun spelledOut(c: Char): String? = when (c) {
            '\u0130', '\u0131' -> "i"
            '\u00DF', '\u1E9E' -> "ss"
            '\u00C6', '\u00E6' -> "ae"
            '\u0152', '\u0153' -> "oe"
            '\u00D8', '\u00F8' -> "o"
            '\u0110', '\u0111', '\u00D0', '\u00F0' -> "d"
            '\u0141', '\u0142' -> "l"
            '\u00DE', '\u00FE' -> "th"
            '\u0126', '\u0127' -> "h"
            '\u0166', '\u0167' -> "t"
            '\u03C2' -> "\u03C3"
            else -> null
        }

        private fun isDiacritic(c: Char): Boolean {
            val code = c.code
            return (code in 0x0300..0x036F) ||
                (code in 0x1AB0..0x1AFF) ||
                (code in 0x1DC0..0x1DFF) ||
                (code in 0x20D0..0x20FF) ||
                (code in 0xFE20..0xFE2F)
        }

        private fun tokens(s: String): List<String> =
            normalize(s).split(' ').filter { it.isNotEmpty() }

        private fun compact(s: String): String =
            normalize(s).replace(" ", "")

        private fun containsPhrase(text: String, phrase: String): Boolean =
            " $text ".contains(" $phrase ")
    }
}
