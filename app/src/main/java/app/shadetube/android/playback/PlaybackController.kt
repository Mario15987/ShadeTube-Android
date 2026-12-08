package app.shadetube.android.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.shadetube.android.audio.AudioDspHub
import app.shadetube.android.audio.AutoEqRepository
import app.shadetube.android.audio.DspSettingsSnapshot
import app.shadetube.android.audio.LoudnessCalculator
import app.shadetube.android.audio.PeqProfile
import app.shadetube.android.catalog.CatalogRepository
import app.shadetube.android.core.AiDjCommentaryMode
import app.shadetube.android.core.AppLanguage
import app.shadetube.android.core.LocaleSafety
import app.shadetube.android.core.SettingsRepository
import app.shadetube.android.core.SoundCloudUnavailableMode
import app.shadetube.android.audio.TransitionMode
import app.shadetube.android.db.LocalTrackEntity
import app.shadetube.android.db.PodcastEpisodeEntity
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import app.shadetube.android.offline.LocalLibraryScanner
import app.shadetube.android.offline.PodcastRepository
import app.shadetube.android.smart.AiDjEngine
import app.shadetube.android.smart.AiDjVoiceHost
import app.shadetube.android.smart.ContentFilterManager
import app.shadetube.android.smart.DjBlock
import app.shadetube.android.smart.DjLiveState
import app.shadetube.android.smart.DjSourceMode
import app.shadetube.android.smart.DjSteerAction
import app.shadetube.android.smart.PlaybackRadioSeed
import app.shadetube.android.smart.PlaybackRadioSeedKind
import app.shadetube.android.smart.PlaylistImportExport
import app.shadetube.android.smart.QueueManager
import app.shadetube.android.smart.RadioEngine
import app.shadetube.android.smart.RadioPolicy
import app.shadetube.android.smart.SavedQueueSnapshot
import app.shadetube.android.social.ListenTogetherManager
import app.shadetube.android.social.ScrobbleAndDiscordManager
import app.shadetube.android.spotify.SpotifySession
import app.shadetube.android.stats.ListeningStatsRepository
import app.shadetube.android.ui.widgets.ShadeTubeWidgetProvider
import app.shadetube.android.youtube.AudioStreamInfo
import app.shadetube.android.youtube.MatchService
import app.shadetube.android.youtube.SponsorBlockClient
import app.shadetube.android.youtube.SponsorBlockTracker
import app.shadetube.android.youtube.YouTubeMatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

data class PlaybackUiState(
    val currentTrack: Track? = null,
    val queue: List<Track> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val streamInfo: AudioStreamInfo? = null,
    val currentMatch: YouTubeMatch? = null,
    val liveFormat: LiveAudioFormat = LiveAudioFormat(),
    val activeTransitionLabel: String? = null,
    val playbackSpeed: Float = 1.0f,
    val isCached: Boolean = false,
    val sponsorBlockNotice: String? = null,
    val errorMessage: String? = null,
    val activeFailure: PlaybackFailureInfo? = null,
    val failedTracks: Map<String, PlaybackFailureInfo> = emptyMap(),
    val activeRadioLabel: String? = null,
    val isLoadingRadio: Boolean = false,
    val radioNotice: String? = null,
)

class PlaybackController(
    private val context: Context,
    private val settingsRepo: SettingsRepository,
    private val trackRegistry: TrackRegistry,
    private val matchService: MatchService,
    private val audioCache: AudioCacheManager,
    private val sponsorBlock: SponsorBlockClient,
    private val audioDspHub: AudioDspHub,
    private val autoEq: AutoEqRepository,
    private val deviceMonitor: AudioDeviceMonitor,
    private val serviceBridge: PlaybackServiceBridge,
    val previewPlayer: PreviewPlayer,
    private val catalog: CatalogRepository,
    private val podcastRepo: PodcastRepository,
    private val statsRepo: ListeningStatsRepository,
    private val scrobbler: ScrobbleAndDiscordManager,
    private val listenTogether: ListenTogetherManager,
    private val contentFilters: ContentFilterManager,
    private val queueManager: QueueManager,
    private val radioEngine: RadioEngine,
    private val aiDj: AiDjEngine,
    private val djVoiceHost: AiDjVoiceHost,
    private val spotifySession: SpotifySession,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val sessionFile = File(context.filesDir, "session_queue.json")

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    val previewState: StateFlow<PreviewUiState> = previewPlayer.state
    val diagnosticLog = PlaybackDiagnosticLog(context)

    private val _djState = MutableStateFlow(DjLiveState())
    val djState: StateFlow<DjLiveState> = _djState.asStateFlow()

    private val circuitBreaker = PlaybackCircuitBreaker()
    private var failureSeq: Long = 0L

    private var controller: MediaController? = null
    private var tickerJob: Job? = null
    private var sponsorJob: Job? = null
    private var prefetchJob: Job? = null
    private var previewResolveJob: Job? = null
    private var radioJob: Job? = null
    private var autoplayJob: Job? = null
    private var autoSkipJob: Job? = null
    private var djPreloadJob: Job? = null
    private val djBlocksByStartTrackId = LinkedHashMap<String, DjBlock>()
    private val djPlayedTrackIds = LinkedHashSet<String>()
    private var djBlockCounter: Int = 0
    private var djPreloadInFlight: Boolean = false
    private var djSavedTransitionMode: TransitionMode? = null
    private var queueGeneration: Long = 0L
    private var autoplayInFlight: Boolean = false
    private val autoplayTriedSeeds = LinkedHashSet<String>()
    private var pendingExplicitTrackId: String? = null
    private var previousActiveTrack: Track? = null
    private var lastObservedPositionMs: Long = 0L
    private val sponsorTracker = SponsorBlockTracker()
    private var sponsorLoadedVideoId: String = ""
    private var lastPodcastSaveAtMs: Long = 0L
    private var lastTrimmedUsSnapshot: Long = 0L
    private var trackedTrackId: String = ""
    private var trackedPlayMs: Long = 0L
    private var trackedScrobbled: Boolean = false
    private var trackedStartEpochSec: Long = 0L
    private var applyingRemoteSync: Boolean = false

    @Serializable
    private data class SavedSession(
        val queue: List<Track> = emptyList(),
        val index: Int = 0,
        val positionMs: Long = 0L,
    )

    init {
        connectService()
        observeResolvedMeta()
        observeDspAndPlaybackSettings()
        observeServiceBridge()
        observeDjVoiceAndSettings()
        bindDeviceWatcher()
        bindListenTogether()
    }

    private fun observeDjVoiceAndSettings() {
        scope.launch {
            djVoiceHost.isSpeaking.collect { speaking ->
                _djState.update { it.copy(isSpeaking = speaking) }
            }
        }
        scope.launch {
            settingsRepo.settings.collect { s ->
                _djState.update { it.copy(commentaryMode = s.aiDjCommentaryMode) }
                if (s.aiDjCommentaryMode != AiDjCommentaryMode.VOICE_AND_TEXT && djVoiceHost.isSpeaking.value) {
                    djVoiceHost.stop()
                }
            }
        }
    }

    private fun bindListenTogether() {
        listenTogether.onRemotePlaybackSync = { remoteTrack, posMs, shouldPlay, speed ->
            scope.launch {
                val mc = controller ?: return@launch
                applyingRemoteSync = true
                try {
                    if (remoteTrack != null && _uiState.value.currentTrack?.id != remoteTrack.id) {
                        trackRegistry.register(remoteTrack)
                        mc.setMediaItems(listOf(toMediaItem(remoteTrack)), 0, posMs.coerceAtLeast(0L))
                        mc.prepare()
                    } else if (kotlin.math.abs(mc.currentPosition - posMs) > 900L) {
                        mc.seekTo(posMs.coerceAtLeast(0L))
                    }
                    applyPlaybackSpeed(mc, speed)
                    if (shouldPlay && !mc.isPlaying) mc.play()
                    else if (!shouldPlay && mc.isPlaying) mc.pause()
                } finally {
                    applyingRemoteSync = false
                }
            }
        }
    }

    private fun connectService() {
        val token = SessionToken(context, ComponentName(context, ShadeTubePlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener(
            {
                val mc = runCatching { future.get() }.getOrNull() ?: return@addListener
                controller = mc
                attachPlayerListener(mc)
                applyPlaybackSpeed(mc, settingsRepo.settings.value.playbackSpeed)
                if (mc.mediaItemCount > 0) {
                    syncFromController(mc)
                } else {
                    restoreSavedSession(mc)
                }
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    private fun observeDspAndPlaybackSettings() {
        scope.launch {
            combine(
                settingsRepo.settings,
                deviceMonitor.activeDevice,
                autoEq.bindings,
            ) { appSettings, activeDev, bindings ->
                val binding = bindings[activeDev.id]
                val peqEnabled = binding != null && binding.enabled && binding.profile.filters.isNotEmpty()
                val snapshot = DspSettingsSnapshot(
                    eqEnabled = appSettings.eqEnabled,
                    eqPreampDb = appSettings.eqPreampDb,
                    eqBandsDb = appSettings.eqBandsDb.toFloatArray(),
                    peqEnabled = peqEnabled,
                    peqProfile = binding?.profile ?: PeqProfile(),
                    crossfeedMode = appSettings.crossfeedMode,
                    loudnessMode = appSettings.loudnessMode,
                    voiceBoostEnabled = audioDspHub.settings.voiceBoostEnabled,
                    silenceTrimEnabled = audioDspHub.settings.silenceTrimEnabled,
                )
                Triple(appSettings, snapshot, activeDev)
            }.collect { (appSettings, snapshot, _) ->
                audioDspHub.updateSettings(snapshot)
                updateLoudnessGain(appSettings.loudnessMode)
                controller?.let { mc ->
                    applyPlaybackSpeed(mc, appSettings.playbackSpeed)
                    if (appSettings.autoplayEnabled && mc.isPlaying) {
                        checkAutoplayRefill(mc, playbackEnded = false)
                    }
                }
                _uiState.update { it.copy(playbackSpeed = appSettings.playbackSpeed) }
            }
        }
    }

    private fun observeServiceBridge() {
        scope.launch {
            serviceBridge.liveFormat.collect { fmt ->
                _uiState.update { it.copy(liveFormat = fmt) }
            }
        }
        scope.launch {
            serviceBridge.activeTransitionLabel.collect { label ->
                _uiState.update { it.copy(activeTransitionLabel = label) }
            }
        }
    }

    private fun bindDeviceWatcher() {
        deviceMonitor.onExternalDeviceDisconnected = { _ ->
            val shouldPause = settingsRepo.settings.value.pauseOnDeviceLoss
            val mc = controller
            if (shouldPause && mc != null && mc.isPlaying) {
                mc.pause()
                true
            } else {
                false
            }
        }
        deviceMonitor.onExternalDeviceReconnected = { _ ->
            if (settingsRepo.settings.value.resumeOnDeviceReturn) {
                controller?.let { mc ->
                    if (!mc.isPlaying && mc.mediaItemCount > 0) {
                        if (mc.playbackState == Player.STATE_IDLE) mc.prepare()
                        mc.play()
                    }
                }
            }
        }
    }

    private fun updateLoudnessGain(mode: app.shadetube.android.audio.LoudnessMode) {
        val stream = _uiState.value.streamInfo
        audioDspHub.loudnessGain = LoudnessCalculator.linearGainForYoutube(mode, stream?.loudnessDb)
    }

    private fun applyPlaybackSpeed(mc: MediaController, speed: Float) {
        val safe = speed.coerceIn(0.5f, 3.0f)
        if (kotlin.math.abs(mc.playbackParameters.speed - safe) > 0.005f ||
            kotlin.math.abs(mc.playbackParameters.pitch - 1.0f) > 0.005f
        ) {
            mc.playbackParameters = PlaybackParameters(safe, 1.0f)
        }
    }

    private fun observeResolvedMeta() {
        scope.launch {
            trackRegistry.resolvedMeta.collect { metaMap ->
                val cur = _uiState.value.currentTrack ?: return@collect
                val meta = metaMap[cur.id]
                _uiState.update {
                    it.copy(
                        streamInfo = meta?.stream,
                        currentMatch = meta?.match,
                        isCached = audioCache.isTrackCached(cur.id),
                    )
                }
                updateLoudnessGain(settingsRepo.settings.value.loudnessMode)
                if (meta != null && meta.match.videoId != sponsorLoadedVideoId) {
                    loadSponsorBlock(meta.match.videoId, cur.durationMs.toLong())
                }
            }
        }
    }

    private fun attachPlayerListener(mc: MediaController) {
        mc.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _uiState.update { it.copy(isPlaying = isPlaying) }
                if (isPlaying) startTicker() else {
                    stopTicker()
                    persistPodcastProgressNow()
                    scrobbler.onPlaybackPaused()
                }
                if (!applyingRemoteSync) {
                    val s = _uiState.value
                    listenTogether.broadcastPlaybackState(s.currentTrack, s.positionMs, isPlaying, s.playbackSpeed)
                }
                ShadeTubeWidgetProvider.requestUpdate(context, _uiState.value)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                _uiState.update {
                    it.copy(
                        isBuffering = playbackState == Player.STATE_BUFFERING,
                        durationMs = mc.duration.takeIf { d -> d > 0 } ?: (it.currentTrack?.durationMs?.toLong() ?: 0L),
                    )
                }
                if (playbackState == Player.STATE_READY) {
                    val cur = _uiState.value.currentTrack
                    if (cur != null) {
                        _uiState.update { s -> s.copy(isCached = audioCache.isTrackCached(cur.id)) }
                    }
                } else if (playbackState == Player.STATE_ENDED) {
                    if (_djState.value.active) {
                        preloadNextDjBlock(mc, playImmediatelyIfEnded = true)
                    } else {
                        checkAutoplayRefill(mc, playbackEnded = true)
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val endedTrack = previousActiveTrack
                val endedPlayedMs = trackedPlayMs
                val endedLastPosMs = lastObservedPositionMs
                persistPodcastProgressNow()
                flushTrackedStreamStats()
                sponsorTracker.clear()
                sponsorLoadedVideoId = ""
                lastObservedPositionMs = 0L
                syncFromController(mc)
                previousActiveTrack = _uiState.value.currentTrack
                syncPodcastSpeechDsp()
                prefetchNextTrack(mc)
                saveSession()
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
                    endedTrack != null &&
                    endedTrack.id != mediaItem?.mediaId &&
                    circuitBreaker.isSilentInstantEnd(
                        expectedDurationMs = endedTrack.durationMs.toLong(),
                        actuallyPlayedAudioMs = endedPlayedMs,
                        lastObservedPositionMs = endedLastPosMs,
                    )
                ) {
                    handleSilentInstantEnd(mc, endedTrack, endedPlayedMs, endedLastPosMs)
                    if (!mc.playWhenReady) {
                        ShadeTubeWidgetProvider.requestUpdate(context, _uiState.value)
                        return
                    }
                }
                onActiveTrackChanged(mc)
                ShadeTubeWidgetProvider.requestUpdate(context, _uiState.value)
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                _uiState.update { it.copy(shuffleEnabled = shuffleModeEnabled) }
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                _uiState.update { it.copy(repeatMode = repeatMode) }
                if (repeatMode == Player.REPEAT_MODE_OFF) {
                    checkAutoplayRefill(mc, playbackEnded = false)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                cancelPendingAutoSkip()
                val cur = _uiState.value.currentTrack
                if (cur != null && serviceBridge.retryingTrackId.value == cur.id) {
                    // ShadeTubePlaybackService is performing its single stream-refresh retry;
                    // do not race to auto-skip while retry is in flight.
                    return
                }

                val signal = cur?.id?.let { serviceBridge.consumeFailureFor(it) }
                val effectiveCode = error.errorCode.takeIf { it != 0 } ?: (signal?.errorCode ?: 0)
                val (kind, detail) = PlaybackFailureClassifier.classify(
                    throwable = error,
                    errorCode = effectiveCode,
                    signal = signal,
                )
                val match = _uiState.value.currentMatch ?: cur?.let { matchService.cachedMatch(it.id) }
                val sourceLabel = cur?.let {
                    PlaybackFailureClassifier.sourceDisplayName(
                        track = it,
                        sourceCode = signal?.sourceLabel?.ifBlank { null } ?: match?.sourceId,
                    )
                } ?: "Audio Source"
                val mediaId = signal?.mediaId?.ifBlank { null } ?: match?.videoId ?: cur?.videoId.orEmpty()
                val scMode = settingsRepo.settings.value.soundCloudUnavailableMode
                val stopOnError = cur?.isSoundCloud == true && scMode == SoundCloudUnavailableMode.STOP_WITH_ERROR

                val decision = circuitBreaker.recordError(
                    trackId = cur?.id.orEmpty(),
                    kind = kind,
                    hasNextTrack = mc.hasNextMediaItem(),
                    stopOnErrorSetting = stopOnError,
                )

                val actionTag = when (decision) {
                    is CircuitBreakerDecision.AutoSkip -> "AUTO_SKIP(${decision.delayMs}ms)"
                    is CircuitBreakerDecision.StopAndNotify -> if (decision.tripped) "CIRCUIT_BREAKER_HALT" else "STOP_WITH_ERROR"
                }
                if (cur != null) {
                    diagnosticLog.record(
                        track = cur,
                        sourceLabel = sourceLabel,
                        mediaId = mediaId,
                        kind = kind,
                        errorCode = effectiveCode,
                        detail = detail,
                        actionTaken = actionTag,
                        consecutiveCount = when (decision) {
                            is CircuitBreakerDecision.AutoSkip -> decision.consecutiveCount
                            is CircuitBreakerDecision.StopAndNotify -> decision.consecutiveCount
                        },
                        throwable = error,
                    )
                }

                val failureInfo = cur?.let {
                    PlaybackFailureInfo(
                        id = ++failureSeq,
                        track = it,
                        kind = kind,
                        sourceLabel = sourceLabel,
                        technicalDetail = detail,
                        mediaId = mediaId,
                        errorCode = effectiveCode,
                        consecutiveFailures = when (decision) {
                            is CircuitBreakerDecision.AutoSkip -> decision.consecutiveCount
                            is CircuitBreakerDecision.StopAndNotify -> decision.consecutiveCount
                        },
                        autoSkippedToNext = decision is CircuitBreakerDecision.AutoSkip,
                        circuitBreakerTripped = decision is CircuitBreakerDecision.StopAndNotify && decision.tripped,
                    )
                }

                when (decision) {
                    is CircuitBreakerDecision.AutoSkip -> {
                        val failedTrackId = cur?.id
                        _uiState.update { s ->
                            s.copy(
                                isBuffering = false,
                                activeFailure = failureInfo,
                                failedTracks = if (cur != null && failureInfo != null) s.failedTracks + (cur.id to failureInfo) else s.failedTracks,
                            )
                        }
                        autoSkipJob = scope.launch {
                            delay(decision.delayMs)
                            if (mc.currentMediaItem?.mediaId == failedTrackId && mc.hasNextMediaItem()) {
                                mc.seekToNextMediaItem()
                                mc.prepare()
                                mc.play()
                            }
                        }
                    }
                    is CircuitBreakerDecision.StopAndNotify -> {
                        runCatching { mc.pause() }
                        _uiState.update { s ->
                            s.copy(
                                isPlaying = false,
                                isBuffering = false,
                                activeFailure = failureInfo,
                                failedTracks = if (cur != null && failureInfo != null) s.failedTracks + (cur.id to failureInfo) else s.failedTracks,
                                errorMessage = if (failureInfo == null) detail else null,
                            )
                        }
                    }
                }
            }
        })
        syncFromController(mc)
        if (mc.isPlaying) startTicker()
    }

    private fun syncFromController(mc: MediaController) {
        val count = mc.mediaItemCount
        val idx = mc.currentMediaItemIndex.takeIf { it in 0 until count } ?: -1
        val queue = (0 until count).mapNotNull { i ->
            val id = mc.getMediaItemAt(i).mediaId
            trackRegistry.get(id)
        }
        val currentTrack = queue.getOrNull(idx)
        val meta = currentTrack?.let { trackRegistry.resolvedMeta.value[it.id] }
        val cachedMatch = currentTrack?.let { matchService.cachedMatch(it.id) }
        _uiState.update {
            it.copy(
                currentTrack = currentTrack,
                queue = queue,
                currentIndex = idx,
                isPlaying = mc.isPlaying,
                isBuffering = mc.playbackState == Player.STATE_BUFFERING,
                positionMs = mc.currentPosition.coerceAtLeast(0L),
                durationMs = mc.duration.takeIf { d -> d > 0 } ?: (currentTrack?.durationMs?.toLong() ?: 0L),
                shuffleEnabled = mc.shuffleModeEnabled,
                repeatMode = mc.repeatMode,
                streamInfo = meta?.stream,
                currentMatch = meta?.match ?: cachedMatch,
                isCached = currentTrack != null && audioCache.isTrackCached(currentTrack.id),
            )
        }
        updateLoudnessGain(settingsRepo.settings.value.loudnessMode)
        val vid = (meta?.match ?: cachedMatch)?.videoId
        if (currentTrack != null && !vid.isNullOrEmpty() && vid != sponsorLoadedVideoId) {
            loadSponsorBlock(vid, currentTrack.durationMs.toLong())
        }
        ShadeTubeWidgetProvider.requestUpdate(context, _uiState.value)
    }

    private fun startTicker() {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (isActive) {
                val mc = controller
                if (mc != null) {
                    val pos = mc.currentPosition.coerceAtLeast(0L)
                    lastObservedPositionMs = maxOf(lastObservedPositionMs, pos)
                    val dur = mc.duration.takeIf { it > 0 } ?: (_uiState.value.currentTrack?.durationMs?.toLong() ?: 0L)
                    _uiState.update { it.copy(positionMs = pos, durationMs = dur) }
                    if (settingsRepo.settings.value.sponsorBlockEnabled && mc.isPlaying) {
                        val skipTo = sponsorTracker.check(pos)
                        if (skipTo != null) {
                            mc.seekTo(skipTo)
                            val cat = sponsorTracker.lastSkippedCategory ?: "segment"
                            _uiState.update { it.copy(sponsorBlockNotice = cat) }
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (mc.isPlaying) {
                        accumulateStreamTelemetry(250L)
                    }
                    if (now - lastPodcastSaveAtMs >= 5_000L) {
                        lastPodcastSaveAtMs = now
                        persistPodcastProgressNow()
                    }
                }
                delay(250L)
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun loadSponsorBlock(videoId: String, durationMs: Long) {
        val s = settingsRepo.settings.value
        if (!s.sponsorBlockEnabled || videoId.isEmpty() || videoId.startsWith("sc:") || videoId.startsWith("local:")) return
        val cats = s.sponsorBlockCategories.toList()
        if (cats.isEmpty()) return
        sponsorLoadedVideoId = videoId
        sponsorJob?.cancel()
        sponsorJob = ioScope.launch {
            val segments = sponsorBlock.fetchSegments(videoId, categories = cats)
            sponsorTracker.setVideo(videoId, segments, durationMs)
        }
    }

    private fun prefetchNextTrack(mc: MediaController) {
        val nextIdx = mc.nextMediaItemIndex
        if (nextIdx == androidx.media3.common.C.INDEX_UNSET) return
        val nextId = mc.getMediaItemAt(nextIdx).mediaId
        val nextTrack = trackRegistry.get(nextId) ?: return
        if (audioCache.isTrackCached(nextId)) return
        prefetchJob?.cancel()
        prefetchJob = ioScope.launch {
            runCatching {
                matchService.resolve(nextTrack, settingsRepo.settings.value.dataSaver)
            }
        }
    }

    // --- 20-Second Hold-to-Preview ---

    fun startPreviewTrack(track: Track) {
        if (!settingsRepo.settings.value.holdPreviewEnabled) return
        previewResolveJob?.cancel()
        previewPlayer.startPreview(track) { vol ->
            serviceBridge.setDuckVolume(vol)
        }
    }

    fun startPreviewCard(item: CardItem) {
        if (!settingsRepo.settings.value.holdPreviewEnabled) return
        if (item.track != null) {
            startPreviewTrack(item.track)
            return
        }
        previewResolveJob?.cancel()
        previewResolveJob = scope.launch {
            val previewTrack = runCatching {
                when (item.kind) {
                    CardKind.ALBUM -> catalog.album(item.id).tracks.firstOrNull { it.playable }
                    CardKind.PLAYLIST -> catalog.playlistTracks(item.id, 0, 10).first.items.firstOrNull { it.playable }
                    CardKind.ARTIST -> catalog.artistPage(item.id).topTracks.firstOrNull { it.playable }
                    else -> null
                }
            }.getOrNull()
            if (previewTrack != null) {
                previewPlayer.startPreview(previewTrack) { vol ->
                    serviceBridge.setDuckVolume(vol)
                }
            }
        }
    }

    fun stopPreview() {
        previewResolveJob?.cancel()
        previewResolveJob = null
        previewPlayer.stopPreview()
    }

    private fun syncPodcastSpeechDsp() {
        val cur = _uiState.value.currentTrack
        if (cur == null || !cur.id.startsWith(PodcastRepository.PODCAST_TRACK_PREFIX)) {
            audioDspHub.isPodcastMode = false
            return
        }
        val epId = cur.id.removePrefix(PodcastRepository.PODCAST_TRACK_PREFIX)
        ioScope.launch {
            val ep = podcastRepo.getEpisode(epId) ?: return@launch
            val (trim, voice) = podcastRepo.effectiveSpeechSettings(ep.feedUrl)
            audioDspHub.isPodcastMode = true
            audioDspHub.updateSettings(
                audioDspHub.settings.copy(
                    silenceTrimEnabled = trim,
                    voiceBoostEnabled = voice,
                ),
            )
            lastTrimmedUsSnapshot = audioDspHub.trimmedSilenceUs
        }
    }

    private fun persistPodcastProgressNow() {
        val cur = _uiState.value.currentTrack ?: return
        if (!cur.id.startsWith(PodcastRepository.PODCAST_TRACK_PREFIX)) return
        val epId = cur.id.removePrefix(PodcastRepository.PODCAST_TRACK_PREFIX)
        val pos = controller?.currentPosition?.coerceAtLeast(0L) ?: _uiState.value.positionMs
        val dur = controller?.duration?.takeIf { it > 0L } ?: _uiState.value.durationMs
        val trimNow = audioDspHub.trimmedSilenceUs
        val deltaSavedMs = ((trimNow - lastTrimmedUsSnapshot).coerceAtLeast(0L)) / 1000L
        lastTrimmedUsSnapshot = trimNow
        ioScope.launch {
            podcastRepo.updatePlaybackPosition(epId, pos, dur)
            if (deltaSavedMs > 0L) {
                val ep = podcastRepo.getEpisode(epId)
                if (ep != null) podcastRepo.addSavedSilenceMs(ep.feedUrl, deltaSavedMs)
            }
        }
    }

    fun refreshPodcastSpeechDsp() {
        syncPodcastSpeechDsp()
    }

    fun playPodcastEpisodes(
        episodes: List<PodcastEpisodeEntity>,
        showTitle: String,
        startIndex: Int,
    ) {
        if (episodes.isEmpty()) return
        val safeIdx = startIndex.coerceIn(0, episodes.lastIndex)
        val tracks = episodes.map { PodcastRepository.toTrack(it, showTitle) }
        val resumeMs = episodes[safeIdx].positionMs.coerceAtLeast(0L)
        deactivateAiDjSession()
        stopPreview()
        deviceMonitor.clearPendingReconnect()
        bumpQueueGeneration(radioLabel = null)
        trackRegistry.registerAll(tracks)
        val mc = controller ?: return
        mc.shuffleModeEnabled = false
        mc.setMediaItems(tracks.map(::toMediaItem), safeIdx, resumeMs)
        applyPlaybackSpeed(mc, settingsRepo.settings.value.playbackSpeed)
        mc.prepare()
        mc.play()
        syncFromController(mc)
        syncPodcastSpeechDsp()
        saveSession()
    }

    private fun onActiveTrackChanged(mc: MediaController) {
        val cur = _uiState.value.currentTrack ?: return
        val priv = settingsRepo.settings.value.privateSession
        trackedTrackId = cur.id
        trackedPlayMs = 0L
        trackedScrobbled = false
        trackedStartEpochSec = System.currentTimeMillis() / 1000L
        scrobbler.onTrackStarted(cur, priv)
        if (!applyingRemoteSync) {
            listenTogether.broadcastPlaybackState(cur, 0L, mc.isPlaying, _uiState.value.playbackSpeed)
        }
        // Check blacklist / snooze / skip-explicit / AI-hide with circuit-breaker protection
        val accId = spotifySession.activeAccountId.value
        val wasExplicitSelection = pendingExplicitTrackId == cur.id
        if (wasExplicitSelection) pendingExplicitTrackId = null
        scope.launch {
            val skipReason = contentFilters.skipReasonForTrack(accId, cur)
            if (skipReason != null) {
                val decision = circuitBreaker.recordFilterSkip(
                    hasNextTrack = mc.hasNextMediaItem(),
                    wasExplicitUserSelection = wasExplicitSelection,
                )
                val sourceLabel = PlaybackFailureClassifier.sourceDisplayName(cur, cur.source)
                val detail = "Filtered ($skipReason)"
                diagnosticLog.record(
                    track = cur,
                    sourceLabel = sourceLabel,
                    mediaId = cur.videoId,
                    kind = PlaybackFailureKind.CONTENT_FILTERED,
                    errorCode = 0,
                    detail = detail,
                    actionTaken = if (decision is CircuitBreakerDecision.AutoSkip) "FILTER_SKIP" else "FILTER_STOP",
                    consecutiveCount = when (decision) {
                        is CircuitBreakerDecision.AutoSkip -> decision.consecutiveCount
                        is CircuitBreakerDecision.StopAndNotify -> decision.consecutiveCount
                    },
                )
                val failureInfo = PlaybackFailureInfo(
                    id = ++failureSeq,
                    track = cur,
                    kind = PlaybackFailureKind.CONTENT_FILTERED,
                    sourceLabel = sourceLabel,
                    technicalDetail = detail,
                    mediaId = cur.videoId,
                    consecutiveFailures = when (decision) {
                        is CircuitBreakerDecision.AutoSkip -> decision.consecutiveCount
                        is CircuitBreakerDecision.StopAndNotify -> decision.consecutiveCount
                    },
                    autoSkippedToNext = decision is CircuitBreakerDecision.AutoSkip,
                    circuitBreakerTripped = decision is CircuitBreakerDecision.StopAndNotify && decision.tripped,
                    filterReason = skipReason,
                )
                when (decision) {
                    is CircuitBreakerDecision.AutoSkip -> {
                        _uiState.update { it.copy(activeFailure = failureInfo) }
                        cancelPendingAutoSkip()
                        val filteredId = cur.id
                        autoSkipJob = scope.launch {
                            delay(decision.delayMs)
                            if (mc.currentMediaItem?.mediaId == filteredId && mc.hasNextMediaItem()) {
                                mc.seekToNextMediaItem()
                                mc.play()
                            }
                        }
                    }
                    is CircuitBreakerDecision.StopAndNotify -> {
                        runCatching { mc.pause() }
                        _uiState.update {
                            it.copy(
                                isPlaying = false,
                                isBuffering = false,
                                activeFailure = failureInfo,
                            )
                        }
                    }
                }
                return@launch
            }
            // AI DJ continuous block tracking & seamless preloading
            if (_djState.value.active) {
                handleDjTrackTransition(mc, cur)
            } else {
                // Proactive Autoplay refill when <= 1 track remains in queue
                checkAutoplayRefill(mc, playbackEnded = false)
            }
        }
    }

    private fun handleSilentInstantEnd(
        mc: MediaController,
        endedTrack: Track,
        playedMs: Long,
        lastPosMs: Long,
    ) {
        val match = matchService.cachedMatch(endedTrack.id)
        val sourceLabel = PlaybackFailureClassifier.sourceDisplayName(endedTrack, match?.sourceId ?: endedTrack.source)
        val detail = "Stream ended silently after ${playedMs}ms (pos=${lastPosMs}ms / expected=${endedTrack.durationMs}ms)"
        val decision = circuitBreaker.recordError(
            trackId = endedTrack.id,
            kind = PlaybackFailureKind.EMPTY_STREAM,
            hasNextTrack = mc.hasNextMediaItem(),
            stopOnErrorSetting = false,
        )
        val count = when (decision) {
            is CircuitBreakerDecision.AutoSkip -> decision.consecutiveCount
            is CircuitBreakerDecision.StopAndNotify -> decision.consecutiveCount
        }
        diagnosticLog.record(
            track = endedTrack,
            sourceLabel = sourceLabel,
            mediaId = match?.videoId ?: endedTrack.videoId,
            kind = PlaybackFailureKind.EMPTY_STREAM,
            errorCode = 0,
            detail = detail,
            actionTaken = if (decision is CircuitBreakerDecision.StopAndNotify) "SILENT_END_HALT" else "SILENT_END_ALLOW_NEXT",
            consecutiveCount = count,
        )
        val info = PlaybackFailureInfo(
            id = ++failureSeq,
            track = endedTrack,
            kind = PlaybackFailureKind.EMPTY_STREAM,
            sourceLabel = sourceLabel,
            technicalDetail = detail,
            mediaId = match?.videoId ?: endedTrack.videoId,
            consecutiveFailures = count,
            autoSkippedToNext = decision is CircuitBreakerDecision.AutoSkip,
            circuitBreakerTripped = decision is CircuitBreakerDecision.StopAndNotify && decision.tripped,
        )
        if (decision is CircuitBreakerDecision.StopAndNotify) {
            runCatching { mc.pause() }
        }
        _uiState.update { s ->
            s.copy(
                isPlaying = if (decision is CircuitBreakerDecision.StopAndNotify) false else s.isPlaying,
                isBuffering = false,
                activeFailure = info,
                failedTracks = s.failedTracks + (endedTrack.id to info),
            )
        }
    }

    private fun cancelPendingAutoSkip() {
        autoSkipJob?.cancel()
        autoSkipJob = null
    }

    private fun bumpQueueGeneration(radioLabel: String? = null) {
        queueGeneration++
        autoplayJob?.cancel()
        autoplayJob = null
        autoplayInFlight = false
        autoplayTriedSeeds.clear()
        _uiState.update { it.copy(activeRadioLabel = radioLabel) }
    }

    private fun checkAutoplayRefill(mc: MediaController, playbackEnded: Boolean) {
        if (_djState.value.active) return
        val state = _uiState.value
        val curTrack = state.currentTrack
        val shouldTrigger = RadioPolicy.shouldTriggerAutoplay(
            autoplayEnabled = settingsRepo.settings.value.autoplayEnabled,
            repeatMode = mc.repeatMode,
            queueSize = state.queue.size,
            currentIndex = state.currentIndex,
            currentTrackId = curTrack?.id,
            inFlight = autoplayInFlight,
            triedSeedsCount = autoplayTriedSeeds.size,
            playbackEnded = playbackEnded,
        )
        if (!shouldTrigger) return

        val gen = queueGeneration
        val accId = spotifySession.activeAccountId.value
        val priv = settingsRepo.settings.value.privateSession
        val queueSnapshot = state.queue
        val curIdxSnapshot = state.currentIndex
        autoplayInFlight = true

        autoplayJob = scope.launch {
            try {
                val (_, recs) = radioEngine.fetchAutoplayRecommendations(
                    queue = queueSnapshot,
                    currentIndex = curIdxSnapshot,
                    triedSeeds = autoplayTriedSeeds,
                    accountId = accId,
                    privateSession = priv,
                    limit = 15,
                )
                if (gen != queueGeneration || !settingsRepo.settings.value.autoplayEnabled || mc.repeatMode != Player.REPEAT_MODE_OFF) {
                    return@launch
                }
                val liveIds = (0 until mc.mediaItemCount).map { mc.getMediaItemAt(it).mediaId }.toSet()
                val fresh = recs.filter { it.id !in liveIds }
                if (fresh.isEmpty()) return@launch

                val insertStart = mc.mediaItemCount
                trackRegistry.registerAll(fresh)
                mc.addMediaItems(fresh.map(::toMediaItem))
                syncFromController(mc)
                saveSession()
                if (playbackEnded || mc.playbackState == Player.STATE_ENDED) {
                    mc.seekTo(insertStart, 0L)
                    mc.prepare()
                    mc.play()
                }
                _uiState.update { it.copy(radioNotice = "+${fresh.size}") }
            } finally {
                if (gen == queueGeneration) {
                    autoplayInFlight = false
                }
            }
        }
    }

    // --- Explicit Radio Launch (Track / Artist / Album / Playlist) ---

    fun startTrackRadio(track: Track) {
        launchRadio(
            PlaybackRadioSeed(
                kind = PlaybackRadioSeedKind.TRACK,
                id = track.id,
                name = track.name,
                seedTrack = track,
            ),
        )
    }

    fun startArtistRadio(artistId: String, artistName: String) {
        launchRadio(
            PlaybackRadioSeed(
                kind = PlaybackRadioSeedKind.ARTIST,
                id = artistId,
                name = artistName,
            ),
        )
    }

    fun startAlbumRadio(albumId: String, albumName: String, seedTracks: List<Track> = emptyList()) {
        launchRadio(
            PlaybackRadioSeed(
                kind = PlaybackRadioSeedKind.ALBUM,
                id = albumId,
                name = albumName,
                seedTracks = seedTracks,
            ),
        )
    }

    fun startPlaylistRadio(playlistId: String, playlistName: String, seedTracks: List<Track> = emptyList()) {
        launchRadio(
            PlaybackRadioSeed(
                kind = PlaybackRadioSeedKind.PLAYLIST,
                id = playlistId,
                name = playlistName,
                seedTracks = seedTracks,
            ),
        )
    }

    fun startAiDj(
        vibePrompt: String = "",
        sourceMode: DjSourceMode = DjSourceMode.ALL_ENABLED,
    ) {
        val mc = controller ?: return
        radioJob?.cancel()
        djPreloadJob?.cancel()
        djVoiceHost.stop()
        val accId = spotifySession.activeAccountId.value
        val s = settingsRepo.settings.value
        val curQueue = _uiState.value.queue
        val curTrack = _uiState.value.currentTrack
        val isRu = isRussianUi(s.appLanguage)

        _uiState.update { it.copy(isLoadingRadio = true, errorMessage = null) }
        _djState.update {
            it.copy(
                isLoadingBlock = true,
                sourceMode = sourceMode,
                activePrompt = vibePrompt.trim(),
                commentaryMode = s.aiDjCommentaryMode,
            )
        }

        radioJob = scope.launch {
            try {
                djBlocksByStartTrackId.clear()
                djPlayedTrackIds.clear()
                djBlockCounter = 1
                djPreloadInFlight = false

                val block = aiDj.buildNextBlock(
                    accountId = accId,
                    blockIndex = djBlockCounter,
                    blockHistory = emptyList(),
                    currentTrack = curTrack,
                    currentQueue = curQueue,
                    excludeTrackIds = emptySet(),
                    energyLevel = 0.55,
                    steerAction = if (vibePrompt.isNotBlank()) DjSteerAction.CUSTOM_PROMPT else null,
                    vibePrompt = vibePrompt,
                    sourceMode = sourceMode,
                    soundCloudEnabled = s.soundCloudEnabled,
                    privateSession = s.privateSession,
                    blockLength = s.aiDjBlockLength,
                    isRussian = isRu,
                    providerMode = s.aiDjProviderMode,
                    customModel = s.aiDjCustomModel,
                    customBaseUrl = s.aiDjCustomBaseUrl,
                )
                if (block.tracks.isEmpty()) {
                    _uiState.update { it.copy(isLoadingRadio = false, radioNotice = "empty:AI DJ") }
                    _djState.update { it.copy(isLoadingBlock = false) }
                    return@launch
                }

                // Smoothly enable AutoMix for DJ sets when configured (restored on exit)
                if (s.aiDjAutoMixEnabled && s.transitionMode == TransitionMode.GAPLESS) {
                    djSavedTransitionMode = s.transitionMode
                    settingsRepo.setTransitionMode(TransitionMode.AUTOMIX)
                }

                cancelPendingAutoSkip()
                circuitBreaker.reset()
                stopPreview()
                deviceMonitor.clearPendingReconnect()
                bumpQueueGeneration(radioLabel = "AI DJ • ${block.title}")

                djBlocksByStartTrackId[block.startTrackId] = block
                block.tracks.forEach { djPlayedTrackIds.add(it.id) }
                trackRegistry.registerAll(block.tracks)
                previousActiveTrack = block.tracks.first()
                pendingExplicitTrackId = block.tracks.first().id
                mc.shuffleModeEnabled = false
                mc.repeatMode = Player.REPEAT_MODE_OFF
                mc.setMediaItems(block.tracks.map(::toMediaItem), 0, 0L)
                applyPlaybackSpeed(mc, s.playbackSpeed)
                mc.prepare()
                mc.play()
                syncFromController(mc)
                saveSession()

                _djState.value = DjLiveState(
                    active = true,
                    isLoadingBlock = false,
                    isSpeaking = djVoiceHost.isSpeaking.value,
                    currentBlock = block,
                    upcomingBlock = null,
                    blockHistory = listOf(block),
                    energyLevel = block.targetEnergy,
                    activePrompt = vibePrompt.trim(),
                    sourceMode = sourceMode,
                    activeIntroText = if (s.aiDjCommentaryMode != AiDjCommentaryMode.MUSIC_ONLY) block.introLine else null,
                    commentaryMode = s.aiDjCommentaryMode,
                    sessionTracks = block.tracks,
                )
                _uiState.update {
                    it.copy(
                        isLoadingRadio = false,
                        activeRadioLabel = "AI DJ • ${block.title}",
                        radioNotice = "started:AI DJ • ${block.title}:${block.tracks.size}",
                    )
                }
                deliverDjCommentary(block, s, isRu)
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingRadio = false,
                        errorMessage = e.message ?: "Failed to start AI DJ",
                    )
                }
                _djState.update { it.copy(isLoadingBlock = false) }
            }
        }
    }

    /**
     * Live on-the-fly Spotify-style DJ steering:
     * - NEXT_VIBE: switch immediately to a fresh contrasting musical block
     * - MORE_LIKE_THIS: lock onto current track/artist vibe
     * - ENERGY_UP / ENERGY_DOWN: dial session energy up or down
     * - CUSTOM_PROMPT: steer by free-form text or voice request (e.g. "мрачное 125 BPM без вокала")
     */
    fun steerAiDj(
        action: DjSteerAction,
        customPrompt: String = "",
        sourceModeOverride: DjSourceMode? = null,
    ) {
        val currentDj = _djState.value
        val effectiveMode = sourceModeOverride ?: currentDj.sourceMode
        if (!currentDj.active) {
            startAiDj(
                vibePrompt = if (action == DjSteerAction.CUSTOM_PROMPT) customPrompt else "",
                sourceMode = effectiveMode,
            )
            return
        }
        val mc = controller ?: return
        radioJob?.cancel()
        djPreloadJob?.cancel()
        djPreloadInFlight = false
        djVoiceHost.stop()

        val accId = spotifySession.activeAccountId.value
        val s = settingsRepo.settings.value
        val isRu = isRussianUi(s.appLanguage)
        val curTrack = _uiState.value.currentTrack
        val curQueue = _uiState.value.queue
        val promptToUse = if (action == DjSteerAction.CUSTOM_PROMPT) customPrompt.trim() else ""

        _djState.update {
            it.copy(
                isLoadingBlock = true,
                sourceMode = effectiveMode,
                activePrompt = if (action == DjSteerAction.CUSTOM_PROMPT) promptToUse else "",
            )
        }

        radioJob = scope.launch {
            try {
                djBlockCounter++
                val block = aiDj.buildNextBlock(
                    accountId = accId,
                    blockIndex = djBlockCounter,
                    blockHistory = currentDj.blockHistory.map { it.theme },
                    currentTrack = curTrack,
                    currentQueue = curQueue,
                    excludeTrackIds = djPlayedTrackIds.toSet(),
                    energyLevel = currentDj.energyLevel,
                    steerAction = action,
                    vibePrompt = promptToUse,
                    sourceMode = effectiveMode,
                    soundCloudEnabled = s.soundCloudEnabled,
                    privateSession = s.privateSession,
                    blockLength = s.aiDjBlockLength,
                    isRussian = isRu,
                    providerMode = s.aiDjProviderMode,
                    customModel = s.aiDjCustomModel,
                    customBaseUrl = s.aiDjCustomBaseUrl,
                )
                if (block.tracks.isEmpty()) {
                    _djState.update { it.copy(isLoadingBlock = false) }
                    _uiState.update { it.copy(radioNotice = "empty:AI DJ") }
                    return@launch
                }

                cancelPendingAutoSkip()
                circuitBreaker.reset()
                djBlocksByStartTrackId[block.startTrackId] = block
                block.tracks.forEach { djPlayedTrackIds.add(it.id) }
                trackRegistry.registerAll(block.tracks)

                // Replace upcoming queue items with the steered block and jump immediately into it
                val curIdx = mc.currentMediaItemIndex.coerceIn(0, (mc.mediaItemCount - 1).coerceAtLeast(0))
                if (mc.mediaItemCount > 0 && curIdx + 1 < mc.mediaItemCount) {
                    mc.removeMediaItems(curIdx + 1, mc.mediaItemCount)
                }
                val insertAt = mc.mediaItemCount
                mc.addMediaItems(block.tracks.map(::toMediaItem))
                pendingExplicitTrackId = block.tracks.first().id
                mc.seekTo(insertAt, 0L)
                mc.prepare()
                mc.play()
                syncFromController(mc)
                saveSession()

                _djState.update { st ->
                    val mergedSession = (st.sessionTracks + block.tracks).distinctBy { it.id }
                    st.copy(
                        active = true,
                        isLoadingBlock = false,
                        currentBlock = block,
                        upcomingBlock = null,
                        blockHistory = (st.blockHistory + block).takeLast(12),
                        energyLevel = block.targetEnergy,
                        activePrompt = promptToUse,
                        sourceMode = effectiveMode,
                        activeIntroText = if (s.aiDjCommentaryMode != AiDjCommentaryMode.MUSIC_ONLY) block.introLine else null,
                        sessionTracks = mergedSession,
                    )
                }
                _uiState.update { it.copy(activeRadioLabel = "AI DJ • ${block.title}") }
                deliverDjCommentary(block, s, isRu)
            } catch (e: Exception) {
                _djState.update { it.copy(isLoadingBlock = false) }
                _uiState.update { it.copy(errorMessage = e.message ?: "AI DJ error") }
            }
        }
    }

    private fun handleDjTrackTransition(mc: MediaController, cur: Track) {
        djPlayedTrackIds.add(cur.id)
        val enteringBlock = djBlocksByStartTrackId.remove(cur.id)
        if (enteringBlock != null && enteringBlock.blockIndex != _djState.value.currentBlock?.blockIndex) {
            val s = settingsRepo.settings.value
            val isRu = isRussianUi(s.appLanguage)
            _djState.update { st ->
                st.copy(
                    currentBlock = enteringBlock,
                    upcomingBlock = if (st.upcomingBlock?.blockIndex == enteringBlock.blockIndex) null else st.upcomingBlock,
                    blockHistory = (st.blockHistory + enteringBlock).distinctBy { it.blockIndex }.takeLast(12),
                    energyLevel = enteringBlock.targetEnergy,
                    activeIntroText = if (s.aiDjCommentaryMode != AiDjCommentaryMode.MUSIC_ONLY) enteringBlock.introLine else null,
                )
            }
            _uiState.update { it.copy(activeRadioLabel = "AI DJ • ${enteringBlock.title}") }
            deliverDjCommentary(enteringBlock, s, isRu)
        }

        // Proactively build & append the next contrasting block when <= 1 track remains
        val remaining = (mc.mediaItemCount - 1) - mc.currentMediaItemIndex
        if (remaining <= 1) {
            preloadNextDjBlock(mc, playImmediatelyIfEnded = false)
        }
    }

    private fun preloadNextDjBlock(mc: MediaController, playImmediatelyIfEnded: Boolean) {
        val currentDj = _djState.value
        if (!currentDj.active || djPreloadInFlight) return
        val gen = queueGeneration
        val accId = spotifySession.activeAccountId.value
        val s = settingsRepo.settings.value
        val isRu = isRussianUi(s.appLanguage)
        val curTrack = _uiState.value.currentTrack
        val curQueue = _uiState.value.queue
        djPreloadInFlight = true

        djPreloadJob = scope.launch {
            try {
                djBlockCounter++
                val nextBlock = aiDj.buildNextBlock(
                    accountId = accId,
                    blockIndex = djBlockCounter,
                    blockHistory = currentDj.blockHistory.map { it.theme },
                    currentTrack = curTrack,
                    currentQueue = curQueue,
                    excludeTrackIds = djPlayedTrackIds.toSet(),
                    energyLevel = currentDj.energyLevel,
                    steerAction = null,
                    vibePrompt = "",
                    sourceMode = currentDj.sourceMode,
                    soundCloudEnabled = s.soundCloudEnabled,
                    privateSession = s.privateSession,
                    blockLength = s.aiDjBlockLength,
                    isRussian = isRu,
                    providerMode = s.aiDjProviderMode,
                    customModel = s.aiDjCustomModel,
                    customBaseUrl = s.aiDjCustomBaseUrl,
                )
                if (gen != queueGeneration || !_djState.value.active || nextBlock.tracks.isEmpty()) return@launch

                val liveIds = (0 until mc.mediaItemCount).map { mc.getMediaItemAt(it).mediaId }.toSet()
                val freshTracks = nextBlock.tracks.filter { it.id !in liveIds }
                if (freshTracks.isEmpty()) return@launch

                val normalizedBlock = nextBlock.copy(
                    tracks = freshTracks,
                    startTrackId = freshTracks.first().id,
                )
                val insertStart = mc.mediaItemCount
                djBlocksByStartTrackId[normalizedBlock.startTrackId] = normalizedBlock
                freshTracks.forEach { djPlayedTrackIds.add(it.id) }
                trackRegistry.registerAll(freshTracks)
                mc.addMediaItems(freshTracks.map(::toMediaItem))
                syncFromController(mc)
                saveSession()

                _djState.update { st ->
                    st.copy(
                        upcomingBlock = normalizedBlock,
                        sessionTracks = (st.sessionTracks + freshTracks).distinctBy { it.id },
                    )
                }

                if (playImmediatelyIfEnded || mc.playbackState == Player.STATE_ENDED) {
                    mc.seekTo(insertStart, 0L)
                    mc.prepare()
                    mc.play()
                }
            } finally {
                if (gen == queueGeneration) {
                    djPreloadInFlight = false
                }
            }
        }
    }

    private fun deliverDjCommentary(block: DjBlock, settings: app.shadetube.android.core.AppSettings, isRu: Boolean) {
        when (settings.aiDjCommentaryMode) {
            AiDjCommentaryMode.MUSIC_ONLY -> {
                djVoiceHost.stop()
                _djState.update { it.copy(activeIntroText = null) }
            }
            AiDjCommentaryMode.TEXT_ONLY -> {
                djVoiceHost.stop()
                _djState.update { it.copy(activeIntroText = block.introLine) }
            }
            AiDjCommentaryMode.VOICE_AND_TEXT -> {
                _djState.update { it.copy(activeIntroText = block.introLine) }
                djVoiceHost.speak(
                    text = block.introLine,
                    isRussian = isRu,
                    preferredVoiceName = settings.aiDjVoiceName,
                    speechRate = settings.aiDjVoiceSpeed,
                )
            }
        }
    }

    fun skipDjVoiceIntro() {
        djVoiceHost.stop()
    }

    fun dismissDjIntroText() {
        djVoiceHost.stop()
        _djState.update { it.copy(activeIntroText = null) }
    }

    fun stopAiDj() {
        deactivateAiDjSession()
    }

    /**
     * Saves the current AI DJ broadcast tracks as a Spotify playlist (if signed in and Spotify tracks exist)
     * and/or a persistent Named Queue + M3U8 backup so multi-source sets are always saved reliably.
     */
    suspend fun saveAiDjSetAsPlaylist(customName: String = ""): Result<String> {
        val st = _djState.value
        val tracks = st.sessionTracks.ifEmpty { _uiState.value.queue }.distinctBy { it.id }
        if (tracks.isEmpty()) return Result.failure(IllegalStateException("No tracks in DJ set"))

        val finalName = customName.trim().ifEmpty {
            val blockPart = st.currentBlock?.title?.takeIf { it.isNotBlank() } ?: "Mix"
            "AI DJ • $blockPart"
        }

        val spotifyUris = tracks.map { it.id }.filter { it.startsWith("spotify:track:") }
        val savedSpotify = if (spotifySession.isSignedIn && spotifyUris.isNotEmpty()) {
            spotifySession.createPlaylist(
                name = finalName,
                description = "Saved from ShadeTube AI DJ (${tracks.size} tracks)",
                initialTrackUris = spotifyUris,
            ).isSuccess
        } else false

        // Always save full multi-source snapshot to Named Queues (if slot available) + local .m3u8
        queueManager.createQueue(finalName, SavedQueueSnapshot(tracks = tracks))
        runCatching {
            val dir = File(context.filesDir, "dj_sets").apply { mkdirs() }
            val safeFile = finalName.replace(Regex("""[^\p{L}\p{N}_\- ]"""), "_").take(48).trim()
            File(dir, "${safeFile.ifEmpty { "ai_dj_set" }}.m3u8").writeText(
                PlaylistImportExport.exportM3u8(finalName, tracks),
            )
        }

        val summary = if (savedSpotify) {
            "$finalName (${spotifyUris.size} Spotify / ${tracks.size} total)"
        } else {
            "$finalName (${tracks.size})"
        }
        return Result.success(summary)
    }

    private fun deactivateAiDjSession() {
        djPreloadJob?.cancel()
        djPreloadJob = null
        djPreloadInFlight = false
        djVoiceHost.stop()
        djBlocksByStartTrackId.clear()
        val savedMode = djSavedTransitionMode
        if (savedMode != null) {
            djSavedTransitionMode = null
            scope.launch { settingsRepo.setTransitionMode(savedMode) }
        }
        if (_djState.value.active || _djState.value.isLoadingBlock) {
            _djState.value = DjLiveState(commentaryMode = settingsRepo.settings.value.aiDjCommentaryMode)
            if (_uiState.value.activeRadioLabel?.startsWith("AI DJ") == true) {
                _uiState.update { it.copy(activeRadioLabel = null) }
            }
        }
    }

    private fun isRussianUi(lang: AppLanguage): Boolean {
        val loc = LocaleSafety.resolveTargetLocale(lang)
        return loc.language.equals("ru", ignoreCase = true)
    }

    private fun launchRadio(seed: PlaybackRadioSeed) {
        val mc = controller ?: return
        radioJob?.cancel()
        val accId = spotifySession.activeAccountId.value
        val priv = settingsRepo.settings.value.privateSession
        val label = seed.name.ifBlank { "Radio" }
        _uiState.update { it.copy(isLoadingRadio = true, errorMessage = null) }

        radioJob = scope.launch {
            try {
                val seedPlaying = seed.kind == PlaybackRadioSeedKind.TRACK &&
                    _uiState.value.currentTrack?.id == seed.id &&
                    mc.playbackState != Player.STATE_IDLE
                val exclude = if (seed.kind == PlaybackRadioSeedKind.TRACK) setOf(seed.id) else emptySet()
                val res = radioEngine.buildRadio(
                    seed = seed,
                    accountId = accId,
                    excludeIds = exclude,
                    privateSession = priv,
                    limit = 35,
                )
                if (res.tracks.isEmpty()) {
                    _uiState.update { it.copy(isLoadingRadio = false, radioNotice = "empty:$label") }
                    return@launch
                }

                deactivateAiDjSession()
                stopPreview()
                deviceMonitor.clearPendingReconnect()
                bumpQueueGeneration(radioLabel = label)

                if (seedPlaying && mc.mediaItemCount > 0) {
                    val curIdx = mc.currentMediaItemIndex.coerceIn(0, mc.mediaItemCount - 1)
                    if (curIdx + 1 < mc.mediaItemCount) {
                        mc.removeMediaItems(curIdx + 1, mc.mediaItemCount)
                    }
                    trackRegistry.registerAll(res.tracks)
                    mc.addMediaItems(res.tracks.map(::toMediaItem))
                    syncFromController(mc)
                    saveSession()
                    _uiState.update {
                        it.copy(
                            isLoadingRadio = false,
                            activeRadioLabel = label,
                            radioNotice = "queued:$label:${res.tracks.size}",
                        )
                    }
                } else {
                    val finalQueue = if (seed.kind == PlaybackRadioSeedKind.TRACK && seed.seedTrack != null) {
                        listOf(seed.seedTrack) + res.tracks
                    } else {
                        res.tracks
                    }
                    trackRegistry.registerAll(finalQueue)
                    mc.shuffleModeEnabled = false
                    mc.setMediaItems(finalQueue.map(::toMediaItem), 0, 0L)
                    applyPlaybackSpeed(mc, settingsRepo.settings.value.playbackSpeed)
                    mc.prepare()
                    mc.play()
                    syncFromController(mc)
                    saveSession()
                    _uiState.update {
                        it.copy(
                            isLoadingRadio = false,
                            activeRadioLabel = label,
                            radioNotice = "started:$label:${finalQueue.size}",
                        )
                    }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingRadio = false,
                        errorMessage = e.message ?: "Failed to start radio",
                    )
                }
            }
        }
    }

    fun dismissRadioNotice() {
        _uiState.update { it.copy(radioNotice = null) }
    }

    private fun accumulateStreamTelemetry(deltaMs: Long) {
        val cur = _uiState.value.currentTrack ?: return
        if (cur.id != trackedTrackId) {
            trackedTrackId = cur.id
            trackedPlayMs = 0L
            trackedScrobbled = false
            trackedStartEpochSec = System.currentTimeMillis() / 1000L
        }
        trackedPlayMs += deltaMs
        if (trackedPlayMs >= PlaybackCircuitBreaker.SUSTAINED_PLAYBACK_MS) {
            circuitBreaker.recordSustainedPlaybackConfirmed()
            val curState = _uiState.value
            val clearBanner = curState.activeFailure?.track?.id == cur.id
            val hadFailedFlag = cur.id in curState.failedTracks
            if (clearBanner || hadFailedFlag) {
                _uiState.update { s ->
                    s.copy(
                        activeFailure = if (s.activeFailure?.track?.id == cur.id) null else s.activeFailure,
                        failedTracks = s.failedTracks - cur.id,
                    )
                }
            }
        }
        val dur = cur.durationMs.toLong()
        val qualified = trackedPlayMs >= 30_000L || (dur in 5_000L..60_000L && trackedPlayMs >= dur / 2L)
        if (qualified && !trackedScrobbled) {
            trackedScrobbled = true
            val priv = settingsRepo.settings.value.privateSession
            scrobbler.onTrackScrobbleQualified(cur, trackedStartEpochSec, priv)
        }
    }

    private fun flushTrackedStreamStats() {
        val prevTrack = _uiState.value.currentTrack ?: return
        val played = trackedPlayMs
        if (played < 5_000L) return
        val accId = spotifySession.activeAccountId.value
        val priv = settingsRepo.settings.value.privateSession
        ioScope.launch {
            statsRepo.recordPlayIfQualified(accId, prevTrack, played, priv)
        }
        trackedPlayMs = 0L
    }

    fun switchNamedQueue(targetQueueId: Int) {
        scope.launch {
            val s = _uiState.value
            val currentSnap = SavedQueueSnapshot(
                tracks = s.queue,
                currentIndex = s.currentIndex.coerceAtLeast(0),
                positionMs = s.positionMs,
                shuffle = s.shuffleEnabled,
                repeatMode = s.repeatMode,
            )
            val targetSnap = queueManager.switchQueue(targetQueueId, currentSnap) ?: return@launch
            val mc = controller ?: return@launch
            deactivateAiDjSession()
            bumpQueueGeneration(radioLabel = null)
            if (targetSnap.tracks.isEmpty()) {
                mc.clearMediaItems()
                syncFromController(mc)
            } else {
                trackRegistry.registerAll(targetSnap.tracks)
                mc.shuffleModeEnabled = targetSnap.shuffle
                mc.repeatMode = targetSnap.repeatMode
                mc.setMediaItems(
                    targetSnap.tracks.map(::toMediaItem),
                    targetSnap.currentIndex.coerceIn(0, targetSnap.tracks.lastIndex),
                    targetSnap.positionMs.coerceAtLeast(0L),
                )
                mc.prepare()
                syncFromController(mc)
            }
        }
    }

    fun replaceQueueOrder(newOrder: List<Track>) {
        if (newOrder.isEmpty()) return
        val curId = _uiState.value.currentTrack?.id
        val newIdx = newOrder.indexOfFirst { it.id == curId }.coerceAtLeast(0)
        val pos = controller?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val wasPlaying = controller?.isPlaying == true
        trackRegistry.registerAll(newOrder)
        val mc = controller ?: return
        mc.setMediaItems(newOrder.map(::toMediaItem), newIdx, pos)
        mc.prepare()
        if (wasPlaying) mc.play()
        syncFromController(mc)
        saveSession()
    }

    fun playLocalTracks(entities: List<LocalTrackEntity>, startIndex: Int = 0, shuffle: Boolean = false) {
        val tracks = entities.map(LocalLibraryScanner::toTrack)
        playTracks(tracks, startIndex, shuffle)
    }

    // --- Transport & Queue Controls ---

    fun playTracks(tracks: List<Track>, startIndex: Int = 0, shuffle: Boolean = false) {
        deactivateAiDjSession()
        cancelPendingAutoSkip()
        circuitBreaker.reset()
        val allowScFallback = settingsRepo.settings.value.soundCloudUnavailableMode == SoundCloudUnavailableMode.FALLBACK_YOUTUBE
        val requestedTrack = tracks.getOrNull(startIndex)
        fun isTrackPlayable(t: Track): Boolean =
            t.playable ||
                matchService.cachedMatch(t.id)?.manual == true ||
                (t.isSoundCloud && allowScFallback)

        val playable = tracks.filter(::isTrackPlayable)
        if (playable.isEmpty()) {
            val failedTrack = requestedTrack ?: tracks.firstOrNull()
            val info = failedTrack?.let { t ->
                val srcLabel = PlaybackFailureClassifier.sourceDisplayName(t, t.source)
                val detail = if (t.availabilityNote.isNotEmpty()) {
                    "Unavailable (${t.availabilityNote})"
                } else {
                    "Unavailable on primary source"
                }
                diagnosticLog.record(
                    track = t,
                    sourceLabel = srcLabel,
                    mediaId = t.videoId,
                    kind = PlaybackFailureKind.STREAM_UNAVAILABLE,
                    errorCode = 0,
                    detail = detail,
                    actionTaken = "CATALOG_UNAVAILABLE",
                    consecutiveCount = 1,
                )
                PlaybackFailureInfo(
                    id = ++failureSeq,
                    track = t,
                    kind = PlaybackFailureKind.STREAM_UNAVAILABLE,
                    sourceLabel = srcLabel,
                    technicalDetail = detail,
                    mediaId = t.videoId,
                )
            }
            _uiState.update { s ->
                s.copy(
                    activeFailure = info,
                    failedTracks = if (failedTrack != null && info != null) s.failedTracks + (failedTrack.id to info) else s.failedTracks,
                    errorMessage = if (info == null) "No playable tracks available" else null,
                )
            }
            return
        }
        val mappedIdx = if (requestedTrack != null) {
            val exact = playable.indexOfFirst { it.id == requestedTrack.id && it.uid == requestedTrack.uid }
            if (exact >= 0) exact else startIndex.coerceIn(0, playable.lastIndex)
        } else {
            startIndex.coerceIn(0, playable.lastIndex)
        }
        stopPreview()
        deviceMonitor.clearPendingReconnect()
        bumpQueueGeneration(radioLabel = null)
        trackRegistry.registerAll(playable)
        val mc = controller ?: return
        val safeIdx = mappedIdx.coerceIn(0, playable.lastIndex)
        pendingExplicitTrackId = playable[safeIdx].id
        previousActiveTrack = playable[safeIdx]
        mc.shuffleModeEnabled = shuffle
        mc.setMediaItems(playable.map(::toMediaItem), safeIdx, 0L)
        applyPlaybackSpeed(mc, settingsRepo.settings.value.playbackSpeed)
        mc.prepare()
        mc.play()
        syncFromController(mc)
        val skippedFailure = if (requestedTrack != null && !isTrackPlayable(requestedTrack)) {
            val srcLabel = PlaybackFailureClassifier.sourceDisplayName(requestedTrack, requestedTrack.source)
            PlaybackFailureInfo(
                id = ++failureSeq,
                track = requestedTrack,
                kind = PlaybackFailureKind.STREAM_UNAVAILABLE,
                sourceLabel = srcLabel,
                technicalDetail = requestedTrack.availabilityNote.ifBlank { "Unavailable on catalog source" },
                mediaId = requestedTrack.videoId,
                autoSkippedToNext = true,
            )
        } else null
        _uiState.update {
            it.copy(
                activeFailure = skippedFailure,
                errorMessage = null,
                sponsorBlockNotice = null,
            )
        }
        saveSession()
        checkAutoplayRefill(mc, playbackEnded = false)
    }

    fun playNext(track: Track) {
        trackRegistry.register(track)
        val mc = controller ?: return
        if (mc.mediaItemCount == 0) {
            playTracks(listOf(track), 0)
            return
        }
        val insertIdx = (mc.currentMediaItemIndex + 1).coerceAtMost(mc.mediaItemCount)
        mc.addMediaItem(insertIdx, toMediaItem(track))
        syncFromController(mc)
        saveSession()
    }

    fun addToQueue(track: Track) {
        trackRegistry.register(track)
        val mc = controller ?: return
        if (mc.mediaItemCount == 0) {
            playTracks(listOf(track), 0)
            return
        }
        mc.addMediaItem(toMediaItem(track))
        syncFromController(mc)
        saveSession()
    }

    fun removeFromQueue(index: Int) {
        val mc = controller ?: return
        if (index !in 0 until mc.mediaItemCount) return
        mc.removeMediaItem(index)
        syncFromController(mc)
        saveSession()
        checkAutoplayRefill(mc, playbackEnded = false)
    }

    fun jumpToIndex(index: Int) {
        cancelPendingAutoSkip()
        circuitBreaker.reset()
        val mc = controller ?: return
        if (index !in 0 until mc.mediaItemCount) return
        val targetId = mc.getMediaItemAt(index).mediaId
        pendingExplicitTrackId = targetId
        _uiState.update { it.copy(activeFailure = null, errorMessage = null) }
        mc.seekTo(index, 0L)
        mc.prepare()
        mc.play()
    }

    fun togglePlayPause() {
        cancelPendingAutoSkip()
        val mc = controller ?: return
        deviceMonitor.clearPendingReconnect()
        if (mc.isPlaying) {
            djVoiceHost.stop()
            mc.pause()
        } else {
            circuitBreaker.reset()
            _uiState.update { it.copy(activeFailure = null, errorMessage = null) }
            if (mc.playbackState == Player.STATE_IDLE) mc.prepare()
            mc.play()
        }
    }

    fun seekTo(ms: Long) {
        val mc = controller ?: return
        mc.seekTo(ms.coerceAtLeast(0L))
        _uiState.update { it.copy(positionMs = ms.coerceAtLeast(0L)) }
    }

    fun skipNext() {
        cancelPendingAutoSkip()
        circuitBreaker.reset()
        _uiState.update { it.copy(activeFailure = null, errorMessage = null) }
        val mc = controller ?: return
        if (mc.hasNextMediaItem()) {
            mc.seekToNextMediaItem()
            mc.prepare()
            mc.play()
        }
    }

    fun skipPrevious() {
        cancelPendingAutoSkip()
        circuitBreaker.reset()
        _uiState.update { it.copy(activeFailure = null, errorMessage = null) }
        val mc = controller ?: return
        if (mc.currentPosition > 3000L || !mc.hasPreviousMediaItem()) {
            mc.seekTo(0L)
        } else {
            mc.seekToPreviousMediaItem()
        }
        mc.prepare()
        mc.play()
    }

    fun toggleShuffle() {
        val mc = controller ?: return
        mc.shuffleModeEnabled = !mc.shuffleModeEnabled
    }

    fun cycleRepeatMode() {
        val mc = controller ?: return
        mc.repeatMode = when (mc.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    fun dismissSponsorNotice() {
        _uiState.update { it.copy(sponsorBlockNotice = null) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun dismissActiveFailure() {
        _uiState.update { it.copy(activeFailure = null) }
    }

    fun retryTrack(track: Track) {
        cancelPendingAutoSkip()
        circuitBreaker.reset()
        ioScope.launch {
            matchService.cachedMatch(track.id)?.let { matchService.forgetStream(it.videoId) }
            if (track.videoId.isNotEmpty()) matchService.forgetStream(track.videoId)
            audioCache.evictTrack(track.id)
            serviceBridge.clearFailureFor(track.id)
            scope.launch {
                _uiState.update { s ->
                    s.copy(
                        activeFailure = null,
                        errorMessage = null,
                        failedTracks = s.failedTracks - track.id,
                    )
                }
                val mc = controller ?: return@launch
                trackRegistry.register(track)
                trackRegistry.markRefresh(track.id)
                val queueIdx = (0 until mc.mediaItemCount).firstOrNull { mc.getMediaItemAt(it).mediaId == track.id }
                if (queueIdx != null) {
                    pendingExplicitTrackId = track.id
                    mc.replaceMediaItem(queueIdx, toMediaItem(track))
                    mc.seekTo(queueIdx, 0L)
                    mc.prepare()
                    mc.play()
                } else {
                    playTracks(listOf(track.copy(playable = true)), 0)
                }
            }
        }
    }

    fun applyPinnedMatch(track: Track, match: YouTubeMatch, playImmediately: Boolean = true) {
        cancelPendingAutoSkip()
        circuitBreaker.reset()
        ioScope.launch {
            matchService.pin(track.id, match)
            matchService.forgetStream(match.videoId)
            audioCache.evictTrack(track.id)
            serviceBridge.clearFailureFor(track.id)
            scope.launch {
                val rescued = track.copy(playable = true)
                trackRegistry.register(rescued)
                _uiState.update { s ->
                    s.copy(
                        activeFailure = if (s.activeFailure?.track?.id == track.id) null else s.activeFailure,
                        failedTracks = s.failedTracks - track.id,
                        errorMessage = null,
                    )
                }
                val mc = controller ?: return@launch
                val queueIdx = (0 until mc.mediaItemCount).firstOrNull { mc.getMediaItemAt(it).mediaId == track.id }
                if (queueIdx != null) {
                    trackRegistry.markRefresh(track.id)
                    mc.replaceMediaItem(queueIdx, toMediaItem(rescued))
                    if (queueIdx == mc.currentMediaItemIndex || playImmediately) {
                        pendingExplicitTrackId = track.id
                        mc.seekTo(queueIdx, 0L)
                        mc.prepare()
                        mc.play()
                    }
                } else if (playImmediately) {
                    playTracks(listOf(rescued), 0)
                }
            }
        }
    }

    private fun toMediaItem(track: Track): MediaItem {
        val artUri = track.album.images.bestUrl(512)?.let { Uri.parse(it) }
        val meta = MediaMetadata.Builder()
            .setTitle(track.name)
            .setArtist(track.artistLine)
            .setAlbumTitle(track.album.name)
            .setArtworkUri(artUri)
            .build()
        return MediaItem.Builder()
            .setMediaId(track.id)
            .setCustomCacheKey(track.id)
            .setUri(TrackRegistry.uriForTrack(track.id))
            .setMediaMetadata(meta)
            .build()
    }

    private fun saveSession() {
        val state = _uiState.value
        val snapshot = SavedSession(
            queue = state.queue,
            index = state.currentIndex.coerceAtLeast(0),
            positionMs = state.positionMs,
        )
        ioScope.launch {
            runCatching {
                val tmp = File(sessionFile.parentFile, "${sessionFile.name}.tmp")
                tmp.writeText(json.encodeToString(snapshot))
                if (!tmp.renameTo(sessionFile)) {
                    sessionFile.writeText(tmp.readText())
                    tmp.delete()
                }
            }
        }
    }

    private fun restoreSavedSession(mc: MediaController) {
        if (!sessionFile.exists()) return
        val saved = runCatching { json.decodeFromString<SavedSession>(sessionFile.readText()) }.getOrNull() ?: return
        if (saved.queue.isEmpty()) return
        trackRegistry.registerAll(saved.queue)
        val idx = saved.index.coerceIn(0, saved.queue.lastIndex)
        mc.setMediaItems(saved.queue.map(::toMediaItem), idx, saved.positionMs.coerceAtLeast(0L))
        mc.prepare()
        syncFromController(mc)
    }
}
