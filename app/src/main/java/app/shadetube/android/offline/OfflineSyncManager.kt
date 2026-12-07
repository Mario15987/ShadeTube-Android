package app.shadetube.android.offline

import android.content.Context
import android.net.ConnectivityManager
import app.shadetube.android.catalog.CatalogRepository
import app.shadetube.android.db.DownloadDao
import app.shadetube.android.db.SyncRuleDao
import app.shadetube.android.db.SyncRuleEntity
import app.shadetube.android.model.LIKED_SONGS_URI
import app.shadetube.android.model.Track
import app.shadetube.android.spotify.SpotifySession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class SyncDiffPlan(
    val toDownload: List<String>,
    val toRemove: List<String>,
    val blockedByShrinkGuard: Boolean = false,
)

/**
 * Auto-sync engine for Liked Songs, Playlists, and Albums:
 * - Per-track exclusions
 * - Metered-network pause option
 * - Suspicious-shrink guard (blocks mass deletions if remote drops >50% when previous count >= 10)
 * - Total offline storage budget enforcement
 */
class OfflineSyncManager(
    private val context: Context,
    private val syncRuleDao: SyncRuleDao,
    private val downloadDao: DownloadDao,
    private val downloadManager: DownloadManager,
    private val catalog: CatalogRepository,
    private val spotifySession: SpotifySession,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    val rules: Flow<List<SyncRuleEntity>> = syncRuleDao.observeAll()

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    @Volatile
    var pauseOnMetered: Boolean = true

    @Volatile
    var budgetBytes: Long = 4L * 1024L * 1024L * 1024L // 4 GiB default

    fun isNetworkMetered(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return cm.isActiveNetworkMetered
    }

    suspend fun addRule(kind: String, id: String, name: String, imageUrl: String = "") = withContext(Dispatchers.IO) {
        val accId = spotifySession.activeAccountId.value
        syncRuleDao.upsert(
            SyncRuleEntity(
                id = id,
                kind = kind,
                accountId = accId,
                name = name,
                imageUrl = imageUrl,
                lastSyncedSec = 0L,
            ),
        )
        syncRuleById(id, allowMetered = true)
    }

    suspend fun removeRule(ruleId: String, deleteTracks: Boolean = false) = withContext(Dispatchers.IO) {
        val allRules = syncRuleDao.getAll()
        val target = allRules.firstOrNull { it.id == ruleId }
        syncRuleDao.delete(ruleId)
        if (deleteTracks && target != null) {
            val remainingIds = allRules.filter { it.id != ruleId }
                .flatMap { decodeIdList(it.trackIdsJson) }
                .toSet()
            for (tid in decodeIdList(target.trackIdsJson)) {
                if (tid !in remainingIds) {
                    val dl = downloadDao.getById(tid)
                    if (dl?.synced == true) {
                        downloadManager.removeDownload(tid)
                    }
                }
            }
        }
    }

    suspend fun setRulePaused(ruleId: String, paused: Boolean) = withContext(Dispatchers.IO) {
        val cur = syncRuleDao.getAll().firstOrNull { it.id == ruleId } ?: return@withContext
        syncRuleDao.upsert(cur.copy(paused = paused))
    }

    suspend fun toggleExcludeTrack(ruleId: String, trackId: String) = withContext(Dispatchers.IO) {
        val cur = syncRuleDao.getAll().firstOrNull { it.id == ruleId } ?: return@withContext
        val excluded = decodeIdList(cur.excludedIdsJson).toMutableSet()
        if (!excluded.add(trackId)) {
            excluded.remove(trackId)
        } else {
            // Check if no other rule needs this track
            val otherNeeds = syncRuleDao.getAll().any { it.id != ruleId && trackId in decodeIdList(it.trackIdsJson) }
            if (!otherNeeds) {
                val dl = downloadDao.getById(trackId)
                if (dl?.synced == true) downloadManager.removeDownload(trackId)
            }
        }
        syncRuleDao.upsert(cur.copy(excludedIdsJson = json.encodeToString(excluded.toList())))
    }

    fun syncAllAsync(allowMetered: Boolean = false) {
        scope.launch { syncAll(allowMetered) }
    }

    suspend fun syncAll(allowMetered: Boolean = false) = withContext(Dispatchers.IO) {
        if (!allowMetered && pauseOnMetered && isNetworkMetered()) return@withContext
        _syncing.value = true
        try {
            val all = syncRuleDao.getAll().filter { !it.paused }
            for (rule in all) {
                syncSingleRule(rule)
            }
        } finally {
            _syncing.value = false
        }
    }

    suspend fun syncRuleById(ruleId: String, allowMetered: Boolean = false) = withContext(Dispatchers.IO) {
        if (!allowMetered && pauseOnMetered && isNetworkMetered()) return@withContext
        val rule = syncRuleDao.getAll().firstOrNull { it.id == ruleId } ?: return@withContext
        _syncing.value = true
        try {
            syncSingleRule(rule)
        } finally {
            _syncing.value = false
        }
    }

    private suspend fun syncSingleRule(rule: SyncRuleEntity) {
        val remoteTracks = fetchRemoteTracks(rule) ?: return
        val remoteById = remoteTracks.associateBy { it.id }
        val prevIds = decodeIdList(rule.trackIdsJson)
        val excludedIds = decodeIdList(rule.excludedIdsJson).toSet()

        val plan = computeSyncDiff(
            previousTrackIds = prevIds,
            remoteTrackIds = remoteTracks.map { it.id },
            excludedTrackIds = excludedIds,
        )
        if (plan.blockedByShrinkGuard) return

        // Enforce storage budget before queuing new downloads
        val currentUsed = downloadDao.getAll().sumOf { it.sizeBytes }
        var remainingBudget = (budgetBytes - currentUsed).coerceAtLeast(0L)
        val estPerTrack = 5L * 1024L * 1024L

        for (tid in plan.toDownload) {
            if (remainingBudget < estPerTrack) break
            val track = remoteById[tid] ?: continue
            downloadManager.enqueue(track, synced = true)
            remainingBudget -= estPerTrack
        }

        // Remove tracks dropped from this rule if no other rule holds them
        if (plan.toRemove.isNotEmpty()) {
            val otherRules = syncRuleDao.getAll().filter { it.id != rule.id }
            val protectedIds = otherRules.flatMap { decodeIdList(it.trackIdsJson) }.toSet()
            for (tid in plan.toRemove) {
                if (tid !in protectedIds) {
                    val dl = downloadDao.getById(tid)
                    if (dl?.synced == true) {
                        downloadManager.removeDownload(tid)
                    }
                }
            }
        }

        syncRuleDao.upsert(
            rule.copy(
                trackIdsJson = json.encodeToString(remoteTracks.map { it.id }),
                lastSyncedSec = System.currentTimeMillis() / 1000L,
            ),
        )
    }

    private suspend fun fetchRemoteTracks(rule: SyncRuleEntity): List<Track>? {
        return runCatching {
            when (rule.kind) {
                KIND_LIKED -> {
                    val all = mutableListOf<Track>()
                    var off = 0
                    while (off < 2000) {
                        val (page, _) = catalog.playlistTracks(LIKED_SONGS_URI, off, 100)
                        all.addAll(page.items)
                        if (!page.hasMore || page.items.isEmpty()) break
                        off = page.nextOffset
                    }
                    all
                }
                KIND_PLAYLIST -> {
                    val all = mutableListOf<Track>()
                    var off = 0
                    while (off < 2000) {
                        val (page, _) = catalog.playlistTracks(rule.id, off, 100)
                        all.addAll(page.items)
                        if (!page.hasMore || page.items.isEmpty()) break
                        off = page.nextOffset
                    }
                    all
                }
                KIND_ALBUM -> catalog.album(rule.id).tracks
                else -> emptyList()
            }
        }.getOrNull()
    }

    fun decodeIdList(raw: String): List<String> =
        runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())

    companion object {
        const val KIND_LIKED = "liked"
        const val KIND_PLAYLIST = "playlist"
        const val KIND_ALBUM = "album"

        /**
         * Pure diff planner with suspicious-shrink guard (blocks mass deletions when remote shrinks >50%
         * and previous count >= 10) and per-track exclusion filtering.
         */
        fun computeSyncDiff(
            previousTrackIds: List<String>,
            remoteTrackIds: List<String>,
            excludedTrackIds: Set<String>,
        ): SyncDiffPlan {
            if (previousTrackIds.size >= 10 && remoteTrackIds.size < previousTrackIds.size / 2) {
                return SyncDiffPlan(emptyList(), emptyList(), blockedByShrinkGuard = true)
            }
            val remoteSet = remoteTrackIds.toSet()
            val desired = remoteTrackIds.filter { it !in excludedTrackIds }
            val removed = previousTrackIds.filter { it !in remoteSet || it in excludedTrackIds }
            return SyncDiffPlan(
                toDownload = desired.distinct(),
                toRemove = removed.distinct(),
                blockedByShrinkGuard = false,
            )
        }
    }
}
