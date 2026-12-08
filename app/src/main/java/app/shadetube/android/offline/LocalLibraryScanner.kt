package app.shadetube.android.offline

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import app.shadetube.android.db.LocalTrackDao
import app.shadetube.android.db.LocalTrackEntity
import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale

data class LocalFolderRef(
    val uri: String,
    val displayName: String,
)

/**
 * Storage Access Framework (SAF) Local Music Library Scanner & Tag Editor Bridge:
 * - Connects user-chosen folders via ACTION_OPEN_DOCUMENT_TREE
 * - Incrementally scans MP3, FLAC, M4A/ALAC, AAC, WAV, WMA, OGG, OPUS
 * - Deduplicates embedded album covers by SHA-256 in cacheDir/local_covers/
 * - Converts local files to standard ShadeTube Track models (id = "local:<hash>")
 * - Supports single and batch binary tag editing directly via SAF
 */
class LocalLibraryScanner(
    private val context: Context,
    private val localTrackDao: LocalTrackDao,
) {
    private val prefs = context.getSharedPreferences("local_library_folders", Context.MODE_PRIVATE)
    private val coverCacheDir = File(context.cacheDir, "local_covers").apply { mkdirs() }

    val tracks: Flow<List<LocalTrackEntity>> = localTrackDao.observeAll()

    private val _folders = MutableStateFlow(loadSavedFolders())
    val folders: StateFlow<List<LocalFolderRef>> = _folders.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    suspend fun addFolder(treeUri: Uri): Int = withContext(Dispatchers.IO) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { context.contentResolver.takePersistableUriPermission(treeUri, flags) }
            .onFailure {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        val doc = DocumentFile.fromTreeUri(context, treeUri)
        val name = doc?.name ?: treeUri.lastPathSegment?.substringAfterLast(':') ?: "Music Folder"
        val updated = (_folders.value.filterNot { it.uri == treeUri.toString() } + LocalFolderRef(treeUri.toString(), name))
        saveFolders(updated)
        _folders.value = updated
        scanFolder(treeUri.toString())
    }

    suspend fun removeFolder(folderUri: String) = withContext(Dispatchers.IO) {
        val updated = _folders.value.filterNot { it.uri == folderUri }
        saveFolders(updated)
        _folders.value = updated
        localTrackDao.deleteByFolder(folderUri)
    }

    suspend fun rescanAll(): Int = withContext(Dispatchers.IO) {
        _scanning.value = true
        try {
            var count = 0
            for (folder in _folders.value) {
                count += scanFolderInternal(folder.uri)
            }
            count
        } finally {
            _scanning.value = false
        }
    }

    suspend fun scanFolder(folderUri: String): Int = withContext(Dispatchers.IO) {
        _scanning.value = true
        try {
            scanFolderInternal(folderUri)
        } finally {
            _scanning.value = false
        }
    }

    private suspend fun scanFolderInternal(folderUri: String): Int {
        val tree = DocumentFile.fromTreeUri(context, Uri.parse(folderUri)) ?: return 0
        val existingById = localTrackDao.getAll().associateBy { it.trackId }
        val discovered = mutableListOf<LocalTrackEntity>()

        fun walk(dir: DocumentFile) {
            for (child in dir.listFiles()) {
                if (child.isDirectory) {
                    walk(child)
                } else if (child.isFile) {
                    val name = child.name.orEmpty()
                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (ext !in SUPPORTED_EXTENSIONS) continue
                    val uriStr = child.uri.toString()
                    val id = trackIdForUri(uriStr)
                    val modified = child.lastModified()
                    val size = child.length()
                    val prev = existingById[id]
                    if (prev != null && prev.modifiedMs == modified && prev.sizeBytes == size) {
                        discovered.add(prev)
                    } else {
                        discovered.add(extractTrackEntity(id, child.uri, folderUri, name, size, modified, child.type.orEmpty()))
                    }
                }
            }
        }
        walk(tree)
        localTrackDao.deleteByFolder(folderUri)
        if (discovered.isNotEmpty()) {
            localTrackDao.upsertAll(discovered)
        }
        return discovered.size
    }

    private fun extractTrackEntity(
        trackId: String,
        uri: Uri,
        folderUri: String,
        displayName: String,
        sizeBytes: Long,
        modifiedMs: Long,
        mimeType: String,
    ): LocalTrackEntity {
        var title = displayName.substringBeforeLast('.')
        var artist = ""
        var albumArtist = ""
        var album = ""
        var genre = ""
        var year = ""
        var trackNum = 0
        var discNum = 0
        var durationMs = 0
        var coverPath = ""

        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, uri)
            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
            artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
            albumArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST).orEmpty()
            album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty()
            genre = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE).orEmpty()
            year = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR).orEmpty().take(4)
            trackNum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                ?.substringBefore('/')?.toIntOrNull() ?: 0
            discNum = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)
                ?.substringBefore('/')?.toIntOrNull() ?: 0
            durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
            mmr.embeddedPicture?.let { pic ->
                coverPath = cacheCoverBytes(pic)
            }
        } catch (_: Exception) {
            // Fall back to binary TagWriter head probe
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val head = ByteArray(256 * 1024)
                    val n = input.read(head)
                    if (n > 16) {
                        val tags = TagWriter.readTagsFromBytes(head.copyOf(n), displayName)
                        tags.title?.let { title = it }
                        tags.artist?.let { artist = it }
                        tags.albumArtist?.let { albumArtist = it }
                        tags.album?.let { album = it }
                        tags.genre?.let { genre = it }
                        tags.year?.let { year = it }
                        tags.trackNumber?.let { trackNum = it }
                        tags.discNumber?.let { discNum = it }
                        tags.coverJpeg?.let { coverPath = cacheCoverBytes(it) }
                    }
                }
            }
        } finally {
            runCatching { mmr.release() }
        }

        return LocalTrackEntity(
            trackId = trackId,
            contentUri = uri.toString(),
            folderUri = folderUri,
            displayName = displayName,
            sizeBytes = sizeBytes,
            modifiedMs = modifiedMs,
            title = title,
            artistName = artist.ifBlank { "Unknown Artist" },
            albumArtist = albumArtist,
            albumName = album.ifBlank { "Local Files" },
            discNumber = discNum,
            trackNumber = trackNum,
            year = year,
            durationMs = durationMs,
            genre = genre,
            coverCachePath = coverPath,
            mimeType = mimeType,
        )
    }

    suspend fun updateTagsForTracks(
        entities: List<LocalTrackEntity>,
        updates: AudioTagData,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            var updatedCount = 0
            val newCoverPath = updates.coverJpeg?.let { cacheCoverBytes(it) }
            val updatedEntities = mutableListOf<LocalTrackEntity>()

            for (entity in entities) {
                val uri = Uri.parse(entity.contentUri)
                val res = TagWriter.writeTagsToSafUri(
                    context = context,
                    uri = uri,
                    displayName = entity.displayName,
                    updates = updates,
                    mergeWithExisting = true,
                )
                if (res.isSuccess) {
                    updatedCount++
                    updatedEntities.add(
                        entity.copy(
                            title = updates.title?.takeIf { it.isNotBlank() } ?: entity.title,
                            artistName = updates.artist?.takeIf { it.isNotBlank() } ?: entity.artistName,
                            albumArtist = updates.albumArtist?.takeIf { it.isNotBlank() } ?: entity.albumArtist,
                            albumName = updates.album?.takeIf { it.isNotBlank() } ?: entity.albumName,
                            genre = updates.genre?.takeIf { it.isNotBlank() } ?: entity.genre,
                            year = updates.year?.takeIf { it.isNotBlank() } ?: entity.year,
                            trackNumber = updates.trackNumber ?: entity.trackNumber,
                            discNumber = updates.discNumber ?: entity.discNumber,
                            coverCachePath = newCoverPath ?: entity.coverCachePath,
                            modifiedMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }
            if (updatedEntities.isNotEmpty()) {
                localTrackDao.upsertAll(updatedEntities)
            }
            if (updatedCount == 0 && entities.isNotEmpty()) {
                error("Could not write tags (ensure folder has write permission and format is MP3/FLAC/M4A)")
            }
            updatedCount
        }
    }

    private fun cacheCoverBytes(bytes: ByteArray): String {
        val hash = sha256Short(bytes)
        val f = File(coverCacheDir, "$hash.jpg")
        if (!f.exists()) {
            runCatching { f.writeBytes(bytes) }
        }
        return f.absolutePath
    }

    private fun loadSavedFolders(): List<LocalFolderRef> {
        val raw = prefs.getStringSet(KEY_FOLDERS, emptySet()).orEmpty()
        return raw.mapNotNull { entry ->
            val sep = entry.indexOf('|')
            if (sep <= 0) null
            else LocalFolderRef(uri = entry.substring(0, sep), displayName = entry.substring(sep + 1))
        }.sortedBy { it.displayName.lowercase(Locale.ROOT) }
    }

    private fun saveFolders(list: List<LocalFolderRef>) {
        prefs.edit()
            .putStringSet(KEY_FOLDERS, list.map { "${it.uri}|${it.displayName}" }.toSet())
            .apply()
    }

    companion object {
        const val LOCAL_TRACK_PREFIX = "local:"
        val SUPPORTED_EXTENSIONS = setOf("mp3", "flac", "m4a", "alac", "aac", "wav", "wma", "ogg", "opus")
        private const val KEY_FOLDERS = "saf_folders"

        fun trackIdForUri(uriStr: String): String = "$LOCAL_TRACK_PREFIX${sha256Short(uriStr.toByteArray(Charsets.UTF_8))}"

        private fun sha256Short(data: ByteArray): String {
            val d = MessageDigest.getInstance("SHA-256").digest(data)
            return d.take(8).joinToString("") { "%02x".format(it) }
        }

        fun toTrack(entity: LocalTrackEntity): Track {
            val coverImages = if (entity.coverCachePath.isNotEmpty()) {
                listOf(ImageRef(url = "file://${entity.coverCachePath}"))
            } else {
                emptyList()
            }
            return Track(
                id = entity.trackId,
                name = entity.title.ifBlank { entity.displayName },
                artists = listOf(ArtistRef(id = "local_artist:${entity.artistName}", name = entity.artistName)),
                album = AlbumRef(
                    id = "local_album:${entity.albumName}",
                    name = entity.albumName,
                    images = coverImages,
                ),
                durationMs = entity.durationMs,
                trackNumber = entity.trackNumber,
                playable = true,
                source = "local",
                genre = entity.genre,
            )
        }
    }
}
