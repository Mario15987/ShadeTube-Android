package app.shadetube.android.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.catalog.ActiveCatalogSource
import app.shadetube.android.core.HomeLayoutLogic
import app.shadetube.android.core.HomePin
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.MoodCategory
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import app.shadetube.android.spotify.SessionState
import app.shadetube.android.ui.components.AccountAvatarChip
import app.shadetube.android.ui.components.ShelfSection
import app.shadetube.android.ui.theme.ShadeLocalCyan
import app.shadetube.android.ui.theme.ShadeSoundCloudOrange
import app.shadetube.android.ui.theme.ShadeSpotifyGreen
import app.shadetube.android.ui.theme.ShadeVolt
import app.shadetube.android.ui.theme.ShadeYouTubeClassicRed
import app.shadetube.android.ui.theme.ShadeYoutubeRed
import kotlinx.coroutines.launch
import java.util.Calendar

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    container: AppContainer,
    bottomPadding: androidx.compose.ui.unit.Dp,
    onOpenPlaylist: (String) -> Unit,
    onOpenAlbum: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenMood: (MoodCategory) -> Unit,
    onPlayTrack: (Track) -> Unit,
    onOpenLogin: () -> Unit,
    onOpenAccountSwitcher: () -> Unit,
    onOpenAiDj: () -> Unit = {},
) {
    val sessionState by container.spotifySession.state.collectAsState()
    val accounts by container.spotifySession.accounts.collectAsState()
    val activeAccountId by container.spotifySession.activeAccountId.collectAsState()
    val settings by container.settings.settings.collectAsState()
    val homeLayout by container.homeLayout.layout.collectAsState()
    val djState by container.playbackController.djState.collectAsState()
    val scope = rememberCoroutineScope()

    var shelves by remember { mutableStateOf<List<Shelf>>(emptyList()) }
    var moods by remember { mutableStateOf<List<MoodCategory>>(emptyList()) }
    var activeSource by remember { mutableStateOf(container.catalog.activeSource()) }
    var loading by remember { mutableStateOf(true) }
    var refreshing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showCustomizeSheet by remember { mutableStateOf(false) }

    LaunchedEffect(activeAccountId) {
        container.homeLayout.switchAccount(activeAccountId)
    }

    suspend fun load(isRefresh: Boolean = false) {
        if (isRefresh) refreshing = true else if (shelves.isEmpty()) loading = true
        error = null
        runCatching { container.catalog.home() }
            .onSuccess { (src, list) ->
                activeSource = src
                shelves = list
                if (src == ActiveCatalogSource.YTMUSIC) {
                    runCatching { container.catalog.moodsAndGenres() }
                        .onSuccess { secs -> moods = secs.flatMap { it.items }.take(14) }
                }
            }
            .onFailure {
                error = it.message ?: "Failed to load feed"
            }
        loading = false
        refreshing = false
    }

    LaunchedEffect(
        sessionState,
        activeAccountId,
        settings.catalogPreference,
        settings.enabledSources,
        settings.sourcePriority,
    ) {
        load(isRefresh = false)
    }

    val hour = remember { Calendar.getInstance().get(Calendar.HOUR_OF_DAY) }
    val greeting = when (hour) {
        in 5..11 -> stringResource(R.string.greeting_morning)
        in 12..17 -> stringResource(R.string.greeting_afternoon)
        in 18..22 -> stringResource(R.string.greeting_evening)
        else -> stringResource(R.string.greeting_night)
    }

    val pinnedShelfTitle = stringResource(R.string.home_pinned_shelf)
    val allNaturalShelves = remember(shelves, homeLayout.pins, pinnedShelfTitle) {
        buildList {
            if (homeLayout.pins.isNotEmpty()) {
                add(
                    Shelf(
                        id = HomeLayoutLogic.PINNED_SHELF_ID,
                        title = pinnedShelfTitle,
                        items = homeLayout.pins.map { p ->
                            val kind = when (p.kind) {
                                "album" -> CardKind.ALBUM
                                "artist" -> CardKind.ARTIST
                                else -> CardKind.PLAYLIST
                            }
                            CardItem(
                                kind = kind,
                                id = p.id,
                                title = p.name,
                                subtitle = p.subtitle,
                                images = if (p.image.isNotEmpty()) listOf(ImageRef(p.image)) else emptyList(),
                            )
                        },
                    ),
                )
            }
            addAll(shelves)
        }
    }
    val shelfById = remember(allNaturalShelves) { allNaturalShelves.associateBy { it.id } }
    val arrangedIds = remember(allNaturalShelves, homeLayout) {
        HomeLayoutLogic.arrange(allNaturalShelves.map { it.id }, homeLayout)
    }
    val visibleShelves = remember(arrangedIds, shelfById, homeLayout.hidden) {
        arrangedIds.filterNot { homeLayout.isHidden(it) }.mapNotNull { shelfById[it] }
    }

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = { scope.launch { load(isRefresh = true) } },
        modifier = Modifier.fillMaxSize(),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 12.dp, bottom = bottomPadding + 16.dp),
        ) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ShadeTubeLogoMark(modifier = Modifier.size(28.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = greeting,
                        style = MaterialTheme.typography.headlineMedium,
                        modifier = Modifier.weight(1f),
                    )
                    SourceBadgePill(source = activeSource)
                    IconButton(onClick = { showCustomizeSheet = true }) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = stringResource(R.string.home_customize_title),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (sessionState is SessionState.SignedIn || accounts.isNotEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        AccountAvatarChip(
                            sessionState = sessionState,
                            accountsCount = accounts.size,
                            onClick = onOpenAccountSwitcher,
                        )
                    } else if (sessionState is SessionState.SignedOut || sessionState is SessionState.Error) {
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onOpenLogin,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.connect_spotify),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                // Spotify-style AI DJ quick launch / live broadcast bar
                Surface(
                    onClick = onOpenAiDj,
                    shape = RoundedCornerShape(14.dp),
                    color = if (djState.active) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (djState.isSpeaking) Icons.Rounded.GraphicEq else Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (djState.active) stringResource(R.string.ai_dj_on_air) else stringResource(R.string.ai_dj_title),
                                style = MaterialTheme.typography.titleSmall,
                                color = if (djState.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = djState.currentBlock?.title ?: stringResource(R.string.ai_dj_home_cta),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        if (djState.active) {
                            IconButton(
                                onClick = {
                                    container.playbackController.steerAiDj(app.shadetube.android.smart.DjSteerAction.NEXT_VIBE)
                                },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SkipNext,
                                    contentDescription = stringResource(R.string.ai_dj_steer_next_vibe),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            if (activeSource == ActiveCatalogSource.YTMUSIC && moods.isNotEmpty()) {
                item {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(bottom = 12.dp),
                    ) {
                        items(moods, key = { "${it.title}_${it.params}" }) { mood ->
                            FilterChip(
                                selected = false,
                                onClick = { onOpenMood(mood) },
                                label = { Text(mood.title) },
                            )
                        }
                    }
                }
            }

            if (loading && shelves.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    }
                }
            } else if (error != null && shelves.isEmpty()) {
                item {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = { scope.launch { load() } },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        ) {
                            Text(stringResource(R.string.retry))
                        }
                    }
                }
            } else {
                if (error != null) {
                    item {
                        Surface(
                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = error.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { scope.launch { load(isRefresh = true) } }) {
                                    Text(stringResource(R.string.retry))
                                }
                            }
                        }
                    }
                }
                items(visibleShelves, key = { "${it.id}_${it.title}" }) { shelf ->
                    ShelfSection(
                        shelf = shelf,
                        onItemClick = { card: CardItem ->
                            when (card.kind) {
                                CardKind.PLAYLIST -> onOpenPlaylist(card.id)
                                CardKind.ALBUM -> onOpenAlbum(card.id)
                                CardKind.ARTIST -> onOpenArtist(card.id)
                                CardKind.TRACK -> card.track?.let(onPlayTrack)
                                CardKind.PODCAST, CardKind.PROFILE -> {}
                            }
                        },
                    )
                }
            }
        }
    }

    if (showCustomizeSheet) {
        val pinnedLabel = stringResource(R.string.home_pinned_shelf)
        val naturalAll = buildList {
            if (homeLayout.pins.isNotEmpty()) add(HomeLayoutLogic.PINNED_SHELF_ID to pinnedLabel)
            shelves.forEach { add(it.id to it.title) }
        }
        val titleMap = naturalAll.toMap()
        val orderedIds = HomeLayoutLogic.arrange(naturalAll.map { it.first }, homeLayout)

        ModalBottomSheet(onDismissRequest = { showCustomizeSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(stringResource(R.string.home_customize_title), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = { container.homeLayout.update { HomeLayoutLogic.reset(it) } }) {
                        Text(stringResource(R.string.home_reset_layout))
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.home_customize_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                LazyColumn(
                    modifier = Modifier.height(340.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(orderedIds, key = { it }) { shelfId ->
                        val idx = orderedIds.indexOf(shelfId)
                        val hidden = homeLayout.isHidden(shelfId)
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                IconButton(
                                    enabled = idx > 0,
                                    onClick = {
                                        container.homeLayout.update { HomeLayoutLogic.move(it, orderedIds, shelfId, idx - 1) }
                                    },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(Icons.Rounded.ArrowUpward, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                IconButton(
                                    enabled = idx in 0 until orderedIds.lastIndex,
                                    onClick = {
                                        container.homeLayout.update { HomeLayoutLogic.move(it, orderedIds, shelfId, idx + 1) }
                                    },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(Icons.Rounded.ArrowDownward, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = titleMap[shelfId] ?: shelfId,
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = !hidden,
                                    onCheckedChange = { vis ->
                                        container.homeLayout.update { HomeLayoutLogic.setHidden(it, shelfId, !vis) }
                                    },
                                )
                            }
                        }
                    }

                    if (homeLayout.pins.isNotEmpty()) {
                        item {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                            Text(
                                "${stringResource(R.string.home_pinned_shelf)} (${homeLayout.pins.size}/${HomeLayoutLogic.MAX_PINS})",
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                        items(homeLayout.pins, key = { "pin_${it.kind}_${it.id}" }) { pin: HomePin ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.PushPin, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(pin.name, style = MaterialTheme.typography.bodyMedium)
                                    if (pin.subtitle.isNotEmpty()) {
                                        Text(pin.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                IconButton(onClick = {
                                    container.homeLayout.update { HomeLayoutLogic.unpin(it, pin.kind, pin.id) }
                                }) {
                                    Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = { showCustomizeSheet = false },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.close))
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
fun ShadeTubeLogoMark(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val r = minOf(w, h) / 2f
        val center = Offset(w / 2f, h / 2f)
        drawCircle(color = ShadeVolt, radius = r, center = center)
        drawArc(
            color = Color(0xD90F0D0B),
            startAngle = -90f,
            sweepAngle = 180f,
            useCenter = true,
            topLeft = Offset(center.x - r, center.y - r),
            size = Size(r * 2f, r * 2f),
        )
        drawCircle(color = Color(0xFF0F0D0B), radius = r * 0.30f, center = center)
        drawCircle(color = ShadeVolt, radius = r * 0.10f, center = center)
    }
}

@Composable
fun SourceBadgePill(source: ActiveCatalogSource) {
    val dotColor = when (source) {
        ActiveCatalogSource.SPOTIFY -> ShadeSpotifyGreen
        ActiveCatalogSource.YOUTUBE -> ShadeYouTubeClassicRed
        ActiveCatalogSource.SOUNDCLOUD -> ShadeSoundCloudOrange
        ActiveCatalogSource.LOCAL -> ShadeLocalCyan
        ActiveCatalogSource.YTMUSIC -> ShadeYoutubeRed
    }
    val labelRes = when (source) {
        ActiveCatalogSource.SPOTIFY -> R.string.source_spotify
        ActiveCatalogSource.YOUTUBE -> R.string.source_youtube
        ActiveCatalogSource.SOUNDCLOUD -> R.string.source_soundcloud
        ActiveCatalogSource.LOCAL -> R.string.source_local
        ActiveCatalogSource.YTMUSIC -> R.string.source_ytmusic
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(999.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Canvas(modifier = Modifier.size(7.dp)) {
                drawCircle(color = dotColor)
            }
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
