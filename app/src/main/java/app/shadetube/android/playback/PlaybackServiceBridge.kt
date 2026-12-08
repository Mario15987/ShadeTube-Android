package app.shadetube.android.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LiveAudioFormat(
    val codec: String = "",
    val sampleRateHz: Int = 0,
    val channelCount: Int = 0,
    val bitrateKbps: Int = 0,
) {
    val sampleRateLabel: String
        get() = when {
            sampleRateHz <= 0 -> ""
            sampleRateHz % 1000 == 0 -> "${sampleRateHz / 1000} kHz"
            else -> "%.1f kHz".format(java.util.Locale.US, sampleRateHz / 1000.0)
        }
}

data class ServiceFailureSignal(
    val trackId: String,
    val sourceLabel: String = "",
    val mediaId: String = "",
    val errorCode: Int = 0,
    val errorName: String = "",
    val exceptionClass: String = "",
    val detail: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * In-process bridge allowing ShadeTubePlaybackService (MediaLibraryService + Dual-Deck DSP)
 * to report live decoded audio format, active transitions, stream resolution/decoder errors
 * (which Media3 strips across MediaSession IPC), retry ownership, and expose volume ducking.
 */
class PlaybackServiceBridge {
    private val _liveFormat = MutableStateFlow(LiveAudioFormat())
    val liveFormat: StateFlow<LiveAudioFormat> = _liveFormat.asStateFlow()

    private val _activeTransitionLabel = MutableStateFlow<String?>(null)
    val activeTransitionLabel: StateFlow<String?> = _activeTransitionLabel.asStateFlow()

    private val _lastFailureSignal = MutableStateFlow<ServiceFailureSignal?>(null)
    val lastFailureSignal: StateFlow<ServiceFailureSignal?> = _lastFailureSignal.asStateFlow()

    private val _retryingTrackId = MutableStateFlow<String?>(null)
    val retryingTrackId: StateFlow<String?> = _retryingTrackId.asStateFlow()

    @Volatile
    private var volumeDuckHandler: ((Float) -> Unit)? = null

    fun publishFormat(format: LiveAudioFormat) {
        _liveFormat.value = format
    }

    fun publishTransition(label: String?) {
        _activeTransitionLabel.value = label
    }

    fun reportFailure(signal: ServiceFailureSignal) {
        _lastFailureSignal.value = signal
    }

    fun consumeFailureFor(trackId: String, maxAgeMs: Long = 15_000L): ServiceFailureSignal? {
        val current = _lastFailureSignal.value ?: return null
        if (current.trackId != trackId) return null
        if (System.currentTimeMillis() - current.timestampMs > maxAgeMs) return null
        _lastFailureSignal.value = null
        return current
    }

    fun clearFailureFor(trackId: String) {
        if (_lastFailureSignal.value?.trackId == trackId) {
            _lastFailureSignal.value = null
        }
    }

    fun markRetrying(trackId: String?) {
        _retryingTrackId.value = trackId
    }

    fun registerVolumeDuckHandler(handler: ((Float) -> Unit)?) {
        volumeDuckHandler = handler
    }

    fun setDuckVolume(volume: Float) {
        volumeDuckHandler?.invoke(volume.coerceIn(0f, 1f))
    }
}
