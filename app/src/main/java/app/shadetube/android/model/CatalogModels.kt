package app.shadetube.android.model

import kotlinx.serialization.Serializable

const val LIKED_SONGS_URI = "spotify:collection:tracks"

@Serializable
data class ImageRef(
    val url: String,
    val width: Int = 0,
    val height: Int = 0,
)

fun List<ImageRef>.bestUrl(targetWidth: Int = 640): String? {
    if (isEmpty()) return null
    val sized = filter { it.width > 0 }
    if (sized.isEmpty()) return last().url
    val biggerOrEqual = sized.filter { it.width >= targetWidth }.minByOrNull { it.width }
    return (biggerOrEqual ?: sized.maxByOrNull { it.width })?.url
}

@Serializable
data class ArtistRef(
    val id: String = "",
    val name: String = "",
)

@Serializable
data class AlbumRef(
    val id: String = "",
    val name: String = "",
    val images: List<ImageRef> = emptyList(),
)

@Serializable
data class PlaybackVariant(
    val sourceId: String,
    val mediaId: String,
    val title: String,
    val subtitle: String = "",
    val durationSec: Int = 0,
    val score: Double = 0.0,
    val thumbnailUrl: String = "",
    val isPreview: Boolean = false,
    val manual: Boolean = false,
)

@Serializable
data class Track(
    val id: String,
    val name: String,
    val artists: List<ArtistRef> = emptyList(),
    val album: AlbumRef = AlbumRef(),
    val durationMs: Int = 0,
    val trackNumber: Int = 0,
    val explicit: Boolean = false,
    val playable: Boolean = true,
    val videoId: String = "",
    val uid: String = "",
    val source: String = "",
    val genre: String = "",
    val isPreview: Boolean = false,
    val availabilityNote: String = "",
    val variants: List<PlaybackVariant> = emptyList(),
) {
    val artistLine: String
        get() = artists.joinToString(", ") { it.name }.ifBlank { "Unknown Artist" }

    val effectiveSource: String
        get() = when {
            source.isNotEmpty() -> source
            id.startsWith("sc:") -> "soundcloud"
            id.startsWith("ytv:") -> "youtube"
            id.startsWith("spotify:") -> "spotify"
            id.startsWith("yt:") || id.startsWith("ytm:") || videoId.isNotEmpty() -> "ytmusic"
            id.startsWith("local:") -> "local"
            id.startsWith("podcast:") -> "podcast"
            id.startsWith("radio:") -> "radio"
            else -> "unknown"
        }

    val isSoundCloud: Boolean
        get() = effectiveSource == "soundcloud"

    val isRegularYouTube: Boolean
        get() = effectiveSource == "youtube"

    val isLocal: Boolean
        get() = effectiveSource == "local"
}

@Serializable
data class Album(
    val id: String,
    val name: String,
    val artists: List<ArtistRef> = emptyList(),
    val images: List<ImageRef> = emptyList(),
    val primaryType: String = "Album",
    val releaseDate: String = "",
    val label: String = "",
    val totalTracks: Int = 0,
    val tracks: List<Track> = emptyList(),
    val releaseId: String = "",
) {
    val artistLine: String
        get() = artists.joinToString(", ") { it.name }
}

@Serializable
data class Artist(
    val id: String,
    val name: String,
    val images: List<ImageRef> = emptyList(),
    val listenCount: Long = 0L,
)

@Serializable
data class Playlist(
    val id: String,
    val name: String,
    val description: String = "",
    val images: List<ImageRef> = emptyList(),
    val ownerId: String = "",
    val ownerName: String = "",
    val totalTracks: Int = 0,
    val countKnown: Boolean = true,
    val owned: Boolean = false,
    val editable: Boolean = false,
    val addedAtSec: Long = 0L,
    val durationMs: Long = 0L,
)

@Serializable
data class PlaylistFolder(
    val id: String,
    val name: String,
    val parentId: String = "",
    val playlistCount: Int = 0,
)

@Serializable
data class PlaylistTree(
    val folders: List<PlaylistFolder> = emptyList(),
    val folderOf: Map<String, String> = emptyMap(),
)

@Serializable
data class PodcastShowRef(
    val id: String,
    val name: String,
    val publisher: String = "",
    val description: String = "",
    val images: List<ImageRef> = emptyList(),
)

@Serializable
data class UserSearchRef(
    val id: String,
    val username: String,
    val name: String,
    val images: List<ImageRef> = emptyList(),
)

@Serializable
data class MoodCategory(
    val title: String,
    val params: String,
    val browseId: String = "FEmusic_moods_and_genres_category",
    val accentArgb: Long = 0L,
)

@Serializable
data class MoodSection(
    val title: String,
    val items: List<MoodCategory> = emptyList(),
)

@Serializable
enum class LibrarySortMode { RECENT, ADDED, ALPHABETICAL, CREATOR }

@Serializable
enum class CardKind { TRACK, ALBUM, ARTIST, PLAYLIST, PODCAST, PROFILE }

@Serializable
data class CardItem(
    val kind: CardKind,
    val id: String,
    val title: String,
    val subtitle: String = "",
    val images: List<ImageRef> = emptyList(),
    val track: Track? = null,
    val artists: List<ArtistRef> = emptyList(),
)

@Serializable
data class Shelf(
    val id: String = "",
    val title: String,
    val label: String = "",
    val items: List<CardItem> = emptyList(),
)

data class Page<T>(
    val items: List<T>,
    val offset: Int = 0,
    val total: Int = 0,
    val nextOffset: Int = 0,
    val hasMore: Boolean = false,
)

data class SearchResults(
    val topResult: String = "",
    val tracks: List<Track> = emptyList(),
    val albums: List<Album> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val podcasts: List<PodcastShowRef> = emptyList(),
    val profiles: List<UserSearchRef> = emptyList(),
)

data class PublicUserProfile(
    val id: String,
    val username: String,
    val name: String,
    val imageUrl: String = "",
    val followersCount: Long = 0L,
    val followingCount: Long = 0L,
    val publicPlaylists: List<Playlist> = emptyList(),
)

data class ArtistPageData(
    val artist: Artist,
    val banner: List<ImageRef> = emptyList(),
    val monthlyListeners: Long = 0L,
    val followers: Long = 0L,
    val verified: Boolean = false,
    val bio: String = "",
    val topTracks: List<Track> = emptyList(),
    val albums: List<Album> = emptyList(),
    val singles: List<Album> = emptyList(),
    val similar: List<Artist> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
)

data class UserProfile(
    val id: String = "",
    val name: String = "",
    val username: String = "",
    val imageUrl: String = "",
) {
    val valid: Boolean get() = id.isNotEmpty()
}

fun formatDurationMs(ms: Int): String {
    if (ms <= 0) return "0:00"
    val totalSec = ms / 1000
    val hours = totalSec / 3600
    val minutes = (totalSec % 3600) / 60
    val seconds = totalSec % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(java.util.Locale.US, hours, minutes, seconds)
    } else {
        "%d:%02d".format(java.util.Locale.US, minutes, seconds)
    }
}
