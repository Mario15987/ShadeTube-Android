package app.shadetube.android.ui.screens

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RssFeed
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.shadetube.android.AppContainer
import app.shadetube.android.R
import app.shadetube.android.db.PodcastEpisodeEntity
import app.shadetube.android.db.PodcastShowEntity
import app.shadetube.android.model.formatDurationMs
import app.shadetube.android.offline.AudiobookRepository
import app.shadetube.android.offline.LibriVoxBook
import app.shadetube.android.offline.PodcastSearchItem
import app.shadetube.android.ui.components.ArtworkImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PodcastsScreen(
    container: AppContainer,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onOpenShow: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val subscribed by container.podcastRepo.subscribedPodcasts.collectAsState(initial = emptyList())
    val globalTrim by container.podcastRepo.globalTrimSilence.collectAsState()
    val globalVoice by container.podcastRepo.globalVoiceBoost.collectAsState()

    var query by rememberSaveable { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<PodcastSearchItem>>(emptyList()) }
    var topCharts by remember { mutableStateOf<List<PodcastSearchItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var showRssDialog by remember { mutableStateOf(false) }
    var showSpotifyImportDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        topCharts = container.podcastRepo.topCharts()
    }

    LaunchedEffect(query) {
        if (query.trim().length < 2) {
            searchResults = emptyList()
            return@LaunchedEffect
        }
        loading = true
        delay(280L)
        searchResults = container.podcastRepo.searchApplePodcasts(query)
        loading = false
    }

    fun openPodcastItem(item: PodcastSearchItem) {
        scope.launch {
            loading = true
            val feed = item.feedUrl.ifEmpty {
                container.podcastRepo.lookupFeedByAppleId(item.appleId)?.feedUrl.orEmpty()
            }
            if (feed.isEmpty()) {
                snackbarHostState.showSnackbar("No RSS feed available for ${item.title}")
            } else {
                container.podcastRepo.fetchAndCacheFeed(feed, appleId = item.appleId)
                    .onSuccess { onOpenShow(it.feedUrl) }
                    .onFailure { snackbarHostState.showSnackbar(it.message ?: "Failed to load feed") }
            }
            loading = false
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.podcasts_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                }
            },
            actions = {
                IconButton(onClick = { showRssDialog = true }) {
                    Icon(Icons.Rounded.RssFeed, contentDescription = stringResource(R.string.podcasts_add_rss))
                }
                TextButton(onClick = { showSpotifyImportDialog = true }) {
                    Text("Spotify")
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.podcasts_search_hint)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = { if (loading) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Global Speech DSP Controls
            item {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.podcasts_trim_silence), style = MaterialTheme.typography.labelLarge)
                            Spacer(Modifier.width(6.dp))
                            Switch(checked = globalTrim, onCheckedChange = {
                                container.podcastRepo.setGlobalTrimSilence(it)
                                container.playbackController.refreshPodcastSpeechDsp()
                            })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.podcasts_voice_boost), style = MaterialTheme.typography.labelLarge)
                            Spacer(Modifier.width(6.dp))
                            Switch(checked = globalVoice, onCheckedChange = {
                                container.podcastRepo.setGlobalVoiceBoost(it)
                                container.playbackController.refreshPodcastSpeechDsp()
                            })
                        }
                    }
                }
            }

            if (searchResults.isNotEmpty()) {
                items(searchResults, key = { "${it.appleId}_${it.feedUrl}" }) { item ->
                    PodcastSearchRow(item = item, onClick = { openPodcastItem(item) })
                }
            } else {
                if (subscribed.isNotEmpty()) {
                    item {
                        Text(stringResource(R.string.podcasts_subscribed), style = MaterialTheme.typography.titleMedium)
                    }
                    items(subscribed, key = { it.feedUrl }) { show ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenShow(show.feedUrl) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ArtworkImage(url = show.imageUrl, contentDescription = show.title, modifier = Modifier.size(56.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(show.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(show.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                if (show.savedSilenceMs > 1000L) {
                                    Text(
                                        text = stringResource(R.string.podcasts_saved_time, formatDurationMs(show.savedSilenceMs.toInt())),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }

                if (topCharts.isNotEmpty()) {
                    item {
                        Spacer(Modifier.height(4.dp))
                        Text(stringResource(R.string.podcasts_charts), style = MaterialTheme.typography.titleMedium)
                    }
                    items(topCharts, key = { it.appleId }) { item ->
                        PodcastSearchRow(item = item, onClick = { openPodcastItem(item) })
                    }
                }
            }
        }
    }

    if (showRssDialog) {
        var rssUrl by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showRssDialog = false },
            title = { Text(stringResource(R.string.podcasts_add_rss)) },
            text = {
                OutlinedTextField(
                    value = rssUrl,
                    onValueChange = { rssUrl = it },
                    placeholder = { Text("https://feeds.example.com/podcast.xml") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(onClick = {
                    val u = rssUrl.trim()
                    showRssDialog = false
                    if (u.isNotEmpty()) {
                        scope.launch {
                            container.podcastRepo.subscribeFeed(u)
                                .onSuccess { onOpenShow(it.feedUrl) }
                                .onFailure { snackbarHostState.showSnackbar(it.message ?: "Invalid RSS") }
                        }
                    }
                }) { Text(stringResource(R.string.podcasts_subscribe)) }
            },
            dismissButton = { TextButton(onClick = { showRssDialog = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (showSpotifyImportDialog) {
        var showName by remember { mutableStateOf("") }
        var publisher by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showSpotifyImportDialog = false },
            title = { Text(stringResource(R.string.podcasts_import_spotify)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = showName, onValueChange = { showName = it }, label = { Text("Show name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = publisher, onValueChange = { publisher = it }, label = { Text("Publisher (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(onClick = {
                    val n = showName.trim()
                    val p = publisher.trim()
                    showSpotifyImportDialog = false
                    if (n.isNotEmpty()) {
                        scope.launch {
                            container.podcastRepo.importSpotifyShowToRss(n, p)
                                .onSuccess { onOpenShow(it.feedUrl) }
                                .onFailure { snackbarHostState.showSnackbar(it.message ?: "Import failed") }
                        }
                    }
                }) { Text(stringResource(R.string.apply)) }
            },
            dismissButton = { TextButton(onClick = { showSpotifyImportDialog = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun PodcastSearchRow(item: PodcastSearchItem, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ArtworkImage(url = item.imageUrl, contentDescription = item.title, modifier = Modifier.size(52.dp))
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = if (item.genre.isNotEmpty()) "${item.author} • ${item.genre}" else item.author,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PodcastShowDetailScreen(
    feedUrl: String,
    container: AppContainer,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var show by remember(feedUrl) { mutableStateOf<PodcastShowEntity?>(null) }
    val episodes by container.podcastRepo.observeEpisodes(feedUrl).collectAsState(initial = emptyList())
    val dlProgress by container.podcastRepo.episodeDownloadProgress.collectAsState()
    var refreshing by remember { mutableStateOf(false) }
    var notesEpisode by remember { mutableStateOf<PodcastEpisodeEntity?>(null) }

    LaunchedEffect(feedUrl) {
        show = container.podcastRepo.getShow(feedUrl)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(show?.title ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                }
            },
            actions = {
                if (show?.isAudiobook != true) {
                    IconButton(onClick = {
                        scope.launch {
                            refreshing = true
                            container.podcastRepo.fetchAndCacheFeed(feedUrl)
                                .onSuccess { show = it }
                            refreshing = false
                        }
                    }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null)
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )
        if (refreshing) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            show?.let { s ->
                item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ArtworkImage(url = s.imageUrl, contentDescription = s.title, modifier = Modifier.size(92.dp))
                        Spacer(Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(s.title, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(s.author, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = {
                                scope.launch {
                                    container.podcastRepo.setSubscribed(s.feedUrl, !s.subscribed)
                                    show = container.podcastRepo.getShow(s.feedUrl)
                                }
                            }) {
                                Text(stringResource(if (s.subscribed) R.string.podcasts_unsubscribe else R.string.podcasts_subscribe))
                            }
                        }
                    }
                }

                // Per-show Speech DSP overrides
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.podcasts_trim_silence), style = MaterialTheme.typography.labelMedium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(-1 to R.string.podcasts_inherit, 1 to R.string.podcasts_on, 0 to R.string.podcasts_off).forEach { (v, resId) ->
                                    FilterChip(
                                        selected = s.trimSilence == v,
                                        onClick = {
                                            scope.launch {
                                                container.podcastRepo.setShowSpeechOverrides(s.feedUrl, v, s.voiceBoost)
                                                show = container.podcastRepo.getShow(s.feedUrl)
                                                container.playbackController.refreshPodcastSpeechDsp()
                                            }
                                        },
                                        label = { Text(stringResource(resId)) },
                                    )
                                }
                            }
                            Text(stringResource(R.string.podcasts_voice_boost), style = MaterialTheme.typography.labelMedium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(-1 to R.string.podcasts_inherit, 1 to R.string.podcasts_on, 0 to R.string.podcasts_off).forEach { (v, resId) ->
                                    FilterChip(
                                        selected = s.voiceBoost == v,
                                        onClick = {
                                            scope.launch {
                                                container.podcastRepo.setShowSpeechOverrides(s.feedUrl, s.trimSilence, v)
                                                show = container.podcastRepo.getShow(s.feedUrl)
                                                container.playbackController.refreshPodcastSpeechDsp()
                                            }
                                        },
                                        label = { Text(stringResource(resId)) },
                                    )
                                }
                            }
                            if (s.savedSilenceMs > 1000L) {
                                Text(
                                    text = stringResource(R.string.podcasts_saved_time, formatDurationMs(s.savedSilenceMs.toInt())),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }

            itemsIndexed(episodes, key = { _, e -> e.episodeId }) { idx, ep ->
                val prog = dlProgress[ep.episodeId]
                val downloaded = ep.localFilePath.isNotEmpty()
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth().clickable {
                        container.playbackController.playPodcastEpisodes(episodes, show?.title ?: "Podcast", idx)
                    },
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = ep.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (ep.played) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val meta = buildString {
                                    if (ep.readerName.isNotEmpty()) append("${ep.readerName} • ")
                                    if (ep.durationMs > 0) append(formatDurationMs(ep.durationMs))
                                    if (ep.positionMs > 5_000L && !ep.played) append(" • ▶ ${formatDurationMs(ep.positionMs.toInt())}")
                                    if (ep.played) append(" • ${stringResource(R.string.podcasts_played)}")
                                }
                                Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (ep.description.isNotBlank()) {
                                TextButton(onClick = { notesEpisode = ep }) {
                                    Text(stringResource(R.string.podcasts_show_notes), maxLines = 1)
                                }
                            }
                            if (downloaded) {
                                IconButton(onClick = { scope.launch { container.podcastRepo.deleteEpisodeDownload(ep.episodeId) } }) {
                                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                }
                            } else {
                                IconButton(
                                    enabled = prog == null,
                                    onClick = {
                                        scope.launch {
                                            container.podcastRepo.downloadEpisode(ep)
                                                .onFailure { snackbarHostState.showSnackbar(it.message ?: "Download failed") }
                                        }
                                    },
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = null)
                                }
                            }
                        }
                        if (prog != null) {
                            Spacer(Modifier.height(6.dp))
                            LinearProgressIndicator(progress = { prog }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }

    notesEpisode?.let { ep ->
        AlertDialog(
            onDismissRequest = { notesEpisode = null },
            title = { Text(ep.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = { Text(ep.description, style = MaterialTheme.typography.bodySmall) },
            confirmButton = {
                TextButton(onClick = { notesEpisode = null }) { Text(stringResource(R.string.confirm)) }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudiobooksScreen(
    container: AppContainer,
    bottomPadding: Dp,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onOpenShow: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val savedBooks by container.audiobookRepo.savedAudiobooks.collectAsState(initial = emptyList())

    var query by rememberSaveable { mutableStateOf("") }
    var selectedLang by rememberSaveable { mutableStateOf("All") }
    var selectedGenre by rememberSaveable { mutableStateOf("All") }
    var sortPopular by rememberSaveable { mutableStateOf(true) }
    var books by remember { mutableStateOf<List<LibriVoxBook>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }

    LaunchedEffect(query, selectedLang, selectedGenre, sortPopular) {
        loading = true
        if (query.isNotBlank()) delay(260L)
        books = container.audiobookRepo.searchBooks(
            query = query,
            language = selectedLang,
            genre = selectedGenre,
            sortPopular = sortPopular,
        )
        loading = false
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.audiobooks_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = bottomPadding + 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.audiobooks_search_hint)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = { if (loading) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = sortPopular,
                        onClick = { sortPopular = true },
                        label = { Text(stringResource(R.string.audiobooks_popular)) },
                    )
                    FilterChip(
                        selected = !sortPopular,
                        onClick = { sortPopular = false },
                        label = { Text(stringResource(R.string.audiobooks_recent)) },
                    )
                }
            }

            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(AudiobookRepository.LANGUAGES, key = { it }) { lang ->
                        FilterChip(
                            selected = selectedLang == lang,
                            onClick = { selectedLang = lang },
                            label = { Text(lang) },
                        )
                    }
                }
            }

            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(AudiobookRepository.GENRES, key = { it }) { genre ->
                        FilterChip(
                            selected = selectedGenre == genre,
                            onClick = { selectedGenre = genre },
                            label = { Text(genre) },
                        )
                    }
                }
            }

            if (savedBooks.isNotEmpty() && query.isBlank()) {
                item {
                    Text(stringResource(R.string.audiobooks_saved), style = MaterialTheme.typography.titleMedium)
                }
                items(savedBooks, key = { it.feedUrl }) { book ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenShow(book.feedUrl) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ArtworkImage(url = book.imageUrl, contentDescription = book.title, modifier = Modifier.size(54.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(book.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(book.author, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
                item { HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant) }
            }

            items(books, key = { it.id }) { book ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            scope.launch {
                                loading = true
                                container.audiobookRepo.loadBookChapters(book, saveToLibrary = false)
                                    .onSuccess { (show, _) -> onOpenShow(show.feedUrl) }
                                    .onFailure { snackbarHostState.showSnackbar(it.message ?: "Failed to open audiobook") }
                                loading = false
                            }
                        }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ArtworkImage(url = book.coverUrl, contentDescription = book.title, modifier = Modifier.size(56.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(book.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = buildString {
                                append(book.author)
                                append(" • ${book.language}")
                                if (book.totalTime.isNotEmpty()) append(" • ${book.totalTime}")
                            },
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
