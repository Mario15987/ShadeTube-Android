package app.shadetube.android.playback

import android.net.Uri
import app.shadetube.android.model.Track
import app.shadetube.android.youtube.AudioStreamInfo
import app.shadetube.android.youtube.YouTubeMatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

data class TrackPlaybackMeta(
    val match: YouTubeMatch,
    val stream: AudioStreamInfo,
)

class TrackRegistry {
    private val tracks = ConcurrentHashMap<String, Track>()
    private val refreshFlags = ConcurrentHashMap<String, Boolean>()

    private val _resolvedMeta = MutableStateFlow<Map<String, TrackPlaybackMeta>>(emptyMap())
    val resolvedMeta: StateFlow<Map<String, TrackPlaybackMeta>> = _resolvedMeta.asStateFlow()

    fun registerAll(list: List<Track>) {
        for (t in list) tracks[t.id] = t
    }

    fun register(track: Track) {
        tracks[track.id] = track
    }

    fun get(trackId: String): Track? = tracks[trackId]

    fun markRefresh(trackId: String) {
        refreshFlags[trackId] = true
    }

    fun consumeRefresh(trackId: String): Boolean = refreshFlags.remove(trackId) == true

    fun recordResolved(trackId: String, match: YouTubeMatch, stream: AudioStreamInfo) {
        val next = _resolvedMeta.value.toMutableMap()
        next[trackId] = TrackPlaybackMeta(match, stream)
        if (next.size > 256) {
            val firstKey = next.keys.firstOrNull()
            if (firstKey != null) next.remove(firstKey)
        }
        _resolvedMeta.value = next
    }

    fun clearResolved() {
        _resolvedMeta.value = emptyMap()
    }

    companion object {
        private const val SCHEME = "shadetube"
        private const val HOST = "track"

        fun uriForTrack(trackId: String): Uri =
            Uri.Builder().scheme(SCHEME).authority(HOST).appendPath(trackId).build()

        fun trackIdFromUri(uri: Uri): String? {
            if (uri.scheme != SCHEME || uri.host != HOST) return null
            return uri.lastPathSegment
        }
    }
}
