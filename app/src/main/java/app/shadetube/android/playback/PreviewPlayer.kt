package app.shadetube.android.playback

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.Track
import app.shadetube.android.youtube.InnerTubeClient
import app.shadetube.android.youtube.MatchService
import app.shadetube.android.youtube.SponsorBlockClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class PreviewUiState(
    val track: Track? = null,
    val isLoading: Boolean = false,
    val isPlaying: Boolean = false,
    val progressFraction: Float = 0f,
    val remainingSec: Int = 20,
) {
    val active: Boolean get() = track != null
}

/**
 * 20-second Hold-to-Preview player (port of upstream PreviewPlayer):
 * Starts at ~35% into the track (skipping SponsorBlock segments), smoothly ducks the main player
 * (250 ms out / 400 ms in) without disturbing the main queue, position, history, or scrobbling.
 */
@OptIn(UnstableApi::class)
class PreviewPlayer(
    private val context: Context,
    private val http: HttpClient,
    private val matchService: MatchService,
    private val sponsorBlock: SponsorBlockClient,
) {
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(PreviewUiState())
    val state: StateFlow<PreviewUiState> = _state.asStateFlow()

    private var player: ExoPlayer? = null
    private var previewJob: Job? = null
    private var duckRampJob: Job? = null
    private var activeDuckCallback: ((Float) -> Unit)? = null
    private var generation = 0L

    fun startPreview(track: Track, setMainVolume: (Float) -> Unit) {
        if (!track.playable) return
        val gen = ++generation
        previewJob?.cancel()
        activeDuckCallback = setMainVolume
        _state.value = PreviewUiState(track = track, isLoading = true, isPlaying = false, progressFraction = 0f, remainingSec = 20)

        previewJob = mainScope.launch {
            val resolved = runCatching {
                matchService.resolveForPlayback(track, lowQuality = true, refresh = false)
            }.getOrNull()
            if (gen != generation || resolved == null) {
                if (gen == generation) stopPreview()
                return@launch
            }

            // Pick start position around 35% of duration, skipping any overlapping SponsorBlock segment
            val durationMs = (track.durationMs.takeIf { it > 0 } ?: (resolved.match.durationSec * 1000)).toLong()
            var startMs = if (durationMs > 30_000L) (durationMs * 0.35).toLong() else 0L
            val sbSegments = if (resolved.match.videoId.isNotEmpty() &&
                !resolved.match.videoId.startsWith("sc:") &&
                !resolved.match.videoId.startsWith("local:")
            ) {
                runCatching { sponsorBlock.fetchSegments(resolved.match.videoId) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val normalized = SponsorBlockClient.normalize(sbSegments, durationMs)
            for (seg in normalized) {
                if (startMs in seg.startMs until seg.endMs) {
                    startMs = seg.endMs
                }
            }
            if (durationMs > 0L && startMs > durationMs - 8_000L) {
                startMs = (durationMs * 0.15).toLong().coerceAtLeast(0L)
            }

            if (gen != generation) return@launch

            val exo = ensurePlayer()
            rampMainVolume(from = 1.0f, to = 0.08f, durationMs = 250L, setMainVolume = setMainVolume)
            exo.setMediaItem(MediaItem.fromUri(Uri.parse(resolved.stream.url)), startMs)
            exo.volume = 0.92f
            exo.prepare()
            exo.play()

            val startedAt = System.currentTimeMillis()
            while (isActive && gen == generation) {
                val elapsed = System.currentTimeMillis() - startedAt
                if (elapsed >= PREVIEW_DURATION_MS) break
                val frac = (elapsed.toFloat() / PREVIEW_DURATION_MS.toFloat()).coerceIn(0f, 1f)
                val remSec = (((PREVIEW_DURATION_MS - elapsed) + 999L) / 1000L).toInt().coerceIn(0, 20)
                _state.value = PreviewUiState(
                    track = track,
                    isLoading = exo.playbackState == Player.STATE_BUFFERING,
                    isPlaying = exo.isPlaying,
                    progressFraction = frac,
                    remainingSec = remSec,
                )
                delay(100L)
            }
            if (gen == generation) {
                stopPreview()
            }
        }
    }

    fun stopPreview() {
        generation++
        previewJob?.cancel()
        previewJob = null
        runCatching {
            player?.stop()
            player?.clearMediaItems()
        }
        val restoreCb = activeDuckCallback
        activeDuckCallback = null
        if (restoreCb != null) {
            rampMainVolume(from = 0.08f, to = 1.0f, durationMs = 400L, setMainVolume = restoreCb)
        }
        _state.value = PreviewUiState()
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val okHttpFactory = OkHttpDataSource.Factory(http.callFactory)
            .setUserAgent(InnerTubeClient.VISIONOS_USER_AGENT)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(okHttpFactory))
            .setAudioAttributes(audioAttrs, false) // Don't steal audio focus from main player
            .build().also { player = it }
    }

    private fun rampMainVolume(from: Float, to: Float, durationMs: Long, setMainVolume: (Float) -> Unit) {
        duckRampJob?.cancel()
        duckRampJob = mainScope.launch {
            val steps = 10
            val stepDelay = (durationMs / steps).coerceAtLeast(15L)
            for (i in 1..steps) {
                val u = i.toFloat() / steps.toFloat()
                setMainVolume(from + (to - from) * u)
                delay(stepDelay)
            }
            setMainVolume(to)
        }
    }

    fun release() {
        stopPreview()
        runCatching { player?.release() }
        player = null
    }

    companion object {
        const val PREVIEW_DURATION_MS = 20_000L
    }
}
