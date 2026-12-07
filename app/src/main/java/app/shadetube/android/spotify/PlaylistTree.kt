package app.shadetube.android.spotify

import app.shadetube.android.model.Playlist
import app.shadetube.android.model.PlaylistFolder
import app.shadetube.android.model.PlaylistTree

sealed interface LibraryTreeRow {
    data class FolderRow(val folder: PlaylistFolder) : LibraryTreeRow
    data class PlaylistRow(val playlist: Playlist) : LibraryTreeRow
}

/**
 * Exact port of upstream src/spotify/PlaylistTree.cpp: parses Spotify rootlist
 * start-group / end-group folder markers into a nested tree and orders folders
 * alongside libraryV3 playlists.
 */
object PlaylistTreeParser {
    private const val START_PREFIX = "spotify:start-group:"
    private const val END_PREFIX = "spotify:end-group:"
    private const val PLAYLIST_PREFIX = "spotify:playlist:"
    private const val SENTINEL_NONE = "\u0000"

    fun parse(rootlistUris: List<String>): PlaylistTree {
        val folders = mutableListOf<PlaylistFolder>()
        val folderIndexById = HashMap<String, Int>()
        val folderOf = LinkedHashMap<String, String>()
        val stack = ArrayDeque<String>()

        fun innermostOpen(): String {
            for (i in stack.lastIndex downTo 0) {
                val id = stack[i]
                if (id != SENTINEL_NONE) return id
            }
            return ""
        }

        for (uri in rootlistUris) {
            when {
                uri.startsWith(START_PREFIX) -> {
                    val rest = uri.substring(START_PREFIX.length)
                    val colon = rest.indexOf(':')
                    val groupId = if (colon >= 0) rest.substring(0, colon) else rest
                    val rawName = if (colon >= 0) rest.substring(colon + 1) else ""
                    if (groupId.isEmpty() || groupId in folderIndexById) {
                        stack.addLast(SENTINEL_NONE)
                    } else {
                        val parent = innermostOpen()
                        val idx = folders.size
                        folders.add(
                            PlaylistFolder(
                                id = groupId,
                                name = decodeGroupName(rawName).ifBlank { "Folder" },
                                parentId = parent,
                                playlistCount = 0,
                            ),
                        )
                        folderIndexById[groupId] = idx
                        stack.addLast(groupId)
                    }
                }
                uri.startsWith(END_PREFIX) -> {
                    val groupId = uri.substring(END_PREFIX.length)
                    val matchIdx = stack.indexOfLast { it == groupId }
                    if (matchIdx >= 0) {
                        while (stack.size > matchIdx) {
                            stack.removeLast()
                        }
                    }
                }
                uri.startsWith(PLAYLIST_PREFIX) -> {
                    if (uri !in folderOf) {
                        val parent = innermostOpen()
                        if (parent.isNotEmpty()) {
                            folderOf[uri] = parent
                            // Increment playlistCount for every open ancestor folder
                            val visited = HashSet<String>()
                            for (openId in stack) {
                                if (openId != SENTINEL_NONE && visited.add(openId)) {
                                    val idx = folderIndexById[openId]
                                    if (idx != null) {
                                        val f = folders[idx]
                                        folders[idx] = f.copy(playlistCount = f.playlistCount + 1)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        return PlaylistTree(folders = folders, folderOf = folderOf)
    }

    /**
     * Produces ordered child rows (folders + playlists) for the given parent folderId ("" = root).
     */
    fun rowsForFolder(
        playlists: List<Playlist>,
        tree: PlaylistTree,
        parentFolderId: String = "",
    ): List<LibraryTreeRow> {
        val indexByUri = HashMap<String, Int>(playlists.size)
        playlists.forEachIndexed { idx, p -> indexByUri[p.id] = idx }

        val folderById = tree.folders.associateBy { it.id }
        val childFoldersByParent = tree.folders.groupBy { it.parentId }
        val playlistsByFolder = playlists.groupBy { tree.folderOf[it.id].orEmpty() }
        val sortKeyMemo = HashMap<String, Int>()
        val folderListIdx = HashMap<String, Int>()
        tree.folders.forEachIndexed { idx, f -> folderListIdx[f.id] = idx }

        fun folderSortKey(folderId: String, visiting: MutableSet<String> = HashSet()): Int {
            sortKeyMemo[folderId]?.let { return it }
            if (!visiting.add(folderId)) return Int.MAX_VALUE
            var best = Int.MAX_VALUE
            for (p in playlistsByFolder[folderId].orEmpty()) {
                val idx = indexByUri[p.id] ?: continue
                if (idx < best) best = idx
            }
            for (child in childFoldersByParent[folderId].orEmpty()) {
                val childKey = folderSortKey(child.id, visiting)
                if (childKey < best) best = childKey
            }
            if (best == Int.MAX_VALUE) {
                best = playlists.size + (folderListIdx[folderId] ?: 0)
            }
            sortKeyMemo[folderId] = best
            return best
        }

        val items = mutableListOf<Pair<Int, LibraryTreeRow>>()
        for (f in childFoldersByParent[parentFolderId].orEmpty()) {
            if (f.id in folderById) {
                items.add(folderSortKey(f.id) to LibraryTreeRow.FolderRow(f))
            }
        }
        for (p in playlistsByFolder[parentFolderId].orEmpty()) {
            val idx = indexByUri[p.id] ?: playlists.size
            items.add(idx to LibraryTreeRow.PlaylistRow(p))
        }
        return items.sortedBy { it.first }.map { it.second }
    }

    fun decodeGroupName(encoded: String): String {
        if (encoded.isEmpty()) return ""
        val bytes = ArrayList<Byte>(encoded.length)
        var i = 0
        while (i < encoded.length) {
            val ch = encoded[i]
            when {
                ch == '+' -> {
                    bytes.add(' '.code.toByte())
                    i++
                }
                ch == '%' && i + 2 < encoded.length -> {
                    val hi = hexDigit(encoded[i + 1])
                    val lo = hexDigit(encoded[i + 2])
                    if (hi >= 0 && lo >= 0) {
                        bytes.add(((hi shl 4) or lo).toByte())
                        i += 3
                    } else {
                        bytes.add(ch.code.toByte())
                        i++
                    }
                }
                else -> {
                    val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
                    for (b in utf8) bytes.add(b)
                    i++
                }
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
