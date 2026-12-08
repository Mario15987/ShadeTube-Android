package app.shadetube.android.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.catalog.ActiveCatalogSource
import app.shadetube.android.core.HomePin
import app.shadetube.android.core.LinkParser
import app.shadetube.android.core.ParsedLink
import app.shadetube.android.lyrics.GeniusLyricHit
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.MoodCategory
import app.shadetube.android.model.MoodSection
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import app.shadetube.android.model.formatDurationMs
import app.shadetube.android.soundcloud.SoundCloudParser
import app.shadetube.android.sources.MusicSourceId
import app.shadetube.android.youtube.YouTubeWebParser
import app.shadetube.android.ui.components.ArtworkImage
import app.shadetube.android.ui.components.EntityActionsBottomSheet
import app.shadetube.android.ui.components.MediaCard
import app.shadetube.android.ui.components.TrackRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class SearchFilter { ALL, SONGS, ALBUMS, ARTISTS, PLAYLISTS, PODCASTS, PROFILES, LYRICS }

private data class SearchEntityMenuTarget(
    val kind: String,
    val id: String,
    val title: String,
    val subtitle: String,
    val imageUrl: String?,
    val circular: Boolean,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    container: AppContainer,
    bottomPadding: Dp,
    currentTrackId: String?,
    isPlaying: Boolean,
    initialQuery: String = "",
    onPlayTracks: (List<Track>, Int) -> Unit,
    onTrackMore: (Track) -> Unit,
    onOpenAlbum: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onOpenUserProfile: (String) -> Unit,
    onOpenMood: (MoodCategory) -> Unit,
    onOpenLink: (ParsedLink) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val settings by container.settings.settings.collectAsState()
    val sessionState by container.spotifySession.state.collectAsState()
    var query by rememberSaveable { mutableStateOf(initialQuery) }
    var filter by rememberSaveable { mutableStateOf(SearchFilter.ALL) }
    var selectedSourceCode by rememberSaveable { mutableStateOf("") } // "" = Auto (priority order)
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<SearchResults?>(null) }
    var lyricHits by remember { mutableStateOf<List<GeniusLyricHit>>(emptyList()) }
    var activeSource by remember { mutableStateOf(container.catalog.activeSource()) }
    var moodSections by remember { mutableStateOf<List<MoodSection>>(emptyList()) }
    var entityMenuTarget by remember { mutableStateOf<SearchEntityMenuTarget?>(null) }
    val homeLayout by container.homeLayout.layout.collectAsState()

    val parsedInQuery = remember(query) { LinkParser.parse(query) }

    LaunchedEffect(initialQuery) {
        if (initialQuery.isNotBlank() && initialQuery != query) {
            query = initialQuery
        }
        val q = query.trim()
        if (q.length >= 3) {
            lyricHits = container.lyrics.searchByLyricSnippet(q)
        } else {
            lyricHits = emptyList()
        }
    }

    LaunchedEffect(Unit) {
        runCatching { container.catalog.moodsAndGenres() }
            .onSuccess { moodSections = it }
    }

    val enabledSources = remember(settings.enabledSources, settings.sourcePriority, sessionState) {
        container.sourceRegistry.orderedEnabledSources(includeUnavailable = false)
    }

    LaunchedEffect(query, selectedSourceCode, settings.catalogPreference, settings.enabledSources, settings.sourcePriority, sessionState) {
        val chosenId = MusicSourceId.fromCode(selectedSourceCode)
        val validChosen = chosenId?.takeIf { id -> enabledSources.any { it.id == id } }
        if (selectedSourceCode.isNotEmpty() && validChosen == null) {
            selectedSourceCode = ""
        }
        val overrideSrc = validChosen?.let { ActiveCatalogSource.fromSourceId(it) }
        val trimmed = query.trim()
        if (trimmed.isEmpty() || LinkParser.parse(trimmed) != null) {
            if (trimmed.isEmpty()) results = null
            loading = false
            error = null
            activeSource = overrideSrc ?: container.catalog.activeSource()
            return@LaunchedEffect
        }
        delay(300L)
        loading = true
        error = null
        runCatching { container.catalog.search(trimmed, sourceOverride = overrideSrc) }
            .onSuccess { (src, res) ->
                activeSource = src
                results = res
            }
            .onFailure {
                error = it.message ?: "Search failed"
            }
        loading = false
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.nav_search),
                    style = MaterialTheme.typography.headlineMedium,
                )
                SourceBadgePill(activeSource)
            }
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.search_hint), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Rounded.Close, contentDescription = null)
                        }
                    } else {
                        IconButton(onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                            if (clip.isNotEmpty()) {
                                val parsed = LinkParser.parse(clip)
                                if (parsed != null) {
                                    onOpenLink(parsed)
                                } else {
                                    query = clip
                                }
                            }
                        }) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = stringResource(R.string.paste_link))
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(999.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    keyboard?.hide()
                    parsedInQuery?.let(onOpenLink)
                }),
                modifier = Modifier.fillMaxWidth(),
            )

            if (enabledSources.size > 1) {
                Spacer(Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        val autoLbl = sourceLabelFor(container.catalog.activeSource())
                        FilterChip(
                            selected = selectedSourceCode.isEmpty(),
                            onClick = { selectedSourceCode = "" },
                            label = { Text("${stringResource(R.string.search_source_auto)} ($autoLbl)") },
                        )
                    }
                    items(enabledSources, key = { it.id.code }) { src ->
                        FilterChip(
                            selected = selectedSourceCode == src.id.code,
                            onClick = { selectedSourceCode = src.id.code },
                            label = { Text(sourceLabelFor(ActiveCatalogSource.fromSourceId(src.id))) },
                        )
                    }
                }
            }

            if (parsedInQuery != null) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenLink(parsedInQuery) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Link, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = query.trim(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { onOpenLink(parsedInQuery) }) {
                            Text(stringResource(R.string.open_pasted_link))
                        }
                    }
                }
            }
        }

        if (results != null) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(SearchFilter.entries) { item ->
                    val label = when (item) {
                        SearchFilter.ALL -> stringResource(R.string.filter_all)
                        SearchFilter.SONGS -> stringResource(R.string.filter_songs)
                        SearchFilter.ALBUMS -> stringResource(R.string.filter_albums)
                        SearchFilter.ARTISTS -> stringResource(R.string.filter_artists)
                        SearchFilter.PLAYLISTS -> stringResource(R.string.filter_playlists)
                        SearchFilter.PODCASTS -> stringResource(R.string.filter_podcasts)
                        SearchFilter.PROFILES -> stringResource(R.string.filter_profiles)
                        SearchFilter.LYRICS -> stringResource(R.string.search_by_lyrics)
                    }
                    FilterChip(
                        selected = filter == item,
                        onClick = { filter = item },
                        label = { Text(label) },
                    )
                }
            }
        }

        when {
            query.isBlank() -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (moodSections.isNotEmpty()) {
                        items(moodSections, key = { it.title }) { sec ->
                            Column {
                                Text(sec.title, style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(8.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    sec.items.forEach { mood ->
                                        FilterChip(
                                            selected = false,
                                            onClick = { onOpenMood(mood) },
                                            label = { Text(mood.title) },
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        item {
                            val srcLabel = sourceLabelFor(activeSource)
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 64.dp, start = 24.dp, end = 24.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = null,
                                    modifier = Modifier.size(48.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(stringResource(R.string.search_empty_title), style = MaterialTheme.typography.titleLarge)
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.search_empty_subtitle, srcLabel),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = bottomPadding),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            }
            error != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                }
            }
            results != null -> {
                val res = results!!
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = 8.dp, bottom = bottomPadding + 16.dp),
                ) {
                    // Prominent Top Result card
                    if (filter == SearchFilter.ALL && res.topResult.isNotEmpty()) {
                        item {
                            TopResultCard(
                                results = res,
                                onPlayTrack = { t -> onPlayTracks(listOf(t), 0) },
                                onOpenAlbum = onOpenAlbum,
                                onOpenArtist = onOpenArtist,
                                onOpenPlaylist = onOpenPlaylist,
                                onOpenUserProfile = onOpenUserProfile,
                            )
                        }
                    }

                    if ((filter == SearchFilter.ALL || filter == SearchFilter.SONGS) && res.tracks.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.filter_songs),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                        val shownTracks = if (filter == SearchFilter.ALL) res.tracks.take(6) else res.tracks
                        itemsIndexed(shownTracks, key = { idx, t -> "${idx}_${t.id}" }) { idx, track ->
                            TrackRow(
                                track = track,
                                isPlaying = isPlaying,
                                isCurrent = track.id == currentTrackId,
                                onClick = { onPlayTracks(shownTracks, idx) },
                                onMoreClick = { onTrackMore(track) },
                            )
                        }
                    }

                    if ((filter == SearchFilter.ALL || filter == SearchFilter.ARTISTS) && res.artists.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.filter_artists),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                            )
                        }
                        if (filter == SearchFilter.ALL) {
                            item {
                                LazyRow(
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(res.artists, key = { it.id }) { artist ->
                                        MediaCard(
                                            item = CardItem(CardKind.ARTIST, artist.id, artist.name, images = artist.images),
                                            onClick = { onOpenArtist(artist.id) },
                                        )
                                    }
                                }
                            }
                        } else {
                            items(res.artists, key = { it.id }) { artist ->
                                val arSub = stringResource(R.string.filter_artists)
                                SearchEntityRow(
                                    title = artist.name,
                                    subtitle = arSub,
                                    imageUrl = artist.images.bestUrl(160),
                                    circular = true,
                                    onClick = { onOpenArtist(artist.id) },
                                    onMoreClick = {
                                        entityMenuTarget = SearchEntityMenuTarget("artist", artist.id, artist.name, arSub, artist.images.bestUrl(160), true)
                                    },
                                )
                            }
                        }
                    }

                    if ((filter == SearchFilter.ALL || filter == SearchFilter.ALBUMS) && res.albums.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.filter_albums),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                            )
                        }
                        if (filter == SearchFilter.ALL) {
                            item {
                                LazyRow(
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(res.albums, key = { it.id }) { album ->
                                        MediaCard(
                                            item = CardItem(CardKind.ALBUM, album.id, album.name, album.artistLine, album.images),
                                            onClick = { onOpenAlbum(album.id) },
                                        )
                                    }
                                }
                            }
                        } else {
                            items(res.albums, key = { it.id }) { album ->
                                SearchEntityRow(
                                    title = album.name,
                                    subtitle = album.artistLine,
                                    imageUrl = album.images.bestUrl(160),
                                    circular = false,
                                    onClick = { onOpenAlbum(album.id) },
                                    onMoreClick = {
                                        entityMenuTarget = SearchEntityMenuTarget("album", album.id, album.name, album.artistLine, album.images.bestUrl(160), false)
                                    },
                                )
                            }
                        }
                    }

                    if ((filter == SearchFilter.ALL || filter == SearchFilter.PLAYLISTS) && res.playlists.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.filter_playlists),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                            )
                        }
                        if (filter == SearchFilter.ALL) {
                            item {
                                LazyRow(
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(res.playlists, key = { it.id }) { pl ->
                                        val plSub = buildList {
                                            when {
                                                SoundCloudParser.isSoundCloudId(pl.id) -> add("SoundCloud")
                                                YouTubeWebParser.isYouTubeId(pl.id) -> add("YouTube")
                                            }
                                            if (pl.ownerName.isNotEmpty()) add(pl.ownerName)
                                            if (pl.durationMs > 0L) add(formatDurationMs(pl.durationMs.toInt().coerceAtLeast(0)))
                                        }.joinToString(" • ")
                                        MediaCard(
                                            item = CardItem(CardKind.PLAYLIST, pl.id, pl.name, plSub, pl.images),
                                            onClick = { onOpenPlaylist(pl.id) },
                                        )
                                    }
                                }
                            }
                        } else {
                            items(res.playlists, key = { it.id }) { pl ->
                                val plSub = buildList {
                                    when {
                                        SoundCloudParser.isSoundCloudId(pl.id) -> add("SoundCloud")
                                        YouTubeWebParser.isYouTubeId(pl.id) -> add("YouTube")
                                    }
                                    if (pl.ownerName.isNotEmpty()) add(pl.ownerName)
                                    if (pl.totalTracks > 0) add("${pl.totalTracks}")
                                    if (pl.durationMs > 0L) add(formatDurationMs(pl.durationMs.toInt().coerceAtLeast(0)))
                                }.joinToString(" • ")
                                SearchEntityRow(
                                    title = pl.name,
                                    subtitle = plSub,
                                    imageUrl = pl.images.bestUrl(160),
                                    circular = false,
                                    onClick = { onOpenPlaylist(pl.id) },
                                    onMoreClick = {
                                        entityMenuTarget = SearchEntityMenuTarget("playlist", pl.id, pl.name, plSub, pl.images.bestUrl(160), false)
                                    },
                                )
                            }
                        }
                    }

                    if ((filter == SearchFilter.ALL || filter == SearchFilter.PODCASTS) && res.podcasts.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.filter_podcasts),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                            )
                        }
                        items(res.podcasts, key = { it.id }) { show ->
                            SearchEntityRow(
                                title = show.name,
                                subtitle = show.publisher,
                                imageUrl = show.images.bestUrl(160),
                                circular = false,
                                onClick = {
                                    scope.launch {
                                        container.podcastRepo.importSpotifyShowToRss(show.name, show.publisher)
                                    }
                                },
                            )
                        }
                    }

                    if ((filter == SearchFilter.ALL || filter == SearchFilter.PROFILES) && res.profiles.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.filter_profiles),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                            )
                        }
                        items(res.profiles, key = { it.id }) { prof ->
                            SearchEntityRow(
                                title = prof.name,
                                subtitle = "@${prof.username}",
                                imageUrl = prof.images.bestUrl(160),
                                circular = true,
                                onClick = { onOpenUserProfile(prof.username) },
                            )
                        }
                    }

                    if (filter == SearchFilter.LYRICS && lyricHits.isNotEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.search_by_lyrics),
                                style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                            )
                        }
                        items(lyricHits, key = { "${it.id}_${it.title}" }) { hit ->
                            SearchEntityRow(
                                title = "${hit.title} — ${hit.artist}",
                                subtitle = hit.snippet.replace('\n', ' '),
                                imageUrl = hit.imageUrl,
                                circular = false,
                                onClick = {
                                    filter = SearchFilter.SONGS
                                    query = "${hit.artist} ${hit.title}"
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    entityMenuTarget?.let { target ->
        EntityActionsBottomSheet(
            title = target.title,
            subtitle = target.subtitle,
            imageUrl = target.imageUrl,
            circular = target.circular,
            onDismiss = { entityMenuTarget = null },
            onStartRadio = {
                when (target.kind) {
                    "playlist" -> container.playbackController.startPlaylistRadio(target.id, target.title)
                    "album" -> container.playbackController.startAlbumRadio(target.id, target.title)
                    "artist" -> container.playbackController.startArtistRadio(target.id, target.title)
                }
            },
            onOpen = {
                when (target.kind) {
                    "playlist" -> onOpenPlaylist(target.id)
                    "album" -> onOpenAlbum(target.id)
                    "artist" -> onOpenArtist(target.id)
                }
            },
            onPinToHome = {
                container.homeLayout.togglePin(
                    HomePin(target.kind, target.id, target.title, target.subtitle, target.imageUrl.orEmpty()),
                )
            },
            isPinned = homeLayout.isPinned(target.kind, target.id),
        )
    }
}

@Composable
private fun sourceLabelFor(source: ActiveCatalogSource): String = stringResource(
    when (source) {
        ActiveCatalogSource.SPOTIFY -> R.string.source_spotify
        ActiveCatalogSource.YOUTUBE -> R.string.source_youtube
        ActiveCatalogSource.SOUNDCLOUD -> R.string.source_soundcloud
        ActiveCatalogSource.LOCAL -> R.string.source_local
        ActiveCatalogSource.YTMUSIC -> R.string.source_ytmusic
    },
)

@Composable
private fun TopResultCard(
    results: SearchResults,
    onPlayTrack: (Track) -> Unit,
    onOpenAlbum: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onOpenUserProfile: (String) -> Unit,
) {
    val topId = results.topResult
    val track = results.tracks.firstOrNull { it.id == topId }
    val artist = results.artists.firstOrNull { it.id == topId }
    val album = results.albums.firstOrNull { it.id == topId }
    val playlist = results.playlists.firstOrNull { it.id == topId }
    val profile = results.profiles.firstOrNull { it.id == topId }

    val (title, subtitle, imageUrl, circular, onClick) = when {
        track != null -> topCardInfo(track.name, track.artistLine, track.album.images.bestUrl(320), false) { onPlayTrack(track) }
        artist != null -> topCardInfo(artist.name, stringResource(R.string.filter_artists), artist.images.bestUrl(320), true) { onOpenArtist(artist.id) }
        album != null -> topCardInfo(album.name, album.artistLine, album.images.bestUrl(320), false) { onOpenAlbum(album.id) }
        playlist != null -> topCardInfo(playlist.name, playlist.ownerName, playlist.images.bestUrl(320), false) { onOpenPlaylist(playlist.id) }
        profile != null -> topCardInfo(profile.name, "@${profile.username}", profile.images.bestUrl(320), true) { onOpenUserProfile(profile.username) }
        else -> return
    }

    val titleStr = title
    val subStr = subtitle
    val imgStr = imageUrl
    val isCirc = circular

    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(
            text = stringResource(R.string.top_result).uppercase(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(6.dp))
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onClick),
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ArtworkImage(
                    url = imgStr,
                    contentDescription = titleStr,
                    modifier = Modifier.size(68.dp),
                    circular = isCirc,
                )
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(titleStr, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (subStr.isNotEmpty()) {
                        Spacer(Modifier.height(2.dp))
                        Text(subStr, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
                if (track != null) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(32.dp),
                    )
                }
            }
        }
    }
}

private fun topCardInfo(
    a: String,
    b: String,
    c: String?,
    d: Boolean,
    e: () -> Unit,
): TopCardSpec = TopCardSpec(a, b, c, d, e)

private data class TopCardSpec(
    val title: String,
    val subtitle: String,
    val imageUrl: String?,
    val circular: Boolean,
    val onClick: () -> Unit,
)

@Composable
private fun SearchEntityRow(
    title: String,
    subtitle: String,
    imageUrl: String?,
    circular: Boolean,
    onClick: () -> Unit,
    onMoreClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = if (onMoreClick != null) 4.dp else 16.dp, top = 8.dp, bottom = 8.dp),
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
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotEmpty()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
        if (onMoreClick != null) {
            IconButton(onClick = onMoreClick) {
                Icon(Icons.Rounded.MoreVert, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
