package app.shadetube.android

import android.app.Application
import android.content.Context
import app.shadetube.android.audio.AudioDspHub
import app.shadetube.android.audio.AutoEqRepository
import app.shadetube.android.catalog.CatalogRepository
import app.shadetube.android.catalog.MetadataContextRepository
import app.shadetube.android.core.AppUpdater
import app.shadetube.android.core.HomeLayoutStore
import app.shadetube.android.core.HttpClient
import app.shadetube.android.core.I18nManager
import app.shadetube.android.core.LocaleSafety
import app.shadetube.android.core.ProxyConfig
import app.shadetube.android.core.SecureStore
import app.shadetube.android.core.SettingsRepository
import app.shadetube.android.ui.theme.ThemeStudioStore
import app.shadetube.android.db.ShadeTubeDatabase
import app.shadetube.android.lyrics.LyricsRepository
import app.shadetube.android.musicbrainz.MusicBrainzClient
import app.shadetube.android.offline.AudiobookRepository
import app.shadetube.android.offline.DownloadManager
import app.shadetube.android.offline.LocalLibraryScanner
import app.shadetube.android.offline.OfflineSyncManager
import app.shadetube.android.offline.PodcastRepository
import app.shadetube.android.recognize.ShazamRecognizer
import app.shadetube.android.smart.AiDjEngine
import app.shadetube.android.smart.AiDjVoiceHost
import app.shadetube.android.smart.ContentFilterManager
import app.shadetube.android.smart.QueueManager
import app.shadetube.android.smart.RadioAndStationsRepository
import app.shadetube.android.smart.RadioEngine
import app.shadetube.android.sources.LocalFilesMusicSource
import app.shadetube.android.sources.MusicSourceRegistry
import app.shadetube.android.sources.RegularYouTubeSource
import app.shadetube.android.sources.SoundCloudMusicSource
import app.shadetube.android.sources.SpotifyMusicSource
import app.shadetube.android.sources.YtMusicSource
import app.shadetube.android.social.CastEngine
import app.shadetube.android.social.ListenTogetherManager
import app.shadetube.android.social.ScrobbleAndDiscordManager
import app.shadetube.android.social.WebRemoteServer
import app.shadetube.android.stats.ListeningStatsRepository
import app.shadetube.android.playback.AudioCacheManager
import app.shadetube.android.playback.AudioDeviceMonitor
import app.shadetube.android.playback.PlaybackController
import app.shadetube.android.playback.PlaybackServiceBridge
import app.shadetube.android.playback.PreviewPlayer
import app.shadetube.android.playback.TrackRegistry
import app.shadetube.android.spotify.HashRegistry
import app.shadetube.android.spotify.SpotifyApi
import app.shadetube.android.spotify.SpotifyAuth
import app.shadetube.android.spotify.SpotifySession
import app.shadetube.android.video.VideoModeEngine
import app.shadetube.android.youtube.InnerTubeClient
import app.shadetube.android.youtube.MatchService
import app.shadetube.android.youtube.SponsorBlockClient
import app.shadetube.android.youtube.YouTubeWebClient
import app.shadetube.android.ytmusic.YtMusicClient
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AppContainer(context: Context) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database = ShadeTubeDatabase.getInstance(context)
    val secureStore = SecureStore(context)
    val settings = SettingsRepository(context)
    val http = HttpClient(buildProxyConfig())

    val audioCache = AudioCacheManager(context, settings.settings.value.audioCacheLimitMb)
    val audioDspHub = AudioDspHub()
    val autoEq = AutoEqRepository(context, http)
    val deviceMonitor = AudioDeviceMonitor(context)
    val serviceBridge = PlaybackServiceBridge()

    val hashRegistry = HashRegistry(context, http)
    val spotifyAuth = SpotifyAuth(http)
    val spotifyApi = SpotifyApi(http, hashRegistry)
    val spotifySession = SpotifySession(spotifyAuth, spotifyApi, secureStore, database.accountDao())

    val innerTube = InnerTubeClient(http)
    val matchService = MatchService(context, http, innerTube, settings, secureStore)
    val ytMusic = YtMusicClient(innerTube)
    val youtubeWeb = YouTubeWebClient(innerTube)
    val musicBrainz = MusicBrainzClient(http)
    val sourceRegistry = MusicSourceRegistry(settings).apply {
        register(SpotifyMusicSource(spotifySession))
        register(YtMusicSource(ytMusic, matchService.matcher))
        register(RegularYouTubeSource(youtubeWeb, innerTube, matchService.matcher))
        register(SoundCloudMusicSource(matchService.soundCloud, matchService.matcher))
        register(LocalFilesMusicSource(database.localTrackDao()))
    }
    val catalog = CatalogRepository(
        settingsRepository = settings,
        spotifySession = spotifySession,
        ytMusic = ytMusic,
        innerTube = innerTube,
        youtubeWeb = youtubeWeb,
        musicBrainz = musicBrainz,
        soundCloud = matchService.soundCloud,
        registry = sourceRegistry,
    )

    val lyrics = LyricsRepository(context, http)
    val videoMode = VideoModeEngine(innerTube)
    val metadataContext = MetadataContextRepository(http, spotifySession, musicBrainz)
    val sponsorBlock = SponsorBlockClient(http)
    val previewPlayer = PreviewPlayer(context, http, matchService, sponsorBlock)

    val downloadManager = DownloadManager(
        context = context,
        http = http,
        settingsRepo = settings,
        matchService = matchService,
        audioCache = audioCache,
        sponsorBlock = sponsorBlock,
        lyricsRepo = lyrics,
        downloadDao = database.downloadDao(),
    )
    val offlineSync = OfflineSyncManager(
        context = context,
        syncRuleDao = database.syncRuleDao(),
        downloadDao = database.downloadDao(),
        downloadManager = downloadManager,
        catalog = catalog,
        spotifySession = spotifySession,
    )
    val localLibrary = LocalLibraryScanner(context, database.localTrackDao())
    val podcastRepo = PodcastRepository(context, http, database.podcastDao())
    val audiobookRepo = AudiobookRepository(http, database.podcastDao())

    // Phase 5: Smart Queues, Radio, Rules, Filters, Stats/WorldMap, Social, Cast, Web Remote & Shazam
    val queueManager = QueueManager(database.namedQueueDao(), catalog)
    val radioRepo = RadioAndStationsRepository(context, http, catalog)
    val contentFilters = ContentFilterManager(context, http, database.filterDao(), database.ruleListDao())
    val radioEngine = RadioEngine(catalog, spotifySession, contentFilters)
    val statsRepo = ListeningStatsRepository(context, http, database.listeningPlayDao())
    val aiDj = AiDjEngine(
        catalog = catalog,
        radioEngine = radioEngine,
        statsRepo = statsRepo,
        contentFilters = contentFilters,
        bpmKeyDao = database.bpmKeyDao(),
        http = http,
        secureStore = secureStore,
    )
    val aiDjVoiceHost = AiDjVoiceHost(context, serviceBridge)
    val scrobbler = ScrobbleAndDiscordManager(http, secureStore)
    val listenTogether = ListenTogetherManager(http)
    val castEngine = CastEngine(http)
    val shazam = ShazamRecognizer(http)

    val trackRegistry = TrackRegistry()
    val playbackController = PlaybackController(
        context = context,
        settingsRepo = settings,
        trackRegistry = trackRegistry,
        matchService = matchService,
        audioCache = audioCache,
        sponsorBlock = sponsorBlock,
        audioDspHub = audioDspHub,
        autoEq = autoEq,
        deviceMonitor = deviceMonitor,
        serviceBridge = serviceBridge,
        previewPlayer = previewPlayer,
        catalog = catalog,
        podcastRepo = podcastRepo,
        statsRepo = statsRepo,
        scrobbler = scrobbler,
        listenTogether = listenTogether,
        contentFilters = contentFilters,
        queueManager = queueManager,
        radioEngine = radioEngine,
        aiDj = aiDj,
        djVoiceHost = aiDjVoiceHost,
        spotifySession = spotifySession,
    )
    val webRemote = WebRemoteServer(context, playbackController)

    // Phase 6: Theme Studio, Home Layout, 11-Language Localization & GitHub Releases Updater
    val themeStudio = ThemeStudioStore(context)
    val homeLayout = HomeLayoutStore(context)
    val i18n = I18nManager(context)
    val updater = AppUpdater(context, http, settings)

    init {
        matchService.bindSourceRegistry(sourceRegistry)
        lyrics.spotifyTokenProvider = { spotifySession.api.currentAccessToken().takeIf { it.isNotEmpty() } }
        lyrics.localFilePathProvider = { trackId -> downloadManager.getCompletedFile(trackId) }
        runCatching {
            val initialLang = settings.settings.value.appLanguage
            java.util.Locale.setDefault(LocaleSafety.resolveTargetLocale(initialLang))
            i18n.setLanguage(initialLang)
        }
        appScope.launch { queueManager.loadAll() }
        appScope.launch { contentFilters.refreshAiBlocklistIfStale() }
        appScope.launch { updater.checkIfDue() }
        appScope.launch {
            settings.settings.collect { s ->
                http.applyProxy(buildProxyConfig())
                runCatching { i18n.setLanguage(s.appLanguage) }
                queueManager.setEndlessRadio(s.autoplayEnabled)
            }
        }
    }

    fun getProxyPassword(): String = secureStore.getSecret(KEY_PROXY_PASSWORD).orEmpty()

    fun saveProxyPassword(password: String) {
        if (password.isEmpty()) {
            secureStore.removeSecret(KEY_PROXY_PASSWORD)
        } else {
            secureStore.putSecret(KEY_PROXY_PASSWORD, password)
        }
        http.applyProxy(buildProxyConfig())
    }

    fun buildProxyConfig(): ProxyConfig {
        val s = settings.settings.value
        return ProxyConfig(
            mode = s.proxyMode,
            host = s.proxyHost,
            port = s.proxyPort,
            username = s.proxyUsername,
            password = secureStore.getSecret(KEY_PROXY_PASSWORD).orEmpty(),
            bypassLocal = s.proxyBypassLocal,
        )
    }

    companion object {
        private const val KEY_PROXY_PASSWORD = "proxy_password"
    }
}

class ShadeTubeApp : Application(), SingletonImageLoader.Factory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.spotifySession.restoreSessionAsync()
    }

    override fun newImageLoader(context: Context): ImageLoader {
        return ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { container.http.callFactory }))
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("image_cache"))
                    .maxSizeBytes(150L * 1024L * 1024L)
                    .build()
            }
            .build()
    }
}
