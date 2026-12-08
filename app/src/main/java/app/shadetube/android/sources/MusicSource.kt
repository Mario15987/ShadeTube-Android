package app.shadetube.android.sources

import app.shadetube.android.model.Album
import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.Page
import app.shadetube.android.model.PlaybackVariant
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import app.shadetube.android.smart.PlaybackRadioSeed
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
enum class MusicSourceId(
    val code: String,
    val displayName: String,
    val shortBadge: String,
    val supportsStreamFallback: Boolean = false,
    val isOffline: Boolean = false,
) {
    SPOTIFY("spotify", "Spotify", "SP", supportsStreamFallback = false),
    YTMUSIC("ytmusic", "YT Music", "YTM", supportsStreamFallback = true),
    YOUTUBE("youtube", "YouTube", "YT", supportsStreamFallback = true),
    SOUNDCLOUD("soundcloud", "SoundCloud", "SC", supportsStreamFallback = true),
    LOCAL("local", "Local Files", "LOC", supportsStreamFallback = true, isOffline = true);

    companion object {
        fun fromCode(raw: String?): MusicSourceId? {
            if (raw.isNullOrBlank()) return null
            val norm = raw.trim().lowercase(Locale.ROOT)
            return entries.firstOrNull { it.code == norm || it.name.lowercase(Locale.ROOT) == norm }
        }
    }
}

/**
 * Pure, JVM-testable priority & enablement policy for modular music sources.
 */
object MusicSourcePolicy {
    val DEFAULT_PRIORITY: List<MusicSourceId> = listOf(
        MusicSourceId.SPOTIFY,
        MusicSourceId.YTMUSIC,
        MusicSourceId.YOUTUBE,
        MusicSourceId.SOUNDCLOUD,
        MusicSourceId.LOCAL,
    )

    val DEFAULT_ENABLED: Set<MusicSourceId> = DEFAULT_PRIORITY.toSet()

    fun normalizePriority(raw: List<MusicSourceId>): List<MusicSourceId> {
        val out = LinkedHashSet<MusicSourceId>(DEFAULT_PRIORITY.size)
        for (id in raw) out.add(id)
        for (id in DEFAULT_PRIORITY) out.add(id)
        return out.toList()
    }

    fun parsePriorityCsv(csv: String?): List<MusicSourceId> {
        if (csv.isNullOrBlank()) return DEFAULT_PRIORITY
        val parsed = csv.split(',').mapNotNull { MusicSourceId.fromCode(it) }
        return normalizePriority(parsed)
    }

    fun formatPriorityCsv(priority: List<MusicSourceId>): String =
        normalizePriority(priority).joinToString(",") { it.code }

    fun parseEnabledCsv(csv: String?): Set<MusicSourceId> {
        if (csv == null) return DEFAULT_ENABLED
        val parsed = csv.split(',').mapNotNull { MusicSourceId.fromCode(it) }.toSet()
        // Never allow an empty set — keep at least YT Music enabled as safe fallback
        return parsed.ifEmpty { setOf(MusicSourceId.YTMUSIC) }
    }

    fun formatEnabledCsv(enabled: Set<MusicSourceId>): String {
        val safe = enabled.ifEmpty { setOf(MusicSourceId.YTMUSIC) }
        return DEFAULT_PRIORITY.filter { it in safe }.joinToString(",") { it.code }
    }

    fun moveSource(priority: List<MusicSourceId>, id: MusicSourceId, delta: Int): List<MusicSourceId> {
        val list = normalizePriority(priority).toMutableList()
        val idx = list.indexOf(id)
        if (idx < 0) return list
        val target = (idx + delta).coerceIn(0, list.lastIndex)
        if (target == idx) return list
        val moved = list.removeAt(idx)
        list.add(target, moved)
        return list
    }

    fun toggleSource(enabled: Set<MusicSourceId>, id: MusicSourceId, enable: Boolean): Set<MusicSourceId> {
        val next = enabled.toMutableSet()
        if (enable) {
            next.add(id)
        } else if (next.size > 1) {
            next.remove(id)
        }
        return next
    }

    fun orderedEnabled(
        priority: List<MusicSourceId>,
        enabled: Set<MusicSourceId>,
        availabilityCheck: (MusicSourceId) -> Boolean = { true },
    ): List<MusicSourceId> {
        val safeEnabled = enabled.ifEmpty { setOf(MusicSourceId.YTMUSIC) }
        return normalizePriority(priority).filter { it in safeEnabled && availabilityCheck(it) }
    }
}

/**
 * Unified modular contract for any music catalog & playback variant provider
 * (Spotify, YouTube Music, regular YouTube, SoundCloud, Local Files, or future extensions).
 */
interface MusicSource {
    val id: MusicSourceId

    /** Returns true if this provider owns entity URIs such as track/artist/album/playlist IDs. */
    fun ownsEntityId(uri: String): Boolean

    /** Returns true if this provider is currently usable (e.g., signed in for Spotify). */
    fun isAvailable(): Boolean = true

    suspend fun home(): List<Shelf> = emptyList()

    suspend fun search(query: String, limit: Int = 20): SearchResults = SearchResults()

    suspend fun playlistTracks(uri: String, offset: Int = 0, limit: Int = 100): Pair<Page<Track>, Playlist> {
        throw UnsupportedOperationException("Playlist loading not supported by ${id.displayName}")
    }

    suspend fun album(uri: String): Album {
        throw UnsupportedOperationException("Album loading not supported by ${id.displayName}")
    }

    suspend fun artistPage(uri: String): ArtistPageData {
        throw UnsupportedOperationException("Artist page not supported by ${id.displayName}")
    }

    /** Generates similar/radio tracks for a seed owned by this provider. */
    suspend fun radio(seed: PlaybackRadioSeed, limit: Int = 25): List<Track> = emptyList()

    /** Finds playable variants in this source matching a track (used by Variant Picker & Fallback). */
    suspend fun findVariants(track: Track, manualQuery: String = "", limit: Int = 12): List<PlaybackVariant> =
        emptyList()
}
