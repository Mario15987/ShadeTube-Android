package app.shadetube.android.smart

import app.shadetube.android.catalog.ActiveCatalogSource
import app.shadetube.android.catalog.CatalogRepository
import app.shadetube.android.core.AiDjCommentaryMode
import app.shadetube.android.core.AiDjProviderMode
import app.shadetube.android.core.HttpClient
import app.shadetube.android.core.SecureStore
import app.shadetube.android.db.BpmKeyDao
import app.shadetube.android.model.Track
import app.shadetube.android.soundcloud.SoundCloudParser
import app.shadetube.android.sources.MusicSourceId
import app.shadetube.android.stats.ListeningStatsRepository
import app.shadetube.android.stats.StatsWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.LocalTime
import java.util.Locale
import kotlin.math.abs

enum class DjSourceMode {
    ALL_ENABLED,
    SOUNDCLOUD_ONLY,
    PRIMARY_ONLY,
}

enum class DjBlockTheme {
    FAVORITES_ROTATION,
    FRESH_DISCOVERY,
    VIBE_SHIFT,
    THROWBACK_ERA,
    ENERGY_PEAK,
    CHILL_COOLDOWN,
    DEEP_CUTS,
    CUSTOM_REQUEST,
}

enum class DjSteerAction {
    NEXT_VIBE,
    MORE_LIKE_THIS,
    ENERGY_UP,
    ENERGY_DOWN,
    CUSTOM_PROMPT,
}

data class DjPromptSpec(
    val rawPrompt: String = "",
    val targetBpm: Int? = null,
    val instrumentalOnly: Boolean = false,
    val energyBias: Double? = null,
    val moodTags: List<String> = emptyList(),
    val eraTag: String? = null,
    val searchQueries: List<String> = emptyList(),
    val recommendedArc: SmartReorderArc = SmartReorderArc.FLOW,
)

data class DjBlock(
    val blockIndex: Int,
    val theme: DjBlockTheme,
    val title: String,
    val subtitle: String,
    val introLine: String,
    val tracks: List<Track>,
    val targetEnergy: Double = 0.55,
    val targetBpm: Int? = null,
    val instrumentalOnly: Boolean = false,
    val arc: SmartReorderArc = SmartReorderArc.FLOW,
    val sourcesUsed: Set<String> = emptySet(),
    val startTrackId: String = tracks.firstOrNull()?.id.orEmpty(),
    val createdAtMs: Long = System.currentTimeMillis(),
)

data class DjLiveState(
    val active: Boolean = false,
    val isLoadingBlock: Boolean = false,
    val isSpeaking: Boolean = false,
    val currentBlock: DjBlock? = null,
    val upcomingBlock: DjBlock? = null,
    val blockHistory: List<DjBlock> = emptyList(),
    val energyLevel: Double = 0.55,
    val activePrompt: String = "",
    val sourceMode: DjSourceMode = DjSourceMode.ALL_ENABLED,
    val activeIntroText: String? = null,
    val commentaryMode: AiDjCommentaryMode = AiDjCommentaryMode.VOICE_AND_TEXT,
    val sessionTracks: List<Track> = emptyList(),
)

data class DjSetResult(
    val title: String,
    val moodSummary: String,
    val tracks: List<Track>,
    val sourcesUsed: Set<String>,
)

/**
 * Pure JVM-testable NLP parser extracting BPM, instrumental preference, energy shifts,
 * mood tags, eras, and high-yield search queries from free-form Russian or English DJ prompts
 * (e.g., "поставь что-нибудь мрачное 125 BPM без вокала").
 */
object DjPromptParser {
    private val BPM_REGEX = Regex("""(?<!\d)(\d{2,3})\s*(?:bpm|бпм|уд\.?/мин|уд/мин)(?!\w)""", RegexOption.IGNORE_CASE)
    private val ERA_REGEX = Regex("""(?<!\d)(19[6-9]0|20[0-2]0|[6-9]0|2000|2010)(?:'?s|-?[хx]|-?е)?(?!\d)""", RegexOption.IGNORE_CASE)

    private val INSTRUMENTAL_MARKERS = listOf(
        "без вокала", "без слов", "без голоса", "инструментал", "минус",
        "no vocal", "no vocals", "without vocals", "instrumental", "beats only",
    )

    private val DARK_MARKERS = listOf("мрачн", "тёмн", "темн", "дарк", "готик", "нуар", "dark", "moody", "brooding", "gothic", "noir", "industrial")
    private val CHILL_MARKERS = listOf("спокойн", "чилл", "расслаб", "тихо", "лоуфай", "лоу-фай", "эмбиент", "сон", "вечер", "chill", "ambient", "lofi", "lo-fi", "calm", "mellow", "sleep", "downtempo")
    private val ENERGETIC_MARKERS = listOf("бодр", "энерг", "кач", "рейв", "клуб", "танц", "бег", "тренир", "драйв", "мощн", "быстр", "energetic", "upbeat", "rave", "workout", "gym", "hype", "fast", "club", "banger", "hard")
    private val MELANCHOLIC_MARKERS = listOf("грустн", "печал", "меланхол", "тоск", "дожд", "sad", "melanchol", "rainy", "emotional")
    private val FOCUS_MARKERS = listOf("фокус", "работ", "учёб", "учеб", "концентр", "кодинг", "focus", "study", "work", "coding", "deep work")
    private val CINEMATIC_MARKERS = listOf("кино", "саундтрек", "эпич", "космос", "атмосфер", "cinematic", "soundtrack", "epic", "space", "atmospheric")

    private val FILLER_WORDS = setOf(
        "поставь", "включи", "сыграй", "дай", "хочу", "сделай", "что-нибудь", "что", "нибудь",
        "какую-нибудь", "музыку", "треки", "песни", "подбери", "пожалуйста", "мне", "для",
        "play", "put", "give", "me", "some", "something", "music", "tracks", "songs", "please", "with", "without", "no",
    )

    fun parse(rawPrompt: String): DjPromptSpec {
        val trimmed = rawPrompt.trim()
        if (trimmed.isEmpty()) return DjPromptSpec()
        val lower = trimmed.lowercase(Locale.ROOT)

        val bpm = BPM_REGEX.find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(55, 210)
        val instrumental = INSTRUMENTAL_MARKERS.any { it in lower }

        val eraMatch = ERA_REGEX.find(lower)?.groupValues?.getOrNull(1)
        val eraTag = when (eraMatch) {
            "60", "1960" -> "60s"
            "70", "1970" -> "70s"
            "80", "1980" -> "80s"
            "90", "1990" -> "90s"
            "2000" -> "2000s"
            "2010" -> "2010s"
            "2020" -> "2020s"
            else -> null
        }

        val moods = mutableListOf<String>()
        var energySum = 0.0
        var energyVotes = 0
        if (DARK_MARKERS.any { it in lower }) {
            moods.add("dark")
            energySum += 0.05
            energyVotes++
        }
        if (CHILL_MARKERS.any { it in lower }) {
            moods.add("chill")
            energySum -= 0.30
            energyVotes++
        }
        if (ENERGETIC_MARKERS.any { it in lower }) {
            moods.add("energetic")
            energySum += 0.32
            energyVotes++
        }
        if (MELANCHOLIC_MARKERS.any { it in lower }) {
            moods.add("melancholic")
            energySum -= 0.18
            energyVotes++
        }
        if (FOCUS_MARKERS.any { it in lower }) {
            moods.add("focus")
            energySum -= 0.10
            energyVotes++
        }
        if (CINEMATIC_MARKERS.any { it in lower }) {
            moods.add("cinematic")
            energySum -= 0.05
            energyVotes++
        }
        if (bpm != null) {
            when {
                bpm >= 132 -> { energySum += 0.25; energyVotes++ }
                bpm in 118..131 -> { energySum += 0.10; energyVotes++ }
                bpm <= 92 -> { energySum -= 0.22; energyVotes++ }
            }
        }
        val energyBias = if (energyVotes > 0) (energySum / energyVotes).coerceIn(-0.4, 0.4) else null

        val arc = when {
            "energetic" in moods || (bpm != null && bpm >= 128) -> SmartReorderArc.PEAK
            "chill" in moods || "melancholic" in moods || (bpm != null && bpm <= 92) -> SmartReorderArc.COOLDOWN
            "focus" in moods -> SmartReorderArc.FLOW
            else -> SmartReorderArc.FLOW
        }

        val cleanedTerms = buildCleanedTerms(trimmed)
        val queries = buildSearchQueries(cleanedTerms, moods, bpm, instrumental, eraTag)

        return DjPromptSpec(
            rawPrompt = trimmed,
            targetBpm = bpm,
            instrumentalOnly = instrumental,
            energyBias = energyBias,
            moodTags = moods,
            eraTag = eraTag,
            searchQueries = queries,
            recommendedArc = arc,
        )
    }

    private fun buildCleanedTerms(raw: String): String {
        var s = BPM_REGEX.replace(raw, " ")
        for (marker in INSTRUMENTAL_MARKERS) {
            s = s.replace(marker, " ", ignoreCase = true)
        }
        return s.split(Regex("""[\s,;.!?/]+"""))
            .map { it.trim() }
            .filter { it.length >= 2 && it.lowercase(Locale.ROOT) !in FILLER_WORDS }
            .joinToString(" ")
    }

    private fun buildSearchQueries(
        cleanedTerms: String,
        moods: List<String>,
        bpm: Int?,
        instrumental: Boolean,
        eraTag: String?,
    ): List<String> {
        val out = LinkedHashSet<String>()
        val instSuffix = if (instrumental) " instrumental" else ""
        val bpmHint = if (bpm != null) " $bpm bpm" else ""

        // Translate rich Russian mood combos into strong cross-catalog search queries
        if ("dark" in moods && bpm != null && bpm in 115..135) {
            out.add("dark techno darkwave$bpmHint$instSuffix".trim())
            out.add("dark electronic$instSuffix".trim())
        } else if ("dark" in moods) {
            out.add("dark electronic darkwave$instSuffix".trim())
        }
        if ("chill" in moods) out.add("chill ambient lofi$instSuffix".trim())
        if ("energetic" in moods) out.add("high energy electronic dance$bpmHint$instSuffix".trim())
        if ("focus" in moods) out.add("deep focus electronic ambient$instSuffix".trim())
        if ("melancholic" in moods) out.add("melancholic atmospheric indie$instSuffix".trim())
        if ("cinematic" in moods) out.add("cinematic atmospheric soundtrack$instSuffix".trim())
        if (eraTag != null) out.add("$eraTag classic hits$instSuffix".trim())

        if (cleanedTerms.isNotEmpty()) {
            out.add("$cleanedTerms$instSuffix".trim())
            if (bpm != null) out.add("$cleanedTerms $bpm bpm$instSuffix".trim())
        }
        if (out.isEmpty()) {
            out.add("electronic mix$bpmHint$instSuffix".trim())
        }
        return out.take(3).toList()
    }
}

/**
 * Pure JVM-testable planner for Spotify-style AI DJ continuous thematic block rotation,
 * energy steering, BPM/instrumental scoring, harmonic Smart Reorder, and localized DJ host scripts.
 */
object AiDjBlockPlanner {

    fun nextTheme(
        history: List<DjBlockTheme>,
        hourOfDay: Int,
        energyLevel: Double,
        steerAction: DjSteerAction?,
        hasFavorites: Boolean,
        hasPrompt: Boolean,
    ): DjBlockTheme {
        if (hasPrompt || steerAction == DjSteerAction.CUSTOM_PROMPT) return DjBlockTheme.CUSTOM_REQUEST
        if (steerAction == DjSteerAction.ENERGY_UP) return DjBlockTheme.ENERGY_PEAK
        if (steerAction == DjSteerAction.ENERGY_DOWN) return DjBlockTheme.CHILL_COOLDOWN
        if (steerAction == DjSteerAction.MORE_LIKE_THIS) return DjBlockTheme.FRESH_DISCOVERY

        val last = history.lastOrNull()
        val recentTwo = history.takeLast(2).toSet()

        // First block of a fresh broadcast starts with familiar favorites (if not private & history exists)
        // or daypart-appropriate vibe
        if (history.isEmpty()) {
            return when {
                hasFavorites -> DjBlockTheme.FAVORITES_ROTATION
                hourOfDay in 22..23 || hourOfDay in 0..4 -> DjBlockTheme.CHILL_COOLDOWN
                hourOfDay in 12..20 && energyLevel >= 0.65 -> DjBlockTheme.ENERGY_PEAK
                else -> DjBlockTheme.FRESH_DISCOVERY
            }
        }

        val cycle = buildList {
            if (hasFavorites) add(DjBlockTheme.FAVORITES_ROTATION)
            add(DjBlockTheme.FRESH_DISCOVERY)
            add(DjBlockTheme.VIBE_SHIFT)
            if (energyLevel >= 0.55) add(DjBlockTheme.ENERGY_PEAK) else add(DjBlockTheme.CHILL_COOLDOWN)
            add(DjBlockTheme.DEEP_CUTS)
            add(DjBlockTheme.THROWBACK_ERA)
            if (energyLevel < 0.55) add(DjBlockTheme.ENERGY_PEAK) else add(DjBlockTheme.CHILL_COOLDOWN)
        }.distinct()

        return cycle.firstOrNull { it !in recentTwo }
            ?: cycle.firstOrNull { it != last }
            ?: DjBlockTheme.VIBE_SHIFT
    }

    fun adjustEnergy(
        currentEnergy: Double,
        steerAction: DjSteerAction?,
        promptSpec: DjPromptSpec?,
    ): Double {
        var next = currentEnergy.coerceIn(0.15, 0.95)
        when (steerAction) {
            DjSteerAction.ENERGY_UP -> next += 0.22
            DjSteerAction.ENERGY_DOWN -> next -= 0.22
            DjSteerAction.NEXT_VIBE -> next = if (next >= 0.62) next - 0.15 else next + 0.15
            else -> {}
        }
        promptSpec?.energyBias?.let { bias ->
            next = (0.55 + bias).coerceIn(0.15, 0.95)
        }
        return next.coerceIn(0.15, 0.95)
    }

    fun arcForBlock(
        theme: DjBlockTheme,
        energy: Double,
        promptSpec: DjPromptSpec?,
    ): SmartReorderArc {
        if (promptSpec != null && promptSpec.rawPrompt.isNotBlank()) return promptSpec.recommendedArc
        return when (theme) {
            DjBlockTheme.ENERGY_PEAK -> SmartReorderArc.PEAK
            DjBlockTheme.CHILL_COOLDOWN -> SmartReorderArc.COOLDOWN
            DjBlockTheme.VIBE_SHIFT -> if (energy >= 0.6) SmartReorderArc.WARMUP else SmartReorderArc.COOLDOWN
            DjBlockTheme.FAVORITES_ROTATION,
            DjBlockTheme.FRESH_DISCOVERY,
            DjBlockTheme.DEEP_CUTS,
            DjBlockTheme.THROWBACK_ERA,
            DjBlockTheme.CUSTOM_REQUEST,
            -> SmartReorderArc.FLOW
        }
    }

    fun blockTitle(
        theme: DjBlockTheme,
        isRussian: Boolean,
        prompt: String = "",
        anchorArtist: String = "",
    ): String {
        val cleanPrompt = prompt.trim()
        if (theme == DjBlockTheme.CUSTOM_REQUEST && cleanPrompt.isNotEmpty()) {
            return if (isRussian) "Запрос: $cleanPrompt" else "Request: $cleanPrompt"
        }
        return if (isRussian) {
            when (theme) {
                DjBlockTheme.FAVORITES_ROTATION -> "Твои главные хиты"
                DjBlockTheme.FRESH_DISCOVERY -> if (anchorArtist.isNotBlank()) "В духе $anchorArtist" else "Свежие открытия"
                DjBlockTheme.VIBE_SHIFT -> "Смена вайба"
                DjBlockTheme.THROWBACK_ERA -> "Назад во времени"
                DjBlockTheme.ENERGY_PEAK -> "Поднимаем энергию"
                DjBlockTheme.CHILL_COOLDOWN -> "Сбавляем темп"
                DjBlockTheme.DEEP_CUTS -> "Редкие находки"
                DjBlockTheme.CUSTOM_REQUEST -> "Особый сет"
            }
        } else {
            when (theme) {
                DjBlockTheme.FAVORITES_ROTATION -> "Heavy Rotation"
                DjBlockTheme.FRESH_DISCOVERY -> if (anchorArtist.isNotBlank()) "More Like $anchorArtist" else "Fresh Discoveries"
                DjBlockTheme.VIBE_SHIFT -> "Vibe Shift"
                DjBlockTheme.THROWBACK_ERA -> "Throwback Era"
                DjBlockTheme.ENERGY_PEAK -> "Energy Peak"
                DjBlockTheme.CHILL_COOLDOWN -> "Chill Cooldown"
                DjBlockTheme.DEEP_CUTS -> "Deep Cuts"
                DjBlockTheme.CUSTOM_REQUEST -> "Custom Request"
            }
        }
    }

    fun buildLocalIntro(
        blockIndex: Int,
        theme: DjBlockTheme,
        isRussian: Boolean,
        hourOfDay: Int,
        tracks: List<Track>,
        steerAction: DjSteerAction?,
        promptSpec: DjPromptSpec?,
        energyLevel: Double,
        privateSession: Boolean,
    ): String {
        val leadTrack = tracks.firstOrNull()
        val leadArtist = leadTrack?.artists?.firstOrNull()?.name?.takeIf { it.isNotBlank() } ?: ""
        val leadTitle = leadTrack?.name?.takeIf { it.isNotBlank() } ?: ""
        val trackPair = when {
            leadArtist.isNotEmpty() && leadTitle.isNotEmpty() -> "$leadArtist — «$leadTitle»"
            leadArtist.isNotEmpty() -> leadArtist
            else -> ""
        }

        if (isRussian) {
            val greet = when {
                blockIndex > 1 -> ""
                hourOfDay in 5..11 -> "Доброе утро! С тобой ИИ Диджей. "
                hourOfDay in 12..17 -> "Привет! В эфире ИИ Диджей. "
                hourOfDay in 18..22 -> "Добрый вечер! ИИ Диджей на связи. "
                else -> "Ночной эфир с ИИ Диджеем. "
            }
            val body = when {
                theme == DjBlockTheme.CUSTOM_REQUEST && promptSpec != null -> {
                    val details = buildList {
                        promptSpec.targetBpm?.let { add("около $it BPM") }
                        if (promptSpec.instrumentalOnly) add("без вокала")
                    }.joinToString(", ")
                    val specPart = if (details.isNotEmpty()) " ($details)" else ""
                    val open = if (trackPair.isNotEmpty()) " Открываем с $trackPair." else ""
                    "Принял запрос: «${promptSpec.rawPrompt}»$specPart. Собрал подходящий блок.$open"
                }
                steerAction == DjSteerAction.MORE_LIKE_THIS -> {
                    if (trackPair.isNotEmpty()) "Понял, держим этот курс! Ещё больше треков в похожем духе, начинаем с $trackPair."
                    else "Отличный выбор — остаёмся на этой волне и продолжаем в том же стиле."
                }
                steerAction == DjSteerAction.ENERGY_UP || theme == DjBlockTheme.ENERGY_PEAK -> {
                    val pct = (energyLevel * 100).toInt()
                    val open = if (trackPair.isNotEmpty()) " Разгоняем с $trackPair." else ""
                    "Поднимаем энергию до $pct процентов — плотнее ритм и больше драйва.$open"
                }
                steerAction == DjSteerAction.ENERGY_DOWN || theme == DjBlockTheme.CHILL_COOLDOWN -> {
                    val open = if (trackPair.isNotEmpty()) " Переходим мягко через $trackPair." else ""
                    "Сбавляем обороты — более спокойный и атмосферный блок, чтобы перевести дух.$open"
                }
                theme == DjBlockTheme.FAVORITES_ROTATION -> {
                    if (!privateSession && trackPair.isNotEmpty()) {
                        "Начнём с того, что ты любишь переслушивать. В первом блоке — $trackPair и ещё несколько проверенных хитов."
                    } else {
                        "Запускаем плотный стартовый блок — поехали!"
                    }
                }
                theme == DjBlockTheme.FRESH_DISCOVERY -> {
                    val open = if (trackPair.isNotEmpty()) " Например, $trackPair." else ""
                    "Время свежих открытий — подобрал треки, которые отлично ложатся в твой вкус.$open"
                }
                theme == DjBlockTheme.VIBE_SHIFT -> {
                    val open = if (trackPair.isNotEmpty()) " Новый вектор задаёт $trackPair." else ""
                    "Меняем атмосферу, чтобы эфир не приедался — переходим к следующему музыкальному блоку.$open"
                }
                theme == DjBlockTheme.THROWBACK_ERA -> {
                    val open = if (trackPair.isNotEmpty()) " Включаем $trackPair." else ""
                    "Короткий прыжок назад во времени — немного ностальгии и проверенного звучания.$open"
                }
                theme == DjBlockTheme.DEEP_CUTS -> {
                    val open = if (trackPair.isNotEmpty()) " Начинаем с $trackPair." else ""
                    "Копнул глубже по источникам — в этом блоке редкие и неочевидные находки.$open"
                }
                else -> "Поехали дальше — следующий блок уже готов."
            }
            return (greet + body).trim()
        } else {
            val greet = when {
                blockIndex > 1 -> ""
                hourOfDay in 5..11 -> "Good morning, I'm your AI DJ. "
                hourOfDay in 12..17 -> "Hey, your AI DJ is live. "
                hourOfDay in 18..22 -> "Good evening, tuning in with your AI DJ. "
                else -> "Late night session with your AI DJ. "
            }
            val body = when {
                theme == DjBlockTheme.CUSTOM_REQUEST && promptSpec != null -> {
                    val details = buildList {
                        promptSpec.targetBpm?.let { add("around $it BPM") }
                        if (promptSpec.instrumentalOnly) add("instrumental")
                    }.joinToString(", ")
                    val specPart = if (details.isNotEmpty()) " ($details)" else ""
                    val open = if (trackPair.isNotEmpty()) " Kicking off with $trackPair." else ""
                    "Got your request: ${promptSpec.rawPrompt}$specPart.$open"
                }
                steerAction == DjSteerAction.MORE_LIKE_THIS -> {
                    if (trackPair.isNotEmpty()) "Locking into that vibe — queuing up more tracks like this, starting with $trackPair."
                    else "Staying locked on this vibe with more tracks in the same lane."
                }
                steerAction == DjSteerAction.ENERGY_UP || theme == DjBlockTheme.ENERGY_PEAK -> {
                    val open = if (trackPair.isNotEmpty()) " Lifting off with $trackPair." else ""
                    "Turning up the energy now — faster pulse and heavier drive.$open"
                }
                steerAction == DjSteerAction.ENERGY_DOWN || theme == DjBlockTheme.CHILL_COOLDOWN -> {
                    val open = if (trackPair.isNotEmpty()) " Easing in with $trackPair." else ""
                    "Bringing the tempo down for a smoother, deeper cooldown block.$open"
                }
                theme == DjBlockTheme.FAVORITES_ROTATION -> {
                    if (!privateSession && trackPair.isNotEmpty()) {
                        "Starting with your heavy rotation — kicking things off with $trackPair."
                    } else {
                        "Launching your live mix with a curated opening set."
                    }
                }
                theme == DjBlockTheme.FRESH_DISCOVERY -> {
                    val open = if (trackPair.isNotEmpty()) " First up: $trackPair." else ""
                    "Switching into fresh discoveries picked to match your sound.$open"
                }
                theme == DjBlockTheme.VIBE_SHIFT -> {
                    val open = if (trackPair.isNotEmpty()) " Leading the shift with $trackPair." else ""
                    "Time to switch up the vibe and take the session somewhere new.$open"
                }
                theme == DjBlockTheme.THROWBACK_ERA -> {
                    val open = if (trackPair.isNotEmpty()) " Spinning $trackPair." else ""
                    "Throwing it back for a quick nostalgic block.$open"
                }
                theme == DjBlockTheme.DEEP_CUTS -> {
                    val open = if (trackPair.isNotEmpty()) " Starting with $trackPair." else ""
                    "Digging into deep cuts and hidden gems across your sources.$open"
                }
                else -> "Rolling right into the next block."
            }
            return (greet + body).trim()
        }
    }

    /**
     * Scores candidates against BPM, instrumental preference, and target energy,
     * then harmonically orders the selected block via [SmartReorderEngine].
     */
    fun curateAndOrderBlock(
        candidates: List<Track>,
        featuresById: Map<String, MusicalFeatures>,
        targetEnergy: Double,
        promptSpec: DjPromptSpec?,
        arc: SmartReorderArc,
        limit: Int,
    ): List<Track> {
        if (candidates.isEmpty()) return emptyList()
        val deduped = candidates.distinctBy { it.id }

        val targetBpm = promptSpec?.targetBpm
        val wantInstrumental = promptSpec?.instrumentalOnly == true

        val scored = deduped.mapIndexed { idx, track ->
            val feat = featuresById[track.id]
            val titleLower = "${track.name} ${track.album.name} ${track.genre}".lowercase(Locale.ROOT)
            var score = 50.0 - idx * 0.35

            if (feat != null && feat.bpm in 50.0..220.0 && targetBpm != null) {
                val d1 = abs(feat.bpm - targetBpm)
                val d2 = abs(feat.bpm * 2.0 - targetBpm)
                val d3 = abs(feat.bpm - targetBpm * 2.0)
                val bestDiff = minOf(d1, d2, d3)
                score += when {
                    bestDiff <= 5.0 -> 35.0
                    bestDiff <= 12.0 -> 22.0
                    bestDiff <= 22.0 -> 8.0
                    else -> -12.0
                }
            }
            if (feat != null && feat.energy in 0.0..1.0) {
                score += (1.0 - abs(feat.energy - targetEnergy)) * 20.0
            }
            if (wantInstrumental) {
                if ("instrumental" in titleLower || "ambient" in titleLower || "beat" in titleLower ||
                    "techno" in titleLower || "dub" in titleLower || "synth" in titleLower ||
                    "lofi" in titleLower || "lo-fi" in titleLower || "минус" in titleLower
                ) {
                    score += 18.0
                }
                if ("vocal" in titleLower || "karaoke" in titleLower || "lyrics" in titleLower || "feat." in titleLower) {
                    score -= 16.0
                }
            }
            track to score
        }

        val picked = scored.sortedByDescending { it.second }.take(limit).map { it.first }
        return if (picked.size >= 3) {
            SmartReorderEngine.reorder(picked, featuresById, arc)
        } else {
            picked
        }
    }
}

/**
 * Pure, JVM-testable helper logic preserved for compatibility + daypart/source blending.
 */
object AiDjPolicy {
    fun soundCloudGenreForHour(hourOfDay: Int): Pair<String, String> = when (hourOfDay) {
        in 5..11 -> "soundcloud:genres:ambient" to "Morning Flow"
        in 12..17 -> "soundcloud:genres:all-music" to "Afternoon Energy"
        in 18..22 -> "soundcloud:genres:electronic" to "Evening Club"
        else -> "soundcloud:genres:ambient" to "Late Night Chill"
    }

    fun resolveSourceMode(requested: DjSourceMode, soundCloudEnabled: Boolean): DjSourceMode {
        if (!soundCloudEnabled && requested == DjSourceMode.SOUNDCLOUD_ONLY) return DjSourceMode.PRIMARY_ONLY
        if (!soundCloudEnabled && requested == DjSourceMode.ALL_ENABLED) return DjSourceMode.PRIMARY_ONLY
        return requested
    }

    fun blendAndOrder(
        primaryTracks: List<Track>,
        soundCloudTracks: List<Track>,
        mode: DjSourceMode,
        limit: Int,
    ): List<Track> {
        val raw = when (mode) {
            DjSourceMode.SOUNDCLOUD_ONLY -> soundCloudTracks.take(limit)
            DjSourceMode.PRIMARY_ONLY -> primaryTracks.take(limit)
            DjSourceMode.ALL_ENABLED -> {
                val pools = listOfNotNull(
                    primaryTracks.takeIf { it.isNotEmpty() },
                    soundCloudTracks.takeIf { it.isNotEmpty() },
                )
                RadioPolicy.interleaveLists(pools, limit)
            }
        }
        return if (raw.size >= 3) {
            SmartReorderEngine.reorder(raw, emptyMap(), SmartReorderArc.FLOW)
        } else {
            raw
        }
    }
}

/**
 * Spotify-style continuous interactive AI DJ engine.
 * - Rotates diverse thematic blocks (Heavy Rotation, Fresh Discovery, Vibe Shift, Energy Peak,
 *   Chill Cooldown, Deep Cuts, Throwback Era, Custom Prompts)
 * - Understands free-form RU/EN prompts (BPM, instrumental, mood, era)
 * - Generates natural Russian & English DJ host commentary locally OR via optional Gemini / OpenAI-compatible LLM
 * - Integrates with BpmKeyDao + SmartReorderEngine + AutoMix + all enabled MusicSources
 * - Strictly enforces Blacklist, AI-Artist Filter, Skip Explicit, 30-day Snooze, Blocked Genres, and Private Session.
 */
class AiDjEngine(
    private val catalog: CatalogRepository,
    private val radioEngine: RadioEngine,
    private val statsRepo: ListeningStatsRepository,
    private val contentFilters: ContentFilterManager,
    private val bpmKeyDao: BpmKeyDao? = null,
    private val http: HttpClient? = null,
    private val secureStore: SecureStore? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun getApiKey(): String = secureStore?.getSecret(KEY_AI_DJ_API_KEY).orEmpty()

    fun saveApiKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) {
            secureStore?.removeSecret(KEY_AI_DJ_API_KEY)
        } else {
            secureStore?.putSecret(KEY_AI_DJ_API_KEY, trimmed)
        }
    }

    suspend fun testProviderConnection(
        providerMode: AiDjProviderMode,
        customModel: String = "",
        customBaseUrl: String = "",
        isRussian: Boolean = true,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (providerMode == AiDjProviderMode.LOCAL) {
            return@withContext true to if (isRussian) {
                "Локальный режим активен (без API-ключа, 0 мс задержки)"
            } else {
                "Local engine active (offline, zero latency)"
            }
        }
        val key = getApiKey()
        if (key.isBlank()) {
            return@withContext false to if (isRussian) "Укажите API-ключ и сохраните его" else "Enter and save an API key first"
        }
        val line = generateLlmIntro(
            providerMode = providerMode,
            apiKey = key,
            customModel = customModel,
            customBaseUrl = customBaseUrl,
            themeTitle = if (isRussian) "Тест эфира" else "Broadcast Check",
            tracks = emptyList(),
            prompt = if (isRussian) "короткое приветствие" else "short hello",
            isRussian = isRussian,
        )
        if (!line.isNullOrBlank()) {
            true to line
        } else {
            false to if (isRussian) "Не удалось получить ответ от провайдера" else "Provider request failed"
        }
    }

    /**
     * Builds the next thematic block in a continuous AI DJ broadcast.
     */
    suspend fun buildNextBlock(
        accountId: String,
        blockIndex: Int,
        blockHistory: List<DjBlockTheme>,
        currentTrack: Track?,
        currentQueue: List<Track>,
        excludeTrackIds: Set<String>,
        energyLevel: Double,
        steerAction: DjSteerAction? = null,
        vibePrompt: String = "",
        sourceMode: DjSourceMode = DjSourceMode.ALL_ENABLED,
        soundCloudEnabled: Boolean = true,
        privateSession: Boolean = false,
        blockLength: Int = 4,
        isRussian: Boolean = true,
        providerMode: AiDjProviderMode = AiDjProviderMode.LOCAL,
        customModel: String = "",
        customBaseUrl: String = "",
    ): DjBlock = withContext(Dispatchers.IO) {
        val safeBlockLen = blockLength.coerceIn(3, 8)
        val effectiveMode = AiDjPolicy.resolveSourceMode(sourceMode, soundCloudEnabled)
        val hour = LocalTime.now().hour
        val (scGenreUrn, _) = AiDjPolicy.soundCloudGenreForHour(hour)
        val promptSpec = DjPromptParser.parse(vibePrompt)
        val hasPrompt = promptSpec.rawPrompt.isNotEmpty()

        // Never read persistent listening history in Private Session
        val summary30 = if (!privateSession) {
            runCatching { statsRepo.computeSummary(accountId, StatsWindow.DAYS_30) }.getOrNull()
        } else null
        val recentTopArtists = summary30?.topArtists?.take(6)?.map { it.title }.orEmpty()
        val recentTopTrackTitles = summary30?.topTracks?.take(5)?.map { "${it.subtitle} ${it.title}".trim() }.orEmpty()

        val nextEnergy = AiDjBlockPlanner.adjustEnergy(energyLevel, steerAction, promptSpec.takeIf { hasPrompt })
        val theme = AiDjBlockPlanner.nextTheme(
            history = blockHistory,
            hourOfDay = hour,
            energyLevel = nextEnergy,
            steerAction = steerAction,
            hasFavorites = recentTopArtists.isNotEmpty(),
            hasPrompt = hasPrompt,
        )
        val arc = AiDjBlockPlanner.arcForBlock(theme, nextEnergy, promptSpec.takeIf { hasPrompt })

        val primaryPool = mutableListOf<Track>()
        val scPool = mutableListOf<Track>()
        val anchorTrack = currentTrack?.takeIf { it.playable }
            ?: currentQueue.firstOrNull { it.playable }
        val anchorArtist = anchorTrack?.artists?.firstOrNull()?.name.orEmpty()

        // Optional LLM query expansion for rich custom prompts
        val effectiveQueries = buildQueriesForBlock(
            theme = theme,
            promptSpec = promptSpec,
            recentTopArtists = recentTopArtists,
            recentTopTracks = recentTopTrackTitles,
            anchorArtist = anchorArtist,
            energy = nextEnergy,
            hour = hour,
        )

        val fetchLimit = (safeBlockLen * 4).coerceAtLeast(16)

        // 1. Primary sources (Spotify / YouTube Music / Regular YouTube / Local)
        if (effectiveMode != DjSourceMode.SOUNDCLOUD_ONLY) {
            if (steerAction == DjSteerAction.MORE_LIKE_THIS && anchorTrack != null) {
                val radioRes = runCatching {
                    radioEngine.buildRadio(
                        seed = PlaybackRadioSeed(PlaybackRadioSeedKind.TRACK, anchorTrack.id, anchorTrack.name, seedTrack = anchorTrack),
                        accountId = accountId,
                        excludeIds = excludeTrackIds,
                        privateSession = privateSession,
                        limit = fetchLimit,
                    )
                }.getOrNull()
                if (radioRes != null) primaryPool.addAll(radioRes.tracks)
            }

            for (q in effectiveQueries.take(2)) {
                if (primaryPool.size >= fetchLimit) break
                val (_, sr) = runCatching { catalog.search(q) }.getOrNull() ?: (null to null)
                primaryPool.addAll(sr?.tracks.orEmpty().take(10))
            }

            if (theme in setOf(DjBlockTheme.FAVORITES_ROTATION, DjBlockTheme.FRESH_DISCOVERY) && anchorTrack != null && primaryPool.size < fetchLimit) {
                val radioRes = runCatching {
                    radioEngine.buildRadio(
                        seed = PlaybackRadioSeed(PlaybackRadioSeedKind.TRACK, anchorTrack.id, anchorTrack.name, seedTrack = anchorTrack),
                        accountId = accountId,
                        excludeIds = excludeTrackIds,
                        privateSession = privateSession,
                        limit = 14,
                    )
                }.getOrNull()
                if (radioRes != null) primaryPool.addAll(radioRes.tracks)
            }

            // Pull from Regular YouTube if enabled and pool needs diversity (especially Deep Cuts / Custom)
            if (primaryPool.size < fetchLimit && catalog.isSourceEnabled(MusicSourceId.YOUTUBE)) {
                val ytQuery = effectiveQueries.firstOrNull().orEmpty()
                if (ytQuery.isNotEmpty()) {
                    val (_, ytSr) = runCatching {
                        catalog.search(ytQuery, sourceOverride = ActiveCatalogSource.YOUTUBE)
                    }.getOrNull() ?: (null to null)
                    primaryPool.addAll(ytSr?.tracks.orEmpty().take(8))
                }
            }

            // Pull from Local Files if enabled
            if (catalog.isSourceEnabled(MusicSourceId.LOCAL)) {
                val locQuery = effectiveQueries.firstOrNull().orEmpty().ifEmpty { recentTopArtists.firstOrNull().orEmpty() }
                if (locQuery.isNotEmpty()) {
                    val (_, locSr) = runCatching {
                        catalog.search(locQuery, sourceOverride = ActiveCatalogSource.LOCAL)
                    }.getOrNull() ?: (null to null)
                    primaryPool.addAll(locSr?.tracks.orEmpty().take(5))
                }
            }
        }

        // 2. SoundCloud pool
        if (effectiveMode != DjSourceMode.PRIMARY_ONLY && soundCloudEnabled) {
            if (anchorTrack != null && SoundCloudParser.isTrackId(anchorTrack.id) &&
                (steerAction == DjSteerAction.MORE_LIKE_THIS || theme == DjBlockTheme.FRESH_DISCOVERY)
            ) {
                val rel = runCatching { catalog.soundCloud.relatedTracks(anchorTrack.id, limit = 16) }.getOrDefault(emptyList())
                scPool.addAll(rel)
            }
            for (q in effectiveQueries.take(2)) {
                if (scPool.size >= fetchLimit) break
                val found = runCatching { catalog.soundCloud.searchTracks(q, limit = 12) }.getOrDefault(emptyList())
                scPool.addAll(found)
            }
            if (scPool.size < safeBlockLen * 2 && !hasPrompt) {
                val genreForTheme = when (theme) {
                    DjBlockTheme.ENERGY_PEAK -> "soundcloud:genres:electronic"
                    DjBlockTheme.CHILL_COOLDOWN -> "soundcloud:genres:ambient"
                    DjBlockTheme.DEEP_CUTS -> "soundcloud:genres:indie"
                    else -> scGenreUrn
                }
                val charts = runCatching { catalog.soundCloud.fetchCharts(genreForTheme, limit = 14) }.getOrDefault(emptyList())
                scPool.addAll(charts)
            }
        }

        // Enforce ContentFilterManager (Blacklist, AI-Artist Filter, Skip Explicit, 30-day Snooze, Blocked Genres)
        val filteredPrimary = contentFilters.filterTracksForRecommendations(accountId, primaryPool, excludeTrackIds)
        val filteredSc = contentFilters.filterTracksForRecommendations(accountId, scPool, excludeTrackIds)
        val blended = AiDjPolicy.blendAndOrder(filteredPrimary, filteredSc, effectiveMode, fetchLimit)

        // Load cached BPM/Key/Energy features from Room for harmonic Smart Reorder + BPM/energy curation
        val featureMap = loadMusicalFeatures()
        val curated = AiDjBlockPlanner.curateAndOrderBlock(
            candidates = blended,
            featuresById = featureMap,
            targetEnergy = nextEnergy,
            promptSpec = promptSpec.takeIf { hasPrompt },
            arc = arc,
            limit = safeBlockLen,
        )

        val finalTracks = contentFilters.filterTracksForRecommendations(accountId, curated, excludeTrackIds).take(safeBlockLen)
        val sources = finalTracks.map { it.effectiveSource.lowercase(Locale.ROOT) }.toSet()
        val title = AiDjBlockPlanner.blockTitle(
            theme = theme,
            isRussian = isRussian,
            prompt = promptSpec.rawPrompt,
            anchorArtist = if (steerAction == DjSteerAction.MORE_LIKE_THIS) anchorArtist else "",
        )

        val subtitle = buildList {
            promptSpec.targetBpm?.let { add("~${it} BPM") }
            if (promptSpec.instrumentalOnly) add(if (isRussian) "Без вокала" else "Instrumental")
            add(arc.name)
            if (sources.isNotEmpty()) add(sources.joinToString(" + ") { it.uppercase(Locale.ROOT) })
            if (privateSession) add(if (isRussian) "Приватно" else "Private")
        }.joinToString(" • ")

        // Generate DJ host intro (optional LLM if configured, always falling back smoothly to local host)
        val apiKey = getApiKey()
        val llmIntro = if (providerMode != AiDjProviderMode.LOCAL && apiKey.isNotBlank() && finalTracks.isNotEmpty()) {
            generateLlmIntro(
                providerMode = providerMode,
                apiKey = apiKey,
                customModel = customModel,
                customBaseUrl = customBaseUrl,
                themeTitle = title,
                tracks = finalTracks,
                prompt = promptSpec.rawPrompt,
                isRussian = isRussian,
            )
        } else null

        val introLine = llmIntro?.takeIf { it.isNotBlank() } ?: AiDjBlockPlanner.buildLocalIntro(
            blockIndex = blockIndex,
            theme = theme,
            isRussian = isRussian,
            hourOfDay = hour,
            tracks = finalTracks,
            steerAction = steerAction,
            promptSpec = promptSpec.takeIf { hasPrompt },
            energyLevel = nextEnergy,
            privateSession = privateSession,
        )

        DjBlock(
            blockIndex = blockIndex,
            theme = theme,
            title = title,
            subtitle = subtitle,
            introLine = introLine,
            tracks = finalTracks,
            targetEnergy = nextEnergy,
            targetBpm = promptSpec.targetBpm,
            instrumentalOnly = promptSpec.instrumentalOnly,
            arc = arc,
            sourcesUsed = sources,
            startTrackId = finalTracks.firstOrNull()?.id.orEmpty(),
        )
    }

    /**
     * Backwards-compatible single-shot set builder.
     */
    suspend fun buildDjSet(
        accountId: String,
        currentQueue: List<Track>,
        vibePrompt: String = "",
        sourceMode: DjSourceMode = DjSourceMode.ALL_ENABLED,
        soundCloudEnabled: Boolean = true,
        privateSession: Boolean = false,
        limit: Int = 30,
    ): DjSetResult {
        val block = buildNextBlock(
            accountId = accountId,
            blockIndex = 1,
            blockHistory = emptyList(),
            currentTrack = currentQueue.firstOrNull(),
            currentQueue = currentQueue,
            excludeTrackIds = emptySet(),
            energyLevel = 0.55,
            vibePrompt = vibePrompt,
            sourceMode = sourceMode,
            soundCloudEnabled = soundCloudEnabled,
            privateSession = privateSession,
            blockLength = limit.coerceIn(3, 8),
        )
        return DjSetResult(
            title = "AI DJ • ${block.title}",
            moodSummary = block.subtitle,
            tracks = block.tracks,
            sourcesUsed = block.sourcesUsed,
        )
    }

    private fun buildQueriesForBlock(
        theme: DjBlockTheme,
        promptSpec: DjPromptSpec,
        recentTopArtists: List<String>,
        recentTopTracks: List<String>,
        anchorArtist: String,
        energy: Double,
        hour: Int,
    ): List<String> {
        if (promptSpec.searchQueries.isNotEmpty()) return promptSpec.searchQueries
        return when (theme) {
            DjBlockTheme.FAVORITES_ROTATION -> {
                (recentTopArtists.shuffled().take(2) + recentTopTracks.take(1)).ifEmpty {
                    listOf(anchorArtist.ifBlank { "indie electronic mix" })
                }
            }
            DjBlockTheme.FRESH_DISCOVERY -> {
                val base = anchorArtist.ifBlank { recentTopArtists.firstOrNull().orEmpty() }
                if (base.isNotBlank()) listOf("$base similar artists", "$base type beat mix")
                else listOf("new indie electronic releases", "fresh alternative discoveries")
            }
            DjBlockTheme.VIBE_SHIFT -> when (hour) {
                in 5..11 -> listOf("indie morning groove", "warm soul electronic")
                in 12..17 -> listOf("nu disco synth funk", "alternative indie groove")
                in 18..22 -> listOf("melodic house progressive", "synthwave night drive")
                else -> listOf("deep dub techno", "midnight ambient chillstep")
            }
            DjBlockTheme.THROWBACK_ERA -> listOf("2000s alternative classics", "90s trip hop electronic classics")
            DjBlockTheme.ENERGY_PEAK -> {
                if (energy >= 0.8) listOf("high energy drum and bass workout", "peak time techno club")
                else listOf("upbeat electronic house energy", "energetic indie rock dance")
            }
            DjBlockTheme.CHILL_COOLDOWN -> listOf("ambient chillout downtempo", "late night lofi atmospheric")
            DjBlockTheme.DEEP_CUTS -> {
                val a = recentTopArtists.lastOrNull().orEmpty()
                if (a.isNotBlank()) listOf("$a underground remix", "underground electronic deep cuts")
                else listOf("underground electronic deep cuts", "indie deep cuts")
            }
            DjBlockTheme.CUSTOM_REQUEST -> listOf("curated music mix")
        }
    }

    private suspend fun loadMusicalFeatures(): Map<String, MusicalFeatures> {
        val dao = bpmKeyDao ?: return emptyMap()
        return runCatching {
            dao.getAll().associate { e ->
                e.trackId to MusicalFeatures(
                    trackId = e.trackId,
                    bpm = e.bpm,
                    keyIndex = e.musicalKey,
                    energy = if (e.energy in 0.0..1.0) e.energy else 0.5,
                )
            }
        }.getOrDefault(emptyMap())
    }

    private suspend fun generateLlmIntro(
        providerMode: AiDjProviderMode,
        apiKey: String,
        customModel: String,
        customBaseUrl: String,
        themeTitle: String,
        tracks: List<Track>,
        prompt: String,
        isRussian: Boolean,
    ): String? {
        val client = http ?: return null
        val trackList = tracks.take(3).joinToString(", ") { "${it.artistLine} - ${it.name}" }
        val langInstr = if (isRussian) {
            "Ответь на естественном русском языке как живой музыкальный радио-диджей (как Spotify DJ): максимум 2 коротких предложения, без хэштегов, без эмодзи, без кавычек вокруг ответа."
        } else {
            "Reply in natural spoken English like a music radio DJ (like Spotify DJ): max 2 short sentences, no hashtags, no emojis, no surrounding quotes."
        }
        val userText = buildString {
            append("Block: $themeTitle. ")
            if (prompt.isNotBlank()) append("Listener request: $prompt. ")
            if (trackList.isNotBlank()) append("Upcoming tracks: $trackList. ")
            append("Write a punchy spoken intro.")
        }

        return runCatching {
            when (providerMode) {
                AiDjProviderMode.GEMINI -> {
                    val model = customModel.ifBlank { DEFAULT_GEMINI_MODEL }
                    val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${HttpClient.urlEncode(apiKey)}"
                    val body = buildJsonObject {
                        put(
                            "contents",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put(
                                            "parts",
                                            buildJsonArray {
                                                add(buildJsonObject { put("text", "$langInstr\n\n$userText") })
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    }
                    val resp = withTimeoutOrNull(LLM_TIMEOUT_MS) {
                        client.postJson(url, body.toString())
                    } ?: return@runCatching null
                    if (!resp.isSuccess) return@runCatching null
                    val root = json.parseToJsonElement(resp.body).jsonObject
                    val cand = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
                    val content = cand?.get("content") as? JsonObject
                    val parts = content?.get("parts") as? JsonArray
                    val text = (parts?.firstOrNull() as? JsonObject)?.get("text") as? JsonPrimitive
                    text?.content?.trim()?.take(280)
                }
                AiDjProviderMode.OPENAI_COMPAT -> {
                    val base = customBaseUrl.trimEnd('/').ifBlank { DEFAULT_OPENAI_BASE_URL }
                    val model = customModel.ifBlank { DEFAULT_OPENAI_MODEL }
                    val url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
                    val body = buildJsonObject {
                        put("model", model)
                        put("max_tokens", 110)
                        put("temperature", 0.8)
                        put(
                            "messages",
                            buildJsonArray {
                                add(buildJsonObject { put("role", "system"); put("content", langInstr) })
                                add(buildJsonObject { put("role", "user"); put("content", userText) })
                            },
                        )
                    }
                    val resp = withTimeoutOrNull(LLM_TIMEOUT_MS) {
                        client.postJson(
                            url = url,
                            jsonBody = body.toString(),
                            headers = mapOf("Authorization" to "Bearer $apiKey"),
                        )
                    } ?: return@runCatching null
                    if (!resp.isSuccess) return@runCatching null
                    val root = json.parseToJsonElement(resp.body).jsonObject
                    val choices = root["choices"] as? JsonArray
                    val msg = (choices?.firstOrNull() as? JsonObject)?.get("message") as? JsonObject
                    val content = msg?.get("content") as? JsonPrimitive
                    content?.content?.trim()?.take(280)
                }
                AiDjProviderMode.LOCAL -> null
            }
        }.getOrNull()
    }

    companion object {
        private const val KEY_AI_DJ_API_KEY = "ai_dj_api_key"
        private const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        private const val DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/v1"
        private const val DEFAULT_OPENAI_MODEL = "gpt-4o-mini"
        private const val LLM_TIMEOUT_MS = 6_500L
    }
}
