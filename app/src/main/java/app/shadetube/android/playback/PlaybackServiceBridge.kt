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

/**
 * In-process bridge allowing ShadeTubePlaybackService (MediaLibraryService + Dual-Deck DSP)
 * to report live decoded audio format, active transitions, and expose volume ducking.
 */
class PlaybackServiceBridge {
    private val _liveFormat = MutableStateFlow(LiveAudioFormat())
    val liveFormat: StateFlow<LiveAudioFormat> = _liveFormat.asStateFlow()

    private val _activeTransitionLabel = MutableStateFlow<String?>(null)
    val activeTransitionLabel: StateFlow<String?> = _activeTransitionLabel.asStateFlow()

    @Volatile
    private var volumeDuckHandler: ((Float) -> Unit)? = null

    fun publishFormat(format: LiveAudioFormat) {
        _liveFormat.value = format
    }

    fun publishTransition(label: String?) {
        _activeTransitionLabel.value = label
    }

    fun registerVolumeDuckHandler(handler: ((Float) -> Unit)?) {
        volumeDuckHandler = handler
    }

    fun setDuckVolume(volume: Float) {
        volumeDuckHandler?.invoke(volume.coerceIn(0f, 1f))
    }
}
