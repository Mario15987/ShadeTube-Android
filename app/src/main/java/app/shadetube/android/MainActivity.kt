package app.shadetube.android

import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.shadetube.android.catalog.ResolvedLinkTarget
import app.shadetube.android.core.AppLanguage
import app.shadetube.android.core.HttpClient
import app.shadetube.android.core.LinkParser
import app.shadetube.android.core.LocaleBootstrapStore
import app.shadetube.android.core.LocaleSafety
import app.shadetube.android.core.ParsedLink
import app.shadetube.android.core.SafeFormat
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import app.shadetube.android.playback.ShadeTubePlaybackService
import app.shadetube.android.smart.DjSteerAction
import app.shadetube.android.spotify.SessionState
import app.shadetube.android.ui.components.AccountSwitcherBottomSheet
import app.shadetube.android.ui.components.AddToPlaylistBottomSheet
import app.shadetube.android.ui.components.AiDjLiveSheet
import app.shadetube.android.ui.components.LocalPreviewCallbacks
import app.shadetube.android.ui.components.LocalTrackFailureCallbacks
import app.shadetube.android.ui.components.MatchPickerBottomSheet
import app.shadetube.android.ui.components.MiniPlayerBar
import app.shadetube.android.ui.components.OutputDevicePickerBottomSheet
import app.shadetube.android.ui.components.PlaybackDiagnosticsDialog
import app.shadetube.android.ui.components.PlaybackFailureBanner
import app.shadetube.android.ui.components.PlaylistEditorDialog
import app.shadetube.android.ui.components.PreviewCallbacks
import app.shadetube.android.ui.components.PreviewOverlayBanner
import app.shadetube.android.ui.components.TrackActionsBottomSheet
import app.shadetube.android.ui.components.TrackFailureUiCallbacks
import app.shadetube.android.ui.screens.AlbumDetailScreen
import app.shadetube.android.ui.screens.ArtistDetailScreen
import app.shadetube.android.ui.screens.AudiobooksScreen
import app.shadetube.android.ui.screens.DownloadsScreen
import app.shadetube.android.ui.screens.EqStudioScreen
import app.shadetube.android.ui.screens.HomeScreen
import app.shadetube.android.ui.screens.LibraryScreen
import app.shadetube.android.ui.screens.LocalLibraryScreen
import app.shadetube.android.ui.screens.MoodDetailScreen
import app.shadetube.android.ui.screens.NowPlayingScreen
import app.shadetube.android.ui.screens.PlaylistDetailScreen
import app.shadetube.android.ui.screens.PlaylistEditContext
import app.shadetube.android.ui.screens.PodcastShowDetailScreen
import app.shadetube.android.ui.screens.PodcastsScreen
import app.shadetube.android.ui.screens.RadioAndSmartScreen
import app.shadetube.android.ui.screens.SearchScreen
import app.shadetube.android.ui.screens.SettingsScreen
import app.shadetube.android.ui.screens.SpotifyLoginScreen
import app.shadetube.android.ui.screens.StatsScreen
import app.shadetube.android.ui.screens.ThemeStudioScreen
import app.shadetube.android.ui.screens.TogetherAndConnectScreen
import app.shadetube.android.ui.screens.UserProfileScreen
import app.shadetube.android.ui.theme.AccentMode
import app.shadetube.android.ui.theme.ShadeTubeTheme
import app.shadetube.android.ui.theme.rememberCoverAccent
import kotlinx.coroutines.launch
import java.net.URLDecoder

class MainActivity : ComponentActivity() {
    private var openNowPlayingFromIntent = mutableStateOf(false)
    private var pendingDeepLink = mutableStateOf<ParsedLink?>(null)
    private var inPipMode = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestHighRefreshRate()
        handleIncomingIntent(intent)

        val container = (application as ShadeTubeApp).container

        setContent {
            val settings by container.settings.settings.collectAsState()
            val customThemes by container.themeStudio.customThemes.collectAsState()
            val playbackState by container.playbackController.uiState.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val activeThemeSpec = remember(settings.themePresetId, customThemes, systemDark) {
                container.themeStudio.resolve(settings.themePresetId, systemDark)
            }
            val dark = !activeThemeSpec.isLight
            val coverArtUrl = playbackState.currentTrack?.album?.images?.bestUrl(160)
            val coverAccent = rememberCoverAccent(
                imageUrl = if (settings.accentMode == AccentMode.COVER) coverArtUrl else null,
                fallback = androidx.compose.ui.graphics.Color(activeThemeSpec.accent),
            )

            LaunchedEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT,
                    ) { dark },
                    navigationBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT,
                    ) { dark },
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                }
            }

            val baseContext = LocalContext.current
            val baseConfig = LocalConfiguration.current
            val baseDensity = LocalDensity.current
            val scaleFactor = (settings.uiScalePercent.coerceIn(80, 150)) / 100f
            val scaledDensity = remember(baseDensity, scaleFactor) {
                Density(density = baseDensity.density * scaleFactor, fontScale = baseDensity.fontScale)
            }
            val resolvedLocale = remember(settings.appLanguage, baseContext, baseConfig) {
                LocaleSafety.buildLocalizedContext(baseContext, settings.appLanguage, baseConfig)
            }

            LaunchedEffect(settings.appLanguage, resolvedLocale.fallbackReason) {
                val reason = resolvedLocale.fallbackReason
                if (reason != null && settings.appLanguage != AppLanguage.SYSTEM) {
                    container.settings.revertLanguageToSafeFallback(settings.appLanguage, reason)
                } else {
                    LocaleBootstrapStore.confirmStartupSuccess(this@MainActivity)
                }
            }

            CompositionLocalProvider(
                LocalContext provides resolvedLocale.context,
                LocalResources provides resolvedLocale.resources,
                LocalConfiguration provides resolvedLocale.configuration,
                LocalActivityResultRegistryOwner provides this@MainActivity,
                LocalOnBackPressedDispatcherOwner provides this@MainActivity,
                LocalDensity provides scaledDensity,
            ) {
                ShadeTubeTheme(
                    themeSpec = activeThemeSpec,
                    accentMode = settings.accentMode,
                    dynamicCoverAccent = if (settings.accentMode == AccentMode.COVER && coverArtUrl != null) coverAccent else null,
                    fixedAccentHex = settings.fixedAccentHex,
                    cornerStyle = settings.cornerStyle,
                    fontStyle = settings.uiFontStyle,
                    compactRows = settings.compactRows,
                ) {
                    ShadeTubeRoot(
                        container = container,
                        openNowPlayingSignal = openNowPlayingFromIntent.value,
                        onConsumeNowPlayingSignal = { openNowPlayingFromIntent.value = false },
                        pendingDeepLink = pendingDeepLink.value,
                        onConsumeDeepLink = { pendingDeepLink.value = null },
                        isInPipMode = inPipMode.value,
                        onEnterPip = { enterVideoPip() },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipMode.value = isInPictureInPictureMode
    }

    private fun enterVideoPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val actions = listOf(
                pipRemoteAction(201, android.R.drawable.ic_media_previous, "Previous", ShadeTubePlaybackService.ACTION_WIDGET_PREV),
                pipRemoteAction(202, android.R.drawable.ic_media_play, "Play/Pause", ShadeTubePlaybackService.ACTION_WIDGET_PLAY_PAUSE),
                pipRemoteAction(203, android.R.drawable.ic_media_next, "Next", ShadeTubePlaybackService.ACTION_WIDGET_NEXT),
            )
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .setActions(actions)
                .build()
            enterPictureInPictureMode(params)
        }
    }

    private fun pipRemoteAction(code: Int, iconRes: Int, title: String, action: String): RemoteAction {
        val intent = Intent(this, ShadeTubePlaybackService::class.java).setAction(action)
        val pi = PendingIntent.getForegroundService(
            this,
            code,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return RemoteAction(Icon.createWithResource(this, iconRes), title, title, pi)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(ShadeTubePlaybackService.EXTRA_OPEN_NOW_PLAYING, false)) {
            openNowPlayingFromIntent.value = true
        }
        val linkText = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }
        if (!linkText.isNullOrBlank()) {
            LinkParser.parse(linkText)?.let { pendingDeepLink.value = it }
        }
    }

    private fun requestHighRefreshRate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val displayModes = display?.supportedModes ?: return
                val cur = display?.mode ?: return
                val best = displayModes
                    .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                    .maxByOrNull { it.refreshRate }
                if (best != null && best.modeId != cur.modeId) {
                    window.attributes = window.attributes.apply {
                        preferredDisplayModeId = best.modeId
                    }
                }
            }
        }
    }
}

private object Routes {
    const val HOME = "home"
    const val SEARCH = "search"
    const val LIBRARY = "library"
    const val SETTINGS = "settings"
    const val EQ_STUDIO = "eq_studio"
    const val THEME_STUDIO = "theme_studio"
    const val DOWNLOADS = "downloads"
    const val LOCAL_FILES = "local_files"
    const val PODCASTS = "podcasts"
    const val PODCAST_SHOW = "podcast_show/{feedUrl}"
    const val AUDIOBOOKS = "audiobooks"
    const val STATS = "stats"
    const val TOGETHER = "together"
    const val RADIO_SMART = "radio_smart"
    const val LOGIN = "login"
    const val PLAYLIST = "playlist/{uri}"
    const val ALBUM = "album/{uri}"
    const val ARTIST = "artist/{uri}"
    const val USER_PROFILE = "user/{username}"
    const val MOOD = "mood/{title}/{browseId}/{params}"

    fun playlist(uri: String) = "playlist/${HttpClient.urlEncode(uri)}"
    fun album(uri: String) = "album/${HttpClient.urlEncode(uri)}"
    fun artist(uri: String) = "artist/${HttpClient.urlEncode(uri)}"
    fun userProfile(username: String) = "user/${HttpClient.urlEncode(username)}"
    fun mood(title: String, browseId: String, params: String) =
        "mood/${HttpClient.urlEncode(title)}/${HttpClient.urlEncode(browseId)}/${HttpClient.urlEncode(params.ifEmpty { "_" })}"
    fun podcastShow(feedUrl: String) = "podcast_show/${HttpClient.urlEncode(feedUrl)}"
}

@Composable
private fun ShadeTubeRoot(
    container: AppContainer,
    openNowPlayingSignal: Boolean,
    onConsumeNowPlayingSignal: () -> Unit,
    pendingDeepLink: ParsedLink?,
    onConsumeDeepLink: () -> Unit,
    isInPipMode: Boolean = false,
    onEnterPip: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }

    val playbackState by container.playbackController.uiState.collectAsState()
    val djState by container.playbackController.djState.collectAsState()
    val previewState by container.playbackController.previewState.collectAsState()
    val appSettings by container.settings.settings.collectAsState()
    val availableDevices by container.deviceMonitor.availableDevices.collectAsState()
    val autoEqBindings by container.autoEq.bindings.collectAsState()
    val sessionState by container.spotifySession.state.collectAsState()
    val likedIds by container.spotifySession.likedTrackIds.collectAsState()
    val editablePlaylists by container.spotifySession.editablePlaylists.collectAsState()

    var showNowPlaying by rememberSaveable { mutableStateOf(false) }
    var showAccountSwitcher by remember { mutableStateOf(false) }
    var showOutputPicker by remember { mutableStateOf(false) }
    var actionSheetTrack by remember { mutableStateOf<Track?>(null) }
    var actionSheetEditCtx by remember { mutableStateOf<PlaylistEditContext?>(null) }
    var addToPlaylistTrack by remember { mutableStateOf<Track?>(null) }
    var createPlaylistForTrack by remember { mutableStateOf<Track?>(null) }
    var matchPickerTrack by remember { mutableStateOf<Track?>(null) }
    var showDiagnosticsDialog by remember { mutableStateOf(false) }
    var showAiDjSheet by remember { mutableStateOf(false) }
    var searchPrefill by remember { mutableStateOf("") }
    val diagnosticEntries by container.playbackController.diagnosticLog.entries.collectAsState()

    val addedToPlFmt = stringResource(R.string.added_to_playlist)
    val diagCopiedMsg = stringResource(R.string.playback_diag_copied)
    val djSavedFmt = stringResource(R.string.ai_dj_saved_msg)
    val djVoiceUnavailMsg = stringResource(R.string.ai_dj_voice_unavailable)

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    fun openParsedLink(link: ParsedLink) {
        scope.launch {
            runCatching { container.catalog.resolveLink(link) }
                .onSuccess { target ->
                    when (target) {
                        is ResolvedLinkTarget.OpenPlaylist -> navController.navigate(Routes.playlist(target.uri))
                        is ResolvedLinkTarget.OpenAlbum -> navController.navigate(Routes.album(target.uri))
                        is ResolvedLinkTarget.OpenArtist -> navController.navigate(Routes.artist(target.uri))
                        is ResolvedLinkTarget.OpenUserProfile -> navController.navigate(Routes.userProfile(target.username))
                        is ResolvedLinkTarget.PlayTrack -> {
                            container.playbackController.playTracks(listOf(target.track), 0)
                            showNowPlaying = true
                        }
                        is ResolvedLinkTarget.OpenSearch -> {
                            searchPrefill = target.query
                            navController.navigate(Routes.SEARCH) {
                                popUpTo(Routes.HOME) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        }
                        is ResolvedLinkTarget.HandleShadeTubeLink -> {
                            val raw = target.rawUri
                            val name = (sessionState as? SessionState.SignedIn)?.profile?.name ?: "Listener"
                            if (container.listenTogether.joinRoomByLink(raw, name)) {
                                navController.navigate(Routes.TOGETHER)
                            } else {
                                snackbarHostState.showSnackbar(raw)
                            }
                        }
                        null -> snackbarHostState.showSnackbar("Could not open link")
                    }
                }
                .onFailure {
                    snackbarHostState.showSnackbar(it.message ?: "Failed to resolve link")
                }
        }
    }

    LaunchedEffect(pendingDeepLink) {
        if (pendingDeepLink != null) {
            openParsedLink(pendingDeepLink)
            onConsumeDeepLink()
        }
    }

    LaunchedEffect(openNowPlayingSignal) {
        if (openNowPlayingSignal) {
            showNowPlaying = true
            onConsumeNowPlayingSignal()
        }
    }

    val sponsorNotice = playbackState.sponsorBlockNotice
    val sponsorTemplate = stringResource(R.string.sponsorblock_skipped, sponsorNotice.orEmpty())
    LaunchedEffect(sponsorNotice) {
        if (sponsorNotice != null) {
            snackbarHostState.showSnackbar(sponsorTemplate)
            container.playbackController.dismissSponsorNotice()
        }
    }

    val playbackError = playbackState.errorMessage
    LaunchedEffect(playbackError) {
        if (playbackError != null) {
            snackbarHostState.showSnackbar(playbackError)
            container.playbackController.dismissError()
        }
    }

    val localeFallbackNotice by container.settings.localeFallbackNotice.collectAsState()
    val langFallbackFmt = stringResource(R.string.lang_fallback_notice)
    LaunchedEffect(localeFallbackNotice) {
        val notice = localeFallbackNotice
        if (notice != null) {
            val label = notice.requestedLanguage.ifBlank { "?" }
            snackbarHostState.showSnackbar(SafeFormat.format(langFallbackFmt, label))
            container.settings.dismissLocaleFallbackNotice()
        }
    }

    val radioNotice = playbackState.radioNotice
    val radioStartedFmt = stringResource(R.string.radio_started_msg)
    val radioQueuedFmt = stringResource(R.string.radio_queued_msg)
    val radioEmptyFmt = stringResource(R.string.radio_empty_msg)
    val autoplayAddedFmt = stringResource(R.string.autoplay_added_msg)
    LaunchedEffect(radioNotice) {
        if (radioNotice != null) {
            val msg = when {
                radioNotice.startsWith("started:") -> {
                    val parts = radioNotice.removePrefix("started:").split(':')
                    SafeFormat.format(radioStartedFmt, parts.getOrElse(0) { "" }, parts.getOrElse(1) { "0" })
                }
                radioNotice.startsWith("queued:") -> {
                    val parts = radioNotice.removePrefix("queued:").split(':')
                    SafeFormat.format(radioQueuedFmt, parts.getOrElse(0) { "" }, parts.getOrElse(1) { "0" })
                }
                radioNotice.startsWith("empty:") -> {
                    SafeFormat.format(radioEmptyFmt, radioNotice.removePrefix("empty:"))
                }
                radioNotice.startsWith("+") -> {
                    SafeFormat.format(autoplayAddedFmt, radioNotice.removePrefix("+"))
                }
                else -> radioNotice
            }
            snackbarHostState.showSnackbar(msg)
            container.playbackController.dismissRadioNotice()
        }
    }

    val backEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backEntry?.destination?.route
    val isLoginScreen = currentRoute == Routes.LOGIN
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val navItems = listOf(
        Triple(Routes.HOME, stringResource(R.string.nav_home), Icons.Rounded.Home),
        Triple(Routes.SEARCH, stringResource(R.string.nav_search), Icons.Rounded.Search),
        Triple(Routes.LIBRARY, stringResource(R.string.nav_library), Icons.Rounded.LibraryMusic),
        Triple(Routes.SETTINGS, stringResource(R.string.nav_settings), Icons.Rounded.Settings),
    )

    fun navigateTop(route: String) {
        navController.navigate(route) {
            popUpTo(Routes.HOME) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    val previewCallbacks = remember(appSettings.holdPreviewEnabled) {
        PreviewCallbacks(
            enabled = appSettings.holdPreviewEnabled,
            onStartTrack = { container.playbackController.startPreviewTrack(it) },
            onStartCard = { container.playbackController.startPreviewCard(it) },
            onStop = { container.playbackController.stopPreview() },
        )
    }

    val trackFailureCallbacks = remember(playbackState.failedTracks) {
        TrackFailureUiCallbacks(
            failedTracks = playbackState.failedTracks,
            onPickSource = { failedTrack -> matchPickerTrack = failedTrack },
        )
    }

    CompositionLocalProvider(
        LocalPreviewCallbacks provides previewCallbacks,
        LocalTrackFailureCallbacks provides trackFailureCallbacks,
    ) {
    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                if (!isLandscape && !isLoginScreen) {
                    Column {
                        if (previewState.active) {
                            PreviewOverlayBanner(
                                state = previewState,
                                onStop = { container.playbackController.stopPreview() },
                            )
                        }
                        playbackState.activeFailure?.takeIf { !showNowPlaying }?.let { failure ->
                            PlaybackFailureBanner(
                                failure = failure,
                                onChooseSource = { matchPickerTrack = failure.track },
                                onRetry = { container.playbackController.retryTrack(failure.track) },
                                onOpenDiagnostics = { showDiagnosticsDialog = true },
                                onDismiss = { container.playbackController.dismissActiveFailure() },
                            )
                        }
                        if (playbackState.currentTrack != null) {
                            val curId = playbackState.currentTrack!!.id
                            MiniPlayerBar(
                                state = playbackState,
                                isLiked = curId in likedIds,
                                onOpenNowPlaying = { showNowPlaying = true },
                                onTogglePlay = { container.playbackController.togglePlayPause() },
                                onNext = { container.playbackController.skipNext() },
                                onPrev = { container.playbackController.skipPrevious() },
                                onToggleLike = { scope.launch { container.spotifySession.toggleLike(curId) } },
                            )
                        }
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            navItems.forEach { (route, label, icon) ->
                                val selected = currentRoute == route
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { navigateTop(route) },
                                    icon = { Icon(icon, contentDescription = label) },
                                    label = { Text(label, maxLines = 1) },
                                )
                            }
                        }
                    }
                }
            },
        ) { innerPadding ->
            Row(modifier = Modifier.fillMaxSize()) {
                if (isLandscape && !isLoginScreen) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxHeight()
                            .windowInsetsPadding(WindowInsets.safeDrawing),
                    ) {
                        navItems.forEach { (route, label, icon) ->
                            val selected = currentRoute == route
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTop(route) },
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label, maxLines = 1) },
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .padding(top = innerPadding.calculateTopPadding()),
                ) {
                    val contentBottomPad = if (isLandscape) {
                        if (playbackState.currentTrack != null) 76.dp else 16.dp
                    } else {
                        innerPadding.calculateBottomPadding()
                    }

                    Box(modifier = Modifier.weight(1f)) {
                        NavHost(
                            navController = navController,
                            startDestination = Routes.HOME,
                        ) {
                            composable(Routes.HOME) {
                                HomeScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    onOpenPlaylist = { navController.navigate(Routes.playlist(it)) },
                                    onOpenAlbum = { navController.navigate(Routes.album(it)) },
                                    onOpenArtist = { navController.navigate(Routes.artist(it)) },
                                    onOpenMood = { m -> navController.navigate(Routes.mood(m.title, m.browseId, m.params)) },
                                    onPlayTrack = { track -> container.playbackController.playTracks(listOf(track), 0) },
                                    onOpenLogin = { navController.navigate(Routes.LOGIN) },
                                    onOpenAccountSwitcher = { showAccountSwitcher = true },
                                    onOpenAiDj = {
                                        if (!djState.active) {
                                            container.playbackController.startAiDj()
                                        }
                                        showAiDjSheet = true
                                    },
                                )
                            }
                            composable(Routes.SEARCH) {
                                SearchScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    currentTrackId = playbackState.currentTrack?.id,
                                    isPlaying = playbackState.isPlaying,
                                    initialQuery = searchPrefill,
                                    onPlayTracks = { list, idx -> container.playbackController.playTracks(list, idx) },
                                    onTrackMore = { t -> actionSheetEditCtx = null; actionSheetTrack = t },
                                    onOpenAlbum = { navController.navigate(Routes.album(it)) },
                                    onOpenArtist = { navController.navigate(Routes.artist(it)) },
                                    onOpenPlaylist = { navController.navigate(Routes.playlist(it)) },
                                    onOpenUserProfile = { navController.navigate(Routes.userProfile(it)) },
                                    onOpenMood = { m -> navController.navigate(Routes.mood(m.title, m.browseId, m.params)) },
                                    onOpenLink = { link -> openParsedLink(link) },
                                )
                            }
                            composable(Routes.LIBRARY) {
                                LibraryScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    onOpenPlaylist = { navController.navigate(Routes.playlist(it)) },
                                    onOpenAlbum = { navController.navigate(Routes.album(it)) },
                                    onOpenArtist = { navController.navigate(Routes.artist(it)) },
                                    onOpenLogin = { navController.navigate(Routes.LOGIN) },
                                    onOpenAccountSwitcher = { showAccountSwitcher = true },
                                    onOpenDownloads = { navController.navigate(Routes.DOWNLOADS) },
                                    onOpenLocalFiles = { navController.navigate(Routes.LOCAL_FILES) },
                                    onOpenPodcasts = { navController.navigate(Routes.PODCASTS) },
                                    onOpenAudiobooks = { navController.navigate(Routes.AUDIOBOOKS) },
                                    onOpenStats = { navController.navigate(Routes.STATS) },
                                    onOpenTogether = { navController.navigate(Routes.TOGETHER) },
                                    onOpenRadioSmart = { navController.navigate(Routes.RADIO_SMART) },
                                )
                            }
                            composable(Routes.STATS) {
                                StatsScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    snackbarHostState = snackbarHostState,
                                    onBack = { navController.popBackStack() },
                                    onPlayTracks = { list, idx -> container.playbackController.playTracks(list, idx) },
                                )
                            }
                            composable(Routes.TOGETHER) {
                                TogetherAndConnectScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    snackbarHostState = snackbarHostState,
                                    onBack = { navController.popBackStack() },
                                    onPlayTracks = { list, idx -> container.playbackController.playTracks(list, idx) },
                                    onSearchRecognized = { q ->
                                        searchPrefill = q
                                        navigateTop(Routes.SEARCH)
                                    },
                                )
                            }
                            composable(Routes.RADIO_SMART) {
                                RadioAndSmartScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    snackbarHostState = snackbarHostState,
                                    onBack = { navController.popBackStack() },
                                    onPlayTracks = { list, idx -> container.playbackController.playTracks(list, idx) },
                                )
                            }
                            composable(Routes.DOWNLOADS) {
                                DownloadsScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    onBack = { navController.popBackStack() },
                                    onPlayTracks = { list, idx -> container.playbackController.playTracks(list, idx) },
                                )
                            }
                            composable(Routes.LOCAL_FILES) {
                                LocalLibraryScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    snackbarHostState = snackbarHostState,
                                    onBack = { navController.popBackStack() },
                                    onPlayLocal = { list, idx -> container.playbackController.playLocalTracks(list, idx) },
                                )
                            }
                            composable(Routes.PODCASTS) {
                                PodcastsScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    snackbarHostState = snackbarHostState,
                                    onBack = { navController.popBackStack() },
                                    onOpenShow = { feedUrl -> navController.navigate(Routes.podcastShow(feedUrl)) },
                                )
                            }
                            composable(
                                route = Routes.PODCAST_SHOW,
                                arguments = listOf(navArgument("feedUrl") { type = NavType.StringType }),
                            ) { entry ->
                                val feedUrl = URLDecoder.decode(entry.arguments?.getString("feedUrl").orEmpty(), "UTF-8")
                                PodcastShowDetailScreen(
                                    feedUrl = feedUrl,
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    snackbarHostState = snackbarHostState,
                                    onBack = { navController.popBackStack() },
                                )
                            }
                            composable(Routes.AUDIOBOOKS) {
                                AudiobooksScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    snackbarHostState = snackbarHostState,
                                    onBack = { navController.popBackStack() },
                                    onOpenShow = { feedUrl -> navController.navigate(Routes.podcastShow(feedUrl)) },
                                )
                            }
                            composable(Routes.SETTINGS) {
                                SettingsScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    snackbarHostState = snackbarHostState,
                                    onOpenLogin = { navController.navigate(Routes.LOGIN) },
                                    onOpenAccountSwitcher = { showAccountSwitcher = true },
                                    onOpenAudioStudio = { navController.navigate(Routes.EQ_STUDIO) },
                                    onOpenThemeStudio = { navController.navigate(Routes.THEME_STUDIO) },
                                )
                            }
                            composable(Routes.THEME_STUDIO) {
                                ThemeStudioScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    snackbarHostState = snackbarHostState,
                                    onBack = { navController.popBackStack() },
                                )
                            }
                            composable(Routes.EQ_STUDIO) {
                                EqStudioScreen(
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    snackbarHostState = snackbarHostState,
                                    onBack = { navController.popBackStack() },
                                    onOpenOutputPicker = { showOutputPicker = true },
                                )
                            }
                            composable(Routes.LOGIN) {
                                SpotifyLoginScreen(
                                    spotifySession = container.spotifySession,
                                    onSuccess = { navController.popBackStack() },
                                    onBack = { navController.popBackStack() },
                                )
                            }
                            composable(
                                route = Routes.PLAYLIST,
                                arguments = listOf(navArgument("uri") { type = NavType.StringType }),
                            ) { entry ->
                                val uri = URLDecoder.decode(entry.arguments?.getString("uri").orEmpty(), "UTF-8")
                                PlaylistDetailScreen(
                                    uri = uri,
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    currentTrackId = playbackState.currentTrack?.id,
                                    isPlaying = playbackState.isPlaying,
                                    onBack = { navController.popBackStack() },
                                    onPlayTracks = { list, idx, shuf -> container.playbackController.playTracks(list, idx, shuf) },
                                    onTrackMore = { t, editCtx ->
                                        actionSheetEditCtx = editCtx
                                        actionSheetTrack = t
                                    },
                                )
                            }
                            composable(
                                route = Routes.ALBUM,
                                arguments = listOf(navArgument("uri") { type = NavType.StringType }),
                            ) { entry ->
                                val uri = URLDecoder.decode(entry.arguments?.getString("uri").orEmpty(), "UTF-8")
                                AlbumDetailScreen(
                                    uri = uri,
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    currentTrackId = playbackState.currentTrack?.id,
                                    isPlaying = playbackState.isPlaying,
                                    onBack = { navController.popBackStack() },
                                    onOpenArtist = { navController.navigate(Routes.artist(it)) },
                                    onPlayTracks = { list, idx, shuf -> container.playbackController.playTracks(list, idx, shuf) },
                                    onTrackMore = { t -> actionSheetEditCtx = null; actionSheetTrack = t },
                                )
                            }
                            composable(
                                route = Routes.ARTIST,
                                arguments = listOf(navArgument("uri") { type = NavType.StringType }),
                            ) { entry ->
                                val uri = URLDecoder.decode(entry.arguments?.getString("uri").orEmpty(), "UTF-8")
                                ArtistDetailScreen(
                                    uri = uri,
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    currentTrackId = playbackState.currentTrack?.id,
                                    isPlaying = playbackState.isPlaying,
                                    onBack = { navController.popBackStack() },
                                    onOpenAlbum = { navController.navigate(Routes.album(it)) },
                                    onOpenArtist = { navController.navigate(Routes.artist(it)) },
                                    onOpenPlaylist = { navController.navigate(Routes.playlist(it)) },
                                    onPlayTracks = { list, idx, shuf -> container.playbackController.playTracks(list, idx, shuf) },
                                    onTrackMore = { t -> actionSheetEditCtx = null; actionSheetTrack = t },
                                )
                            }
                            composable(
                                route = Routes.USER_PROFILE,
                                arguments = listOf(navArgument("username") { type = NavType.StringType }),
                            ) { entry ->
                                val username = URLDecoder.decode(entry.arguments?.getString("username").orEmpty(), "UTF-8")
                                UserProfileScreen(
                                    username = username,
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    onBack = { navController.popBackStack() },
                                    onOpenPlaylist = { navController.navigate(Routes.playlist(it)) },
                                )
                            }
                            composable(
                                route = Routes.MOOD,
                                arguments = listOf(
                                    navArgument("title") { type = NavType.StringType },
                                    navArgument("browseId") { type = NavType.StringType },
                                    navArgument("params") { type = NavType.StringType },
                                ),
                            ) { entry ->
                                val title = URLDecoder.decode(entry.arguments?.getString("title").orEmpty(), "UTF-8")
                                val browseId = URLDecoder.decode(entry.arguments?.getString("browseId").orEmpty(), "UTF-8")
                                val rawParams = URLDecoder.decode(entry.arguments?.getString("params").orEmpty(), "UTF-8")
                                MoodDetailScreen(
                                    title = title,
                                    browseId = browseId,
                                    params = if (rawParams == "_") "" else rawParams,
                                    container = container,
                                    bottomPadding = contentBottomPad,
                                    onBack = { navController.popBackStack() },
                                    onOpenPlaylist = { navController.navigate(Routes.playlist(it)) },
                                    onOpenAlbum = { navController.navigate(Routes.album(it)) },
                                    onOpenArtist = { navController.navigate(Routes.artist(it)) },
                                    onPlayTrack = { track -> container.playbackController.playTracks(listOf(track), 0) },
                                )
                            }
                        }
                    }

                    if (isLandscape && !isLoginScreen) {
                        playbackState.activeFailure?.takeIf { !showNowPlaying }?.let { failure ->
                            PlaybackFailureBanner(
                                failure = failure,
                                onChooseSource = { matchPickerTrack = failure.track },
                                onRetry = { container.playbackController.retryTrack(failure.track) },
                                onOpenDiagnostics = { showDiagnosticsDialog = true },
                                onDismiss = { container.playbackController.dismissActiveFailure() },
                            )
                        }
                        if (playbackState.currentTrack != null) {
                            val curId = playbackState.currentTrack!!.id
                            MiniPlayerBar(
                                state = playbackState,
                                isLiked = curId in likedIds,
                                onOpenNowPlaying = { showNowPlaying = true },
                                onTogglePlay = { container.playbackController.togglePlayPause() },
                                onNext = { container.playbackController.skipNext() },
                                onPrev = { container.playbackController.skipPrevious() },
                                onToggleLike = { scope.launch { container.spotifySession.toggleLike(curId) } },
                                modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
                            )
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = showNowPlaying && playbackState.currentTrack != null,
            enter = slideInVertically { it },
            exit = slideOutVertically { it },
        ) {
            val curId = playbackState.currentTrack?.id.orEmpty()
            NowPlayingScreen(
                state = playbackState,
                container = container,
                isLiked = curId in likedIds,
                canLike = sessionState is SessionState.SignedIn,
                onDismiss = { showNowPlaying = false },
                onTogglePlay = { container.playbackController.togglePlayPause() },
                onSeekTo = { container.playbackController.seekTo(it) },
                onSkipNext = { container.playbackController.skipNext() },
                onSkipPrev = { container.playbackController.skipPrevious() },
                onToggleShuffle = { container.playbackController.toggleShuffle() },
                onCycleRepeat = { container.playbackController.cycleRepeatMode() },
                onToggleLike = { scope.launch { container.spotifySession.toggleLike(curId) } },
                onWrongMatch = { playbackState.currentTrack?.let { matchPickerTrack = it } },
                onMoreTrack = { t -> actionSheetEditCtx = null; actionSheetTrack = t },
                onOpenArtist = { artistUri ->
                    showNowPlaying = false
                    navController.navigate(Routes.artist(artistUri))
                },
                onJumpQueue = { container.playbackController.jumpToIndex(it) },
                onRemoveQueue = { container.playbackController.removeFromQueue(it) },
                onOpenAudioStudio = {
                    showNowPlaying = false
                    navController.navigate(Routes.EQ_STUDIO)
                },
                onOpenOutputPicker = { showOutputPicker = true },
                onRetryTrack = { t -> container.playbackController.retryTrack(t) },
                onPickSourceForTrack = { t -> matchPickerTrack = t },
                onDismissFailure = { container.playbackController.dismissActiveFailure() },
                onOpenDiagnostics = { showDiagnosticsDialog = true },
                djState = djState,
                onOpenAiDj = { showAiDjSheet = true },
                onDjNextVibe = { container.playbackController.steerAiDj(DjSteerAction.NEXT_VIBE) },
                onDjSkipVoice = { container.playbackController.skipDjVoiceIntro() },
                onDjDismissText = { container.playbackController.dismissDjIntroText() },
                onEnterPip = onEnterPip,
                isInPipMode = isInPipMode,
            )
        }
    }
    } // end CompositionLocalProvider(LocalPreviewCallbacks)

    if (showOutputPicker) {
        OutputDevicePickerBottomSheet(
            devices = availableDevices,
            bindings = autoEqBindings,
            onSelect = { dev -> container.deviceMonitor.selectDevice(dev) },
            onOpenSystemSwitcher = { container.deviceMonitor.openSystemOutputSwitcher(context) },
            onDismiss = { showOutputPicker = false },
        )
    }

    if (showAccountSwitcher) {
        AccountSwitcherBottomSheet(
            spotifySession = container.spotifySession,
            onAddAccount = { navController.navigate(Routes.LOGIN) },
            onDismiss = { showAccountSwitcher = false },
        )
    }

    actionSheetTrack?.let { t ->
        val editCtx = actionSheetEditCtx
        TrackActionsBottomSheet(
            track = t,
            isLiked = t.id in likedIds,
            canLike = sessionState is SessionState.SignedIn,
            onDismiss = { actionSheetTrack = null; actionSheetEditCtx = null },
            onPlayNext = { container.playbackController.playNext(t) },
            onAddToQueue = { container.playbackController.addToQueue(t) },
            onToggleLike = { scope.launch { container.spotifySession.toggleLike(t.id) } },
            onAddToPlaylist = if (sessionState is SessionState.SignedIn && t.id.startsWith("spotify:track:")) {
                { addToPlaylistTrack = t }
            } else null,
            onRemoveFromPlaylist = editCtx?.onRemove,
            onMoveUp = editCtx?.takeIf { it.canMoveUp }?.onMoveUp,
            onMoveDown = editCtx?.takeIf { it.canMoveDown }?.onMoveDown,
            onGoToAlbum = t.album.id.takeIf { it.isNotEmpty() }?.let { albumId ->
                {
                    showNowPlaying = false
                    navController.navigate(Routes.album(albumId))
                }
            },
            onGoToArtist = t.artists.firstOrNull()?.id?.takeIf { it.isNotEmpty() }?.let { artistId ->
                {
                    showNowPlaying = false
                    navController.navigate(Routes.artist(artistId))
                }
            },
            onWrongMatch = { matchPickerTrack = t },
            onPreview = { container.playbackController.startPreviewTrack(t) },
            onDownload = {
                container.downloadManager.enqueue(t)
                scope.launch { snackbarHostState.showSnackbar("Queued download: ${t.name}") }
            },
            onStartRadio = { container.playbackController.startTrackRadio(t) },
            failureInfo = playbackState.failedTracks[t.id]
                ?: playbackState.activeFailure?.takeIf { it.track.id == t.id },
        )
    }

    addToPlaylistTrack?.let { t ->
        AddToPlaylistBottomSheet(
            track = t,
            playlists = editablePlaylists,
            onPickPlaylist = { pl ->
                scope.launch {
                    if (container.spotifySession.addTracksToPlaylist(pl.id, listOf(t.id))) {
                        snackbarHostState.showSnackbar(SafeFormat.format(addedToPlFmt, pl.name))
                    }
                }
            },
            onCreateNew = { createPlaylistForTrack = t },
            onDismiss = { addToPlaylistTrack = null },
        )
    }

    createPlaylistForTrack?.let { t ->
        PlaylistEditorDialog(
            title = stringResource(R.string.create_playlist),
            allowCoverEdit = false,
            onConfirm = { name, desc, _, _ ->
                createPlaylistForTrack = null
                scope.launch {
                    container.spotifySession.createPlaylist(name, desc, listOf(t.id))
                        .onSuccess {
                            snackbarHostState.showSnackbar(SafeFormat.format(addedToPlFmt, name))
                        }
                }
            },
            onDismiss = { createPlaylistForTrack = null },
        )
    }

    matchPickerTrack?.let { t ->
        MatchPickerBottomSheet(
            track = t,
            currentVideoId = container.matchService.cachedMatch(t.id)?.videoId
                ?: playbackState.currentMatch?.takeIf { playbackState.currentTrack?.id == t.id }?.videoId,
            matchService = container.matchService,
            onPick = { picked ->
                container.playbackController.applyPinnedMatch(t, picked, playImmediately = true)
            },
            onDismiss = { matchPickerTrack = null },
            failureInfo = playbackState.failedTracks[t.id]
                ?: playbackState.activeFailure?.takeIf { it.track.id == t.id },
        )
    }

    if (showDiagnosticsDialog) {
        PlaybackDiagnosticsDialog(
            entries = diagnosticEntries,
            onCopyReport = {
                val report = container.playbackController.diagnosticLog.formatReport()
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("ShadeTube Playback Diagnostics", report))
                showDiagnosticsDialog = false
                scope.launch { snackbarHostState.showSnackbar(diagCopiedMsg) }
            },
            onClear = { container.playbackController.diagnosticLog.clear() },
            onDismiss = { showDiagnosticsDialog = false },
        )
    }

    if (showAiDjSheet) {
        AiDjLiveSheet(
            djState = djState,
            soundCloudEnabled = appSettings.soundCloudEnabled,
            onStartOrSteer = { action, prompt, mode ->
                container.playbackController.steerAiDj(
                    action = action,
                    customPrompt = prompt,
                    sourceModeOverride = mode,
                )
            },
            onSetCommentaryMode = { mode ->
                scope.launch { container.settings.setAiDjCommentaryMode(mode) }
            },
            onSkipVoice = { container.playbackController.skipDjVoiceIntro() },
            onSavePlaylist = {
                scope.launch {
                    container.playbackController.saveAiDjSetAsPlaylist()
                        .onSuccess { summary ->
                            snackbarHostState.showSnackbar(SafeFormat.format(djSavedFmt, summary))
                        }
                        .onFailure { err ->
                            snackbarHostState.showSnackbar(err.message ?: "Failed to save DJ set")
                        }
                }
            },
            onStopDj = { container.playbackController.stopAiDj() },
            onVoiceUnavailable = {
                scope.launch { snackbarHostState.showSnackbar(djVoiceUnavailMsg) }
            },
            onDismiss = { showAiDjSheet = false },
        )
    }
}
