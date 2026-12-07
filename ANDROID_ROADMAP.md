# ShadeTube Android — Architectural Plan & Roadmap (v0.16.0 Port)

Target device: **Samsung Galaxy S25 Ultra** (Android 15+, One UI 7+, Snapdragon 8 Elite, `arm64-v8a`, 6.9" QHD+ 120 Hz AMOLED).  
Upstream reference audited: `ShadeTube` tag `v0.16.0` (`https://github.com/shadesofdeath/ShadeTube`).  
Android project package: `app.shadetube.android` (`minSdk 29`, `targetSdk 35`, `compileSdk 37.2`, `arm64-v8a` release).

---

## 1. Codebase Audit Summary (Upstream v0.16.0 vs Current Android Baseline)

### 1.1 Upstream Desktop Architecture Audited
| Subsystem | Upstream Implementation | Key Protocols, Formats & Algorithms |
|---|---|---|
| **Spotify & Multi-Account** | `src/spotify/{Auth,Totp,HashRegistry,SpotifyApi,PlaylistTree,Accounts,Session,Concerts,Enhance,Social}.cpp` | TOTP (`nuances.json` gist + fallback v61, `/api/server-time`, `/api/token`), Pathfinder GraphQL (`api-partner.spotify.com/pathfinder/v2/query`, 27 self-healing persisted hashes), `spclient.wg.spotify.com/playlist/v2` proto4 JSON (rootlist folders `start-group`/`end-group`, create/rename/delete/cover JPEG upload `image-upload.spotify.com/v4/playlist`), isolated per-account folders (`accounts/<8-hex>/`) + DPAPI `spotify.dat`. |
| **YouTube Music & Audio Fallback** | `src/ytmusic/*`, `src/youtube/{MatchService,AltSource,SoundCloud,OfficialVideo,VideoStreams}.cpp` | Anonymous `WEB_REMIX` InnerTube (`search`, `browse`, `next`, country charts, moods), `TrackMatcher` scoring + midpoint 1 KB probe, Piped (`/streams/`, `/search`) & Invidious (`/api/v1/videos/?local=true`, `/api/v1/search`) with 16-byte Range + magic-byte container sniff + persisted instance health (`altsource-health.json`), SoundCloud (`client_id` JS scrape + `api-v2.soundcloud.com`, `±3 s` duration & score `>=70`). |
| **Proxy & Network Privacy** | `src/core/{Proxy,ProxyProtocol,Http}*.cpp` | Fail-closed HTTP CONNECT / SOCKS5h (remote DNS, RFC 1928/1929 auth), zero-DNS local-host bypass, live `generation` cutover, SSRF-safe `getLimited` (`publicUrl`), connectivity tester (`www.youtube.com:443` + `/generate_204`), zero telemetry. |
| **Audio Engine & DSP** | `src/audio/{AudioEngine,Equalizer,ParametricEq,Crossfeed,Limiter,TimeStretch,AutoMix,SpeechDsp,ReplayGain,Tempo,Key,KeyNotation,Spectrum,VisualAnalysis}.cpp` | Exact DSP chain: `TimeStretch` (WSOLA 90→40 ms + ±1 ms AutoMix beat anchoring) → `SilenceTrimmer` (-42 dBFS, 150 ms head/tail) → `Crossfade/AutoMix` (LR4 160 Hz bass swap, 4/8/16 bars, ±8% tempo match) → `VoiceBoost` (HPF 70 Hz, -2.5 dB @ 300 Hz, +3.5 dB @ 2.8 kHz, 3:1 RMS comp +7 dB) → 10-band RBJ peaking EQ (1/12-oct auto-headroom) → 20-band AutoEq `ParametricEq` (1/48-oct auto-headroom, `jaakkopasanen/AutoEq` on-demand index + Equalizer APO parser, per-device profiles) → `Spectrum` pre-vol tap → `perceptualGain(v^3)` + loudness norm (`-19/-14/-11` LUFS, YouTube `loudnessDb` / ID3 / FLAC / MP4 / Opus `R128_TRACK_GAIN`) + 20 s hold preview ducking → Bauer `Crossfeed` (Light/Medium/Strong) → 5 ms look-ahead `Limiter` (-0.3 dBFS). |
| **BPM, Key, Energy & SmartOrder** | `src/audio/{Tempo,Key,KeyNotation}.cpp`, `src/app/{Bpm,BpmStore,SmartOrder,SmartReorder}.cpp` | 11025 Hz mono: Tempo (512-pt Hann flux + comb ACF + octave disambig, 50–210 BPM), Key (8192-pt HPCP chroma + Temperley & Faraldo EDMA profiles + bass tonic bonus → Camelot `1A..12B`), Energy (RMS + centroid + log flux), `SmartOrder` (`0.55*harmonic + 0.45*bpm + 0.9*energyArc`, greedy + 2-opt window 12, patience-sorting LIS playlist moves). |
| **Downloads, Cache, Local, Tags, Podcasts, Audiobooks** | `src/app/{Downloads,DownloadSync,SyncRules,LocalLibrary,TagEditor,Podcasts*,Audiobooks}.cpp`, `src/player/AudioCache.cpp`, `src/audio/TagWriter.cpp` | `Artist/Album/Title`, MP3/M4A with SponsorBlock 8 ms cosine splice cuts + ID3v2.3 tags/covers/lyrics, smart LRU `AudioCache` (FNV-1a sampled hash, 1 GiB free-space guard), rule-based offline auto-sync, binary `TagWriter` (MP3 ID3v2.3/2.4, FLAC, MP4/M4A with payload SHA-256 verification), Apple Podcasts + RSS 2.0 + Spotify Show matcher + Pod2.0/ID3 `CHAP`/MP4 `chpl` chapters + WebVTT/SRT/JSON/HTML transcripts, LibriVox (`archive.org` + `librivox.org` API). |
| **Lyrics, Video, Visualizer & Metadata** | `src/lyrics/*`, `src/video/*`, `src/app/{Lyrics*,ShareCard,Visualizer,SongInfo,Credits,ArtistEvents*,NewReleases}.cpp` | 6 online providers (`betterlyrics`, `apple`/Paxsenix TTML, `lrclib` + SHA-256 PoW publish, `spotify` color-lyrics, `kugou` KRC XOR+zlib, `netease` YRC) + local `.lrc`/`SYLT`/`USLT`; word/syllable sync, duets (`Voice::One/Two/Both`), backing vocals (`x-bg`), Korean/Japanese/Cyrillic romanization, Google Translate fallback, Genius lyric search & song relationships, tap synchronizer, 1080p/1920p PNG share cards; Official Video OMV discovery + `AudioAlign` (12 kHz 5-band FFT + Viterbi + piecewise linear `TimeMap`) + master-clock `SyncScheduler`; 4-mode Visualizer (Bars/Ring/Wave/Aurora, 96 warped-log bands + BeatDetector + 320-pt oscilloscope); Credits (Spotify Pathfinder + MusicBrainz), Concerts & Pre-Releases. |
| **Queues, Rules, Stats, P2P, Cast, Remote, Recognition, Sync** | `src/player/Queues.cpp`, `src/app/{SmartShuffle,Radio,Stations,StationMix,InternetRadio,RuleLists,Blacklist,ContentFilter,Snooze,Genres,ListenStats,YearReview,ArtistCountries,HistoryImport,ScrobbleImport,SmartLists,Daylist,Jam*,Blend*,Cast*,Remote*,Scrobbler,YtmHistory,YtmSync,DiscordRpc,PlaylistIO,ServiceImport}.cpp`, `src/recognize/*` | 10 named queues, Smart Shuffle/Enhance (Spotify Lens + fallback), Radio Builder (ListenBrainz troi/public), `radio-browser.info`, 20-field/22-op 2-level Rule Lists, Blacklist + ~11k community AI-artist filter (`CennoxX`/`gounetmusic`) + 30d Snooze + Genre tags/MB, Listening history & Wrapped + 7×24 Heatmap + Equal Earth `world.bin` map + Spotify/Last.fm/LB import + Local Made For You & Daylist, Listen Together (**MQTT 3.1.1 over WSS** + **AES-256-GCM** + **ECDH P-256** invite rotation + NTP clock sync), serverless Blend, Cast (SSDP/mDNS + **CASTV2** protobuf over TLS + UPnP/DLNA/Sonos + LAN HTTP media server), Wi-Fi Web Remote (**HTTP/1.1 + SSE** + QR `#p=` pairing + bundled `assets/remote/*`), Shazam `0xcafe2580` keyless recognition, M3U/CSV/XSPF/JSON + YTM/Deezer/Apple/TIDAL import, Last.fm / ListenBrainz / YTM History / YTM Sync / Discord. |
| **Themes, Home, i18n, Updates** | `src/gfx/Theme*.cpp`, `src/app/{ThemeStudio,HomeLayout,Updater}.cpp`, `assets/{i18n,themes,tokens,maps,remote}/*` | 8 presets (`dark`, `amoled`, `nord`, `sepia`, `graphite`, `light`, `pastel`, `snow`) + `shadetube-theme/1` JSON studio + WCAG contrast gate + 4096-bin dynamic cover accent & 5-color Lissajous gradient + corner styles + UI scale 80–150% + compact rows; Home shelf reorder/hide + 48 pins; 11 languages (`tr`, `en`, `ru`, `uk`, `de`, `es`, `fr`, `pt`, `id`, `ja`, `ko`); GitHub Releases checker & APK installer. |

### 1.2 Existing Android Baseline (`ShadeTube-Android`, 33 Kotlin files)
Already built, tested (12/12 unit tests), and compiling cleanly (`arm64-v8a`, `minSdk 29`, `targetSdk 35`):
- **Core**: `HttpClient` (OkHttp 5.5.1), `SecureStore` (Android Keystore AES-256-GCM), `SettingsRepository` (DataStore).
- **Spotify**: `Totp`, `SpotifyAuth` (including strict `extractCookie`), `HashRegistry` (29 hashes + web-player JS/chunk self-healing + community fallback), `SpotifyApi` (home, library playlists/albums/artists, savedTracks, playlistTracks, album, artistPage, search, likes/saves), `SpotifySession` (single account), `SpotifyLoginScreen` (WebView + manual `sp_dc` with Android 15 rendering fixes).
- **YouTube / YTM**: `InnerTubeClient` (`VISIONOS` → `ANDROID` fallback + `WEB_REMIX`), `TrackMatcher`, `MatchService` (match cache + pins + stream cache), `SponsorBlockClient`, `YtMusicClient`, `YtMusicParser`, `CatalogRepository`.
- **Playback & Lyrics**: `ShadeTubePlaybackService` (`MediaSessionService`), `PlaybackController` (single ExoPlayer, queue, shuffle, repeat, SponsorBlock skip), `AudioCacheManager` (Media3 `SimpleCache`), `LrcParser`, `LyricsRepository` (LRCLIB only).
- **UI**: `ShadeTubeTheme` (AMOLED/Dark/Light/System + Material You + `BricolageGrotesque`/`JetBrainsMono`), `CoverAccentExtractor`, `HomeScreen`, `SearchScreen`, `LibraryScreen`, `DetailScreens`, `NowPlayingScreen` (portrait + 2-pane landscape), `SettingsScreen`, `MainActivity` (Edge-to-Edge, 120 Hz `preferredDisplayModeId`, `NavigationBar`/`NavigationRail`).

---

## 2. Windows → Android (Galaxy S25 Ultra) Architectural Mapping

| Desktop Component | Android / Galaxy S25 Ultra Native Design |
|---|---|
| **DPAPI / libsecret** | `SecureStore` backed by **Android Keystore (`AES/GCM/NoPadding`, 256-bit)** per account/integration (`accounts/<id>/sp_dc`, `proxy_pass`, `scrobble_secrets`, `ytm_cookies`, `jam_host`, `blends`). Zero telemetry, `android:allowBackup="false"`. |
| **WinHTTP + Loopback Bridge** | `ProxyAwareHttpClient` over OkHttp 5.5.1: custom `ProxySelector` + `SocketFactory` supporting **HTTP CONNECT** (with `Proxy-Authorization: Basic`) and **SOCKS5h** (RFC 1928/1929 with remote domain resolution `ATYP=3`, zero local DNS leaks), `isLocalName` bypass, **fail-closed** sentinel socket when misconfigured, live `generation` atomic hot-swap cutting active pools, and `ProxyTester` (`www.youtube.com:443` + `/generate_204`). All Coil/Media3/OkHttp traffic shares this client. |
| **WASAPI Shared/Exclusive + C++ DSP** | **AndroidX Media3 (`ExoPlayer` + `MediaLibraryService`)** with custom pure-Kotlin float32/double64 **`ShadeTubeAudioProcessorChain`** running directly on ExoPlayer's audio thread (Android 15 `AudioTrack` / AAudio fast-path on Snapdragon 8 Elite, automatic USB-C DAC hi-res & Bluetooth LDAC/SSC routing). **Environment note:** NDK/CMake are not installed in the local SDK; pure Kotlin float32/double64 biquad/WSOLA/LR4/FFT achieves identical mathematical precision to C++ with zero JNI overhead and instant Gradle builds. Optional NDK/Oboe native sink remains cleanly isolated behind the `AudioEngineBackend` interface if NDK is added later. |
| **Audio Format / Device Badge** | Reads live `ExoPlayer.audioFormat` (codec: Opus/AAC/FLAC/MP3/ALAC, bitrate, sample rate, channel count) + `AudioManager.getDevices(GET_DEVICES_OUTPUTS)` & `MediaRouter` (`BluetoothCodecStatus` / USB DAC / Speaker) for per-device AutoEq switching and Now Playing audio badge. |
| **System Tray, Media Keys, Lockscreen, Mini-Player** | Media3 `MediaLibraryService` (with browseable root tree for Android Auto / One UI Media Output), Foreground Service (`mediaPlayback`), One UI 7 media notification + lockscreen controls + Bluetooth AVRCP + Jetpack Glance / `AppWidgetProvider` home-screen widget. |
| **Explorer Drag, Hotkeys, Ctrl+K** | Mobile-first gestures: swipe-to-queue/like, drag-handle reordering in queues/playlists/home, **350 ms long-press for 20-second hold preview** (dual-deck ducking), bottom `NavigationBar` (portrait) / `NavigationRail` (landscape), quick Command/Search bottom sheet, **Storage Access Framework (SAF)** (`ACTION_OPEN_DOCUMENT_TREE` + `takePersistableUriPermission`) for local music folders. |
| **Always-on-Top Video** | Android **Picture-in-Picture (PiP)** (`enterPictureInPictureMode` with 16:9 `PictureInPictureParams` + Play/Pause/Next `RemoteAction`s) + inline video texture inside `NowPlayingScreen`, synchronized to ExoPlayer's master audio clock via `AudioAlign` `TimeMap`. |
| **MP3 320 kbps / M4A Downloads** | M4A/Opus original stream download + SponsorBlock-cut re-mux via `MediaExtractor`/`MediaMuxer` + binary `TagWriter` (MP4/FLAC/MP3). For 320 kbps MP3 export without NDK, use pure-JVM LAME-compatible encoder (or M4A/AAC hardware `MediaCodec` + pure-Kotlin MP3 encoder module) with SponsorBlock 8 ms cosine splice cuts and ID3v2.3 tags (`TIT2`/`TPE1`/`TALB`/`TYER`/`TKEY`/`APIC`/`USLT`/`SYLT`/ReplayGain). |
| **Database & Persistence** | **Room (SQLite)** (`ShadeTubeDatabase`) for fast indexed queries over listening plays, tracks, BPM/Key/Energy cache, local files index, downloads, sync rules, podcasts/episodes, and rule-list evaluation — plus upstream-compatible atomic JSON/ZIP import & export. |
| **Shazam Internal Audio Capture** | Android 10+ (API 29+) **`AudioPlaybackCaptureConfiguration`** via `MediaProjection` foreground service (`mediaProjection` type) for internal app/system audio capture + `AudioRecord` microphone mode, resampled to 16 kHz mono float → exact upstream `0xcafe2580` Shazam signature binary. |
| **Discord Rich Presence** | **Platform note:** Android sandboxes apps and has no local `\\.\pipe\discord-ipc-0` socket. Implemented as an optional **Discord Gateway WebSocket RPC** module (strictly opt-in, disabled by default, zero telemetry) using `wss://gateway.discord.gg/?v=10&encoding=json` `op:3` presence updates with `type: 2` (Listening), clearly labeled as an Android Gateway bridge. |
| **Galaxy S25 Ultra Display** | Full Android 15 Edge-to-Edge (`enableEdgeToEdge`), `WindowInsets` for punch-hole camera & One UI gesture bar / 3-button nav bar, 120 Hz `preferredDisplayModeId`, pure `#000000` AMOLED preset, 80–150% UI scaling via `CompositionLocalProvider(LocalDensity)`. |

---

## 3. Target Module & Package Architecture

```
app/src/main/java/app/shadetube/android/
├── core/               # ProxyConfig, ProxySocketFactory, HttpClient, SecureStore, SafeFile, SettingsRepository, I18n, LinkParser
├── db/                 # Room ShadeTubeDatabase, DAOs & Entities (plays, tracks, bpm, local_files, downloads, sync_rules, podcasts, episodes, queues, rule_lists, accounts)
├── model/              # Shared domain models (Track, Album, Artist, Playlist, PlaylistFolder, Podcast, Audiobook, Credits, SongFacts, Concert, PreRelease, Station, RuleList)
├── spotify/            # Totp, SpotifyAuth, HashRegistry, SpotifyApi (full CRUD + concerts + credits + enhance + profiles), PlaylistTree, AccountManager, SpotifySession
├── ytmusic/            # YtMusicClient (browse, charts, moods, radio, continuations), YtMusicParser, YtmAuth, YtmHistory, YtmSync
├── youtube/            # InnerTubeClient, TrackMatcher, MatchService, AltSourceClient (Piped/Invidious + health + 16B probe), SoundCloudClient, OfficialVideoFinder, VideoStreamPicker, SponsorBlockClient
├── musicbrainz/        # MusicBrainzClient (credits, relations, genres, countries, upcoming releases, similar artists), ListenBrainzRadioClient
├── audio/              # ShadeTubeAudioProcessorChain, GraphicEqProcessor (10-band), ParametricEqProcessor (20-band), AutoEqRepository, CrossfeedProcessor, LoudnessNormalizer, ReplayGainReader, PeakLimiterProcessor, WsolaTimeStretchProcessor, SpeechDspProcessor (SilenceTrimmer + VoiceBoost), AutoMixAnalyzer, AutoMixCrossover, DualDeckController, PreviewPlayer, AudioFocusManager, SpectrumTap, VizAnalyzer, TempoDetector, KeyDetector, CamelotNotation, EnergyAnalyzer, SmartOrderOptimizer
├── playback/           # ShadeTubePlaybackService (MediaLibraryService), PlaybackController, QueueManager (10 queues), AudioCacheManager, TrackRegistry, AudioDeviceMonitor
├── offline/            # DownloadManager (MP3/M4A + SponsorBlock cut), OfflineSyncManager, LocalLibraryScanner (SAF), TagWriter (MP3/FLAC/MP4), PodcastRepository (Apple + RSS + Spotify bridge + Chapters + Transcripts), AudiobookRepository (LibriVox + Archive.org)
├── lyrics/             # LyricsRepository (6 providers + local .lrc/SYLT/USLT), TtmlParser, KrcParser, YrcParser, LrcParser, Romanizer (KR/JP/Cyrillic), LyricsTranslator, LyricSearchClient (Genius), LyricsSyncEditor, LrclibPublisher (SHA-256 PoW), ShareCardRenderer
├── video/              # SoundtrackDecoder, AudioAligner (Viterbi + piecewise linear TimeMap), VideoSyncController, PipHelper
├── metadata/           # SongFactsRepository (Genius + MB), CreditsRepository, ArtistEventsRepository (Concerts + Pre-Releases + New Releases)
├── smart/              # SmartShuffleEngine, RadioEngine, StationMixEngine, InternetRadioClient (radio-browser.info), RuleListEvaluator, BlacklistStore, ContentFilterStore (AI artists + Explicit), SnoozeStore, GenreRepository
├── stats/              # ListenStatsRepository, YearReviewGenerator (Wrapped), HeatmapCalculator, ArtistCountriesRepository, WorldMapRenderer, HistoryImporter (Spotify ZIP/JSON, Last.fm, ListenBrainz), LocalMadeForYouGenerator (Mixes + Daylist)
├── social/             # JamCrypto (AES-256-GCM + ECDH P-256), JamMqttClient (MQTT 3.1.1 over OkHttp WS), JamProtocol, JamSync, ListenTogetherManager, BlendManager
├── cast/               # CastDiscovery (SSDP + mDNS), CastV2Client (TLS + protobuf), UpnpDlnaClient (SOAP + Sonos), LanMediaServer, CastManager
├── remote/             # WebRemoteServer (HTTP/1.1 + SSE), RemoteAuth (QR pairing + Bearer), QrCodeGenerator
├── recognize/          # AudioCaptureEngine (Mic + AudioPlaybackCapture), ShazamSignatureGenerator, ShazamClient, RecognitionSession
├── transfer/           # PlaylistIO (M3U/M3U8, CSV dialects, XSPF, JSON), ServiceImporter (YTM, Deezer, Apple Music, TIDAL)
├── scrobble/           # ScrobbleManager, LastFmClient, ListenBrainzClient, DiscordGatewayClient
├── update/             # GitHubUpdater (Releases API + SHA-256 + APK FileProvider installer)
└── ui/
    ├── theme/          # ThemeSpec, ThemePresets (8), ThemeStudioStore, CoverAccentExtractor, CoverGradientEngine, ShadeTubeTheme
    ├── components/     # CommonComponents, HoldPreviewModifier, AudioCodecBadge, VisualizerCanvas (4 modes), WorldMapCanvas, ShareCardSheet, QuickPaletteSheet, QueueSwitcherSheet, ProxyTestDialog
    ├── widgets/        # ShadeTubeMediaWidget (AppWidgetProvider)
    └── screens/        # HomeScreen (+ HomeCustomize), SearchScreen, LibraryScreen (+ Folders/Sort/Local/Downloads/SmartLists), DetailScreens (+ Playlist Editor), NowPlayingScreen (+ Video/PiP/Lyrics/Credits/SongInfo/Chapters/Transcripts/Visualizer), PodcastsScreen, AudiobooksScreen, RadioScreen, StatsScreen (+ Wrapped/Heatmap/WorldMap), TogetherScreen (+ Blend), EqStudioScreen (+ AutoEq), RuleListEditorScreen, ThemeStudioScreen, SettingsScreen, SpotifyLoginScreen
```

---

## 4. Phased Implementation Checklist

### Phase 1 — Core, Music Sources, Multi-Account & Network
- [x] **Room Database & Dependencies Setup**: Add Room + KSP (or Room runtime + SQLite), WorkManager, MediaRouter/Core, `android:name` App Links / Intent Filters (`spotify:`, `open.spotify.com`, `youtube.com`, `youtu.be`, `music.youtube.com`, `musicbrainz.org`, `shadetube://`).
- [x] **Multi-Account Spotify Manager (`AccountManager`, `SpotifySession`)**:
  - [x] Isolated per-account profiles (`accounts/<8-hex>/`) with Android Keystore-encrypted `sp_dc`, instant switching from app header without re-login, per-account isolated library/stats/lists/home-layout/blacklist/snooze.
  - [x] Full Spotify library sync: `PlaylistTree` folder hierarchy from `spclient` rootlist, Liked Songs, Saved Albums, Followed Artists, Personal Home (`Made For You`, `Daily Mixes`, `Discover Weekly`, `Recently Played`).
  - [x] Full two-way write sync: like/unlike tracks, save/remove albums, follow/unfollow artists, create/rename/delete playlists, edit description & JPEG cover (`image-upload.spotify.com`), add/remove/reorder playlist tracks (`addToPlaylist`, `removeFromPlaylist`, `moveItemsInPlaylist`).
  - [x] Library UX: Grid/List toggle, sort modes (Recent, Added, Alphabetical, Creator), folder drill-down, instant filter bar.
- [x] **Complete YouTube Music Catalog (accountless)**:
  - [x] Search (parallel All/Songs/Albums/Artists/Playlists + continuations), Albums, full Artist discography (`MPAD` releases), Playlists with pagination, Moods & Genres (`FEmusic_moods_and_genres`), Country Charts (`FEmusic_charts`), Home/Explore shelves with exact recording binding.
- [x] **Audio Sources & Automatic Fallback**:
  - [x] Enhanced `MatchService` ("Wrong Match?" picker with candidates, manual YouTube search, direct YouTube URL/ID paste + midpoint 1 KB preflight probe + 429 cooldown window).
  - [x] `AltSourceClient` (Piped & Invidious with built-in + custom instances, 16-byte Range + magic-byte container sniff, direct/proxied route flipping, persisted `altsource-health.json` backoff).
  - [x] `SoundCloudClient` (anonymous `client_id` scraper + `api-v2.soundcloud.com`, strict `±3 s` & score `>=70` acceptance, last-resort fallback).
- [x] **Unified Instant Search, Deep Links & Clipboard**:
  - [x] Instant debounced search across Tracks, Albums, Artists, Playlists, Podcasts, User Profiles + prominent Top Result card.
  - [x] `LinkParser` + Android Intent Filters + quick clipboard/paste handler for Spotify, YouTube, YouTube Music, and MusicBrainz URLs/URIs.
- [x] **Network Proxy & Privacy**:
  - [x] Full HTTP CONNECT & SOCKS5h proxy engine (with optional username/password stored in Keystore), System Proxy / Direct / HTTP / SOCKS5 modes, local-host bypass, fail-closed guarantee, live apply across OkHttp/Coil/Media3, and "Test Connection" button (`www.youtube.com:443` + `/generate_204`).
- [x] **Phase 1 Verification**: Unit tests (PlaylistTree, AltSource sniff/ranking, LinkParser, ProxyProtocol) + `./gradlew assembleDebug` green with 0 warnings.

### Phase 2 — Audio Engine, DSP & Smart Playback
- [x] **Media3 `MediaLibraryService` & Galaxy S25 Ultra Output**:
  - [x] Upgrade `ShadeTubePlaybackService` to `MediaLibraryService` with browseable tree, lockscreen/One UI 7 media controls, BT AVRCP, Audio Output device selector (`MediaRouter` / `AudioManager`), live codec/bitrate/sample-rate badge (Opus/AAC/FLAC/MP3 + USB-C DAC / LDAC / SSC detection), and Home Screen AppWidget.
- [x] **Custom Float32/Double64 DSP Chain (`ShadeTubeAudioProcessorChain`)**:
  - [x] 10-band RBJ Graphic EQ (`31..16000 Hz`, `±12 dB`, 15 presets, 1/12-oct auto-headroom).
  - [x] 20-band `ParametricEq` + **AutoEq** on-demand index (`jaakkopasanen/AutoEq` ~8,800 headphones, 7-day disk cache) + Equalizer APO `ParametricEQ.txt` file import/export + **per-output-device profile binding** (Phone Speaker, specific BT device MAC/name, USB-C DAC) with live switching on output change.
  - [x] **Bauer Crossfeed** (`Light` / `Medium` / `Strong`, 20 ms ramp, complementary M/S network).
  - [x] **Loudness Normalization** (`Quiet -19` / `Normal -14` / `Loud -11` LUFS, YouTube `loudnessDb` + ReplayGain tag reader for ID3/FLAC/MP4/Ogg/Opus `R128_TRACK_GAIN`) + 5 ms look-ahead Peak Limiter (`-0.3 dBFS`).
  - [x] **Pitch-Preserving Playback Speed** (`0.5x–3.0x`) via WSOLA / Media3 Sonic.
- [x] **Smart Crossfade & AutoMix**:
  - [x] Dual-ExoPlayer deck architecture (`DualDeckController`) supporting album-gapless detection, equal-power crossfade, Smart Crossfade (skip leading silence up to 5 s, fast handoff on 1.5 s silent tail within last 20 s).
  - [x] **AutoMix**: On-device 11025 Hz onset/beat-grid/downbeat/phrase analyzer, `±8%` pitch-preserving tempo matching with beat anchoring, 4th-order Linkwitz-Riley 160 Hz crossover with middle-downbeat bass swap, graceful fallback to Smart Crossfade.
- [x] **AudioFocus, SponsorBlock, Private Session & 20s Hold Preview**:
  - [x] `AudioFocusManager`: auto-pause on BT/wired headphone unplug (`ACTION_AUDIO_BECOMING_NOISY`), optional auto-resume on reconnect (30 min window), duck or pause on phone calls (`AudioManager.OnAudioFocusChangeListener`).
  - [x] **SponsorBlock** configurable categories (`music_offtopic`, `sponsor`, `selfpromo`, `interaction`).
  - [x] **Private Session** toggle (suppresses history, stats, scrobbling, Discord).
  - [x] **20-Second Hold Preview**: 350 ms long-press on any track/album/playlist/artist card plays 20 s preview (starting at 35% skipping SponsorBlock) via secondary preview player while smoothly ducking main playback and restoring seamlessly on release.
- [x] **Phase 2 Verification**: DSP math unit tests (biquad response, AutoEq APO parser, Crossfeed M+S invariance, Limiter ceiling, ReplayGain parser, AutoMix beat/phrase planner) + `./gradlew assembleDebug` green.

### Phase 3 — Offline Downloads, Local Files, Tag Editor, Podcasts & Audiobooks
- [x] **Downloads & Smart Cache**:
  - [x] `DownloadManager` with WorkManager/Foreground notification: 320 kbps MP3 or original M4A, `Music/ShadeTube/Artist/Album/Title.<ext>`, SponsorBlock segment cutting with 8 ms raised-cosine splice fades, embedded artwork & tags & synced/unsynced lyrics, instant offline copy from `AudioCache`.
  - [x] Smart LRU `AudioCache` with configurable cap, FNV-1a sampled integrity check, and 1 GiB free-space guard.
  - [x] `OfflineSyncManager`: auto-sync rules for Liked Songs, Playlists, and Albums with per-track exclusions, metered-network pause, suspicious-shrink guard, and size-cap budget.
- [x] **Local Library (SAF) & Binary Tag Editor**:
  - [x] SAF folder picker (`ACTION_OPEN_DOCUMENT_TREE`), incremental scanner for MP3, FLAC, M4A/ALAC, AAC, WAV, WMA, Ogg/Opus, folder browser view, deduplicated cover art cache.
  - [x] Binary `TagWriter` (MP3 ID3v2.3/2.4, FLAC Vorbis/Picture, MP4/M4A `ilst` + `tmpo` + `initialkey` + `covr`) with atomic temp-write + audio-payload SHA-256 verification; single & batch tag/cover editor UI.
- [x] **Podcasts (Apple + RSS + Spotify Bridge + Chapters + Transcripts + Speech DSP)**:
  - [x] Apple Podcasts search/lookup/charts, custom RSS 2.0 XML parser, Spotify Show → public RSS bridge (`matchScore >= 70`), resumable episode downloads, playback position resume & played state (`>=95%` / last 30 s), show notes.
  - [x] Chapters from Podcasting 2.0 JSON, MP3 `CHAP`/`CTOC`, MP4 `chpl` shown as markers on seekbar and Chapters tab.
  - [x] Synced Transcripts (WebVTT, SRT, Pod2.0 JSON, HTML, plain) with speaker labels and tap-to-seek.
  - [x] Speech DSP (`SilenceTrimmer` & `VoiceBoost`) with global and per-show overrides + saved-time counter.
- [x] **LibriVox Audiobooks**:
  - [x] `archive.org` + `librivox.org` search, Popular/Recent/Genre/28-Language filters, chapter list with reader credits, resume from last position, and offline downloads reusing podcast engine.
- [x] **Phase 3 Verification**: Unit tests (RSS/chapters/transcript parsers, TagWriter round-trip & payload hash, SyncRules planner, LibriVox parser) + `./gradlew assembleDebug` green.

### Phase 4 — Synchronized Lyrics, Video Mode, Visualizer & Metadata
- [x] **Multi-Provider Word/Syllable Lyrics & Karaoke**:
  - [x] Configurable priority chain: BetterLyrics (TTML), Apple Music via Paxsenix (TTML), LRCLIB, Spotify Color Lyrics, KuGou (KRC XOR+zlib), NetEase (YRC), plus local sidecar `.lrc` & embedded `SYLT`/`USLT` (and auto-save `.lrc`/tags on download).
  - [x] Word/syllable-level progressive fill animation, duet alignment (`Voice::One/Two/Both`), backing vocals (`x-bg`), tap-to-seek, per-track timing offset (`±30 s`), variant picker, disable toggle.
  - [x] **Tap Timing Editor + LRCLIB Submission** (multi-threaded SHA-256 Proof-of-Work challenge solver + `/api/publish`).
  - [x] **Romanization** (Korean Revised Romanization, Japanese Hepburn, Ukrainian/Russian Cyrillic auto-detection), translation (embedded + Google Translate fallback), **Lyric Search** (Genius `/api/search/lyric`), and **Lyrics Share Card** (1–6 lines, Gradient/Blurred/Dark/Light, Square/Story/Wide PNG export & Android Share Sheet).
- [x] **Video Mode (Now Playing + PiP) & Visualizer**:
  - [x] `OfficialVideoFinder` (YTM OMV + YouTube fallback, static art-track filter) + `VideoStreamPicker` (480p/720p/1080p H.264/VP9/AV1) + `AudioAligner` (12 kHz 5-band FFT + Viterbi + piecewise-linear `TimeMap`) synchronizing video playback to ShadeTube's master DSP audio clock (EQ, speed, crossfade keep working).
  - [x] Inline Video surface in `NowPlayingScreen` + full Android **Picture-in-Picture (PiP)** mode with playback `RemoteAction`s.
  - [x] Full-screen 120 Hz **Visualizer** in cover palette colors: **Spectrum Bars**, **Ring**, **Wave**, and **Aurora** (fed directly from `SpectrumTap` 96 warped-log bands + `BeatDetector` + 320-pt oscilloscope).
- [x] **Track & Artist Context**:
  - [x] **Credits** (Performers, Writers, Producers, Engineers, Other, Labels via Spotify Pathfinder + MusicBrainz) in Now Playing and Track Menu.
  - [x] **About Song (Genius + MusicBrainz)**: song description, samples, interpolations, covers, remixes, live versions.
  - [x] **Events & Releases**: Artist concerts & ticket links (`ArtistConcerts`, `concert`), announced pre-releases with live countdowns (`queryArtistOverview`, MusicBrainz), and Home shelves ("Concerts near you" & "Coming soon" + "What's New").
- [x] **Phase 4 Verification**: Unit tests (TTML/KRC/YRC/Enhanced-LRC parsers, Korean/JP/Cyrillic romanizers, LRCLIB SHA-256 PoW solver, AudioAligner synthetic offset test, BeatDetector) + `./gradlew assembleDebug` green.

### Phase 5 — Smart Queues, Rules, Analytics, Social & Integrations
- [x] **Queues, Smart Shuffle, Enhance, Radio, Radio Builder & Internet Radio**:
  - [x] Up to **10 Named Queues** with independent position, shuffle, repeat, and Room/JSON persistence.
  - [x] **Smart Shuffle & Enhance** (Spotify Lens protobuf signals + fallback radio/MusicBrainz/local pool + 1-tap add to playlist).
  - [x] **Radio & Endless Playback** (Spotify `inspiredby-mix`, YTM `next`, auto-refill at end of queue).
  - [x] **Radio Builder** (up to 5 seeds: artist/track/tag/mood, familiar↔discovery slider, era range, ListenBrainz integration, Bresenham mix, saved stations).
  - [x] **Internet Radio** (`radio-browser.info` discovery, search by genre/country/name, favorites, ICY live metadata).
- [x] **On-Device BPM/Key, Smart Reorder, Rule Lists & Content Filters**:
  - [x] On-device **BPM (`TempoDetector`)**, **Musical Key (`KeyDetector`, Camelot `1A..12B`)**, and **Energy** analysis worker + tag reading.
  - [x] **Smart Reorder** (harmonic Camelot + BPM + energy arc optimizer with preview & undo, plus minimal LIS Spotify playlist moves).
  - [x] **Rule-Based Smart Lists** (20 fields, 22 operators, 2-level All/Any groups, 15 sort keys incl. `flow`, 6 sources, live auto-refresh).
  - [x] **Blacklist**, **AI Music Filter** (weekly cached ~11k community list `CennoxX` + `gounetmusic`, off/mark/hide + user overrides), **Skip Explicit**, **30-Day Snooze**, and **Genre Filter** (`genre:rock` / `tür:rock` via local tags + MusicBrainz).
- [x] **Stats, Wrapped, Maps, History Import & Local Made For You**:
  - [x] Accurate playback time & stream tracking (`>=30 s` or `>=50%` under 60 s), 7d/30d/All-Time tops, **Yearly Wrapped** story cards, 7×24 **Heatmap**, **Artist World Map** (bundled `world.bin` + `countries.tsv`, Equal Earth projection, MusicBrainz countries + YTM country charts).
  - [x] **History Import**: Spotify Extended/Account Data `.zip`/`.json`, Last.fm API + CSV/JSON, ListenBrainz API + `.zip`/`.jsonl`.
  - [x] **Local Made For You**: Daily Mixes (`mix:1..3` artist co-occurrence graph), Daylist (6 local dayparts + mood derivation), Month Favorites, Discoveries, Rediscover, Forgotten Likes, All-Time Best, Yearly Tops.
- [x] **Listen Together, Blend, Cast, Web Remote, Recognition, Import/Export & Scrobbling**:
  - [x] **Listen Together**: Serverless MQTT 3.1.1 over WSS + AES-256-GCM + ECDH P-256 invite rotation (`shadetube://jam/...`), NTP clock sync, drift-corrected sync for tracks/podcasts/radio, host permissions, survives restart.
  - [x] **Blend**: Serverless taste-profile exchange (`shadetube://blend/...`), consent preview dialog, deterministic merge & pairwise match score.
  - [x] **Cast**: SSDP + mDNS discovery, CASTV2 (TLS + protobuf, Default Media Receiver `CC1AD845`), UPnP/DLNA/Sonos SOAP renderer, LAN HTTP media server, instant audio handback to phone.
  - [x] **Wi-Fi Web Remote**: Local HTTP/1.1 + SSE server serving bundled `assets/remote/*`, QR pairing (`#p=`), Bearer auth + brute-force guard.
  - [x] **Song Recognition**: Microphone + Android 10+ `AudioPlaybackCapture` internal audio → Shazam `0xcafe2580` fingerprint → keyless `amp.shazam.com` match (fingerprint-only privacy).
  - [x] **Playlist Import/Export**: M3U/M3U8, CSV (ShadeTube/Exportify/TuneMyMusic/Soundiiz), XSPF, JSON, plus accountless YouTube Music / Deezer / Apple Music / TIDAL URL imports.
  - [x] **Scrobbling & Sync**: Last.fm (`auth.getToken`/`getSession`, batch 50), ListenBrainz (batch 100), YouTube Music History (`SAPISIDHASH` + `videostatsPlaybackUrl`), optional YTM additive Library Sync, and optional Android Discord Gateway Rich Presence.
- [x] **Phase 5 Verification**: Unit tests (RuleList evaluator, SmartOrder Camelot/LIS, JamCrypto AES-GCM/ECDH, Blend merge, Shazam signature header/CRC, PlaylistIO M3U/CSV/XSPF, Daylist/SmartLists) + `./gradlew assembleDebug` green.

### Phase 6 — Personalization, Localization & Updates
- [x] **Theme Studio**:
  - [x] All 8 upstream presets (`dark`, `amoled`, `nord`, `sepia`, `graphite`, `light`, `pastel`, `snow`) loaded from bundled `assets/themes/*.json` & `assets/tokens/*.json`.
  - [x] Full custom theme editor (`shadetube-theme/1` JSON export/import, 5 key color pickers, WCAG contrast validator, corner style `Sharp`/`Default`/`Round`, custom font picker, Cover/Theme/Fixed dynamic accent + 5-color Lissajous `CoverGradient`, compact track rows, 80–150% UI scale).
- [x] **Home Customization**:
  - [x] Drag-to-reorder shelves, hide/show shelves, pin up to 48 albums/playlists/artists/smart-lists to top Pinned shelf (persisted per account).
- [x] **11-Language Localization**:
  - [x] Bundle upstream `assets/i18n/{de,en,es,fr,id,ja,ko,pt,ru,uk}.json` + built-in `tr` + Android resources for all 11 languages (`ru`, `en`, `tr`, `de`, `es`, `fr`, `pt`, `uk`, `id`, `ja`, `ko`) with CLDR plurals and instant in-app switching.
- [x] **GitHub Updates & Production Packaging**:
  - [x] GitHub Releases checker (`releases/latest`, 24 h cadence, SemVer), notification, APK download with SHA-256 verification and `FileProvider` install intent (`REQUEST_INSTALL_PACKAGES`).
  - [x] Final release verification: `./gradlew testDebugUnitTest assembleDebug assembleRelease`, R8/ProGuard verification (0 warnings, minimal APK size), ABI check (`arm64-v8a`), and installation guide.
