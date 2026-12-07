package app.shadetube.android.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Speaker
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.staticCompositionLocalOf
import app.shadetube.android.audio.DeviceAutoEqBinding
import app.shadetube.android.playback.AudioOutputDevice
import app.shadetube.android.playback.OutputDeviceType
import app.shadetube.android.playback.PreviewUiState
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.LibraryAdd
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.shadetube.android.R
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import app.shadetube.android.model.formatDurationMs
import app.shadetube.android.playback.PlaybackUiState
import app.shadetube.android.ui.theme.LocalCompactRows
import app.shadetube.android.ui.theme.LocalCornerRadii
import app.shadetube.android.youtube.MatchService
import app.shadetube.android.youtube.YouTubeMatch
import coil3.compose.SubcomposeAsyncImage
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun ArtworkImage(
    url: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(LocalCornerRadii.current.art),
    circular: Boolean = false,
) {
    val actualShape = if (circular) CircleShape else shape
    Box(
        modifier = modifier
            .clip(actualShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center,
    ) {
        if (url.isNullOrBlank()) {
            Icon(
                imageVector = if (circular) Icons.Rounded.Person else Icons.Rounded.MusicNote,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(28.dp),
            )
        } else {
            SubcomposeAsyncImage(
                model = url,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                error = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (circular) Icons.Rounded.Person else Icons.Rounded.MusicNote,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        )
                    }
                },
            )
        }
    }
}

data class PreviewCallbacks(
    val enabled: Boolean,
    val onStartTrack: (Track) -> Unit,
    val onStartCard: (CardItem) -> Unit,
    val onStop: () -> Unit,
)

val LocalPreviewCallbacks = staticCompositionLocalOf<PreviewCallbacks?> { null }

private fun Modifier.tapOrHoldPreview(
    enabled: Boolean,
    previewEnabled: Boolean,
    onClick: () -> Unit,
    onHoldStart: () -> Unit,
    onHoldEnd: () -> Unit,
): Modifier {
    if (!enabled) return this
    if (!previewEnabled) return this.clickable(onClick = onClick)
    return this.pointerInput(enabled, previewEnabled, onClick, onHoldStart, onHoldEnd) {
        coroutineScope {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                var previewStarted = false
                val holdJob = launch {
                    delay(350L)
                    previewStarted = true
                    onHoldStart()
                }
                val up = waitForUpOrCancellation()
                holdJob.cancel()
                if (previewStarted) {
                    onHoldEnd()
                } else if (up != null && !up.isConsumed && (up.position - down.position).getDistance() < 24f) {
                    onClick()
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TrackRow(
    track: Track,
    isPlaying: Boolean,
    isCurrent: Boolean,
    onClick: () -> Unit,
    onMoreClick: () -> Unit,
    indexNumber: Int? = null,
    showArtwork: Boolean = true,
) {
    val titleColor = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
    val alpha = if (track.playable) 1f else 0.45f
    val preview = LocalPreviewCallbacks.current
    val compact = LocalCompactRows.current
    val artRadius = LocalCornerRadii.current.art

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .tapOrHoldPreview(
                enabled = track.playable,
                previewEnabled = preview?.enabled == true,
                onClick = onClick,
                onHoldStart = { preview?.onStartTrack?.invoke(track) },
                onHoldEnd = { preview?.onStop?.invoke() },
            )
            .padding(horizontal = 16.dp, vertical = if (compact) 5.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (indexNumber != null) {
            Text(
                text = if (isCurrent && isPlaying) "▶" else indexNumber.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(28.dp),
            )
        }
        if (showArtwork) {
            ArtworkImage(
                url = track.album.images.bestUrl(160),
                contentDescription = track.name,
                modifier = Modifier.size(if (compact) 40.dp else 48.dp),
                shape = RoundedCornerShape(artRadius),
            )
            Spacer(Modifier.width(if (compact) 10.dp else 12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.name,
                style = MaterialTheme.typography.titleSmall,
                color = titleColor.copy(alpha = alpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (track.explicit) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        shape = RoundedCornerShape(2.dp),
                        modifier = Modifier.padding(end = 6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.explicit_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    text = track.artistLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (track.durationMs > 0) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = formatDurationMs(track.durationMs),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onMoreClick, modifier = Modifier.size(36.dp)) {
            Icon(
                imageVector = Icons.Rounded.MoreVert,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
fun MediaCard(
    item: CardItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isArtist = item.kind == CardKind.ARTIST
    val preview = LocalPreviewCallbacks.current
    val canPreview = preview?.enabled == true &&
        item.kind in setOf(CardKind.TRACK, CardKind.ALBUM, CardKind.PLAYLIST, CardKind.ARTIST)
    Column(
        modifier = modifier
            .width(150.dp)
            .clip(RoundedCornerShape(8.dp))
            .tapOrHoldPreview(
                enabled = true,
                previewEnabled = canPreview,
                onClick = onClick,
                onHoldStart = { preview?.onStartCard?.invoke(item) },
                onHoldEnd = { preview?.onStop?.invoke() },
            )
            .padding(4.dp),
        horizontalAlignment = if (isArtist) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        ArtworkImage(
            url = item.images.bestUrl(320),
            contentDescription = item.title,
            modifier = Modifier.size(142.dp),
            circular = isArtist,
            shape = RoundedCornerShape(6.dp),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = item.title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (item.subtitle.isNotEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = item.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun ShelfSection(
    shelf: Shelf,
    onItemClick: (CardItem) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            if (shelf.label.isNotEmpty()) {
                Text(
                    text = shelf.label.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(2.dp))
            }
            Text(
                text = shelf.title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(10.dp))
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(shelf.items, key = { "${shelf.title}_${it.id}" }) { item ->
                MediaCard(item = item, onClick = { onItemClick(item) })
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
fun MiniPlayerBar(
    state: PlaybackUiState,
    isLiked: Boolean,
    onOpenNowPlaying: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrev: () -> Unit,
    onToggleLike: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val track = state.currentTrack ?: return
    var dragX by remember { mutableFloatStateOf(0f) }
    var dragY by remember { mutableFloatStateOf(0f) }
    val animOffsetX by animateFloatAsState(targetValue = dragX, label = "mini_swipe_x")

    val progress = if (state.durationMs > 0L) {
        (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .offset { IntOffset(animOffsetX.roundToInt(), 0) }
            .pointerInput(track.id) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        when {
                            dragX < -100f -> onNext()
                            dragX > 100f -> onPrev()
                        }
                        dragX = 0f
                    },
                    onDragCancel = { dragX = 0f },
                ) { _, dragAmount ->
                    dragX = (dragX + dragAmount).coerceIn(-160f, 160f)
                }
            }
            .pointerInput(track.id) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (dragY < -60f) onOpenNowPlaying()
                        dragY = 0f
                    },
                    onDragCancel = { dragY = 0f },
                ) { _, dragAmount ->
                    dragY += dragAmount
                }
            }
            .clickable(onClick = onOpenNowPlaying),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 4.dp,
    ) {
        Column {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.outlineVariant,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ArtworkImage(
                    url = track.album.images.bestUrl(160),
                    contentDescription = track.name,
                    modifier = Modifier.size(44.dp),
                    shape = RoundedCornerShape(6.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = track.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = track.artistLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (track.id.startsWith("spotify:track:")) {
                    IconButton(onClick = onToggleLike, modifier = Modifier.size(40.dp)) {
                        Icon(
                            imageVector = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            contentDescription = null,
                            tint = if (isLiked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (state.isBuffering) {
                    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else {
                    IconButton(onClick = onTogglePlay, modifier = Modifier.size(40.dp)) {
                        Icon(
                            imageVector = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                IconButton(onClick = onNext, modifier = Modifier.size(36.dp)) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackActionsBottomSheet(
    track: Track,
    isLiked: Boolean,
    canLike: Boolean,
    onDismiss: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onToggleLike: () -> Unit,
    onAddToPlaylist: (() -> Unit)? = null,
    onRemoveFromPlaylist: (() -> Unit)? = null,
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
    onGoToAlbum: (() -> Unit)?,
    onGoToArtist: (() -> Unit)?,
    onWrongMatch: () -> Unit,
    onPreview: (() -> Unit)? = null,
    onDownload: (() -> Unit)? = null,
    onStartRadio: (() -> Unit)? = null,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(modifier = Modifier.padding(bottom = 24.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ArtworkImage(
                    url = track.album.images.bestUrl(160),
                    contentDescription = track.name,
                    modifier = Modifier.size(52.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(track.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(track.artistLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            SheetActionItem(
                icon = Icons.AutoMirrored.Rounded.QueueMusic,
                label = stringResource(R.string.action_play_next),
                onClick = { onPlayNext(); onDismiss() },
            )
            SheetActionItem(
                icon = Icons.AutoMirrored.Rounded.PlaylistAdd,
                label = stringResource(R.string.action_add_queue),
                onClick = { onAddToQueue(); onDismiss() },
            )
            if (onStartRadio != null) {
                SheetActionItem(
                    icon = Icons.Rounded.Radio,
                    label = stringResource(R.string.action_start_radio),
                    tint = MaterialTheme.colorScheme.primary,
                    onClick = { onStartRadio(); onDismiss() },
                )
            }
            if (canLike && track.id.startsWith("spotify:track:")) {
                SheetActionItem(
                    icon = if (isLiked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    label = stringResource(if (isLiked) R.string.action_unlike else R.string.action_like),
                    tint = if (isLiked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    onClick = { onToggleLike(); onDismiss() },
                )
            }
            if (onAddToPlaylist != null && track.id.startsWith("spotify:track:")) {
                SheetActionItem(
                    icon = Icons.Rounded.LibraryAdd,
                    label = stringResource(R.string.action_add_to_playlist),
                    onClick = { onDismiss(); onAddToPlaylist() },
                )
            }
            if (onMoveUp != null) {
                SheetActionItem(
                    icon = Icons.Rounded.ArrowUpward,
                    label = stringResource(R.string.action_move_up),
                    onClick = { onDismiss(); onMoveUp() },
                )
            }
            if (onMoveDown != null) {
                SheetActionItem(
                    icon = Icons.Rounded.ArrowDownward,
                    label = stringResource(R.string.action_move_down),
                    onClick = { onDismiss(); onMoveDown() },
                )
            }
            if (onRemoveFromPlaylist != null) {
                SheetActionItem(
                    icon = Icons.Rounded.DeleteOutline,
                    label = stringResource(R.string.action_remove_from_playlist),
                    tint = MaterialTheme.colorScheme.error,
                    onClick = { onDismiss(); onRemoveFromPlaylist() },
                )
            }
            if (onGoToAlbum != null) {
                SheetActionItem(
                    icon = Icons.Rounded.Album,
                    label = stringResource(R.string.action_go_album),
                    onClick = { onGoToAlbum(); onDismiss() },
                )
            }
            if (onGoToArtist != null) {
                SheetActionItem(
                    icon = Icons.Rounded.Person,
                    label = stringResource(R.string.action_go_artist),
                    onClick = { onGoToArtist(); onDismiss() },
                )
            }
            SheetActionItem(
                icon = Icons.Rounded.SwapHoriz,
                label = stringResource(R.string.action_wrong_match),
                onClick = { onDismiss(); onWrongMatch() },
            )
            if (onPreview != null) {
                SheetActionItem(
                    icon = Icons.Rounded.Hearing,
                    label = stringResource(R.string.action_preview_20s),
                    onClick = { onDismiss(); onPreview() },
                )
            }
            if (onDownload != null) {
                SheetActionItem(
                    icon = Icons.Rounded.Download,
                    label = stringResource(R.string.action_download),
                    onClick = { onDismiss(); onDownload() },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EntityActionsBottomSheet(
    title: String,
    subtitle: String,
    imageUrl: String?,
    circular: Boolean = false,
    onDismiss: () -> Unit,
    onStartRadio: () -> Unit,
    onOpen: (() -> Unit)? = null,
    onPinToHome: (() -> Unit)? = null,
    isPinned: Boolean = false,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(modifier = Modifier.padding(bottom = 24.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ArtworkImage(
                    url = imageUrl,
                    contentDescription = title,
                    modifier = Modifier.size(52.dp),
                    circular = circular,
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (subtitle.isNotBlank()) {
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SheetActionItem(
                icon = Icons.Rounded.Radio,
                label = stringResource(R.string.action_start_radio),
                tint = MaterialTheme.colorScheme.primary,
                onClick = { onStartRadio(); onDismiss() },
            )
            if (onPinToHome != null) {
                SheetActionItem(
                    icon = Icons.Rounded.PushPin,
                    label = stringResource(R.string.home_pin_action),
                    tint = if (isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    onClick = { onPinToHome(); onDismiss() },
                )
            }
            if (onOpen != null) {
                SheetActionItem(
                    icon = Icons.Rounded.PlayArrow,
                    label = stringResource(R.string.action_open),
                    onClick = { onOpen(); onDismiss() },
                )
            }
        }
    }
}

@Composable
fun PreviewOverlayBanner(
    state: PreviewUiState,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val track = state.track ?: return
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        tonalElevation = 8.dp,
    ) {
        Column {
            LinearProgressIndicator(
                progress = { state.progressFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.outlineVariant,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ArtworkImage(
                    url = track.album.images.bestUrl(160),
                    contentDescription = track.name,
                    modifier = Modifier.size(40.dp),
                    shape = RoundedCornerShape(6.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.preview_banner_label, state.remainingSec),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "${track.name} — ${track.artistLine}",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (state.isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                IconButton(onClick = onStop, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Rounded.Stop, contentDescription = null)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OutputDevicePickerBottomSheet(
    devices: List<AudioOutputDevice>,
    bindings: Map<String, DeviceAutoEqBinding>,
    onSelect: (AudioOutputDevice) -> Unit,
    onOpenSystemSwitcher: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(stringResource(R.string.output_picker_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(12.dp))
            devices.forEach { dev ->
                val icon = when (dev.type) {
                    OutputDeviceType.BLUETOOTH -> Icons.Rounded.BluetoothAudio
                    OutputDeviceType.USB_DAC -> Icons.Rounded.Usb
                    OutputDeviceType.WIRED_HEADSET -> Icons.Rounded.Headphones
                    else -> Icons.Rounded.Speaker
                }
                val bound = bindings[dev.id]?.takeIf { it.enabled }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            onSelect(dev)
                            onDismiss()
                        }
                        .padding(horizontal = 10.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (dev.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = dev.name,
                            style = MaterialTheme.typography.titleSmall,
                            color = if (dev.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val sub = buildString {
                            append(dev.detail)
                            if (bound != null) append(" • AutoEq: ${bound.profile.name}")
                        }
                        Text(
                            text = sub,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (dev.isActive) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = {
                    onDismiss()
                    onOpenSystemSwitcher()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.output_system_switcher))
            }
        }
    }
}

@Composable
private fun SheetActionItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = tint)
        Spacer(Modifier.width(16.dp))
        Text(label, color = tint, style = MaterialTheme.typography.bodyLarge)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MatchPickerBottomSheet(
    track: Track,
    currentVideoId: String?,
    matchService: MatchService,
    onPick: (YouTubeMatch) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var candidates by remember { mutableStateOf<List<YouTubeMatch>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }

    fun load(manualQuery: String) {
        scope.launch {
            loading = true
            error = null
            runCatching {
                if (manualQuery.isBlank()) matchService.candidates(track)
                else matchService.searchCandidates(track, manualQuery)
            }.onSuccess {
                candidates = it
            }.onFailure {
                error = it.message ?: "Failed to load candidates"
            }
            loading = false
        }
    }

    LaunchedEffect(track.id) { load("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = stringResource(R.string.match_picker_title),
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = "${track.name} — ${track.artistLine}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(12.dp))

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.match_picker_search_hint)) },
                singleLine = true,
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = ""; load("") }) {
                            Icon(Icons.Rounded.Close, contentDescription = null)
                        }
                    } else {
                        IconButton(onClick = { load(query) }) {
                            Icon(Icons.Rounded.Search, contentDescription = null)
                        }
                    }
                },
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                    onSearch = { load(query) },
                    onDone = { load(query) },
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))

            when {
                loading -> Box(
                    Modifier
                        .fillMaxWidth()
                        .height(180.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
                error != null -> Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                else -> LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp),
                ) {
                    items(candidates, key = { it.videoId }) { item ->
                        val selected = item.videoId == currentVideoId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    onPick(item)
                                    onDismiss()
                                }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ArtworkImage(
                                url = item.thumbnailUrl,
                                contentDescription = item.title,
                                modifier = Modifier.size(width = 72.dp, height = 42.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${item.channel} • ${formatDurationMs(item.durationSec * 1000)} • ${stringResource(R.string.match_score, item.score.roundToInt())}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (selected) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
