package app.shadetube.android.ui.screens

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
import app.shadetube.android.playback.PlaybackUiState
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
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                // Top bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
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
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = stringResource(R.string.now_playing_label).uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val badge = buildQualityBadge(state, activeDevice.name, stringResource(R.string.cached_badge))
                        if (badge.isNotEmpty()) {
                            Spacer(Modifier.height(2.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.8f),
                                shape = RoundedCornerShape(4.dp),
                                modifier = Modifier.clickable(onClick = onOpenAudioStudio),
                            ) {
                                Text(
                                    text = badge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (state.activeTransitionLabel != null) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = state.activeTransitionLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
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

                if (isLandscape) {
                    // Two-pane landscape layout
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            verticalArrangement = Arrangement.SpaceBetween,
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
                            )
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        ) {
                            val sideTab = if (activeTab == NowPlayingTab.QUEUE) NowPlayingTab.QUEUE else NowPlayingTab.LYRICS
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                SegmentedButton(
                                    selected = sideTab == NowPlayingTab.LYRICS,
                                    onClick = { activeTab = NowPlayingTab.LYRICS },
                                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                                    label = { Text(stringResource(R.string.tab_lyrics)) },
                                )
                                SegmentedButton(
                                    selected = sideTab == NowPlayingTab.QUEUE,
                                    onClick = { activeTab = NowPlayingTab.QUEUE },
                                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                                    label = { Text(stringResource(R.string.tab_queue)) },
                                )
                            }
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
                    SingleChoiceSegmentedButtonRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                    ) {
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
                        tabs.forEachIndexed { idx, (tab, title) ->
                            SegmentedButton(
                                selected = activeTab == tab,
                                onClick = { activeTab = tab },
                                shape = SegmentedButtonDefaults.itemShape(idx, tabs.size),
                                label = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }

                    when (activeTab) {
                        NowPlayingTab.PLAYER -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 24.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.SpaceBetween,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (videoModeEnabled && !isPodcast) {
                                        InlineVideoPlayerBox(
                                            container = container,
                                            videoChoice = videoChoice,
                                            loading = videoLoading,
                                            audioPositionMs = state.positionMs,
                                            isAudioPlaying = state.isPlaying,
                                            playbackSpeed = state.playbackSpeed,
                                            qualityCap = videoQuality,
                                            onSelectQuality = { videoQuality = it },
                                            onEnterPip = onEnterPip,
                                        )
                                    } else {
                                        ArtworkImage(
                                            url = artUrl,
                                            contentDescription = track.name,
                                            modifier = Modifier
                                                .widthIn(max = 360.dp)
                                                .fillMaxWidth()
                                                .aspectRatio(1f),
                                            shape = RoundedCornerShape(14.dp),
                                        )
                                    }
                                }

                                TrackMetadataBlock(
                                    track = track,
                                    isLiked = isLiked,
                                    canLike = canLike,
                                    onToggleLike = onToggleLike,
                                    onOpenArtist = onOpenArtist,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Spacer(Modifier.height(14.dp))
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
                                )
                                Spacer(Modifier.height(8.dp))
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
                                    .fillMaxSize()
                                    .padding(horizontal = 20.dp),
                            )
                        }
                        NowPlayingTab.CHAPTERS -> {
                            ChaptersPane(
                                chapters = chapters,
                                positionMs = state.positionMs,
                                onSeekTo = onSeekTo,
                                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                            )
                        }
                        NowPlayingTab.TRANSCRIPT -> {
                            TranscriptPane(
                                cues = transcript,
                                positionMs = state.positionMs,
                                onSeekTo = onSeekTo,
                                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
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
                                modifier = Modifier.fillMaxSize(),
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
private fun TrackMetadataBlock(
    track: Track,
    isLiked: Boolean,
    canLike: Boolean,
    onToggleLike: () -> Unit,
    onOpenArtist: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.name,
                style = MaterialTheme.typography.headlineSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            val firstArtistId = track.artists.firstOrNull()?.id.orEmpty()
            Text(
                text = track.artistLine,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(enabled = firstArtistId.isNotEmpty()) {
                    onOpenArtist(firstArtistId)
                },
            )
        }
        if (canLike && track.id.startsWith("spotify:track:")) {
            IconButton(onClick = onToggleLike) {
                Icon(
                    imageVector = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    contentDescription = null,
                    tint = if (isLiked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(28.dp),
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
        // Phase 2 DSP & Output Quick Strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onOpenAudioStudio) {
                Icon(
                    imageVector = Icons.Rounded.Equalizer,
                    contentDescription = stringResource(R.string.audio_studio_title),
                    tint = if (hasActiveDsp) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (kotlin.math.abs(state.playbackSpeed - 1f) > 0.02f) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                } else {
                    Color.Transparent
                },
                modifier = Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick = onCycleSpeed),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Speed,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = if (kotlin.math.abs(state.playbackSpeed - 1f) > 0.02f) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = if (state.playbackSpeed % 1f == 0f) "${state.playbackSpeed.toInt()}x"
                        else "%.2fx".format(Locale.US, state.playbackSpeed).trimEnd('0').trimEnd('.') + "x",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (kotlin.math.abs(state.playbackSpeed - 1f) > 0.02f) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(onClick = onOpenOutputPicker) {
                Icon(
                    imageVector = Icons.Rounded.Speaker,
                    contentDescription = stringResource(R.string.output_picker_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (onToggleVideo != null) {
                IconButton(onClick = onToggleVideo) {
                    Icon(
                        imageVector = Icons.Rounded.MusicVideo,
                        contentDescription = stringResource(R.string.video_mode),
                        tint = if (videoModeEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(onClick = onOpenVisualizer) {
                Icon(
                    imageVector = Icons.Rounded.AutoGraph,
                    contentDescription = stringResource(R.string.visualizer_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onOpenCredits) {
                Icon(
                    imageVector = Icons.Rounded.Info,
                    contentDescription = stringResource(R.string.credits_and_facts_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onTogglePrivateSession) {
                Icon(
                    imageVector = Icons.Rounded.VisibilityOff,
                    contentDescription = stringResource(R.string.private_session),
                    tint = if (privateSession) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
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
            .height(28.dp)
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

private fun buildQualityBadge(state: PlaybackUiState, outputName: String, cachedLabel: String): String {
    val parts = mutableListOf<String>()
    val live = state.liveFormat
    val stream = state.streamInfo
    when {
        stream?.source == "soundcloud_preview" -> parts.add("SoundCloud 30s")
        stream?.source == "soundcloud" || state.currentTrack?.isSoundCloud == true -> parts.add("SoundCloud")
        stream?.source == "local" || state.currentTrack?.isLocal == true -> parts.add("Local")
        state.currentMatch?.sourceId == "youtube" || state.currentTrack?.isRegularYouTube == true -> parts.add("YouTube")
        state.currentMatch?.sourceId == "ytmusic" -> parts.add("YT Music")
    }
    val codec = when {
        live.codec.isNotEmpty() -> live.codec
        stream != null && stream.codec.contains("opus", ignoreCase = true) -> "OPUS"
        stream != null && stream.codec.contains("mp4a", ignoreCase = true) -> "AAC"
        stream != null -> stream.codec.uppercase(java.util.Locale.ROOT)
        else -> ""
    }
    val kbps = stream?.bitrateKbps?.takeIf { it > 0 } ?: live.bitrateKbps
    if (codec.isNotEmpty()) {
        parts.add(if (kbps > 0) "$codec $kbps kbps" else codec)
    }
    if (live.sampleRateLabel.isNotEmpty()) {
        parts.add(live.sampleRateLabel)
    }
    if (outputName.isNotEmpty()) {
        parts.add(outputName)
    }
    if (state.isCached) {
        parts.add(cachedLabel)
    }
    return parts.joinToString(" • ")
}
