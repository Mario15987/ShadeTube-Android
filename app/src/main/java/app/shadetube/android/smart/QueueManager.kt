package app.shadetube.android.smart

import app.shadetube.android.catalog.CatalogRepository
import app.shadetube.android.db.NamedQueueDao
import app.shadetube.android.db.NamedQueueEntity
import app.shadetube.android.model.Track
import app.shadetube.android.ytmusic.YtMusicParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SavedQueueSnapshot(
    val tracks: List<Track> = emptyList(),
    val currentIndex: Int = 0,
    val positionMs: Long = 0L,
    val shuffle: Boolean = false,
    val repeatMode: Int = 0,
)

data class NamedQueueInfo(
    val id: Int,
    val name: String,
    val trackCount: Int,
    val snapshot: SavedQueueSnapshot,
    val updatedAtMs: Long,
)

/**
 * Manages up to 10 independent Named Queues (persisted in Room), Smart Shuffle / Enhance,
 * and Radio / Endless Playback auto-refill.
 */
class QueueManager(
    private val dao: NamedQueueDao,
    private val catalog: CatalogRepository,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val _queues = MutableStateFlow<List<NamedQueueInfo>>(emptyList())
    val queues: StateFlow<List<NamedQueueInfo>> = _queues.asStateFlow()

    private val _activeQueueId = MutableStateFlow(1)
    val activeQueueId: StateFlow<Int> = _activeQueueId.asStateFlow()

    private val _smartShuffleEnabled = MutableStateFlow(false)
    val smartShuffleEnabled: StateFlow<Boolean> = _smartShuffleEnabled.asStateFlow()

    private val _endlessRadioEnabled = MutableStateFlow(false)
    val endlessRadioEnabled: StateFlow<Boolean> = _endlessRadioEnabled.asStateFlow()

    suspend fun loadAll() = withContext(Dispatchers.IO) {
        val rows = dao.getAll()
        if (rows.isEmpty()) {
            val def = NamedQueueEntity(1, "Main Queue", json.encodeToString(SavedQueueSnapshot()), System.currentTimeMillis())
            dao.upsert(def)
            _queues.value = listOf(toInfo(def))
        } else {
            _queues.value = rows.map(::toInfo)
        }
    }

    suspend fun saveActiveState(snapshot: SavedQueueSnapshot) = withContext(Dispatchers.IO) {
        val id = _activeQueueId.value
        val curName = _queues.value.firstOrNull { it.id == id }?.name ?: "Queue $id"
        val entity = NamedQueueEntity(id, curName, json.encodeToString(snapshot), System.currentTimeMillis())
        dao.upsert(entity)
        refreshInMemory()
    }

    suspend fun createQueue(name: String, initial: SavedQueueSnapshot = SavedQueueSnapshot()): NamedQueueInfo? =
        withContext(Dispatchers.IO) {
            val existing = dao.getAll()
            if (existing.size >= MAX_QUEUES) return@withContext null
            val nextId = (1..MAX_QUEUES).firstOrNull { id -> existing.none { it.id == id } } ?: return@withContext null
            val entity = NamedQueueEntity(
                id = nextId,
                name = name.trim().ifEmpty { "Queue $nextId" },
                stateJson = json.encodeToString(initial),
                updatedAtMs = System.currentTimeMillis(),
            )
            dao.upsert(entity)
            refreshInMemory()
            toInfo(entity)
        }

    suspend fun renameQueue(id: Int, newName: String) = withContext(Dispatchers.IO) {
        val existing = dao.getAll().firstOrNull { it.id == id } ?: return@withContext
        dao.upsert(existing.copy(name = newName.trim().ifEmpty { existing.name }, updatedAtMs = System.currentTimeMillis()))
        refreshInMemory()
    }

    suspend fun deleteQueue(id: Int) = withContext(Dispatchers.IO) {
        if (_queues.value.size <= 1) return@withContext
        dao.delete(id)
        refreshInMemory()
        if (_activeQueueId.value == id) {
            _activeQueueId.value = _queues.value.firstOrNull()?.id ?: 1
        }
    }

    suspend fun switchQueue(targetId: Int, currentSnapshot: SavedQueueSnapshot): SavedQueueSnapshot? =
        withContext(Dispatchers.IO) {
            saveActiveState(currentSnapshot)
            val target = _queues.value.firstOrNull { it.id == targetId } ?: return@withContext null
            _activeQueueId.value = targetId
            target.snapshot
        }

    fun setSmartShuffle(enabled: Boolean) {
        _smartShuffleEnabled.value = enabled
    }

    fun setEndlessRadio(enabled: Boolean) {
        _endlessRadioEnabled.value = enabled
    }

    /**
     * Fetches similar/radio recommendations for a seed track (used by Smart Shuffle, Enhance, and Endless Radio).
     */
    suspend fun fetchRecommendations(seedTrack: Track, excludeIds: Set<String>, limit: Int = 15): List<Track> =
        withContext(Dispatchers.IO) {
            val out = mutableListOf<Track>()
            val seen = excludeIds.toMutableSet().apply { add(seedTrack.id) }

            // 0. Delegate first to the modular MusicSource owning this track (SoundCloud, YouTube, Local, etc.)
            val owner = catalog.registry.ownerForEntity(seedTrack.id)
            if (owner != null) {
                val seed = PlaybackRadioSeed(PlaybackRadioSeedKind.TRACK, seedTrack.id, seedTrack.name, seedTrack = seedTrack)
                runCatching { owner.radio(seed, limit) }.getOrDefault(emptyList()).forEach { t ->
                    if (seen.add(t.id) && out.size < limit) out.add(t)
                }
            }

            // 1. If YouTube Music videoId available, pull YTM Radio/Up Next queue
            val vid = seedTrack.videoId.ifEmpty {
                if (seedTrack.id.startsWith(YtMusicParser.TRACK_PREFIX)) seedTrack.id.removePrefix(YtMusicParser.TRACK_PREFIX) else ""
            }
            if (vid.isNotEmpty()) {
                runCatching { catalog.ytMusic.radio("${YtMusicParser.TRACK_PREFIX}$vid", maxTracks = limit) }.getOrDefault(emptyList()).forEach { t ->
                    if (seen.add(t.id) && out.size < limit) out.add(t)
                }
            }

            // 2. Artist similar tracks / search expansion
            if (out.size < limit) {
                val firstArtist = seedTrack.artists.firstOrNull()
                if (firstArtist != null && firstArtist.id.isNotEmpty()) {
                    val page = runCatching { catalog.artistPage(firstArtist.id) }.getOrNull()
                    page?.topTracks.orEmpty().forEach { t ->
                        if (seen.add(t.id) && out.size < limit) out.add(t)
                    }
                    page?.similar.orEmpty().take(3).forEach { rel ->
                        if (out.size >= limit) return@forEach
                        val relPage = runCatching { catalog.artistPage(rel.id) }.getOrNull()
                        relPage?.topTracks.orEmpty().take(3).forEach { t ->
                            if (seen.add(t.id) && out.size < limit) out.add(t)
                        }
                    }
                }
            }

            // 3. Fallback search by artist/title vibe
            if (out.size < limit) {
                val query = "${seedTrack.artists.firstOrNull()?.name.orEmpty()} mix".trim()
                val (_, sr) = runCatching { catalog.search(query) }.getOrNull() ?: (null to null)
                sr?.tracks.orEmpty().forEach { t ->
                    if (seen.add(t.id) && out.size < limit) out.add(t)
                }
            }
            out
        }

    /**
     * Interleaves 1 recommended track every 3 original tracks (Smart Shuffle / Enhance pattern).
     */
    fun interleaveSmartShuffle(baseTracks: List<Track>, recommendations: List<Track>): List<Track> {
        if (recommendations.isEmpty()) return baseTracks
        val out = mutableListOf<Track>()
        var recIdx = 0
        for (i in baseTracks.indices) {
            out.add(baseTracks[i])
            if ((i + 1) % 3 == 0 && recIdx < recommendations.size) {
                out.add(recommendations[recIdx++])
            }
        }
        return out
    }

    private suspend fun refreshInMemory() {
        _queues.value = dao.getAll().map(::toInfo)
    }

    private fun toInfo(e: NamedQueueEntity): NamedQueueInfo {
        val snap = runCatching { json.decodeFromString<SavedQueueSnapshot>(e.stateJson) }.getOrDefault(SavedQueueSnapshot())
        return NamedQueueInfo(e.id, e.name, snap.tracks.size, snap, e.updatedAtMs)
    }

    companion object {
        const val MAX_QUEUES = 10
    }
}
