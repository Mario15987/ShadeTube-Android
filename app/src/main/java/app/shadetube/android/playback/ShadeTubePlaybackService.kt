package app.shadetube.android.playback

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import app.shadetube.android.offline.LocalLibraryScanner
import app.shadetube.android.offline.PodcastRepository
import app.shadetube.android.smart.RadioAndStationsRepository
import java.io.File
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import app.shadetube.android.MainActivity
import app.shadetube.android.ShadeTubeApp
import app.shadetube.android.audio.AutoMixPlan
import app.shadetube.android.audio.AutoMixPlanner
import app.shadetube.android.audio.BeatGridAnalysis
import app.shadetube.android.audio.ShadeTubeAudioProcessor
import app.shadetube.android.audio.ShadeTubeAudioProcessorChain
import app.shadetube.android.audio.TransitionMode
import app.shadetube.android.core.CallFocusMode
import app.shadetube.android.youtube.InnerTubeClient
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@OptIn(UnstableApi::class)
class ShadeTubePlaybackService : MediaLibraryService() {
    private var mediaLibrarySession: MediaLibrarySession? = null
    private var mainPlayer: ExoPlayer? = null
    private var deckBPlayer: ExoPlayer? = null
    private lateinit var mainAudioProcessor: ShadeTubeAudioProcessor
    private lateinit var deckBAudioProcessor: ShadeTubeAudioProcessor

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var transitionMonitorJob: Job? = null
    private var activeFadeJob: Job? = null
    private var tempoRampJob: Job? = null

    private var retriedTrackId: String? = null
    private var duckMultiplier: Float = 1.0f
    private var callFocusMultiplier: Float = 1.0f
    private var fadeMainGain: Float = 1.0f
    private var pausedByCallFocus: Boolean = false
    private var silentTailSinceMs: Long = -1L
    private var transitioningForTrackId: String? = null

    private val beatGridCache = ConcurrentHashMap<String, BeatGridAnalysis>()
    private val analyzingIds = ConcurrentHashMap.newKeySet<String>()

    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        val container = (application as ShadeTubeApp).container
        val focusMode = container.settings.settings.value.callFocusMode
        val p = mainPlayer ?: return@OnAudioFocusChangeListener
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                if (focusMode != CallFocusMode.NOTHING && p.isPlaying) {
                    p.pause()
                    pausedByCallFocus = false
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                when (focusMode) {
                    CallFocusMode.PAUSE -> {
                        if (p.isPlaying) {
                            pausedByCallFocus = true
                            p.pause()
                        }
                    }
                    CallFocusMode.DUCK -> {
                        callFocusMultiplier = 0.22f
                        applyMainVolume()
                    }
                    CallFocusMode.NOTHING -> Unit
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                when (focusMode) {
                    CallFocusMode.DUCK -> {
                        callFocusMultiplier = 0.22f
                        applyMainVolume()
                    }
                    CallFocusMode.PAUSE -> {
                        if (p.isPlaying) {
                            pausedByCallFocus = true
                            p.pause()
                        }
                    }
                    CallFocusMode.NOTHING -> Unit
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                callFocusMultiplier = 1.0f
                applyMainVolume()
                if (pausedByCallFocus) {
                    pausedByCallFocus = false
                    p.play()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val container = (application as ShadeTubeApp).container
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        mainAudioProcessor = ShadeTubeAudioProcessor(container.audioDspHub, enableSpectrumTap = true)
        deckBAudioProcessor = ShadeTubeAudioProcessor(container.audioDspHub, enableSpectrumTap = false)

        val cacheDataSourceFactory = buildCacheDataSourceFactory(container)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val player = ExoPlayer.Builder(this, buildDspRenderersFactory(mainAudioProcessor))
            .setMediaSourceFactory(DefaultMediaSourceFactory(cacheDataSourceFactory))
            .setAudioAttributes(audioAttrs, false) // Managed explicitly via focusChangeListener & CallFocusMode
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        mainPlayer = player

        val secondary = ExoPlayer.Builder(this, buildDspRenderersFactory(deckBAudioProcessor))
            .setMediaSourceFactory(DefaultMediaSourceFactory(cacheDataSourceFactory))
            .setAudioAttributes(audioAttrs, false)
            .build()
        deckBPlayer = secondary

        container.serviceBridge.registerVolumeDuckHandler { vol ->
            Handler(Looper.getMainLooper()).post {
                duckMultiplier = vol.coerceIn(0f, 1f)
                applyMainVolume()
            }
        }

        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?,
            ) {
                val codecName = when {
                    format.codecs?.contains("opus", ignoreCase = true) == true ||
                        format.sampleMimeType?.contains("opus", ignoreCase = true) == true -> "OPUS"
                    format.codecs?.contains("mp4a", ignoreCase = true) == true ||
                        format.sampleMimeType?.contains("mp4a", ignoreCase = true) == true -> "AAC"
                    format.sampleMimeType?.contains("flac", ignoreCase = true) == true -> "FLAC"
                    format.sampleMimeType?.contains("mpeg", ignoreCase = true) == true -> "MP3"
                    else -> format.codecs?.uppercase() ?: format.sampleMimeType?.substringAfter('/')?.uppercase().orEmpty()
                }
                val bitrateKbps = if (format.bitrate > 0) format.bitrate / 1000 else 0
                container.serviceBridge.publishFormat(
                    LiveAudioFormat(
                        codec = codecName,
                        sampleRateHz = format.sampleRate.coerceAtLeast(0),
                        channelCount = format.channelCount.coerceAtLeast(0),
                        bitrateKbps = bitrateKbps,
                    ),
                )
            }
        })

        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) {
                    requestFocusIfNeeded()
                } else {
                    pausedByCallFocus = false
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    startTransitionMonitor(container)
                } else {
                    if (activeFadeJob?.isActive != true) {
                        stopTransitionMonitor()
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    container.serviceBridge.markRetrying(null)
                    player.currentMediaItem?.mediaId?.let { container.serviceBridge.clearFailureFor(it) }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val currentItem = player.currentMediaItem ?: return
                val trackId = currentItem.mediaId
                val cause = error.cause
                val isHttpRefusal = cause is HttpDataSource.InvalidResponseCodeException &&
                    cause.responseCode in setOf(403, 404, 410)
                if (isHttpRefusal && retriedTrackId != trackId) {
                    retriedTrackId = trackId
                    container.serviceBridge.markRetrying(trackId)
                    val meta = container.trackRegistry.resolvedMeta.value[trackId]
                    if (meta != null) {
                        container.matchService.forgetStream(meta.match.videoId)
                    }
                    container.trackRegistry.markRefresh(trackId)
                    container.audioCache.evictTrack(trackId)
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    val idx = player.currentMediaItemIndex
                    player.seekTo(idx, pos)
                    player.prepare()
                    player.play()
                } else {
                    container.serviceBridge.markRetrying(null)
                    val existing = container.serviceBridge.lastFailureSignal.value
                    val hasFreshResolvingSignal = existing != null &&
                        existing.trackId == trackId &&
                        System.currentTimeMillis() - existing.timestampMs < 8_000L
                    if (!hasFreshResolvingSignal) {
                        val meta = container.trackRegistry.resolvedMeta.value[trackId]
                        val deepest = unwrapCause(error)
                        val detail = when (cause) {
                            is HttpDataSource.InvalidResponseCodeException ->
                                "HTTP ${cause.responseCode} (${cause.responseMessage ?: "stream refused"})"
                            else -> deepest.message?.takeIf { it.isNotBlank() }
                                ?: error.message?.takeIf { it.isNotBlank() }
                                ?: error.errorCodeName
                        }
                        container.serviceBridge.reportFailure(
                            ServiceFailureSignal(
                                trackId = trackId,
                                sourceLabel = meta?.stream?.source ?: meta?.match?.sourceId.orEmpty(),
                                mediaId = meta?.match?.videoId.orEmpty(),
                                errorCode = error.errorCode,
                                errorName = error.errorCodeName,
                                exceptionClass = deepest.javaClass.simpleName,
                                detail = detail,
                            ),
                        )
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                retriedTrackId = null
                container.serviceBridge.markRetrying(null)
                silentTailSinceMs = -1L
                if (transitioningForTrackId != null && reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                    cancelActiveTransition(container)
                }
                val id = mediaItem?.mediaId
                if (id != null && container.settings.settings.value.transitionMode == TransitionMode.AUTOMIX) {
                    scheduleBeatGridAnalysis(container, id)
                    val nextIdx = player.nextMediaItemIndex
                    if (nextIdx != C.INDEX_UNSET) {
                        scheduleBeatGridAnalysis(container, player.getMediaItemAt(nextIdx).mediaId)
                    }
                }
            }
        })

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_NOW_PLAYING, true)
        }
        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, player, LibrarySessionCallback(container))
            .setSessionActivity(sessionActivity)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_WIDGET_PLAY_PAUSE -> mainPlayer?.let { p ->
                if (p.isPlaying) p.pause() else {
                    if (p.playbackState == Player.STATE_IDLE) p.prepare()
                    p.play()
                }
            }
            ACTION_WIDGET_NEXT -> mainPlayer?.let { p ->
                if (p.hasNextMediaItem()) {
                    p.seekToNextMediaItem()
                    p.play()
                }
            }
            ACTION_WIDGET_PREV -> mainPlayer?.let { p ->
                if (p.currentPosition > 3000L || !p.hasPreviousMediaItem()) p.seekTo(0L)
                else p.seekToPreviousMediaItem()
                p.play()
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun buildDspRenderersFactory(processor: ShadeTubeAudioProcessor): DefaultRenderersFactory {
        return object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setAudioProcessorChain(ShadeTubeAudioProcessorChain(processor))
                    .build()
            }
        }
    }

    private fun buildCacheDataSourceFactory(container: app.shadetube.android.AppContainer): DataSource.Factory {
        val okHttpFactory = OkHttpDataSource.Factory(container.http.callFactory)
            .setUserAgent(InnerTubeClient.VISIONOS_USER_AGENT)
        val localOrHttpFactory = DefaultDataSource.Factory(this, okHttpFactory)

        val resolvingRemoteFactory = ResolvingDataSource.Factory(localOrHttpFactory) { dataSpec: DataSpec ->
            val trackId = TrackRegistry.trackIdFromUri(dataSpec.uri)
            if (trackId == null) {
                dataSpec
            } else {
                val track = container.trackRegistry.get(trackId)
                    ?: throw IOException("Unknown track in registry: $trackId")
                val refresh = container.trackRegistry.consumeRefresh(trackId)
                val lowQuality = container.settings.settings.value.dataSaver
                val resolved = try {
                    runBlocking {
                        container.matchService.resolveForPlayback(track, lowQuality, refresh)
                    }
                } catch (e: Exception) {
                    val pinned = container.matchService.cachedMatch(trackId)
                    val deepest = unwrapCause(e)
                    container.serviceBridge.reportFailure(
                        ServiceFailureSignal(
                            trackId = trackId,
                            sourceLabel = pinned?.sourceId ?: track.source,
                            mediaId = pinned?.videoId ?: track.videoId,
                            errorCode = 0,
                            errorName = deepest.javaClass.simpleName,
                            exceptionClass = deepest.javaClass.simpleName,
                            detail = deepest.message?.takeIf { it.isNotBlank() }
                                ?: e.message?.takeIf { it.isNotBlank() }
                                ?: "Failed to resolve stream",
                        ),
                    )
                    throw IOException(e.message ?: "Failed to resolve stream", e)
                }
                container.serviceBridge.clearFailureFor(trackId)
                container.trackRegistry.recordResolved(trackId, resolved.match, resolved.stream)
                if (resolved.stream.source == "local") {
                    val entity = runBlocking { container.database.localTrackDao().getById(resolved.match.videoId) }
                        ?: throw IOException("Local track variant missing: ${resolved.match.videoId}")
                    dataSpec.withUri(Uri.parse(entity.contentUri))
                } else {
                    dataSpec.withUri(Uri.parse(resolved.stream.url))
                }
            }
        }

        val cachedRemoteFactory = CacheDataSource.Factory()
            .setCache(container.audioCache.cache)
            .setUpstreamDataSourceFactory(resolvingRemoteFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        return DataSource.Factory {
            object : DataSource {
                private var delegate: DataSource? = null
                private val listeners = mutableListOf<TransferListener>()

                override fun addTransferListener(transferListener: TransferListener) {
                    listeners.add(transferListener)
                    delegate?.addTransferListener(transferListener)
                }

                override fun open(dataSpec: DataSpec): Long {
                    val trackId = TrackRegistry.trackIdFromUri(dataSpec.uri)
                    val (ds, resolvedSpec) = if (trackId != null) {
                        resolveDirectOrRemote(container, trackId, dataSpec, localOrHttpFactory, cachedRemoteFactory)
                    } else if (dataSpec.uri.scheme == "content" || dataSpec.uri.scheme == "file") {
                        localOrHttpFactory.createDataSource() to dataSpec
                    } else {
                        cachedRemoteFactory.createDataSource() to dataSpec
                    }
                    listeners.forEach { ds.addTransferListener(it) }
                    delegate = ds
                    return ds.open(resolvedSpec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    delegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

                override fun getUri(): Uri? = delegate?.uri

                override fun close() {
                    delegate?.close()
                    delegate = null
                }
            }
        }
    }

    private fun resolveDirectOrRemote(
        container: app.shadetube.android.AppContainer,
        trackId: String,
        dataSpec: DataSpec,
        localOrHttpFactory: DefaultDataSource.Factory,
        cachedRemoteFactory: CacheDataSource.Factory,
    ): Pair<DataSource, DataSpec> {
        // 1. Local SAF file (native local track OR manually pinned local variant for an online track)
        if (trackId.startsWith(LocalLibraryScanner.LOCAL_TRACK_PREFIX)) {
            val entity = runBlocking { container.database.localTrackDao().getById(trackId) }
                ?: throw IOException("Local track missing: $trackId")
            return localOrHttpFactory.createDataSource() to dataSpec.withUri(Uri.parse(entity.contentUri))
        }
        val pinnedLocal = container.matchService.cachedMatch(trackId)
            ?.takeIf { it.sourceId == "local" && it.videoId.startsWith(LocalLibraryScanner.LOCAL_TRACK_PREFIX) }
        if (pinnedLocal != null) {
            val entity = runBlocking { container.database.localTrackDao().getById(pinnedLocal.videoId) }
            if (entity != null) {
                return localOrHttpFactory.createDataSource() to dataSpec.withUri(Uri.parse(entity.contentUri))
            }
        }
        // 2. Podcast / Audiobook episode (local download or direct RSS audio URL)
        if (trackId.startsWith(PodcastRepository.PODCAST_TRACK_PREFIX)) {
            val epId = trackId.removePrefix(PodcastRepository.PODCAST_TRACK_PREFIX)
            val ep = runBlocking { container.database.podcastDao().getEpisode(epId) }
                ?: throw IOException("Episode missing: $epId")
            val localFile = ep.localFilePath.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.exists() }
            val uri = if (localFile != null) Uri.fromFile(localFile) else Uri.parse(ep.audioUrl)
            return localOrHttpFactory.createDataSource() to dataSpec.withUri(uri)
        }
        // 2b. Internet Radio live stream (stream URL stored in Track.album.id)
        if (trackId.startsWith(RadioAndStationsRepository.RADIO_TRACK_PREFIX)) {
            val streamUrl = container.trackRegistry.get(trackId)?.album?.id
                ?: throw IOException("Radio station URL missing: $trackId")
            return localOrHttpFactory.createDataSource() to dataSpec.withUri(Uri.parse(streamUrl))
        }
        // 3. Offline downloaded track (zero network)
        val offlineFile = runBlocking { container.downloadManager.getCompletedFile(trackId) }
        if (offlineFile != null) {
            return localOrHttpFactory.createDataSource() to dataSpec.withUri(Uri.fromFile(offlineFile))
        }
        // 4. Online cached stream via YouTube / Piped / Invidious / SoundCloud
        return cachedRemoteFactory.createDataSource() to dataSpec
    }

    private fun unwrapCause(t: Throwable): Throwable {
        var cur = t
        var depth = 0
        while (cur.cause != null && depth < 8) {
            val next = cur.cause!!
            if (next is app.shadetube.android.youtube.TrackUnavailableException ||
                next is app.shadetube.android.youtube.VideoUnplayableException ||
                next is app.shadetube.android.youtube.StreamRefusedError ||
                next is app.shadetube.android.youtube.NoMatchError ||
                next is app.shadetube.android.youtube.RateLimitException
            ) {
                return next
            }
            cur = next
            depth++
        }
        return cur
    }

    private fun applyMainVolume() {
        mainPlayer?.volume = (fadeMainGain * duckMultiplier * callFocusMultiplier).coerceIn(0f, 1f)
    }

    private fun requestFocusIfNeeded() {
        val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                PlatformAudioAttributes.Builder()
                    .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                    .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
            .also { audioFocusRequest = it }
        audioManager.requestAudioFocus(req)
    }

    private fun startTransitionMonitor(container: app.shadetube.android.AppContainer) {
        if (transitionMonitorJob?.isActive == true) return
        transitionMonitorJob = serviceScope.launch {
            while (isActive) {
                checkDualDeckTransition(container)
                delay(150L)
            }
        }
    }

    private fun stopTransitionMonitor() {
        transitionMonitorJob?.cancel()
        transitionMonitorJob = null
    }

    private fun checkDualDeckTransition(container: app.shadetube.android.AppContainer) {
        val p = mainPlayer ?: return
        if (!p.isPlaying || p.repeatMode == Player.REPEAT_MODE_ONE) return
        val settings = container.settings.settings.value
        val mode = settings.transitionMode
        if (mode == TransitionMode.GAPLESS) return
        if (activeFadeJob?.isActive == true) return

        val nextIdx = p.nextMediaItemIndex
        if (nextIdx == C.INDEX_UNSET) return
        val curItem = p.currentMediaItem ?: return
        val nextItem = p.getMediaItemAt(nextIdx)
        val curId = curItem.mediaId
        if (curId == transitioningForTrackId) return

        val durMs = p.duration
        val posMs = p.currentPosition
        if (durMs <= 16_000L || posMs < 4_000L) return
        val remainingMs = durMs - posMs

        val curTrack = container.trackRegistry.get(curId)
        val nextTrack = container.trackRegistry.get(nextItem.mediaId)

        // Same-album gapless protection in SMART & AUTOMIX modes
        if ((mode == TransitionMode.SMART || mode == TransitionMode.AUTOMIX) &&
            curTrack != null && nextTrack != null &&
            curTrack.album.id.isNotEmpty() && curTrack.album.id == nextTrack.album.id
        ) {
            return
        }

        // SMART mode: detect trailing silence (<-50 dBFS for >= 1.5s within final 20s)
        if (mode == TransitionMode.SMART && remainingMs in 2_000L..AutoMixPlanner.SILENT_TAIL_WINDOW_MS) {
            val peak = container.audioDspHub.currentPeakAbs
            val now = System.currentTimeMillis()
            if (peak < AutoMixPlanner.SILENCE_THRESHOLD) {
                if (silentTailSinceMs < 0L) silentTailSinceMs = now
                if (now - silentTailSinceMs >= AutoMixPlanner.SILENT_TAIL_MS) {
                    silentTailSinceMs = -1L
                    launchCrossfade(
                        container = container,
                        curId = curId,
                        nextIdx = nextIdx,
                        nextItem = nextItem,
                        overlapMs = 2_500L,
                        plan = null,
                        label = "Smart Skip Silence",
                    )
                    return
                }
            } else {
                silentTailSinceMs = -1L
            }
        }

        // AUTOMIX mode: check beat-grid plan
        if (mode == TransitionMode.AUTOMIX) {
            val outGrid = beatGridCache[curId]
            val inGrid = beatGridCache[nextItem.mediaId]
            if (outGrid != null && inGrid != null) {
                val plan = AutoMixPlanner.planTransition(
                    outgoing = outGrid,
                    incoming = inGrid,
                    outgoingDurationSec = durMs / 1000.0,
                    incomingDurationSec = ((nextTrack?.durationMs ?: 180_000) / 1000.0).coerceAtLeast(30.0),
                )
                if (plan != null && posMs / 1000.0 >= plan.outgoingStartSec) {
                    launchCrossfade(
                        container = container,
                        curId = curId,
                        nextIdx = nextIdx,
                        nextItem = nextItem,
                        overlapMs = (plan.overlapSec * 1000.0).toLong().coerceIn(4_000L, 24_500L),
                        plan = plan,
                        label = "AutoMix • ${plan.bars} bars",
                    )
                    return
                }
            }
        }

        // Standard CROSSFADE (and fallback for SMART / AUTOMIX when no beat-grid plan applies)
        val crossfadeMs = settings.crossfadeDurationSec * 1000L
        if (remainingMs in 600L..crossfadeMs) {
            launchCrossfade(
                container = container,
                curId = curId,
                nextIdx = nextIdx,
                nextItem = nextItem,
                overlapMs = remainingMs.coerceAtMost(crossfadeMs),
                plan = null,
                label = if (mode == TransitionMode.CROSSFADE) "Crossfade" else "Smart Crossfade",
            )
        }
    }

    private fun launchCrossfade(
        container: app.shadetube.android.AppContainer,
        curId: String,
        nextIdx: Int,
        nextItem: MediaItem,
        overlapMs: Long,
        plan: AutoMixPlan?,
        label: String,
    ) {
        val p = mainPlayer ?: return
        val deckB = deckBPlayer ?: return
        transitioningForTrackId = curId
        container.serviceBridge.publishTransition(label)

        activeFadeJob?.cancel()
        activeFadeJob = serviceScope.launch {
            try {
                val inStartMs = ((plan?.incomingStartSec ?: 0.0) * 1000.0).toLong().coerceAtLeast(0L)
                val userSpeed = container.settings.settings.value.playbackSpeed
                val inSpeed = ((plan?.incomingSpeed ?: 1.0f) * userSpeed).coerceIn(0.5f, 3.0f)

                deckB.setMediaItem(nextItem, inStartMs)
                deckB.playbackParameters = PlaybackParameters(inSpeed, 1.0f)
                deckB.volume = 0f
                deckB.prepare()
                deckB.play()

                // Wait briefly for Deck B to begin outputting audio (max 1.8 s)
                var waited = 0L
                while (deckB.playbackState == Player.STATE_BUFFERING && waited < 1_800L && isActive) {
                    delay(40L)
                    waited += 40L
                }
                if (deckB.playbackState == Player.STATE_IDLE || !isActive) {
                    cancelActiveTransition(container)
                    return@launch
                }

                if (plan != null) {
                    mainAudioProcessor.crossoverActive = true
                    deckBAudioProcessor.crossoverActive = true
                }

                val effectiveOverlap = overlapMs.coerceAtLeast(800L)
                val startWall = System.currentTimeMillis()
                while (isActive) {
                    val elapsed = System.currentTimeMillis() - startWall
                    val u = (elapsed.toDouble() / effectiveOverlap.toDouble()).coerceIn(0.0, 1.0)
                    if (plan != null) {
                        val gains = AutoMixPlanner.mixGainsAt(plan, elapsed / 1000.0)
                        mainAudioProcessor.crossoverLowGain = gains[0]
                        mainAudioProcessor.crossoverHighGain = gains[1]
                        deckBAudioProcessor.crossoverLowGain = gains[2]
                        deckBAudioProcessor.crossoverHighGain = gains[3]
                        fadeMainGain = 1.0f
                        applyMainVolume()
                        deckB.volume = (duckMultiplier * callFocusMultiplier).coerceIn(0f, 1f)
                    } else {
                        fadeMainGain = cos(u * PI * 0.5).toFloat()
                        applyMainVolume()
                        deckB.volume = (sin(u * PI * 0.5).toFloat() * duckMultiplier * callFocusMultiplier).coerceIn(0f, 1f)
                    }
                    if (u >= 1.0) break
                    delay(35L)
                }

                // Handoff to mainPlayer at Deck B's exact position to preserve MediaSession & queue
                val handoffPos = deckB.currentPosition.coerceAtLeast(inStartMs)
                mainAudioProcessor.crossoverActive = false
                deckBAudioProcessor.crossoverActive = false
                fadeMainGain = 1.0f
                applyMainVolume()

                p.seekTo(nextIdx, handoffPos)
                if (plan != null) {
                    p.playbackParameters = PlaybackParameters(inSpeed, 1.0f)
                }
                p.play()

                // Brief 60 ms overlap while mainPlayer locks onto handoff position
                delay(60L)
                deckB.stop()
                deckB.clearMediaItems()
                transitioningForTrackId = null
                container.serviceBridge.publishTransition(null)

                // Smoothly ramp incoming track tempo back to userSpeed after AutoMix
                if (plan != null && kotlin.math.abs(inSpeed - userSpeed) > 0.005f) {
                    rampSpeedBack(p, inSpeed, userSpeed, (plan.tempoRampSec * 1000.0).toLong())
                }
            } catch (_: Exception) {
                cancelActiveTransition(container)
            }
        }
    }

    private fun rampSpeedBack(player: ExoPlayer, fromSpeed: Float, toSpeed: Float, durationMs: Long) {
        tempoRampJob?.cancel()
        tempoRampJob = serviceScope.launch {
            val steps = 20
            val dt = (durationMs / steps).coerceAtLeast(50L)
            for (i in 1..steps) {
                val u = i.toFloat() / steps.toFloat()
                val s = fromSpeed + (toSpeed - fromSpeed) * u
                player.playbackParameters = PlaybackParameters(s, 1.0f)
                delay(dt)
            }
            player.playbackParameters = PlaybackParameters(toSpeed, 1.0f)
        }
    }

    private fun cancelActiveTransition(container: app.shadetube.android.AppContainer) {
        activeFadeJob?.cancel()
        activeFadeJob = null
        transitioningForTrackId = null
        mainAudioProcessor.crossoverActive = false
        deckBAudioProcessor.crossoverActive = false
        fadeMainGain = 1.0f
        applyMainVolume()
        runCatching {
            deckBPlayer?.stop()
            deckBPlayer?.clearMediaItems()
        }
        container.serviceBridge.publishTransition(null)
    }

    private fun scheduleBeatGridAnalysis(container: app.shadetube.android.AppContainer, trackId: String) {
        if (beatGridCache.containsKey(trackId) || !analyzingIds.add(trackId)) return
        ioScope.launch {
            try {
                // Check Room BPM cache first for fast metadata, or decode stream/file
                val track = container.trackRegistry.get(trackId) ?: return@launch
                val meta = container.trackRegistry.resolvedMeta.value[trackId]
                val url = meta?.stream?.url ?: runCatching {
                    container.matchService.resolve(track, lowQuality = true).stream.url
                }.getOrNull() ?: return@launch
                val grid = AudioAnalyzer.analyzeUrlOrFile(
                    sourcePathOrUrl = url,
                    headers = mapOf("User-Agent" to InnerTubeClient.VISIONOS_USER_AGENT),
                )
                if (grid != null && grid.bpm > 0.0) {
                    beatGridCache[trackId] = grid
                }
            } finally {
                analyzingIds.remove(trackId)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaLibrarySession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mainPlayer
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        val container = (application as ShadeTubeApp).container
        container.serviceBridge.registerVolumeDuckHandler(null)
        audioFocusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        serviceScope.cancel()
        ioScope.cancel()
        runCatching { deckBPlayer?.release() }
        deckBPlayer = null
        mediaLibrarySession?.run {
            player.release()
            release()
        }
        mediaLibrarySession = null
        mainPlayer = null
        super.onDestroy()
    }

    private inner class LibrarySessionCallback(
        private val container: app.shadetube.android.AppContainer,
    ) : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val root = MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("ShadeTube")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .build(),
                )
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(root, params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val items = when (parentId) {
                ROOT_ID -> listOf(
                    browsableItem(NODE_QUEUE, "Queue"),
                    browsableItem(NODE_PLAYLISTS, "Playlists"),
                )
                NODE_QUEUE -> {
                    container.playbackController.uiState.value.queue.map { t ->
                        MediaItem.Builder()
                            .setMediaId(t.id)
                            .setUri(TrackRegistry.uriForTrack(t.id))
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle(t.name)
                                    .setArtist(t.artistLine)
                                    .setAlbumTitle(t.album.name)
                                    .setIsBrowsable(false)
                                    .setIsPlayable(true)
                                    .build(),
                            )
                            .build()
                    }
                }
                NODE_PLAYLISTS -> {
                    container.spotifySession.editablePlaylists.value.map { pl ->
                        browsableItem("pl:${pl.id}", pl.name)
                    }
                }
                else -> emptyList()
            }
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
        }

        private fun browsableItem(id: String, title: String): MediaItem =
            MediaItem.Builder()
                .setMediaId(id)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(title)
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .build(),
                )
                .build()
    }

    companion object {
        const val EXTRA_OPEN_NOW_PLAYING = "open_now_playing"
        const val ACTION_WIDGET_PLAY_PAUSE = "app.shadetube.android.action.WIDGET_PLAY_PAUSE"
        const val ACTION_WIDGET_NEXT = "app.shadetube.android.action.WIDGET_NEXT"
        const val ACTION_WIDGET_PREV = "app.shadetube.android.action.WIDGET_PREV"

        private const val ROOT_ID = "shadetube_root"
        private const val NODE_QUEUE = "shadetube_queue"
        private const val NODE_PLAYLISTS = "shadetube_playlists"
    }
}
