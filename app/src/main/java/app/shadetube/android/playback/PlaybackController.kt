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
import app.shadetube.android.core.SettingsRepository
import app.shadetube.android.db.LocalTrackEntity
import app.shadetube.android.db.PodcastEpisodeEntity
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import app.shadetube.android.offline.LocalLibraryScanner
import app.shadetube.android.offline.PodcastRepository
import app.shadetube.android.smart.ContentFilterManager
import app.shadetube.android.smart.PlaybackRadioSeed
import app.shadetube.android.smart.PlaybackRadioSeedKind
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
    private val spotifySession: SpotifySession,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val sessionFile = File(context.filesDir, "session_queue.json")

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    val previewState: StateFlow<PreviewUiState> = previewPlayer.state

    private var controller: MediaController? = null
    private var tickerJob: Job? = null
    private var sponsorJob: Job? = null
    private var prefetchJob: Job? = null
    private var previewResolveJob: Job? = null
    private var radioJob: Job? = null
    private var autoplayJob: Job? = null
    private var queueGeneration: Long = 0L
    private var autoplayInFlight: Boolean = false
    private val autoplayTriedSeeds = LinkedHashSet<String>()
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
        bindDeviceWatcher()
        bindListenTogether()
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
                    checkAutoplayRefill(mc, playbackEnded = true)
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                persistPodcastProgressNow()
                flushTrackedStreamStats()
                sponsorTracker.clear()
                sponsorLoadedVideoId = ""
                syncFromController(mc)
                syncPodcastSpeechDsp()
                prefetchNextTrack(mc)
                saveSession()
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
                _uiState.update {
                    it.copy(errorMessage = error.cause?.message ?: error.message ?: "Playback error")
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
                errorMessage = null,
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
        if (!s.sponsorBlockEnabled || videoId.isEmpty()) return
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
        // Check blacklist / snooze / skip-explicit / AI-hide
        val accId = spotifySession.activeAccountId.value
        scope.launch {
            if (mc.mediaItemCount > 1 && contentFilters.shouldSkipTrack(accId, cur)) {
                if (mc.hasNextMediaItem()) {
                    mc.seekToNextMediaItem()
                    mc.play()
                }
                return@launch
            }
            // Proactive Autoplay refill when <= 1 track remains in queue
            checkAutoplayRefill(mc, playbackEnded = false)
        }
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
        val playable = tracks.filter { it.playable }
        if (playable.isEmpty()) return
        stopPreview()
        deviceMonitor.clearPendingReconnect()
        bumpQueueGeneration(radioLabel = null)
        trackRegistry.registerAll(playable)
        val mc = controller ?: return
        val safeIdx = startIndex.coerceIn(0, playable.lastIndex)
        mc.shuffleModeEnabled = shuffle
        mc.setMediaItems(playable.map(::toMediaItem), safeIdx, 0L)
        applyPlaybackSpeed(mc, settingsRepo.settings.value.playbackSpeed)
        mc.prepare()
        mc.play()
        syncFromController(mc)
        _uiState.update { it.copy(errorMessage = null, sponsorBlockNotice = null) }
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
        val mc = controller ?: return
        if (index !in 0 until mc.mediaItemCount) return
        mc.seekTo(index, 0L)
        mc.prepare()
        mc.play()
    }

    fun togglePlayPause() {
        val mc = controller ?: return
        deviceMonitor.clearPendingReconnect()
        if (mc.isPlaying) {
            mc.pause()
        } else {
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
        val mc = controller ?: return
        if (mc.hasNextMediaItem()) {
            mc.seekToNextMediaItem()
            mc.play()
        }
    }

    fun skipPrevious() {
        val mc = controller ?: return
        if (mc.currentPosition > 3000L || !mc.hasPreviousMediaItem()) {
            mc.seekTo(0L)
        } else {
            mc.seekToPreviousMediaItem()
        }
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

    fun applyPinnedMatch(track: Track, match: YouTubeMatch) {
        ioScope.launch {
            matchService.pin(track.id, match)
            matchService.forgetStream(match.videoId)
            audioCache.evictTrack(track.id)
            scope.launch {
                val mc = controller ?: return@launch
                if (_uiState.value.currentTrack?.id == track.id) {
                    val idx = mc.currentMediaItemIndex
                    trackRegistry.markRefresh(track.id)
                    mc.replaceMediaItem(idx, toMediaItem(track))
                    mc.seekTo(idx, 0L)
                    mc.prepare()
                    mc.play()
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
