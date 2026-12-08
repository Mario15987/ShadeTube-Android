package app.shadetube.android.smart

import android.content.Context
import app.shadetube.android.core.HttpClient
import app.shadetube.android.db.BlacklistEntity
import app.shadetube.android.db.FilterDao
import app.shadetube.android.db.RuleListDao
import app.shadetube.android.db.RuleListEntity
import app.shadetube.android.db.SnoozeEntity
import app.shadetube.android.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

@Serializable
enum class RuleField {
    TITLE, ARTIST, ALBUM, GENRE, YEAR, DURATION_SEC, BPM, KEY, CAMELOT, ENERGY,
    EXPLICIT, PLAY_COUNT, LAST_PLAYED_DAYS, ADDED_DAYS, LIKED, DOWNLOADED, LOCAL, SOURCE, POPULARITY, TRACK_NUMBER,
}

@Serializable
enum class RuleOp {
    EQUALS, NOT_EQUALS, CONTAINS, NOT_CONTAINS, STARTS_WITH, ENDS_WITH,
    GT, GTE, LT, LTE, BETWEEN, IS_TRUE, IS_FALSE, IN_LAST_DAYS, NOT_IN_LAST_DAYS,
    CAMELOT_COMPATIBLE, REGEX, IS_EMPTY, NOT_EMPTY, IN_LIST, NOT_IN_LIST, BPM_HALF_OR_DOUBLE,
}

@Serializable
enum class RuleSortKey {
    ADDED_DESC, ADDED_ASC, TITLE_ASC, TITLE_DESC, ARTIST_ASC, ALBUM_ASC,
    PLAYS_DESC, PLAYS_ASC, BPM_ASC, BPM_DESC, ENERGY_ASC, ENERGY_DESC,
    YEAR_DESC, RANDOM, FLOW,
}

@Serializable
enum class RuleSource { LIKED, LIBRARY, LOCAL, DOWNLOADS, HISTORY, ALL }

@Serializable
data class RuleClause(
    val field: RuleField,
    val op: RuleOp,
    val value: String = "",
    val value2: String = "",
)

@Serializable
data class RuleGroup(
    val matchAll: Boolean = true, // true = AND, false = OR
    val clauses: List<RuleClause> = emptyList(),
)

@Serializable
data class RuleListDefinition(
    val id: String,
    val name: String,
    val source: RuleSource = RuleSource.ALL,
    val matchAllGroups: Boolean = true,
    val groups: List<RuleGroup> = emptyList(),
    val sortKey: RuleSortKey = RuleSortKey.ADDED_DESC,
    val limit: Int = 200,
)

data class TrackEvalContext(
    val track: Track,
    val genre: String = "",
    val year: Int = 0,
    val bpm: Double = 0.0,
    val keyIndex: Int = -1,
    val energy: Double = 0.5,
    val playCount: Int = 0,
    val lastPlayedDaysAgo: Int = 9999,
    val addedDaysAgo: Int = 0,
    val liked: Boolean = false,
    val downloaded: Boolean = false,
    val local: Boolean = false,
    val source: String = "spotify",
    val popularity: Int = 50,
)

/**
 * Full 2-level All/Any Rule-Based Smart Lists evaluator supporting 20 fields, 22 operators,
 * 15 sort keys (including harmonic `FLOW` via SmartReorderEngine), and 6 sources.
 */
object RuleListEvaluator {

    fun evaluate(def: RuleListDefinition, pool: List<TrackEvalContext>): List<Track> {
        val matched = pool.filter { ctx -> matchesDefinition(def, ctx) }
        val sorted: List<TrackEvalContext> = when (def.sortKey) {
            RuleSortKey.ADDED_DESC -> matched.sortedBy { it.addedDaysAgo }
            RuleSortKey.ADDED_ASC -> matched.sortedByDescending { it.addedDaysAgo }
            RuleSortKey.TITLE_ASC -> matched.sortedBy { it.track.name.lowercase(Locale.ROOT) }
            RuleSortKey.TITLE_DESC -> matched.sortedByDescending { it.track.name.lowercase(Locale.ROOT) }
            RuleSortKey.ARTIST_ASC -> matched.sortedBy { it.track.artistLine.lowercase(Locale.ROOT) }
            RuleSortKey.ALBUM_ASC -> matched.sortedBy { it.track.album.name.lowercase(Locale.ROOT) }
            RuleSortKey.PLAYS_DESC -> matched.sortedByDescending { it.playCount }
            RuleSortKey.PLAYS_ASC -> matched.sortedBy { it.playCount }
            RuleSortKey.BPM_ASC -> matched.sortedBy { it.bpm }
            RuleSortKey.BPM_DESC -> matched.sortedByDescending { it.bpm }
            RuleSortKey.ENERGY_ASC -> matched.sortedBy { it.energy }
            RuleSortKey.ENERGY_DESC -> matched.sortedByDescending { it.energy }
            RuleSortKey.YEAR_DESC -> matched.sortedByDescending { it.year }
            RuleSortKey.RANDOM -> matched.shuffled()
            RuleSortKey.FLOW -> {
                val feats = matched.associate {
                    it.track.id to MusicalFeatures(it.track.id, it.bpm, it.keyIndex, it.energy)
                }
                val reorderedIds = SmartReorderEngine.reorder(matched.map { it.track }, feats, SmartReorderArc.FLOW)
                    .map { it.id }
                val byId = matched.associateBy { it.track.id }
                reorderedIds.mapNotNull { byId[it] }
            }
        }
        return sorted.take(def.limit.coerceIn(1, 2000)).map { it.track }
    }

    fun matchesDefinition(def: RuleListDefinition, ctx: TrackEvalContext): Boolean {
        if (def.groups.isEmpty()) return true
        return if (def.matchAllGroups) {
            def.groups.all { matchesGroup(it, ctx) }
        } else {
            def.groups.any { matchesGroup(it, ctx) }
        }
    }

    private fun matchesGroup(group: RuleGroup, ctx: TrackEvalContext): Boolean {
        if (group.clauses.isEmpty()) return true
        return if (group.matchAll) {
            group.clauses.all { matchesClause(it, ctx) }
        } else {
            group.clauses.any { matchesClause(it, ctx) }
        }
    }

    private fun matchesClause(c: RuleClause, ctx: TrackEvalContext): Boolean {
        val strVal: String
        val numVal: Double?
        val boolVal: Boolean?

        when (c.field) {
            RuleField.TITLE -> { strVal = ctx.track.name; numVal = null; boolVal = null }
            RuleField.ARTIST -> { strVal = ctx.track.artistLine; numVal = null; boolVal = null }
            RuleField.ALBUM -> { strVal = ctx.track.album.name; numVal = null; boolVal = null }
            RuleField.GENRE -> { strVal = ctx.genre; numVal = null; boolVal = null }
            RuleField.YEAR -> { strVal = ctx.year.toString(); numVal = ctx.year.toDouble(); boolVal = null }
            RuleField.DURATION_SEC -> { val s = ctx.track.durationMs / 1000.0; strVal = s.toString(); numVal = s; boolVal = null }
            RuleField.BPM -> { strVal = ctx.bpm.toString(); numVal = ctx.bpm; boolVal = null }
            RuleField.KEY -> { strVal = CamelotWheel.toKeyName(ctx.keyIndex); numVal = ctx.keyIndex.toDouble(); boolVal = null }
            RuleField.CAMELOT -> { strVal = CamelotWheel.toCamelot(ctx.keyIndex); numVal = null; boolVal = null }
            RuleField.ENERGY -> { strVal = ctx.energy.toString(); numVal = ctx.energy; boolVal = null }
            RuleField.EXPLICIT -> { strVal = ctx.track.explicit.toString(); numVal = null; boolVal = ctx.track.explicit }
            RuleField.PLAY_COUNT -> { strVal = ctx.playCount.toString(); numVal = ctx.playCount.toDouble(); boolVal = null }
            RuleField.LAST_PLAYED_DAYS -> { strVal = ctx.lastPlayedDaysAgo.toString(); numVal = ctx.lastPlayedDaysAgo.toDouble(); boolVal = null }
            RuleField.ADDED_DAYS -> { strVal = ctx.addedDaysAgo.toString(); numVal = ctx.addedDaysAgo.toDouble(); boolVal = null }
            RuleField.LIKED -> { strVal = ctx.liked.toString(); numVal = null; boolVal = ctx.liked }
            RuleField.DOWNLOADED -> { strVal = ctx.downloaded.toString(); numVal = null; boolVal = ctx.downloaded }
            RuleField.LOCAL -> { strVal = ctx.local.toString(); numVal = null; boolVal = ctx.local }
            RuleField.SOURCE -> { strVal = ctx.source; numVal = null; boolVal = null }
            RuleField.POPULARITY -> { strVal = ctx.popularity.toString(); numVal = ctx.popularity.toDouble(); boolVal = null }
            RuleField.TRACK_NUMBER -> { strVal = ctx.track.trackNumber.toString(); numVal = ctx.track.trackNumber.toDouble(); boolVal = null }
        }

        val v1 = c.value.trim()
        val v2 = c.value2.trim()
        val n1 = v1.toDoubleOrNull()
        val n2 = v2.toDoubleOrNull()

        return when (c.op) {
            RuleOp.EQUALS -> if (numVal != null && n1 != null) kotlin.math.abs(numVal - n1) < 1e-3 else strVal.equals(v1, ignoreCase = true)
            RuleOp.NOT_EQUALS -> if (numVal != null && n1 != null) kotlin.math.abs(numVal - n1) >= 1e-3 else !strVal.equals(v1, ignoreCase = true)
            RuleOp.CONTAINS -> strVal.contains(v1, ignoreCase = true)
            RuleOp.NOT_CONTAINS -> !strVal.contains(v1, ignoreCase = true)
            RuleOp.STARTS_WITH -> strVal.startsWith(v1, ignoreCase = true)
            RuleOp.ENDS_WITH -> strVal.endsWith(v1, ignoreCase = true)
            RuleOp.GT -> numVal != null && n1 != null && numVal > n1
            RuleOp.GTE -> numVal != null && n1 != null && numVal >= n1
            RuleOp.LT -> numVal != null && n1 != null && numVal < n1
            RuleOp.LTE -> numVal != null && n1 != null && numVal <= n1
            RuleOp.BETWEEN -> numVal != null && n1 != null && n2 != null && numVal in minOf(n1, n2)..maxOf(n1, n2)
            RuleOp.IS_TRUE -> boolVal == true
            RuleOp.IS_FALSE -> boolVal == false
            RuleOp.IN_LAST_DAYS -> numVal != null && n1 != null && numVal <= n1
            RuleOp.NOT_IN_LAST_DAYS -> numVal != null && n1 != null && numVal > n1
            RuleOp.CAMELOT_COMPATIBLE -> {
                val targetKey = CamelotWheel.parseKeyName(v1)
                targetKey >= 0 && CamelotWheel.harmonicDistance(ctx.keyIndex, targetKey) <= 0.15
            }
            RuleOp.REGEX -> runCatching { Regex(v1, RegexOption.IGNORE_CASE).containsMatchIn(strVal) }.getOrDefault(false)
            RuleOp.IS_EMPTY -> strVal.isBlank()
            RuleOp.NOT_EMPTY -> strVal.isNotBlank()
            RuleOp.IN_LIST -> v1.split(',').map { it.trim() }.any { it.equals(strVal, ignoreCase = true) }
            RuleOp.NOT_IN_LIST -> v1.split(',').map { it.trim() }.none { it.equals(strVal, ignoreCase = true) }
            RuleOp.BPM_HALF_OR_DOUBLE -> {
                if (numVal == null || n1 == null || n1 <= 0.0) false
                else kotlin.math.abs(numVal - n1) <= 4.0 ||
                    kotlin.math.abs(numVal - n1 * 2.0) <= 6.0 ||
                    kotlin.math.abs(numVal - n1 * 0.5) <= 3.0
            }
        }
    }
}

enum class AiFilterMode { OFF, MARK, HIDE }

/**
 * Pure stateless content-filter evaluator shared by playback skipping, Radio generation,
 * Autoplay refill, and JVM unit tests.
 */
object ContentFilterEvaluator {
    fun blockReason(
        track: Track,
        skipExplicit: Boolean,
        aiFilterMode: AiFilterMode,
        aiArtistsLower: Set<String>,
        blacklistedTrackIds: Set<String>,
        blacklistedArtistsLower: Set<String>,
        snoozedTrackIds: Set<String>,
        blockedGenresLower: Set<String> = emptySet(),
        trackGenresLower: Set<String> = emptySet(),
    ): String? {
        if (!track.playable || track.name.isBlank()) return "unavailable"
        if (skipExplicit && track.explicit) return "explicit"
        if (aiFilterMode == AiFilterMode.HIDE && track.artists.any { a ->
                val norm = a.name.trim().lowercase(Locale.ROOT)
                norm.isNotEmpty() && norm in aiArtistsLower
            }
        ) return "ai_artist"
        if (track.id in snoozedTrackIds) return "snooze"
        if (track.id in blacklistedTrackIds) return "blacklist_track"
        if (track.artists.any { a ->
                a.id.lowercase(Locale.ROOT) in blacklistedArtistsLower ||
                    a.name.trim().lowercase(Locale.ROOT) in blacklistedArtistsLower
            }
        ) return "blacklist_artist"
        if (blockedGenresLower.isNotEmpty()) {
            val combinedGenres = buildSet {
                addAll(trackGenresLower)
                if (track.genre.isNotBlank()) {
                    track.genre.split(',', '/', ';')
                        .map { it.trim().lowercase(Locale.ROOT) }
                        .filter { it.isNotEmpty() }
                        .forEach(::add)
                }
            }
            if (combinedGenres.any { g -> blockedGenresLower.any { bg -> g.contains(bg) } }) return "genre"
            val metaText = "${track.name} ${track.album.name} ${track.artistLine} ${track.genre}".lowercase(Locale.ROOT)
            if (blockedGenresLower.any { bg -> bg.length >= 3 && Regex("""\b${Regex.escape(bg)}\b""").containsMatchIn(metaText) }) {
                return "genre"
            }
        }
        return null
    }

    fun isTrackBlocked(
        track: Track,
        skipExplicit: Boolean,
        aiFilterMode: AiFilterMode,
        aiArtistsLower: Set<String>,
        blacklistedTrackIds: Set<String>,
        blacklistedArtistsLower: Set<String>,
        snoozedTrackIds: Set<String>,
        blockedGenresLower: Set<String> = emptySet(),
        trackGenresLower: Set<String> = emptySet(),
    ): Boolean = blockReason(
        track = track,
        skipExplicit = skipExplicit,
        aiFilterMode = aiFilterMode,
        aiArtistsLower = aiArtistsLower,
        blacklistedTrackIds = blacklistedTrackIds,
        blacklistedArtistsLower = blacklistedArtistsLower,
        snoozedTrackIds = snoozedTrackIds,
        blockedGenresLower = blockedGenresLower,
        trackGenresLower = trackGenresLower,
    ) != null
}

/**
 * Unified Content Filter & Rule-List Repository:
 * - Blacklist (tracks & artists)
 * - 30-Day Snooze (auto-pruned)
 * - Skip Explicit
 * - AI Music Filter (weekly cached ~11k community CSV CennoxX + gounetmusic + user overrides)
 * - Genre query filter (`genre:rock`, `tür:rock`)
 * - Rule Lists CRUD
 */
class ContentFilterManager(
    context: Context,
    private val http: HttpClient,
    private val filterDao: FilterDao,
    private val ruleListDao: RuleListDao,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val aiCacheFile = File(context.cacheDir, "ai_artists_blocklist.txt")
    private val prefs = context.getSharedPreferences("content_filters", Context.MODE_PRIVATE)

    private val _aiArtists = MutableStateFlow<Set<String>>(loadCachedAiArtists())
    val aiArtists: StateFlow<Set<String>> = _aiArtists.asStateFlow()

    private val _aiFilterMode = MutableStateFlow(
        runCatching { AiFilterMode.valueOf(prefs.getString(KEY_AI_MODE, AiFilterMode.MARK.name)!!) }
            .getOrDefault(AiFilterMode.MARK),
    )
    val aiFilterMode: StateFlow<AiFilterMode> = _aiFilterMode.asStateFlow()

    private val _skipExplicit = MutableStateFlow(prefs.getBoolean(KEY_SKIP_EXPLICIT, false))
    val skipExplicit: StateFlow<Boolean> = _skipExplicit.asStateFlow()

    private val _blockedGenres = MutableStateFlow(
        prefs.getStringSet(KEY_BLOCKED_GENRES, emptySet()).orEmpty()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet(),
    )
    val blockedGenres: StateFlow<Set<String>> = _blockedGenres.asStateFlow()

    fun setAiFilterMode(mode: AiFilterMode) {
        prefs.edit().putString(KEY_AI_MODE, mode.name).apply()
        _aiFilterMode.value = mode
    }

    fun setSkipExplicit(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SKIP_EXPLICIT, enabled).apply()
        _skipExplicit.value = enabled
    }

    fun setBlockedGenres(genres: Set<String>) {
        val norm = genres.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()
        prefs.edit().putStringSet(KEY_BLOCKED_GENRES, norm).apply()
        _blockedGenres.value = norm
    }

    fun observeBlacklist(accountId: String): Flow<List<BlacklistEntity>> = filterDao.observeBlacklist(accountId)
    fun observeSnoozed(accountId: String): Flow<List<SnoozeEntity>> =
        filterDao.observeSnoozed(accountId, System.currentTimeMillis() / 1000L)
    fun observeRuleLists(accountId: String): Flow<List<RuleListEntity>> = ruleListDao.observeForAccount(accountId)

    suspend fun saveRuleList(accountId: String, def: RuleListDefinition) = withContext(Dispatchers.IO) {
        ruleListDao.upsert(
            RuleListEntity(
                id = def.id,
                accountId = accountId,
                name = def.name,
                definitionJson = json.encodeToString(def),
                updatedAtSec = System.currentTimeMillis() / 1000L,
            ),
        )
    }

    suspend fun deleteRuleList(id: String) = withContext(Dispatchers.IO) { ruleListDao.delete(id) }

    fun decodeRuleList(entity: RuleListEntity): RuleListDefinition? =
        runCatching { json.decodeFromString<RuleListDefinition>(entity.definitionJson) }.getOrNull()

    suspend fun addTrackToBlacklist(accountId: String, track: Track) = withContext(Dispatchers.IO) {
        filterDao.upsertBlacklist(
            BlacklistEntity(
                key = "$accountId|track|${track.id}",
                accountId = accountId,
                kind = "track",
                targetId = track.id,
                title = track.name,
                artistName = track.artistLine,
                durationMs = track.durationMs,
                addedAtSec = System.currentTimeMillis() / 1000L,
            ),
        )
    }

    suspend fun addArtistToBlacklist(accountId: String, artistId: String, artistName: String) = withContext(Dispatchers.IO) {
        val target = artistId.ifEmpty { artistName.lowercase(Locale.ROOT) }
        filterDao.upsertBlacklist(
            BlacklistEntity(
                key = "$accountId|artist|$target",
                accountId = accountId,
                kind = "artist",
                targetId = target,
                artistName = artistName,
                addedAtSec = System.currentTimeMillis() / 1000L,
            ),
        )
    }

    suspend fun removeFromBlacklist(key: String) = withContext(Dispatchers.IO) { filterDao.deleteBlacklist(key) }

    suspend fun snoozeTrack30Days(accountId: String, track: Track) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis() / 1000L
        filterDao.upsertSnooze(
            SnoozeEntity(
                key = "$accountId|${track.id}",
                accountId = accountId,
                trackId = track.id,
                title = track.name,
                artistName = track.artistLine,
                durationMs = track.durationMs,
                addedAtSec = now,
                untilSec = now + 30L * 86_400L,
            ),
        )
    }

    suspend fun unsnoozeTrack(key: String) = withContext(Dispatchers.IO) { filterDao.deleteSnooze(key) }

    fun isAiArtist(artistName: String): Boolean {
        val norm = artistName.trim().lowercase(Locale.ROOT)
        return norm.isNotEmpty() && norm in _aiArtists.value
    }

    suspend fun refreshAiBlocklistIfStale(force: Boolean = false): Int = withContext(Dispatchers.IO) {
        val fresh = aiCacheFile.exists() && (System.currentTimeMillis() - aiCacheFile.lastModified() < 7L * 86_400L * 1000L)
        if (!force && fresh && _aiArtists.value.isNotEmpty()) return@withContext _aiArtists.value.size

        val combined = LinkedHashSet<String>()
        for (url in AI_LIST_URLS) {
            val resp = runCatching { http.getLimited(url, maxBytes = 4 * 1024 * 1024, timeoutMs = 15_000L) }.getOrNull()
            if (resp != null && resp.isSuccess) {
                parseAiArtistCsv(resp.body, combined)
            }
        }
        if (combined.isNotEmpty()) {
            aiCacheFile.writeText(combined.joinToString("\n"))
            _aiArtists.value = combined
        }
        _aiArtists.value.size
    }

    suspend fun skipReasonForTrack(accountId: String, track: Track): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis() / 1000L
        val snoozedIds = filterDao.getActiveSnoozed(accountId, now).map { it.trackId }.toSet()
        val bl = filterDao.getBlacklist(accountId)
        val blTrackIds = bl.filter { it.kind == "track" }.map { it.targetId }.toSet()
        val blArtists = bl.filter { it.kind == "artist" }.map { it.targetId.trim().lowercase(Locale.ROOT) }.toSet()
        ContentFilterEvaluator.blockReason(
            track = track,
            skipExplicit = _skipExplicit.value,
            aiFilterMode = _aiFilterMode.value,
            aiArtistsLower = _aiArtists.value,
            blacklistedTrackIds = blTrackIds,
            blacklistedArtistsLower = blArtists,
            snoozedTrackIds = snoozedIds,
            blockedGenresLower = _blockedGenres.value,
        )
    }

    suspend fun shouldSkipTrack(accountId: String, track: Track): Boolean =
        skipReasonForTrack(accountId, track) != null

    /**
     * Filters a candidate batch (Radio / Autoplay) in a single DB round-trip against Blacklist,
     * 30-day Snooze, Skip Explicit, AI Artist Filter, Blocked Genres, and excluded/duplicate IDs.
     */
    suspend fun filterTracksForRecommendations(
        accountId: String,
        candidates: List<Track>,
        excludeIds: Set<String> = emptySet(),
    ): List<Track> = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext emptyList()
        val now = System.currentTimeMillis() / 1000L
        val snoozedIds = filterDao.getActiveSnoozed(accountId, now).map { it.trackId }.toSet()
        val bl = filterDao.getBlacklist(accountId)
        val blTrackIds = bl.filter { it.kind == "track" }.map { it.targetId }.toSet()
        val blArtists = bl.filter { it.kind == "artist" }.map { it.targetId.trim().lowercase(Locale.ROOT) }.toSet()
        val seen = excludeIds.toMutableSet()
        val out = ArrayList<Track>(candidates.size)
        for (t in candidates) {
            if (t.id.isNotEmpty() && !seen.add(t.id)) continue
            val blocked = ContentFilterEvaluator.isTrackBlocked(
                track = t,
                skipExplicit = _skipExplicit.value,
                aiFilterMode = _aiFilterMode.value,
                aiArtistsLower = _aiArtists.value,
                blacklistedTrackIds = blTrackIds,
                blacklistedArtistsLower = blArtists,
                snoozedTrackIds = snoozedIds,
                blockedGenresLower = _blockedGenres.value,
            )
            if (!blocked) out.add(t)
        }
        out
    }

    private fun loadCachedAiArtists(): Set<String> {
        if (!aiCacheFile.exists()) return emptySet()
        return runCatching { aiCacheFile.readLines().filter { it.isNotBlank() }.toSet() }.getOrDefault(emptySet())
    }

    companion object {
        private const val KEY_AI_MODE = "ai_filter_mode"
        private const val KEY_SKIP_EXPLICIT = "skip_explicit"
        private const val KEY_BLOCKED_GENRES = "blocked_genres"

        private val AI_LIST_URLS = listOf(
            "https://raw.githubusercontent.com/CennoxX/spotify-ai-blocker/main/artists.csv",
            "https://raw.githubusercontent.com/gounetmusic/ai-music-artists/main/artists.csv",
        )

        fun parseAiArtistCsv(csv: String, out: MutableSet<String>) {
            for (raw in csv.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("artist", ignoreCase = true)) continue
                val firstCol = line.substringBefore(',').trim().trim('"').lowercase(Locale.ROOT)
                if (firstCol.length >= 2) out.add(firstCol)
            }
        }

        fun extractGenreFilterToken(query: String): Pair<String?, String> {
            val m = Regex("""(?:^|\s)(?:genre|tür):([^\s]+)""", RegexOption.IGNORE_CASE).find(query)
                ?: return null to query
            val genre = m.groupValues[1].trim()
            val cleaned = query.removeRange(m.range).replace(Regex("\\s+"), " ").trim()
            return genre to cleaned
        }
    }
}
