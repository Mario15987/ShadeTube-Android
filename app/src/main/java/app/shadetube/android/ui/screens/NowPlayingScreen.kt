package app.shadetube.android.ui.screens

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoGraph
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicVideo
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import app.shadetube.android.lyrics.LyricVoice
import app.shadetube.android.lyrics.Romanizer
import app.shadetube.android.ui.components.CreditsAndFactsBottomSheet
import app.shadetube.android.ui.components.FullScreenVisualizerOverlay
import app.shadetube.android.ui.components.InlineVideoPlayerBox
import app.shadetube.android.ui.components.LyricsShareCardSheet
import app.shadetube.android.ui.components.LyricsVariantPickerSheet
import app.shadetube.android.ui.components.TapSyncLyricsSheet
import app.shadetube.android.video.VideoQualityCap
import app.shadetube.android.video.VideoStreamChoice
import kotlinx.coroutines.launch
import java.util.Locale
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.lyrics.LyricsData
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import app.shadetube.android.model.formatDurationMs
import app.shadetube.android.offline.ChapterMarker
import app.shadetube.android.offline.PodcastRepository
import app.shadetube.android.offline.TranscriptCue
import app.shadetube.android.playback.OutputDeviceType
import app.shadetube.android.playback.PlaybackUiState
import app.shadetube.android.smart.DjLiveState
import app.shadetube.android.ui.components.AiDjHostOverlayCard
import app.shadetube.android.ui.components.ArtworkImage
import app.shadetube.android.ui.components.PlaybackFailureBanner
import app.shadetube.android.ui.theme.CoverGradientBackground
import app.shadetube.android.ui.theme.rememberCoverPalette5

private enum class NowPlayingTab { PLAYER, LYRICS, CHAPTERS, TRANSCRIPT, QUEUE }

@Composable
fun NowPlayingScreen(
    state: PlaybackUiState,
    container: AppContainer,
    isLiked: Boolean,
    canLike: Boolean,
    onDismiss: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrev: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleLike: () -> Unit,
    onWrongMatch: () -> Unit,
    onMoreTrack: (Track) -> Unit,
    onOpenArtist: (String) -> Unit,
    onJumpQueue: (Int) -> Unit,
    onRemoveQueue: (Int) -> Unit,
    onOpenAudioStudio: () -> Unit,
    onOpenOutputPicker: () -> Unit,
    onRetryTrack: (Track) -> Unit = {},
    onPickSourceForTrack: (Track) -> Unit = { onWrongMatch() },
    onDismissFailure: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    djState: DjLiveState = DjLiveState(),
    onOpenAiDj: () -> Unit = {},
    onDjNextVibe: () -> Unit = {},
    onDjSkipVoice: () -> Unit = {},
    onDjDismissText: () -> Unit = {},
    onEnterPip: () -> Unit = {},
    isInPipMode: Boolean = false,
) {
    BackHandler(onBack = onDismiss)

    val track = state.currentTrack
    if (track == null) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    val scope = rememberCoroutineScope()
    val settings by container.settings.settings.collectAsState()
    val activeDevice by container.deviceMonitor.activeDevice.collectAsState()
    val autoEqBindings by container.autoEq.bindings.collectAsState()
    val hasActiveDsp = settings.eqEnabled ||
        (autoEqBindings[activeDevice.id]?.enabled == true) ||
        settings.crossfeedMode != app.shadetube.android.audio.CrossfeedMode.OFF

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isPodcast = track.id.startsWith(PodcastRepository.PODCAST_TRACK_PREFIX)
    var activeTab by remember { mutableStateOf(NowPlayingTab.PLAYER) }
    var lyrics by remember(track.id) { mutableStateOf<LyricsData?>(null) }
    var lyricsLoading by remember(track.id) { mutableStateOf(false) }
    var chapters by remember(track.id) { mutableStateOf<List<ChapterMarker>>(emptyList()) }
    var transcript by remember(track.id) { mutableStateOf<List<TranscriptCue>>(emptyList()) }

    var videoModeEnabled by remember { mutableStateOf(false) }
    var videoQuality by remember { mutableStateOf(VideoQualityCap.P720) }
    var videoChoice by remember(track.id, videoQuality) { mutableStateOf<VideoStreamChoice?>(null) }
    var videoLoading by remember(track.id, videoQuality) { mutableStateOf(false) }
    var showVisualizer by remember { mutableStateOf(false) }
    var showCreditsSheet by remember { mutableStateOf(false) }
    var showLyricsVariants by remember { mutableStateOf(false) }
    var showTapSync by remember { mutableStateOf(false) }
    var showShareCard by remember { mutableStateOf(false) }
    var romanizeEnabled by remember { mutableStateOf(false) }
    var translateEnabled by remember { mutableStateOf(false) }
    var translatedLines by remember(track.id) { mutableStateOf<List<String>>(emptyList()) }
    var lyricsOffsetMs by remember(track.id) { mutableIntStateOf(container.lyrics.getOffsetMs(track.id)) }

    LaunchedEffect(videoModeEnabled, track.id, videoQuality) {
        if (videoModeEnabled && !isPodcast) {
            videoLoading = true
            videoChoice = container.videoMode.resolveVideoForTrack(track, videoQuality)
            videoLoading = false
        } else {
            videoChoice = null
        }
    }

    LaunchedEffect(translateEnabled, lyrics) {
        if (translateEnabled && lyrics != null && translatedLines.isEmpty()) {
            val lyr = lyrics!!
            val hasEmbedded = lyr.lines.any { it.translation.isNotBlank() }
            if (hasEmbedded) {
                translatedLines = lyr.lines.map { it.translation }
            } else {
                val targetLang = Locale.getDefault().language.ifEmpty { "en" }
                translatedLines = container.lyrics.translator.translateLines(lyr.lines.map { it.text }, targetLang)
            }
        }
    }

    LaunchedEffect(track.id) {
        if (isPodcast) {
            val epId = track.id.removePrefix(PodcastRepository.PODCAST_TRACK_PREFIX)
            val ep = container.podcastRepo.getEpisode(epId)
            if (ep != null) {
                chapters = container.podcastRepo.loadChapters(ep)
                transcript = container.podcastRepo.loadTranscript(ep)
            }
            if (activeTab == NowPlayingTab.LYRICS) activeTab = NowPlayingTab.CHAPTERS
        } else {
            chapters = emptyList()
            transcript = emptyList()
            if (activeTab == NowPlayingTab.CHAPTERS || activeTab == NowPlayingTab.TRANSCRIPT) {
                activeTab = NowPlayingTab.PLAYER
            }
            lyricsLoading = true
            lyrics = runCatching { container.lyrics.getLyrics(track) }.getOrNull()
            lyricsLoading = false
        }
    }

    val artUrl = track.album.images.bestUrl(768)
    val coverPalette = rememberCoverPalette5(artUrl, MaterialTheme.colorScheme.primary)
    val coverAccent = coverPalette.firstOrNull() ?: MaterialTheme.colorScheme.primary
    val bgBase = MaterialTheme.colorScheme.background

    var dragDownY by remember { mutableFloatStateOf(0f) }

    if (isInPipMode) {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            if (videoModeEnabled && videoChoice != null) {
                InlineVideoPlayerBox(
                    container = container,
                    videoChoice = videoChoice,
                    loading = videoLoading,
                    audioPositionMs = state.positionMs,
                    isAudioPlaying = state.isPlaying,
                    playbackSpeed = state.playbackSpeed,
                    qualityCap = videoQuality,
                    onSelectQuality = { videoQuality = it },
                    onEnterPip = {},
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                ArtworkImage(url = artUrl, contentDescription = track.name, modifier = Modifier.fillMaxSize())
            }
        }
        return
    }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (dragDownY > 140f) onDismiss()
                        dragDownY = 0f
                    },
                    onDragCancel = { dragDownY = 0f },
                ) { _, delta ->
                    if (delta > 0) dragDownY += delta
                }
            },
        color = bgBase,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            if (settings.coverGradientEnabled) {
                CoverGradientBackground(
                    colors = coverPalette,
                    baseColor = bgBase,
                    modifier = Modifier.fillMaxSize(),
                    intensity = 0.28f,
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    coverAccent.copy(alpha = 0.28f),
                                    coverAccent.copy(alpha = 0.08f),
                                    bgBase,
                                ),
                            ),
                        ),
                )
            }
            // Readability scrim keeping top header and lower metadata/controls legible over bright covers
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to bgBase.copy(alpha = 0.22f),
                            0.32f to Color.Transparent,
                            0.60f to bgBase.copy(alpha = 0.42f),
                            0.84f to bgBase.copy(alpha = 0.78f),
                            1.0f to bgBase.copy(alpha = 0.92f),
                        ),
                    ),
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                // Top bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = null,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val headerTitle = if (
                            activeDevice.type != OutputDeviceType.SPEAKER &&
                            activeDevice.name.isNotBlank()
                        ) {
                            "${stringResource(R.string.now_playing_label).uppercase()} • ${activeDevice.name}"
                        } else {
                            stringResource(R.string.now_playing_label).uppercase()
                        }
                        Text(
                            text = headerTitle,
                            style = MaterialTheme.typography.labelSmall.copy(
                                letterSpacing = 0.5.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                        val cachedLabel = stringResource(R.string.cached_badge)
                        val badgeSpec = remember(
                            state.liveFormat,
                            state.streamInfo,
                            state.currentMatch,
                            track.id,
                            state.isCached,
                            cachedLabel,
                        ) {
                            buildQualityBadgeSpec(state, cachedLabel)
                        }
                        if (!badgeSpec.isEmpty) {
                            Spacer(Modifier.height(3.dp))
                            AudioQualityBadge(
                                spec = badgeSpec,
                                onClick = onOpenAudioStudio,
                            )
                        }
                        if (state.activeTransitionLabel != null) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = state.activeTransitionLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    IconButton(onClick = onWrongMatch) {
                        Icon(Icons.Rounded.SwapHoriz, contentDescription = stringResource(R.string.wrong_match))
                    }
                    IconButton(onClick = { onMoreTrack(track) }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = null)
                    }
                }

                state.activeFailure?.let { failure ->
                    PlaybackFailureBanner(
                        failure = failure,
                        onChooseSource = { onPickSourceForTrack(failure.track) },
                        onRetry = { onRetryTrack(failure.track) },
                        onOpenDiagnostics = onOpenDiagnostics,
                        onDismiss = onDismissFailure,
                    )
                }

                if (djState.active || djState.isLoadingBlock) {
                    AiDjHostOverlayCard(
                        djState = djState,
                        onOpenControls = onOpenAiDj,
                        onNextVibe = onDjNextVibe,
                        onSkipVoice = onDjSkipVoice,
                        onDismissText = onDjDismissText,
                    )
                }

                if (isLandscape) {
                    // Two-pane landscape layout
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                ArtworkImage(
                                    url = artUrl,
                                    contentDescription = track.name,
                                    modifier = Modifier.size(116.dp),
                                    shape = RoundedCornerShape(10.dp),
                                )
                                Spacer(Modifier.width(14.dp))
                                TrackMetadataBlock(
                                    track = track,
                                    isLiked = isLiked,
                                    canLike = canLike,
                                    onToggleLike = onToggleLike,
                                    onOpenArtist = onOpenArtist,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            PlayerControlsSection(
                                state = state,
                                chapters = chapters,
                                privateSession = settings.privateSession,
                                hasActiveDsp = hasActiveDsp,
                                onSeekTo = onSeekTo,
                                onTogglePlay = onTogglePlay,
                                onSkipNext = onSkipNext,
                                onSkipPrev = onSkipPrev,
                                onToggleShuffle = onToggleShuffle,
                                onCycleRepeat = onCycleRepeat,
                                onOpenAudioStudio = onOpenAudioStudio,
                                onOpenOutputPicker = onOpenOutputPicker,
                                videoModeEnabled = videoModeEnabled,
                                onToggleVideo = if (!isPodcast) { { videoModeEnabled = !videoModeEnabled } } else null,
                                onOpenVisualizer = { showVisualizer = true },
                                onOpenCredits = { showCreditsSheet = true },
                                onCycleSpeed = {
                                    val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
                                    val nextIdx = (speeds.indexOfFirst { kotlin.math.abs(it - settings.playbackSpeed) < 0.05f } + 1) % speeds.size
                                    scope.launch { container.settings.setPlaybackSpeed(speeds[nextIdx]) }
                                },
                                onTogglePrivateSession = {
                                    scope.launch { container.settings.setPrivateSession(!settings.privateSession) }
                                },
                                djActive = djState.active,
                                onOpenAiDj = onOpenAiDj,
                            )
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        ) {
                            val sideTab = if (activeTab == NowPlayingTab.QUEUE) NowPlayingTab.QUEUE else NowPlayingTab.LYRICS
                            NowPlayingTabSwitcher(
                                tabs = listOf(
                                    NowPlayingTab.LYRICS to stringResource(R.string.tab_lyrics),
                                    NowPlayingTab.QUEUE to stringResource(R.string.tab_queue),
                                ),
                                activeTab = sideTab,
                                onSelectTab = { activeTab = it },
                            )
                            Spacer(Modifier.height(8.dp))
                            if (sideTab == NowPlayingTab.LYRICS) {
                                LyricsPane(
                                    lyrics = lyrics,
                                    loading = lyricsLoading,
                                    positionMs = state.positionMs + lyricsOffsetMs,
                                    romanize = romanizeEnabled,
                                    translate = translateEnabled,
                                    translatedLines = translatedLines,
                                    onToggleRomanize = { romanizeEnabled = !romanizeEnabled },
                                    onToggleTranslate = { translateEnabled = !translateEnabled },
                                    onOpenOptions = { showLyricsVariants = true },
                                    onOpenTapSync = { showTapSync = true },
                                    onOpenShareCard = { showShareCard = true },
                                    onSeekTo = onSeekTo,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                QueuePane(
                                    state = state,
                                    autoplayEnabled = settings.autoplayEnabled,
                                    onToggleAutoplay = { enabled -> scope.launch { container.settings.setAutoplayEnabled(enabled) } },
                                    onJumpQueue = onJumpQueue,
                                    onRemoveQueue = onRemoveQueue,
                                    onPickSource = onPickSourceForTrack,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }
                } else {
                    // Portrait layout: Segmented switcher + content
                    val tabs = if (isPodcast) {
                        listOf(
                            NowPlayingTab.PLAYER to stringResource(R.string.tab_player),
                            NowPlayingTab.CHAPTERS to stringResource(R.string.tab_chapters),
                            NowPlayingTab.TRANSCRIPT to stringResource(R.string.tab_transcript),
                            NowPlayingTab.QUEUE to stringResource(R.string.tab_queue),
                        )
                    } else {
                        listOf(
                            NowPlayingTab.PLAYER to stringResource(R.string.tab_player),
                            NowPlayingTab.LYRICS to stringResource(R.string.tab_lyrics),
                            NowPlayingTab.QUEUE to stringResource(R.string.tab_queue),
                        )
                    }
                    NowPlayingTabSwitcher(
                        tabs = tabs,
                        activeTab = activeTab,
                        onSelectTab = { activeTab = it },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )

                    when (activeTab) {
                        NowPlayingTab.PLAYER -> {
                            BoxWithConstraints(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                            ) {
                                val needsScroll = maxHeight < 410.dp
                                val compactArtMax = minOf((maxWidth - 40.dp).coerceAtLeast(120.dp), 220.dp)
                                if (needsScroll) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .verticalScroll(rememberScrollState())
                                            .padding(horizontal = 20.dp, vertical = 8.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 6.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            NowPlayingMediaSlot(
                                                maxWidth = compactArtMax,
                                                maxHeight = compactArtMax,
                                                videoModeEnabled = videoModeEnabled,
                                                isPodcast = isPodcast,
                                                container = container,
                                                videoChoice = videoChoice,
                                                videoLoading = videoLoading,
                                                state = state,
                                                videoQuality = videoQuality,
                                                onSelectQuality = { videoQuality = it },
                                                onEnterPip = onEnterPip,
                                                artUrl = artUrl,
                                                trackName = track.name,
                                            )
                                        }
                                        Spacer(Modifier.height(12.dp))
                                        TrackMetadataBlock(
                                            track = track,
                                            isLiked = isLiked,
                                            canLike = canLike,
                                            onToggleLike = onToggleLike,
                                            onOpenArtist = onOpenArtist,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        PlayerControlsSection(
                                            state = state,
                                            chapters = chapters,
                                            privateSession = settings.privateSession,
                                            hasActiveDsp = hasActiveDsp,
                                            onSeekTo = onSeekTo,
                                            onTogglePlay = onTogglePlay,
                                            onSkipNext = onSkipNext,
                                            onSkipPrev = onSkipPrev,
                                            onToggleShuffle = onToggleShuffle,
                                            onCycleRepeat = onCycleRepeat,
                                            onOpenAudioStudio = onOpenAudioStudio,
                                            onOpenOutputPicker = onOpenOutputPicker,
                                            videoModeEnabled = videoModeEnabled,
                                            onToggleVideo = if (!isPodcast) { { videoModeEnabled = !videoModeEnabled } } else null,
                                            onOpenVisualizer = { showVisualizer = true },
                                            onOpenCredits = { showCreditsSheet = true },
                                            onCycleSpeed = {
                                                val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
                                                val nextIdx = (speeds.indexOfFirst { kotlin.math.abs(it - settings.playbackSpeed) < 0.05f } + 1) % speeds.size
                                                scope.launch { container.settings.setPlaybackSpeed(speeds[nextIdx]) }
                                            },
                                            onTogglePrivateSession = {
                                                scope.launch { container.settings.setPrivateSession(!settings.privateSession) }
                                            },
                                            djActive = djState.active,
                                            onOpenAiDj = onOpenAiDj,
                                        )
                                        Spacer(Modifier.height(8.dp))
                                    }
                                } else {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(horizontal = 20.dp, vertical = 8.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        BoxWithConstraints(
                                            modifier = Modifier
                                                .weight(1f)
                                                .fillMaxWidth()
                                                .clipToBounds()
                                                .padding(vertical = 6.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            NowPlayingMediaSlot(
                                                maxWidth = maxWidth,
                                                maxHeight = maxHeight,
                                                videoModeEnabled = videoModeEnabled,
                                                isPodcast = isPodcast,
                                                container = container,
                                                videoChoice = videoChoice,
                                                videoLoading = videoLoading,
                                                state = state,
                                                videoQuality = videoQuality,
                                                onSelectQuality = { videoQuality = it },
                                                onEnterPip = onEnterPip,
                                                artUrl = artUrl,
                                                trackName = track.name,
                                            )
                                        }
                                        Spacer(Modifier.height(10.dp))
                                        TrackMetadataBlock(
                                            track = track,
                                            isLiked = isLiked,
                                            canLike = canLike,
                                            onToggleLike = onToggleLike,
                                            onOpenArtist = onOpenArtist,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        PlayerControlsSection(
                                            state = state,
                                            chapters = chapters,
                                            privateSession = settings.privateSession,
                                            hasActiveDsp = hasActiveDsp,
                                            onSeekTo = onSeekTo,
                                            onTogglePlay = onTogglePlay,
                                            onSkipNext = onSkipNext,
                                            onSkipPrev = onSkipPrev,
                                            onToggleShuffle = onToggleShuffle,
                                            onCycleRepeat = onCycleRepeat,
                                            onOpenAudioStudio = onOpenAudioStudio,
                                            onOpenOutputPicker = onOpenOutputPicker,
                                            videoModeEnabled = videoModeEnabled,
                                            onToggleVideo = if (!isPodcast) { { videoModeEnabled = !videoModeEnabled } } else null,
                                            onOpenVisualizer = { showVisualizer = true },
                                            onOpenCredits = { showCreditsSheet = true },
                                            onCycleSpeed = {
                                                val speeds = listOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
                                                val nextIdx = (speeds.indexOfFirst { kotlin.math.abs(it - settings.playbackSpeed) < 0.05f } + 1) % speeds.size
                                                scope.launch { container.settings.setPlaybackSpeed(speeds[nextIdx]) }
                                            },
                                            onTogglePrivateSession = {
                                                scope.launch { container.settings.setPrivateSession(!settings.privateSession) }
                                            },
                                            djActive = djState.active,
                                            onOpenAiDj = onOpenAiDj,
                                        )
                                        Spacer(Modifier.height(4.dp))
                                    }
                                }
                            }
                        }
                        NowPlayingTab.LYRICS -> {
                            LyricsPane(
                                lyrics = lyrics,
                                loading = lyricsLoading,
                                positionMs = state.positionMs + lyricsOffsetMs,
                                romanize = romanizeEnabled,
                                translate = translateEnabled,
                                translatedLines = translatedLines,
                                onToggleRomanize = { romanizeEnabled = !romanizeEnabled },
                                onToggleTranslate = { translateEnabled = !translateEnabled },
                                onOpenOptions = { showLyricsVariants = true },
                                onOpenTapSync = { showTapSync = true },
                                onOpenShareCard = { showShareCard = true },
                                onSeekTo = onSeekTo,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp),
                            )
                        }
                        NowPlayingTab.CHAPTERS -> {
                            ChaptersPane(
                                chapters = chapters,
                                positionMs = state.positionMs,
                                onSeekTo = onSeekTo,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp),
                            )
                        }
                        NowPlayingTab.TRANSCRIPT -> {
                            TranscriptPane(
                                cues = transcript,
                                positionMs = state.positionMs,
                                onSeekTo = onSeekTo,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp),
                            )
                        }
                        NowPlayingTab.QUEUE -> {
                            QueuePane(
                                state = state,
                                autoplayEnabled = settings.autoplayEnabled,
                                onToggleAutoplay = { enabled -> scope.launch { container.settings.setAutoplayEnabled(enabled) } },
                                onJumpQueue = onJumpQueue,
                                onRemoveQueue = onRemoveQueue,
                                onPickSource = onPickSourceForTrack,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
        if (showVisualizer) {
            FullScreenVisualizerOverlay(
                track = track,
                dspHub = container.audioDspHub,
                accentColor = coverAccent,
                onDismiss = { showVisualizer = false },
            )
        }
    }

    if (showCreditsSheet) {
        CreditsAndFactsBottomSheet(
            track = track,
            container = container,
            onDismiss = { showCreditsSheet = false },
        )
    }

    if (showLyricsVariants) {
        LyricsVariantPickerSheet(
            track = track,
            container = container,
            currentOffsetMs = lyricsOffsetMs,
            onOffsetChange = { off ->
                lyricsOffsetMs = off
                container.lyrics.setOffsetMs(track.id, off)
            },
            onSelectVariant = { chosen ->
                container.lyrics.saveCustomLyrics(track.id, chosen)
                lyrics = chosen
                translatedLines = emptyList()
            },
            onToggleDisable = { dis ->
                container.lyrics.setDisabled(track.id, dis)
                if (dis) lyrics = null
            },
            onDismiss = { showLyricsVariants = false },
        )
    }

    if (showTapSync && lyrics != null) {
        TapSyncLyricsSheet(
            track = track,
            initialLines = lyrics!!.lines,
            positionMs = state.positionMs,
            container = container,
            onSaved = { updated -> lyrics = updated },
            onDismiss = { showTapSync = false },
        )
    }

    if (showShareCard && lyrics != null) {
        LyricsShareCardSheet(
            track = track,
            lines = lyrics!!.lines,
            accentColor = coverAccent,
            container = container,
            onDismiss = { showShareCard = false },
        )
    }
}

@Composable
private fun NowPlayingTabSwitcher(
    tabs: List<Pair<NowPlayingTab, String>>,
    activeTab: NowPlayingTab,
    onSelectTab: (NowPlayingTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { (tab, title) ->
                val selected = activeTab == tab
                Surface(
                    onClick = { onSelectTab(tab) },
                    shape = RoundedCornerShape(19.dp),
                    color = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.88f)
                    } else {
                        Color.Transparent
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .heightIn(min = 38.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = if (selected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AudioQualityBadge(
    spec: QualityBadgeSpec,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val badgeStyle = MaterialTheme.typography.labelSmall.copy(
        fontSize = 10.5.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.2.sp,
    )

    BoxWithConstraints(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        val maxTextWidthPx = with(density) { (maxWidth - 18.dp).coerceAtLeast(60.dp).roundToPx() }
        val resolvedLines = remember(spec, badgeStyle, maxTextWidthPx) {
            val fullLine = spec.fullSingleLine()
            val fullMeasured = textMeasurer.measure(
                text = fullLine,
                style = badgeStyle,
                maxLines = 1,
                softWrap = false,
            )
            if (fullMeasured.size.width <= maxTextWidthPx) {
                listOf(fullLine)
            } else {
                val compactLine = spec.compactSingleLine()
                val compactMeasured = textMeasurer.measure(
                    text = compactLine,
                    style = badgeStyle,
                    maxLines = 1,
                    softWrap = false,
                )
                if (compactMeasured.size.width <= maxTextWidthPx) {
                    listOf(compactLine)
                } else {
                    val (l1Full, l2Full) = spec.twoLineSplit(compactCodec = false)
                    val l1Measured = textMeasurer.measure(
                        text = l1Full,
                        style = badgeStyle,
                        maxLines = 1,
                        softWrap = false,
                    )
                    val (l1, l2) = if (l1Measured.size.width <= maxTextWidthPx) {
                        l1Full to l2Full
                    } else {
                        spec.twoLineSplit(compactCodec = true)
                    }
                    listOf(l1, l2).filter { it.isNotEmpty() }
                }
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.82f),
            shape = RoundedCornerShape(6.dp),
            onClick = onClick,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                resolvedLines.forEach { line ->
                    Text(
                        text = line,
                        style = badgeStyle,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun NowPlayingMediaSlot(
    maxWidth: Dp,
    maxHeight: Dp,
    videoModeEnabled: Boolean,
    isPodcast: Boolean,
    container: AppContainer,
    videoChoice: VideoStreamChoice?,
    videoLoading: Boolean,
    state: PlaybackUiState,
    videoQuality: VideoQualityCap,
    onSelectQuality: (VideoQualityCap) -> Unit,
    onEnterPip: () -> Unit,
    artUrl: String?,
    trackName: String,
) {
    if (videoModeEnabled && !isPodcast) {
        val (targetW, targetH) = computeAspectFitSize(
            maxWidthDp = maxWidth.value,
            maxHeightDp = maxHeight.value,
            aspectRatio = 16f / 9f,
        )
        InlineVideoPlayerBox(
            container = container,
            videoChoice = videoChoice,
            loading = videoLoading,
            audioPositionMs = state.positionMs,
            isAudioPlaying = state.isPlaying,
            playbackSpeed = state.playbackSpeed,
            qualityCap = videoQuality,
            onSelectQuality = onSelectQuality,
            onEnterPip = onEnterPip,
            modifier = Modifier.size(width = targetW.dp, height = targetH.dp),
        )
    } else {
        val artSize = computeSquareArtworkSize(
            maxWidthDp = maxWidth.value,
            maxHeightDp = maxHeight.value,
            capDp = 360f,
        ).dp
        ArtworkImage(
            url = artUrl,
            contentDescription = trackName,
            modifier = Modifier.size(artSize),
            shape = RoundedCornerShape(14.dp),
        )
    }
}

@Composable
private fun TrackMetadataBlock(
    track: Track,
    isLiked: Boolean,
    canLike: Boolean,
    onToggleLike: () -> Unit,
    onOpenArtist: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = track.name,
                style = MaterialTheme.typography.headlineSmall.copy(
                    lineHeight = 26.sp,
                ),
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val firstArtistId = track.artists.firstOrNull()?.id.orEmpty()
            Text(
                text = track.artistLine,
                style = MaterialTheme.typography.bodyLarge.copy(
                    lineHeight = 21.sp,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(enabled = firstArtistId.isNotEmpty()) {
                        onOpenArtist(firstArtistId)
                    }
                    .padding(vertical = 2.dp),
            )
        }
        if (canLike && track.id.startsWith("spotify:track:")) {
            Spacer(Modifier.width(8.dp))
            IconButton(
                onClick = onToggleLike,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    contentDescription = null,
                    tint = if (isLiked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(26.dp),
                )
            }
        }
    }
}

@Composable
private fun PlayerControlsSection(
    state: PlaybackUiState,
    chapters: List<ChapterMarker>,
    privateSession: Boolean,
    hasActiveDsp: Boolean,
    onSeekTo: (Long) -> Unit,
    onTogglePlay: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrev: () -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onOpenAudioStudio: () -> Unit,
    onOpenOutputPicker: () -> Unit,
    videoModeEnabled: Boolean,
    onToggleVideo: (() -> Unit)?,
    onOpenVisualizer: () -> Unit,
    onOpenCredits: () -> Unit,
    onCycleSpeed: () -> Unit,
    onTogglePrivateSession: () -> Unit,
    djActive: Boolean = false,
    onOpenAiDj: () -> Unit = {},
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        StraightSeekBar(
            positionMs = state.positionMs,
            durationMs = state.durationMs,
            chapters = chapters,
            onSeekTo = onSeekTo,
        )
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formatDurationMs(state.positionMs.toInt()),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatDurationMs(state.durationMs.toInt()),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onToggleShuffle) {
                Icon(
                    imageVector = Icons.Rounded.Shuffle,
                    contentDescription = null,
                    tint = if (state.shuffleEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onSkipPrev, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Rounded.SkipPrevious,
                    contentDescription = null,
                    modifier = Modifier.size(34.dp),
                )
            }
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .size(66.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onTogglePlay),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (state.isBuffering) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.5.dp,
                        )
                    } else {
                        Icon(
                            imageVector = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }
            }
            IconButton(onClick = onSkipNext, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Rounded.SkipNext,
                    contentDescription = null,
                    modifier = Modifier.size(34.dp),
                )
            }
            IconButton(onClick = onCycleRepeat) {
                val icon = if (state.repeatMode == Player.REPEAT_MODE_ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat
                val tint = if (state.repeatMode != Player.REPEAT_MODE_OFF) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                Icon(imageVector = icon, contentDescription = null, tint = tint)
            }
        }
        Spacer(Modifier.height(10.dp))
        // Phase 2 DSP & Output Quick Strip + Interactive AI DJ button (horizontally adaptive, >=44dp touch targets)
        PlayerQuickActionsDock(
            djActive = djActive,
            hasActiveDsp = hasActiveDsp,
            playbackSpeed = state.playbackSpeed,
            videoModeEnabled = videoModeEnabled,
            privateSession = privateSession,
            onOpenAiDj = onOpenAiDj,
            onOpenAudioStudio = onOpenAudioStudio,
            onCycleSpeed = onCycleSpeed,
            onOpenOutputPicker = onOpenOutputPicker,
            onToggleVideo = onToggleVideo,
            onOpenVisualizer = onOpenVisualizer,
            onOpenCredits = onOpenCredits,
            onTogglePrivateSession = onTogglePrivateSession,
        )
    }
}

@Composable
private fun PlayerQuickActionsDock(
    djActive: Boolean,
    hasActiveDsp: Boolean,
    playbackSpeed: Float,
    videoModeEnabled: Boolean,
    privateSession: Boolean,
    onOpenAiDj: () -> Unit,
    onOpenAudioStudio: () -> Unit,
    onCycleSpeed: () -> Unit,
    onOpenOutputPicker: () -> Unit,
    onToggleVideo: (() -> Unit)?,
    onOpenVisualizer: () -> Unit,
    onOpenCredits: () -> Unit,
    onTogglePrivateSession: () -> Unit,
) {
    val scrollState = rememberScrollState()
    val fadeColor = MaterialTheme.colorScheme.background
    val speedActive = kotlin.math.abs(playbackSpeed - 1f) > 0.02f
    val speedText = if (playbackSpeed % 1f == 0f) {
        "${playbackSpeed.toInt()}x"
    } else {
        "%.2f".format(Locale.US, playbackSpeed).trimEnd('0').trimEnd('.') + "x"
    }

    Box(modifier = Modifier.fillMaxWidth()) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .horizontalScroll(scrollState)
                    .widthIn(min = maxWidth)
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    onClick = onOpenAiDj,
                    shape = RoundedCornerShape(22.dp),
                    color = if (djActive) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.24f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f)
                    },
                    border = if (djActive) {
                        BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
                    } else {
                        null
                    },
                    modifier = Modifier.heightIn(min = 42.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = stringResource(R.string.ai_dj_title),
                            modifier = Modifier.size(17.dp),
                            tint = if (djActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = stringResource(R.string.ai_dj_btn_short),
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                letterSpacing = 0.3.sp,
                            ),
                            color = if (djActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                QuickDockIconButton(
                    icon = Icons.Rounded.Equalizer,
                    contentDescription = stringResource(R.string.audio_studio_title),
                    active = hasActiveDsp,
                    onClick = onOpenAudioStudio,
                )

                Surface(
                    onClick = onCycleSpeed,
                    shape = RoundedCornerShape(22.dp),
                    color = if (speedActive) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.45f)
                    },
                    modifier = Modifier.heightIn(min = 42.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Speed,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = if (speedActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = speedText,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                letterSpacing = 0.2.sp,
                            ),
                            color = if (speedActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                QuickDockIconButton(
                    icon = Icons.Rounded.Speaker,
                    contentDescription = stringResource(R.string.output_picker_title),
                    active = false,
                    onClick = onOpenOutputPicker,
                )

                if (onToggleVideo != null) {
                    QuickDockIconButton(
                        icon = Icons.Rounded.MusicVideo,
                        contentDescription = stringResource(R.string.video_mode),
                        active = videoModeEnabled,
                        onClick = onToggleVideo,
                    )
                }

                QuickDockIconButton(
                    icon = Icons.Rounded.AutoGraph,
                    contentDescription = stringResource(R.string.visualizer_title),
                    active = false,
                    onClick = onOpenVisualizer,
                )

                QuickDockIconButton(
                    icon = Icons.Rounded.Info,
                    contentDescription = stringResource(R.string.credits_and_facts_title),
                    active = false,
                    onClick = onOpenCredits,
                )

                QuickDockIconButton(
                    icon = Icons.Rounded.VisibilityOff,
                    contentDescription = stringResource(R.string.private_session),
                    active = privateSession,
                    onClick = onTogglePrivateSession,
                )
            }
        }
        if (scrollState.canScrollBackward) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(18.dp)
                    .height(48.dp)
                    .background(
                        Brush.horizontalGradient(
                            listOf(fadeColor.copy(alpha = 0.9f), Color.Transparent),
                        ),
                    ),
            )
        }
        if (scrollState.canScrollForward) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(18.dp)
                    .height(48.dp)
                    .background(
                        Brush.horizontalGradient(
                            listOf(Color.Transparent, fadeColor.copy(alpha = 0.9f)),
                        ),
                    ),
            )
        }
    }
}

@Composable
private fun QuickDockIconButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (active) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.20f)
        } else {
            Color.Transparent
        },
        modifier = Modifier.size(44.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

@Composable
private fun StraightSeekBar(
    positionMs: Long,
    durationMs: Long,
    chapters: List<ChapterMarker> = emptyList(),
    onSeekTo: (Long) -> Unit,
) {
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var widthPx by remember { mutableFloatStateOf(1f) }

    val fraction = if (dragging) {
        dragFraction
    } else if (durationMs > 0L) {
        (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    val activeColor = MaterialTheme.colorScheme.primary
    val trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(32.dp)
            .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(durationMs) {
                detectTapGestures { offset ->
                    if (durationMs > 0L) {
                        val f = (offset.x / widthPx).coerceIn(0f, 1f)
                        onSeekTo((f * durationMs).toLong())
                    }
                }
            }
            .pointerInput(durationMs) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        if (durationMs > 0L) {
                            dragging = true
                            dragFraction = (offset.x / widthPx).coerceIn(0f, 1f)
                        }
                    },
                    onDragEnd = {
                        if (dragging && durationMs > 0L) {
                            onSeekTo((dragFraction * durationMs).toLong())
                        }
                        dragging = false
                    },
                    onDragCancel = { dragging = false },
                ) { change, _ ->
                    if (dragging) {
                        dragFraction = (change.position.x / widthPx).coerceIn(0f, 1f)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(14.dp)) {
            val cy = size.height / 2f
            val stroke = if (dragging) 5.dp.toPx() else 3.dp.toPx()
            drawLine(
                color = trackColor,
                start = Offset(0f, cy),
                end = Offset(size.width, cy),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
            val fillX = (size.width * fraction).coerceIn(0f, size.width)
            drawLine(
                color = activeColor,
                start = Offset(0f, cy),
                end = Offset(fillX, cy),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
            if (durationMs > 0L && chapters.isNotEmpty()) {
                for (ch in chapters) {
                    val f = (ch.startMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                    val cx = size.width * f
                    drawLine(
                        color = Color.White.copy(alpha = 0.75f),
                        start = Offset(cx, cy - 5.dp.toPx()),
                        end = Offset(cx, cy + 5.dp.toPx()),
                        strokeWidth = 1.5.dp.toPx(),
                    )
                }
            }
            drawCircle(
                color = activeColor,
                radius = if (dragging) 7.dp.toPx() else 5.dp.toPx(),
                center = Offset(fillX, cy),
            )
        }
    }
}

@Composable
private fun LyricsPane(
    lyrics: LyricsData?,
    loading: Boolean,
    positionMs: Long,
    romanize: Boolean,
    translate: Boolean,
    translatedLines: List<String>,
    onToggleRomanize: () -> Unit,
    onToggleTranslate: () -> Unit,
    onOpenOptions: () -> Unit,
    onOpenTapSync: () -> Unit,
    onOpenShareCard: () -> Unit,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    when {
        loading -> Box(modifier, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.lyrics_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        lyrics == null -> Box(modifier, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.lyrics_not_found), color = MaterialTheme.colorScheme.onSurfaceVariant)
                FilterChip(selected = false, onClick = onOpenOptions, label = { Text(stringResource(R.string.lyrics_options_title)) })
            }
        }
        lyrics.instrumental -> Box(modifier, contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.lyrics_instrumental), style = MaterialTheme.typography.titleLarge)
        }
        else -> {
            val listState = rememberLazyListState()
            val activeIdx = if (lyrics.synced) {
                lyrics.lines.indexOfLast { it.timeMs >= 0 && it.timeMs <= positionMs }
            } else {
                -1
            }

            LaunchedEffect(activeIdx) {
                if (activeIdx >= 0) {
                    listState.animateScrollToItem((activeIdx - 2).coerceAtLeast(0))
                }
            }

            Column(modifier = modifier) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = buildString {
                            append(stringResource(R.string.lyrics_source, lyrics.source.uppercase()))
                            if (lyrics.wordSynced) append(" • KARAOKE")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onToggleRomanize, modifier = Modifier.size(32.dp)) {
                            Text(
                                text = "Aa",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (romanize) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = onToggleTranslate, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Translate,
                                contentDescription = stringResource(R.string.lyrics_translate),
                                tint = if (translate) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(onClick = onOpenTapSync, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Timer,
                                contentDescription = stringResource(R.string.lyrics_tap_sync_title),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(onClick = onOpenShareCard, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Share,
                                contentDescription = stringResource(R.string.lyrics_share_card_title),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(onClick = onOpenOptions, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Tune,
                                contentDescription = stringResource(R.string.lyrics_options_title),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    itemsIndexed(lyrics.lines) { idx, line ->
                        if (line.text.isEmpty()) {
                            Spacer(Modifier.height(10.dp))
                        } else {
                            val isActive = idx == activeIdx
                            val isPast = lyrics.synced && idx < activeIdx
                            val align = when (line.voice) {
                                LyricVoice.TWO -> TextAlign.End
                                LyricVoice.BOTH -> TextAlign.Center
                                else -> TextAlign.Start
                            }
                            val baseSize = when {
                                line.background -> 16.sp
                                isActive -> 24.sp
                                else -> 20.sp
                            }
                            val activeColor = MaterialTheme.colorScheme.primary
                            val pastColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (line.background) 0.25f else 0.35f)
                            val futureColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (line.background) 0.42f else 0.58f)

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable(enabled = lyrics.synced && line.timeMs >= 0) {
                                        onSeekTo(line.timeMs.toLong())
                                    }
                                    .padding(vertical = 2.dp),
                            ) {
                                if (isActive && line.words.isNotEmpty()) {
                                    val annotated = buildAnnotatedString {
                                        for (w in line.words) {
                                            val sung = positionMs >= w.timeMs
                                            withStyle(
                                                SpanStyle(
                                                    color = if (sung) activeColor else futureColor,
                                                    fontWeight = if (sung) FontWeight.ExtraBold else FontWeight.SemiBold,
                                                ),
                                            ) {
                                                append(if (romanize) Romanizer.romanize(w.text) else w.text)
                                            }
                                        }
                                    }
                                    Text(
                                        text = annotated,
                                        style = MaterialTheme.typography.headlineSmall.copy(
                                            fontSize = baseSize,
                                            lineHeight = 30.sp,
                                        ),
                                        textAlign = align,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                } else {
                                    val color = when {
                                        !lyrics.synced -> MaterialTheme.colorScheme.onSurface
                                        isActive -> activeColor
                                        isPast -> pastColor
                                        else -> futureColor
                                    }
                                    Text(
                                        text = if (romanize) Romanizer.romanize(line.text) else line.text,
                                        style = MaterialTheme.typography.headlineSmall.copy(
                                            fontSize = baseSize,
                                            fontWeight = if (isActive) FontWeight.ExtraBold else FontWeight.SemiBold,
                                            lineHeight = 30.sp,
                                        ),
                                        color = color,
                                        textAlign = align,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                if (translate) {
                                    val tr = line.translation.ifBlank { translatedLines.getOrElse(idx) { "" } }
                                    if (tr.isNotBlank()) {
                                        Text(
                                            text = tr,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textAlign = align,
                                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChaptersPane(
    chapters: List<ChapterMarker>,
    positionMs: Long,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (chapters.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.chapters_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val activeIdx = chapters.indexOfLast { it.startMs <= positionMs }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(chapters) { idx, ch ->
            val active = idx == activeIdx
            Surface(
                color = if (active) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                else MaterialTheme.colorScheme.surfaceContainer,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().clickable { onSeekTo(ch.startMs) },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = formatDurationMs(ch.startMs.toInt()),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = ch.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun TranscriptPane(
    cues: List<TranscriptCue>,
    positionMs: Long,
    onSeekTo: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (cues.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.transcript_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val listState = rememberLazyListState()
    val activeIdx = cues.indexOfLast { it.startMs > 0L && it.startMs <= positionMs }
    LaunchedEffect(activeIdx) {
        if (activeIdx >= 0) listState.animateScrollToItem((activeIdx - 2).coerceAtLeast(0))
    }
    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        itemsIndexed(cues) { idx, cue ->
            val active = idx == activeIdx
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = cue.startMs >= 0L) { onSeekTo(cue.startMs) }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                if (cue.speaker.isNotEmpty() || cue.startMs > 0L) {
                    Text(
                        text = buildString {
                            if (cue.speaker.isNotEmpty()) append(cue.speaker)
                            if (cue.startMs > 0L) {
                                if (isNotEmpty()) append(" • ")
                                append(formatDurationMs(cue.startMs.toInt()))
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = cue.text,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                    ),
                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                )
            }
        }
    }
}

@Composable
private fun QueuePane(
    state: PlaybackUiState,
    autoplayEnabled: Boolean,
    onToggleAutoplay: (Boolean) -> Unit,
    onJumpQueue: (Int) -> Unit,
    onRemoveQueue: (Int) -> Unit,
    onPickSource: (Track) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.queue.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.queue_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 8.dp),
    ) {
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.75f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_autoplay),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        state.activeRadioLabel?.let { lbl ->
                            Text(
                                text = stringResource(R.string.radio_active_badge, lbl),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Switch(
                        checked = autoplayEnabled,
                        onCheckedChange = onToggleAutoplay,
                    )
                }
            }
        }
        itemsIndexed(state.queue, key = { idx, t -> "${idx}_${t.id}" }) { idx, track ->
            val current = idx == state.currentIndex
            val failed = track.id in state.failedTracks
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onJumpQueue(idx) }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ArtworkImage(
                    url = track.album.images.bestUrl(160),
                    contentDescription = track.name,
                    modifier = Modifier.size(44.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = track.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = when {
                            failed -> MaterialTheme.colorScheme.error
                            current -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurface
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = track.artistLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                IconButton(onClick = { onPickSource(track) }) {
                    Icon(
                        imageVector = Icons.Rounded.SwapHoriz,
                        contentDescription = stringResource(R.string.track_pick_source_cd),
                        tint = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                if (!current) {
                    IconButton(onClick = { onRemoveQueue(idx) }) {
                        Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

internal data class QualityBadgeSpec(
    val source: String = "",
    val codec: String = "",
    val bitrateKbps: Int = 0,
    val sampleRate: String = "",
    val cachedLabel: String = "",
) {
    val isEmpty: Boolean
        get() = source.isEmpty() && codec.isEmpty() && sampleRate.isEmpty() && cachedLabel.isEmpty()

    private fun codecSpec(compact: Boolean): String = when {
        codec.isEmpty() -> ""
        bitrateKbps > 0 && compact -> "$codec ${bitrateKbps}k"
        bitrateKbps > 0 -> "$codec $bitrateKbps kbps"
        else -> codec
    }

    fun fullSingleLine(): String = listOfNotNull(
        source.takeIf { it.isNotEmpty() },
        codecSpec(compact = false).takeIf { it.isNotEmpty() },
        sampleRate.takeIf { it.isNotEmpty() },
        cachedLabel.takeIf { it.isNotEmpty() },
    ).joinToString(" • ")

    fun compactSingleLine(): String = listOfNotNull(
        source.takeIf { it.isNotEmpty() },
        codecSpec(compact = true).takeIf { it.isNotEmpty() },
        sampleRate.takeIf { it.isNotEmpty() },
        cachedLabel.takeIf { it.isNotEmpty() },
    ).joinToString(" • ")

    fun twoLineSplit(compactCodec: Boolean = false): Pair<String, String> {
        val line1 = listOfNotNull(
            source.takeIf { it.isNotEmpty() },
            codecSpec(compact = compactCodec).takeIf { it.isNotEmpty() },
        ).joinToString(" • ")
        val line2 = listOfNotNull(
            sampleRate.takeIf { it.isNotEmpty() },
            cachedLabel.takeIf { it.isNotEmpty() },
        ).joinToString(" • ")
        return when {
            line1.isNotEmpty() && line2.isNotEmpty() -> line1 to line2
            line1.isNotEmpty() -> line1 to ""
            else -> line2 to ""
        }
    }
}

internal fun computeSquareArtworkSize(
    maxWidthDp: Float,
    maxHeightDp: Float,
    capDp: Float = 360f,
): Float = minOf(maxWidthDp, maxHeightDp, capDp).coerceAtLeast(0f)

internal fun computeAspectFitSize(
    maxWidthDp: Float,
    maxHeightDp: Float,
    aspectRatio: Float,
): Pair<Float, Float> {
    val safeW = maxWidthDp.coerceAtLeast(0f)
    val safeH = maxHeightDp.coerceAtLeast(0f)
    if (safeW <= 0f || safeH <= 0f || aspectRatio <= 0f) return 0f to 0f
    val targetW = minOf(safeW, safeH * aspectRatio)
    val targetH = minOf(safeH, targetW / aspectRatio)
    return targetW to targetH
}

internal fun buildQualityBadgeSpec(state: PlaybackUiState, cachedLabel: String): QualityBadgeSpec {
    val live = state.liveFormat
    val stream = state.streamInfo
    val source = when {
        stream?.source == "soundcloud_preview" -> "SC 30s"
        stream?.source == "soundcloud" || state.currentTrack?.isSoundCloud == true -> "SoundCloud"
        stream?.source == "local" || state.currentTrack?.isLocal == true -> "Local"
        state.currentMatch?.sourceId == "youtube" || state.currentTrack?.isRegularYouTube == true -> "YouTube"
        state.currentMatch?.sourceId == "ytmusic" -> "YT Music"
        else -> ""
    }
    val codec = when {
        live.codec.isNotEmpty() -> live.codec
        stream != null && stream.codec.contains("opus", ignoreCase = true) -> "OPUS"
        stream != null && stream.codec.contains("mp4a", ignoreCase = true) -> "AAC"
        stream != null -> stream.codec.uppercase(Locale.ROOT)
        else -> ""
    }
    val kbps = stream?.bitrateKbps?.takeIf { it > 0 } ?: live.bitrateKbps
    return QualityBadgeSpec(
        source = source,
        codec = codec,
        bitrateKbps = kbps,
        sampleRate = live.sampleRateLabel,
        cachedLabel = if (state.isCached) cachedLabel else "",
    )
}
