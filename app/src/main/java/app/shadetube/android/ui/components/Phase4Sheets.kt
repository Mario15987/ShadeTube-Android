package app.shadetube.android.ui.components

import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import androidx.annotation.OptIn as AndroidxOptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.catalog.SongFactsInfo
import app.shadetube.android.catalog.TrackCreditsInfo
import app.shadetube.android.lyrics.LrcParser
import app.shadetube.android.lyrics.LyricLine
import app.shadetube.android.lyrics.LyricsData
import app.shadetube.android.lyrics.LyricsShareCardGenerator
import app.shadetube.android.lyrics.ShareCardAspect
import app.shadetube.android.lyrics.ShareCardTheme
import app.shadetube.android.model.Track
import app.shadetube.android.model.formatDurationMs
import app.shadetube.android.video.VideoQualityCap
import app.shadetube.android.video.VideoStreamChoice
import app.shadetube.android.youtube.InnerTubeClient
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Muted inline Official Music Video surface synced to ShadeTube's master DSP audio clock
 * (preserving EQ, AutoEq, Crossfeed, Loudness, and Speed), with quality cap & Android PiP trigger.
 */
@AndroidxOptIn(UnstableApi::class)
@Composable
fun InlineVideoPlayerBox(
    container: AppContainer,
    videoChoice: VideoStreamChoice?,
    loading: Boolean,
    audioPositionMs: Long,
    isAudioPlaying: Boolean,
    playbackSpeed: Float,
    qualityCap: VideoQualityCap,
    onSelectQuality: (VideoQualityCap) -> Unit,
    onEnterPip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val videoPlayer = remember {
        val okHttp = OkHttpDataSource.Factory(container.http.callFactory)
            .setUserAgent(InnerTubeClient.VISIONOS_USER_AGENT)
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(okHttp))
            .build().apply {
                volume = 0f // Master audio comes from ShadeTubePlaybackService + DSP chain
            }
    }

    DisposableEffect(videoPlayer) {
        onDispose { runCatching { videoPlayer.release() } }
    }

    LaunchedEffect(videoChoice?.url) {
        val url = videoChoice?.url
        if (!url.isNullOrEmpty()) {
            videoPlayer.setMediaItem(MediaItem.fromUri(Uri.parse(url)))
            videoPlayer.prepare()
            val mappedPos = videoChoice.timeMap.audioToVideoMs(audioPositionMs)
            videoPlayer.seekTo(mappedPos)
            videoPlayer.playWhenReady = isAudioPlaying
        } else {
            videoPlayer.stop()
            videoPlayer.clearMediaItems()
        }
    }

    // Drift-lock video player to master DSP audio clock
    LaunchedEffect(audioPositionMs, isAudioPlaying, playbackSpeed, videoChoice?.url) {
        if (videoChoice == null) return@LaunchedEffect
        videoPlayer.playWhenReady = isAudioPlaying
        if (abs(videoPlayer.playbackParameters.speed - playbackSpeed) > 0.02f) {
            videoPlayer.playbackParameters = PlaybackParameters(playbackSpeed, 1f)
        }
        val expectedVideoMs = videoChoice.timeMap.audioToVideoMs(audioPositionMs)
        val driftMs = abs(videoPlayer.currentPosition - expectedVideoMs)
        if (driftMs > 450L) {
            videoPlayer.seekTo(expectedVideoMs)
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        when {
            loading -> CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            videoChoice == null -> Text(
                text = stringResource(R.string.video_not_found),
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodyMedium,
            )
            else -> {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            useController = false
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            player = videoPlayer
                        }
                    },
                    modifier = Modifier.matchParentSize(),
                )
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        color = Color.Black.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.clickable {
                            val caps = VideoQualityCap.entries
                            val next = caps[(caps.indexOf(qualityCap) + 1) % caps.size]
                            onSelectQuality(next)
                        },
                    ) {
                        Text(
                            text = "${videoChoice.height}p",
                            color = Color.White,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    Surface(
                        color = Color.Black.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        IconButton(onClick = onEnterPip, modifier = Modifier.size(30.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.PictureInPictureAlt,
                                contentDescription = stringResource(R.string.video_pip),
                                tint = Color.White,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricsVariantPickerSheet(
    track: Track,
    container: AppContainer,
    currentOffsetMs: Int,
    onOffsetChange: (Int) -> Unit,
    onSelectVariant: (LyricsData) -> Unit,
    onToggleDisable: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var loading by remember { mutableStateOf(true) }
    var variants by remember { mutableStateOf<List<LyricsData>>(emptyList()) }
    var disabled by remember { mutableStateOf(container.lyrics.isDisabled(track.id)) }

    LaunchedEffect(track.id) {
        loading = true
        variants = container.lyrics.fetchAllVariants(track)
        loading = false
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.lyrics_options_title), style = MaterialTheme.typography.titleLarge)

            // Per-track timing offset (±30s)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.lyrics_offset_label, currentOffsetMs / 1000f),
                    style = MaterialTheme.typography.titleSmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(onClick = { onOffsetChange((currentOffsetMs - 500).coerceIn(-30_000, 30_000)) }) {
                        Text("-0.5s")
                    }
                    OutlinedButton(onClick = { onOffsetChange(0) }) { Text("0") }
                    OutlinedButton(onClick = { onOffsetChange((currentOffsetMs + 500).coerceIn(-30_000, 30_000)) }) {
                        Text("+0.5s")
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(stringResource(R.string.lyrics_disable_track), style = MaterialTheme.typography.titleSmall)
                Switch(
                    checked = disabled,
                    onCheckedChange = {
                        disabled = it
                        onToggleDisable(it)
                    },
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Text(stringResource(R.string.lyrics_variants_title), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)

            if (loading) {
                Box(Modifier.fillMaxWidth().height(90.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            } else if (variants.isEmpty()) {
                Text(stringResource(R.string.lyrics_not_found), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                variants.forEach { variant ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onSelectVariant(variant)
                                onDismiss()
                            },
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(variant.variantLabel.ifEmpty { variant.source.uppercase() }, style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = variant.lines.firstOrNull { it.text.isNotBlank() }?.text.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TapSyncLyricsSheet(
    track: Track,
    initialLines: List<LyricLine>,
    positionMs: Long,
    container: AppContainer,
    onSaved: (LyricsData) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val plainLines = remember(initialLines) {
        initialLines.map { it.text.trim() }.filter { it.isNotEmpty() }
    }
    var stamped by remember(plainLines) { mutableStateOf(List(plainLines.size) { -1 }) }
    var cursor by remember { mutableIntStateOf(0) }
    var publishing by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.lyrics_tap_sync_title), style = MaterialTheme.typography.titleLarge)
            Text(
                text = "${formatDurationMs(positionMs.toInt())} • ${cursor}/${plainLines.size}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )

            LazyColumn(modifier = Modifier.fillMaxWidth().height(220.dp)) {
                itemsIndexed(plainLines) { idx, text ->
                    val ts = stamped[idx]
                    val active = idx == cursor
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent)
                            .clickable { cursor = idx }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (ts >= 0) formatDurationMs(ts) else "--:--",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (ts >= 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.width(46.dp),
                        )
                        Text(text, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            Button(
                enabled = cursor < plainLines.size,
                onClick = {
                    val next = stamped.toMutableList()
                    next[cursor] = positionMs.toInt().coerceAtLeast(0)
                    stamped = next
                    if (cursor < plainLines.lastIndex) cursor++
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.lyrics_tap_stamp_btn))
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    enabled = stamped.any { it >= 0 },
                    onClick = {
                        val syncedLines = plainLines.mapIndexedNotNull { i, text ->
                            val t = stamped[i]
                            if (t >= 0) LyricLine(timeMs = t, text = text) else null
                        }
                        val data = LyricsData(synced = true, wordSynced = false, source = "custom", lines = syncedLines)
                        container.lyrics.saveCustomLyrics(track.id, data)
                        onSaved(data)
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.save))
                }
                Button(
                    enabled = !publishing && stamped.count { it >= 0 } >= 2,
                    onClick = {
                        publishing = true
                        statusMsg = "Solving LRCLIB SHA-256 PoW…"
                        scope.launch {
                            val syncedLines = plainLines.mapIndexedNotNull { i, text ->
                                val t = stamped[i]
                                if (t >= 0) LyricLine(timeMs = t, text = text) else null
                            }
                            val lrc = LrcParser.formatLrc(syncedLines)
                            val plain = plainLines.joinToString("\n")
                            container.lyrics.publisher.publishSyncedLyrics(track, lrc, plain)
                                .onSuccess {
                                    val data = LyricsData(synced = true, source = "lrclib", lines = syncedLines)
                                    container.lyrics.saveCustomLyrics(track.id, data)
                                    onSaved(data)
                                    statusMsg = "Published to LRCLIB!"
                                }
                                .onFailure { err -> statusMsg = err.message ?: "Publish failed" }
                            publishing = false
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (publishing) "PoW…" else stringResource(R.string.lyrics_publish_lrclib))
                }
            }
            statusMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LyricsShareCardSheet(
    track: Track,
    lines: List<LyricLine>,
    accentColor: Color,
    container: AppContainer,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val nonEmpty = remember(lines) { lines.map { it.text.trim() }.filter { it.isNotEmpty() } }
    var selectedIndices by remember { mutableStateOf(setOf(0).filter { it < nonEmpty.size }.toSet()) }
    var theme by remember { mutableStateOf(ShareCardTheme.GRADIENT) }
    var aspect by remember { mutableStateOf(ShareCardAspect.SQUARE) }
    var exporting by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.lyrics_share_card_title), style = MaterialTheme.typography.titleLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ShareCardTheme.entries.forEach { t ->
                    FilterChip(selected = theme == t, onClick = { theme = t }, label = { Text(t.name) })
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ShareCardAspect.entries.forEach { a ->
                    FilterChip(selected = aspect == a, onClick = { aspect = a }, label = { Text(a.name) })
                }
            }
            LazyColumn(modifier = Modifier.fillMaxWidth().height(210.dp)) {
                itemsIndexed(nonEmpty) { idx, text ->
                    val checked = idx in selectedIndices
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedIndices = if (checked) selectedIndices - idx
                                else if (selectedIndices.size < 6) selectedIndices + idx
                                else selectedIndices
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = checked, onCheckedChange = null)
                        Spacer(Modifier.width(8.dp))
                        Text(text, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Button(
                enabled = selectedIndices.isNotEmpty() && !exporting,
                onClick = {
                    exporting = true
                    scope.launch {
                        val picked = selectedIndices.sorted().map { nonEmpty[it] }
                        LyricsShareCardGenerator.renderAndShare(
                            context = context,
                            http = container.http,
                            track = track,
                            lines = picked,
                            theme = theme,
                            aspect = aspect,
                            accentArgb = accentColor.toArgb(),
                        )
                        exporting = false
                        onDismiss()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.lyrics_share_png_btn))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreditsAndFactsBottomSheet(
    track: Track,
    container: AppContainer,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var credits by remember { mutableStateOf(TrackCreditsInfo()) }
    var facts by remember { mutableStateOf(SongFactsInfo()) }

    LaunchedEffect(track.id) {
        loading = true
        credits = container.metadataContext.fetchTrackCredits(track)
        facts = container.metadataContext.fetchSongFacts(track)
        loading = false
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.credits_and_facts_title), style = MaterialTheme.typography.titleLarge)
            Text("${track.name} — ${track.artistLine}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            if (loading) {
                Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            } else {
                if (credits.groups.isNotEmpty() || credits.labels.isNotEmpty()) {
                    Text(
                        text = "${stringResource(R.string.credits_section)} (${credits.source})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    credits.groups.forEach { g ->
                        Column {
                            Text(g.roleTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(g.names.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (credits.labels.isNotEmpty()) {
                        Text("Label: ${credits.labels.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }

                if (facts.description.isNotEmpty() || facts.relations.isNotEmpty()) {
                    Text(stringResource(R.string.about_song_section), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    if (facts.releaseDate.isNotEmpty()) {
                        Text("Released: ${facts.releaseDate}", style = MaterialTheme.typography.labelMedium)
                    }
                    if (facts.description.isNotEmpty()) {
                        Text(facts.description, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (facts.relations.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(stringResource(R.string.song_relations_section), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        facts.relations.forEach { rel ->
                            Text(
                                text = "${rel.relation}: ${rel.title} — ${rel.artist}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    if (facts.geniusUrl.isNotEmpty()) {
                        TextButton(onClick = {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(facts.geniusUrl)))
                        }) {
                            Text("Open on Genius")
                        }
                    }
                } else if (credits.groups.isEmpty()) {
                    Text(stringResource(R.string.nothing_here), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
