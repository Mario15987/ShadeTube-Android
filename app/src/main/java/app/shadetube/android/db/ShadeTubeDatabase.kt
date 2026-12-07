package app.shadetube.android.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "accounts")
data class AccountEntity(
    @PrimaryKey val id: String,
    val userUri: String = "",
    val username: String = "",
    val displayName: String = "",
    val imageUrl: String = "",
    val addedAtSec: Long = 0L,
    val lastUsedAtSec: Long = 0L,
    val signedIn: Boolean = true,
)

@Entity(
    tableName = "listening_plays",
    indices = [
        Index(value = ["accountId", "startedAtSec"]),
        Index(value = ["accountId", "trackId"]),
        Index(value = ["accountId", "songKey"]),
    ],
)
data class ListeningPlayEntity(
    @PrimaryKey(autoGenerate = true) val rowId: Long = 0L,
    val accountId: String,
    val trackId: String,
    val songKey: String,
    val title: String,
    val artistName: String,
    val artistId: String = "",
    val albumName: String = "",
    val albumId: String = "",
    val imageUrl: String = "",
    val durationMs: Int = 0,
    val startedAtSec: Long,
    val listenedMs: Long,
    val source: String = "live", // live | spotify | lastfm | listenbrainz
)

@Entity(
    tableName = "bpm_key",
    indices = [Index(value = ["songKey"])],
)
data class BpmKeyEntity(
    @PrimaryKey val trackId: String,
    val songKey: String = "",
    val bpm: Double = 0.0,
    val bpmSource: String = "", // tag | audio
    val bpmConfidence: Double = 0.0,
    val musicalKey: Int = -1, // 0..11 major, 12..23 minor, -1 unknown
    val keySource: String = "",
    val keyConfidence: Double = 0.0,
    val energy: Double = -1.0,
    val updatedAtSec: Long = 0L,
)

@Entity(
    tableName = "local_tracks",
    indices = [Index(value = ["folderUri"]), Index(value = ["artistName"]), Index(value = ["albumName"])],
)
data class LocalTrackEntity(
    @PrimaryKey val trackId: String,
    val contentUri: String,
    val folderUri: String,
    val displayName: String,
    val sizeBytes: Long = 0L,
    val modifiedMs: Long = 0L,
    val title: String = "",
    val artistName: String = "",
    val albumArtist: String = "",
    val albumName: String = "",
    val discNumber: Int = 0,
    val trackNumber: Int = 0,
    val year: String = "",
    val durationMs: Int = 0,
    val genre: String = "",
    val coverCachePath: String = "",
    val mimeType: String = "",
)

@Entity(
    tableName = "downloads",
    indices = [Index(value = ["status"]), Index(value = ["synced"])],
)
data class DownloadEntity(
    @PrimaryKey val trackId: String,
    val trackJson: String,
    val status: String, // queued | downloading | done | failed
    val filePath: String = "",
    val sizeBytes: Long = 0L,
    val format: String = "m4a", // m4a | mp3 | opus
    val cutSegments: Int = 0,
    val cutMs: Int = 0,
    val synced: Boolean = false,
    val error: String = "",
    val updatedAtSec: Long = 0L,
)

@Entity(tableName = "sync_rules")
data class SyncRuleEntity(
    @PrimaryKey val id: String,
    val kind: String, // liked | playlist | album
    val accountId: String = "",
    val name: String,
    val imageUrl: String = "",
    val trackIdsJson: String = "[]",
    val excludedIdsJson: String = "[]",
    val lastSyncedSec: Long = 0L,
    val paused: Boolean = false,
)

@Entity(tableName = "podcast_shows")
data class PodcastShowEntity(
    @PrimaryKey val feedUrl: String,
    val title: String,
    val author: String = "",
    val description: String = "",
    val imageUrl: String = "",
    val appleId: String = "",
    val isAudiobook: Boolean = false,
    val subscribed: Boolean = false,
    val trimSilence: Int = -1, // -1 inherit, 0 off, 1 on
    val voiceBoost: Int = -1,
    val savedSilenceMs: Long = 0L,
    val updatedAtSec: Long = 0L,
)

@Entity(
    tableName = "podcast_episodes",
    indices = [Index(value = ["feedUrl", "publishedAtSec"])],
)
data class PodcastEpisodeEntity(
    @PrimaryKey val episodeId: String,
    val feedUrl: String,
    val guid: String,
    val title: String,
    val description: String = "",
    val audioUrl: String,
    val imageUrl: String = "",
    val publishedAtSec: Long = 0L,
    val durationMs: Int = 0,
    val positionMs: Long = 0L,
    val played: Boolean = false,
    val localFilePath: String = "",
    val chaptersUrl: String = "",
    val transcriptUrl: String = "",
    val transcriptType: String = "",
    val readerName: String = "",
)

@Entity(tableName = "named_queues")
data class NamedQueueEntity(
    @PrimaryKey val id: Int,
    val name: String,
    val stateJson: String,
    val updatedAtMs: Long = 0L,
)

@Entity(
    tableName = "rule_lists",
    indices = [Index(value = ["accountId"])],
)
data class RuleListEntity(
    @PrimaryKey val id: String,
    val accountId: String,
    val name: String,
    val definitionJson: String,
    val updatedAtSec: Long = 0L,
)

@Entity(
    tableName = "blacklist_entries",
    indices = [Index(value = ["accountId", "kind"])],
)
data class BlacklistEntity(
    @PrimaryKey val key: String, // accountId|kind|idOrFolded
    val accountId: String,
    val kind: String, // track | artist
    val targetId: String = "",
    val title: String = "",
    val artistName: String = "",
    val durationMs: Int = 0,
    val addedAtSec: Long = 0L,
)

@Entity(
    tableName = "snooze_entries",
    indices = [Index(value = ["accountId", "untilSec"])],
)
data class SnoozeEntity(
    @PrimaryKey val key: String, // accountId|trackId
    val accountId: String,
    val trackId: String,
    val title: String,
    val artistName: String,
    val durationMs: Int = 0,
    val addedAtSec: Long,
    val untilSec: Long,
)

@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts ORDER BY lastUsedAtSec DESC")
    fun observeAll(): Flow<List<AccountEntity>>

    @Query("SELECT * FROM accounts ORDER BY lastUsedAtSec DESC")
    suspend fun getAll(): List<AccountEntity>

    @Query("SELECT * FROM accounts WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): AccountEntity?

    @Query("SELECT * FROM accounts WHERE userUri = :userUri AND userUri != '' LIMIT 1")
    suspend fun findByUserUri(userUri: String): AccountEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(account: AccountEntity)

    @Query("DELETE FROM accounts WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface ListeningPlayDao {
    @Insert
    suspend fun insert(play: ListeningPlayEntity): Long

    @Insert
    suspend fun insertAll(plays: List<ListeningPlayEntity>)

    @Query("SELECT * FROM listening_plays WHERE accountId = :accountId ORDER BY startedAtSec DESC LIMIT :limit")
    suspend fun recent(accountId: String, limit: Int = 500): List<ListeningPlayEntity>

    @Query("SELECT * FROM listening_plays WHERE accountId = :accountId AND startedAtSec >= :sinceSec ORDER BY startedAtSec DESC")
    suspend fun since(accountId: String, sinceSec: Long): List<ListeningPlayEntity>

    @Query("SELECT * FROM listening_plays WHERE accountId = :accountId ORDER BY startedAtSec ASC")
    suspend fun allForAccount(accountId: String): List<ListeningPlayEntity>

    @Query("SELECT COUNT(*) FROM listening_plays WHERE accountId = :accountId")
    suspend fun countForAccount(accountId: String): Int

    @Query("DELETE FROM listening_plays WHERE accountId = :accountId AND source = :source")
    suspend fun deleteBySource(accountId: String, source: String)
}

@Dao
interface BpmKeyDao {
    @Query("SELECT * FROM bpm_key WHERE trackId = :trackId LIMIT 1")
    suspend fun getByTrackId(trackId: String): BpmKeyEntity?

    @Query("SELECT * FROM bpm_key WHERE songKey = :songKey LIMIT 1")
    suspend fun getBySongKey(songKey: String): BpmKeyEntity?

    @Query("SELECT * FROM bpm_key")
    suspend fun getAll(): List<BpmKeyEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: BpmKeyEntity)
}

@Dao
interface LocalTrackDao {
    @Query("SELECT * FROM local_tracks ORDER BY artistName ASC, albumName ASC, discNumber ASC, trackNumber ASC")
    fun observeAll(): Flow<List<LocalTrackEntity>>

    @Query("SELECT * FROM local_tracks")
    suspend fun getAll(): List<LocalTrackEntity>

    @Query("SELECT * FROM local_tracks WHERE trackId = :trackId LIMIT 1")
    suspend fun getById(trackId: String): LocalTrackEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<LocalTrackEntity>)

    @Query("DELETE FROM local_tracks WHERE folderUri = :folderUri")
    suspend fun deleteByFolder(folderUri: String)

    @Query("DELETE FROM local_tracks WHERE trackId NOT IN (:keepIds)")
    suspend fun deleteNotIn(keepIds: List<String>)
}

@Dao
interface DownloadDao {
    @Query("SELECT * FROM downloads ORDER BY updatedAtSec DESC")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads ORDER BY updatedAtSec DESC")
    suspend fun getAll(): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE trackId = :trackId LIMIT 1")
    suspend fun getById(trackId: String): DownloadEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: DownloadEntity)

    @Query("DELETE FROM downloads WHERE trackId = :trackId")
    suspend fun delete(trackId: String)
}

@Dao
interface SyncRuleDao {
    @Query("SELECT * FROM sync_rules ORDER BY name ASC")
    fun observeAll(): Flow<List<SyncRuleEntity>>

    @Query("SELECT * FROM sync_rules")
    suspend fun getAll(): List<SyncRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: SyncRuleEntity)

    @Query("DELETE FROM sync_rules WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface PodcastDao {
    @Query("SELECT * FROM podcast_shows WHERE subscribed = 1 AND isAudiobook = :isAudiobook ORDER BY title ASC")
    fun observeSubscribed(isAudiobook: Boolean = false): Flow<List<PodcastShowEntity>>

    @Query("SELECT * FROM podcast_shows WHERE feedUrl = :feedUrl LIMIT 1")
    suspend fun getShow(feedUrl: String): PodcastShowEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertShow(show: PodcastShowEntity)

    @Query("SELECT * FROM podcast_episodes WHERE feedUrl = :feedUrl ORDER BY publishedAtSec DESC")
    fun observeEpisodes(feedUrl: String): Flow<List<PodcastEpisodeEntity>>

    @Query("SELECT * FROM podcast_episodes WHERE episodeId = :episodeId LIMIT 1")
    suspend fun getEpisode(episodeId: String): PodcastEpisodeEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEpisodes(episodes: List<PodcastEpisodeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEpisode(episode: PodcastEpisodeEntity)
}

@Dao
interface NamedQueueDao {
    @Query("SELECT * FROM named_queues ORDER BY id ASC")
    suspend fun getAll(): List<NamedQueueEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(queue: NamedQueueEntity)

    @Query("DELETE FROM named_queues WHERE id = :id")
    suspend fun delete(id: Int)
}

@Dao
interface RuleListDao {
    @Query("SELECT * FROM rule_lists WHERE accountId = :accountId ORDER BY updatedAtSec DESC")
    fun observeForAccount(accountId: String): Flow<List<RuleListEntity>>

    @Query("SELECT * FROM rule_lists WHERE accountId = :accountId")
    suspend fun getForAccount(accountId: String): List<RuleListEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: RuleListEntity)

    @Query("DELETE FROM rule_lists WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface FilterDao {
    @Query("SELECT * FROM blacklist_entries WHERE accountId = :accountId ORDER BY addedAtSec DESC")
    fun observeBlacklist(accountId: String): Flow<List<BlacklistEntity>>

    @Query("SELECT * FROM blacklist_entries WHERE accountId = :accountId")
    suspend fun getBlacklist(accountId: String): List<BlacklistEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBlacklist(entry: BlacklistEntity)

    @Query("DELETE FROM blacklist_entries WHERE `key` = :key")
    suspend fun deleteBlacklist(key: String)

    @Query("SELECT * FROM snooze_entries WHERE accountId = :accountId AND untilSec > :nowSec")
    fun observeSnoozed(accountId: String, nowSec: Long): Flow<List<SnoozeEntity>>

    @Query("SELECT * FROM snooze_entries WHERE accountId = :accountId AND untilSec > :nowSec")
    suspend fun getActiveSnoozed(accountId: String, nowSec: Long): List<SnoozeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSnooze(entry: SnoozeEntity)

    @Query("DELETE FROM snooze_entries WHERE untilSec <= :nowSec")
    suspend fun pruneExpiredSnoozes(nowSec: Long)

    @Query("DELETE FROM snooze_entries WHERE `key` = :key")
    suspend fun deleteSnooze(key: String)
}

@Database(
    entities = [
        AccountEntity::class,
        ListeningPlayEntity::class,
        BpmKeyEntity::class,
        LocalTrackEntity::class,
        DownloadEntity::class,
        SyncRuleEntity::class,
        PodcastShowEntity::class,
        PodcastEpisodeEntity::class,
        NamedQueueEntity::class,
        RuleListEntity::class,
        BlacklistEntity::class,
        SnoozeEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class ShadeTubeDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
    abstract fun listeningPlayDao(): ListeningPlayDao
    abstract fun bpmKeyDao(): BpmKeyDao
    abstract fun localTrackDao(): LocalTrackDao
    abstract fun downloadDao(): DownloadDao
    abstract fun syncRuleDao(): SyncRuleDao
    abstract fun podcastDao(): PodcastDao
    abstract fun namedQueueDao(): NamedQueueDao
    abstract fun ruleListDao(): RuleListDao
    abstract fun filterDao(): FilterDao

    companion object {
        @Volatile
        private var instance: ShadeTubeDatabase? = null

        fun getInstance(context: Context): ShadeTubeDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    ShadeTubeDatabase::class.java,
                    "shadetube.db",
                )
                    .fallbackToDestructiveMigration(dropAllTables = false)
                    .build()
                    .also { instance = it }
            }
    }
}
