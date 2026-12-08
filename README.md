# ShadeTube Android

[![Version](https://img.shields.io/badge/version-0.16.5-DDFF47?style=flat-square&labelColor=0B0B0B)](https://github.com/Mario15987/ShadeTube-Android/releases/tag/v0.16.5)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029–35)-1ED760?style=flat-square&labelColor=0B0B0B)](#установка)
[![ABI](https://img.shields.io/badge/ABI-arm64--v8a-88C0D0?style=flat-square&labelColor=0B0B0B)](#сборка-из-исходников)
[![License](https://img.shields.io/badge/License-BSD--4--Clause-A69E93?style=flat-square&labelColor=0B0B0B)](LICENSE)

Полноценный нативный Android-порт десктопного музыкального клиента **[ShadeTube v0.16.0](https://github.com/shadesofdeath/ShadeTube)** на Kotlin, Jetpack Compose (Material 3) и AndroidX Media3. Оптимизирован для **Samsung Galaxy S25 Ultra** (Android 15+, One UI 7+, Snapdragon 8 Elite, `arm64-v8a`, 6.9" QHD+ 120 Гц AMOLED, чистый `#000000` AMOLED, Edge-to-Edge).

> **Приватность по умолчанию:** нулевая телеметрия, `android:allowBackup="false"`, шифрование сессий и токенов через **Android Keystore (AES-256-GCM)**, никаких сторонних аккаунтов.

---

## Скриншоты (Samsung Galaxy S25 Ultra)

<table>
  <tr>
    <td align="center">
      <img src="docs/screenshots/now_playing.jpg" alt="Плеер Сейчас играет ShadeTube Android" width="240" />
      <br />
      <sub><b>Сейчас играет</b> — градиент обложки, бейдж <code>OPUS • 48 kHz</code>, EQ/Video/Визуализатор</sub>
    </td>
    <td align="center">
      <img src="docs/screenshots/visualizer.jpg" alt="Визуализатор 120 Гц ShadeTube Android" width="240" />
      <br />
      <sub><b>Визуализатор 120 Гц</b> — живой FFT-спектр в палитре обложки (Столбцы / Кольцо / Волна / Аврора)</sub>
    </td>
    <td align="center">
      <img src="docs/screenshots/home.jpg" alt="Главная лента ShadeTube Android" width="240" />
      <br />
      <sub><b>Главная</b> — персональные станции, полки и мини-плеер в чистом AMOLED</sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="docs/screenshots/playlist.jpg" alt="Плейлист Spotify ShadeTube Android" width="240" />
      <br />
      <sub><b>Плейлист</b> — динамический акцент, закрепление на Главной, офлайн-загрузка и автосинхронизация</sub>
    </td>
    <td align="center">
      <img src="docs/screenshots/search.jpg" alt="Поиск, настроения и жанры ShadeTube Android" width="240" />
      <br />
      <sub><b>Поиск</b> — мгновенный поиск, перехват ссылок из буфера, настроения и жанры</sub>
    </td>
    <td></td>
  </tr>
</table>

---

## Что нового в v0.16.5

- **Исправлена ошибка Android «Приложение не установлено» при обновлении изнутри (`AppUpdater` + `build.gradle.kts`)**:
  - Устранена главная причина ошибки: выбор ассета (`pickAndroidApkAsset`) больше никогда не скачивает `*-unsigned.apk` и подбирает подписанный APK под тип текущей сборки (`debug`/`release`) и архитектуру (`arm64-v8a`).
  - Конфигурация `app/build.gradle.kts` обновлена для стабильной подписи обеих сборок (`debug` и `release` без конфликта сертификатов; `release` автоматически подписывается тем же стабильным ключом, если не задан отдельный `keystore.properties`), благодаря чему компактный R8-релиз (`ShadeTube-0.16.5-arm64-v8a-release.apk`) готов к установке поверх существующего приложения без удаления.
  - Загрузка APK переведена в `filesDir/updates/` с атомарной записью `.part`, `flush/fsync`, проверкой точного размера (`Content-Length` / размер ассета), точной сверкой **SHA-256** для конкретного файла, проверкой целостности ZIP/`AndroidManifest.xml` и предпроверкой через `PackageManager` (`applicationId`, `versionCode`, подпись и совместимость ABI) до запуска системного установщика.
  - Усилен `FileProvider` (`file_paths.xml`, `<queries>` для `application/vnd.android.package-archive`, `ClipData`, `FLAG_GRANT_READ_URI_PERMISSION`) и добавлены понятные карточки ошибок с подсказками (сеть, неполный файл, ошибка SHA-256, конфликт подписи/версии, разрешение на неизвестные источники) и кнопкой повтора в `SettingsScreen`.
- **Тесты**: расширено до **80 модульных тестов** (+`AppUpdaterVerificationTest`).

### В предыдущем обновлении (v0.16.4)

- **Интерактивный «ИИ Диджей» в стиле Spotify DJ (`AiDjEngine` + `AiDjVoiceHost`)**:
  - Непрерывный эфир со сменой тематических музыкальных блоков (любимая ротация, свежие открытия, смена вайба, ностальгия по эпохе, пик энергии, чилл, редкие треки, свободные запросы) и предзагрузкой следующего блока без пауз.
  - Короткие реплики ИИ-ведущего на русском и английском языках перед новым блоком: текстовая карточка в экране плеера (`AiDjHostOverlayCard`) + опциональная озвучка через системный Android TTS (`AiDjVoiceHost`) с мягким приглушением музыки (`ducking` 20% → 100%).
  - Управление эфиром на лету (`AiDjLiveSheet` + кнопка **DJ** в плеере): «Смени вайб», «Больше похожего», повышение/понижение энергии, текстовый и голосовой запрос (распознавание BPM, настроения, эпохи, инструментала без вокала), переключение режима реплик (*Голос + текст / Только текст / Только музыка*) и источников.
  - Интеграция с **AutoMix** и **Smart Reorder** (гармоничный порядок треков по BPM/тональности Camelot), сохранение текущего DJ-сета в плейлист (Spotify / именованная очередь / `.m3u8`), строгое соблюдение фильтров контента (чёрный список, AI-фильтр, Skip Explicit, Snooze, Приватная сессия) и отдельный раздел **«ИИ Диджей»** в Настройках (включая опциональное подключение Gemini / OpenAI-совместимого API с хранением ключа в Android Keystore и тихим офлайн-фоллбэком).
- **Исправления мобильной верстки экрана «Сейчас играет» и карточки «ИИ Диджей»**:
  - Устранено перекрытие вкладок и названия трека обложкой альбома при открытой карточке ИИ Диджея: обложка и inline-видео теперь строго ограничиваются доступной высотой через `BoxWithConstraints` (`computeSquareArtworkSize` / `computeAspectFitSize`), а на компактных экранах включается плавная прокрутка.
  - Карточка `AiDjHostOverlayCard` больше не обрезает подводки на 3-й строке (`softWrap = true`, `lineHeight = 19.sp`, плавный рост высоты и внутренний скролл для длинных фраз), а кнопка «Пропустить голос» вынесена отдельно.
  - Вкладки «Плеер / Текст / Очередь» переведены на `NowPlayingTabSwitcher` с `IntrinsicSize.Min`, корректными отступами и `maxLines = 1` без вертикальной и горизонтальной обрезки.
  - Бейдж качества в шапке (`AudioQualityBadge` + `QualityBadgeSpec`) использует реальный замер ширины (`TextMeasurer`) с 3-уровневой адаптацией (`полная строка → компактная 146k → чистый 2-строчный перенос`), полностью убирая бессмысленную обрезку вида `• 4...`.
  - Нижняя панель быстрых действий (`PlayerQuickActionsDock`) переведена в адаптивный горизонтально прокручиваемый док с зонами касания `≥ 44 dp`, центрированием на широких экранах и индикацией прокрутки по краям — все 8 кнопок (включая Приватную сессию) доступны без сжатия и обрезания.
- **Тесты**: расширено до **76 модульных тестов** (+`AiDjBroadcastTest`, +`NowPlayingLayoutTest`).

### В предыдущем обновлении (v0.16.3)

- **Исправлено мгновенное пролистывание треков альбома без звука (Playback Failure Guard)**:
  - Внедрён **Circuit Breaker** (`PlaybackCircuitBreaker`): при сбое потока или декодирования допускается не более 1 отложенного перехода (`850 мс`); на 2-м сбое подряд (либо мгновенно при ошибке сети или срабатывании фильтра контента на явно выбранном треке) автопереход останавливается, плеер ставится на паузу и выводит понятную причину.
  - Исправлена гонка между `ShadeTubePlaybackService` (повтор 403/404/410) и `PlaybackController`, а также сброс ошибки в `syncFromController` и потеря `error.cause` через Media3 IPC (реальные коды HTTP/Media3 и причины теперь пробрасываются через `PlaybackServiceBridge`).
  - Добавлено обнаружение «тихого» мгновенного завершения трека (`EMPTY_STREAM`, < 1.5 сек без звука) и сброс счётчика сбоев только после ≥ 3 секунд реального воспроизведения.
  - Улучшен фоллбэк потоков: `InnerTubeClient` использует цепочку `VISIONOS → ANDROID → TVHTML5_SIMPLY_EMBEDDED_PLAYER → IOS` с проверкой наличия аудиопотоков; `MatchService` при недоступности прямого `videoId` (например, 18+/гео-ограничение официального трека) автоматически ищет альтернативную загрузку YouTube, локальные файлы и SoundCloud.
  - Добавлен баннер ошибки `PlaybackFailureBanner` (над мини-плеером и в экране плеера) с кнопками **«Выбрать источник»**, **«Повторить»** и **«Лог»**, быстрая смена источника прямо на карточках треков (`TrackRow`, бейдж «Сбой») и в очереди (`QueuePane`), а также журнал диагностики (`PlaybackDiagnosticsDialog` + `playback_diagnostics.log` + Logcat).
- **Модульная архитектура источников (`MusicSource` / `MusicSourceRegistry`) и отдельный обычный YouTube**:
  - Обычный **YouTube** (`ytv:`) добавлен как самостоятельный источник наряду с YouTube Music (`yt:` / `ytm:`): отдельный поиск видео/каналов/плейлистов, обработка ссылок `youtube.com`/`youtu.be`/`@handle`, рекомендации и Радио.
  - В Настройках добавлена карточка **«Источники музыки и приоритет»**: включение/отключение каждого провайдера (Spotify, YT Music, YouTube, SoundCloud, Локальные файлы) и порядок приоритета `#1..#5` для поиска и фоллбэка.
  - Обновлённый выбор варианта трека (`MatchPickerBottomSheet`) ищет и закрепляет варианты сразу по всем источникам (`YT Music / YouTube / SoundCloud / Local`) с мгновенным воспроизведением.
- **Полноценный источник SoundCloud и ИИ Диджей (`AiDjEngine`)**:
  - Самостоятельный поиск треков, артистов, сетов и альбомов SoundCloud, перехват ссылок `soundcloud.com`/`on.soundcloud.com`, Радио (`/related`), адаптивный **ИИ Диджей**, резервный фоллбэк при сбое основного потока, настройки Go+ 30-сек. превью, поведения при недоступности и хранение Client ID / OAuth-токена в Android Keystore.
- **Тесты**: расширено до **67 модульных тестов** (+`SoundCloudIntegrationTest`, +`MusicSourceArchitectureTest`, +`PlaybackFailureGuardTest`).

### В предыдущем обновлении (v0.16.2)

- **Исправлено падение при запуске после смены языка**: устранена критическая ошибка в `MainActivity`, из-за которой выбор любого языка кроме «Как в системе» подменял `LocalContext` на `ContextImpl` (теряя `ActivityResultRegistryOwner` и роняя приложение при старте). Внедрена `Activity`-совместимая обёртка `LocalizedContextWrapper` с корректной передачей `LocalContext`, `LocalResources`, `LocalConfiguration`, `LocalActivityResultRegistryOwner` и `LocalOnBackPressedDispatcherOwner`.
- **Безопасный fallback и защита локалей (`LocaleSafety`)**:
  - Автоматический откат к системному языку / английскому при нехватке переводов, ошибке загрузки JSON-каталога или некорректном коде локали с записью в лог и понятным уведомлением в интерфейсе.
  - Предпроверка языка **до сохранения** в Настройках — некорректный или повреждённый язык больше не записывается в конфиг.
  - Двухфазная защита от краш-лупа при старте (`LocaleBootstrapStore`) и автоматическое восстановление повреждённого значения языка в DataStore.
  - Безопасное форматирование (`SafeFormat`) и исправление локале-зависимых вызовов (`Locale.ROOT` / `Locale.US`) в парсерах и протоколах (включая корректную работу под турецкой локалью `tr-TR`).
  - Добавлено 6 регрессионных тестов локализации (`LocaleSafetyTest`, включая проверку всех `res/values*/strings.xml`).

### В предыдущем обновлении (v0.16.1)

- **Явный запуск «Радио»**: добавлено действие «Запустить радио» в контекстное меню каждого трека, а также в контекстные меню и на страницы **артистов, альбомов и плейлистов** (включая Медиатеку и Поиск).
- **Умный подбор похожих треков**: добавлен движок `RadioEngine` с официальным Spotify `inspiredby-mix`, YouTube Music Automix, расширением по похожим артистам и полной фильтрацией (чёрный список, Snooze 30 дней, Skip Explicit, фильтр AI-артистов, заблокированные жанры и соблюдение приватной сессии).
- **Автовоспроизведение похожих треков**: добавлен переключатель в **Настройки → Воспроизведение и звук** и во вкладке **Очередь** (включён по умолчанию); похожие треки автоматически добавляются в очередь, когда до её конца остаётся ≤ 1 трек или очередь завершена (`STATE_ENDED`), без вмешательства в подкасты, интернет-радио и режим повтора.
- **Автообновления Android**: встроенная проверка обновлений GitHub Releases теперь указывает напрямую на репозиторий `Mario15987/ShadeTube-Android`.

---

## Основные возможности

### 1. Источники музыки, мультиаккаунт и сеть
- **Spotify + Мультиаккаунт**: плейлисты с вложенными папками (`spclient` rootlist), любимые треки, сохранённые альбомы, отслеживаемые артисты, персональная лента (`Made For You`, `Daily Mixes`, `Discover Weekly`, недавно прослушанное). Быстрое переключение между несколькими аккаунтами без повторного входа с изолированной медиатекой, статистикой и настройками Главной.
- **Двусторонняя синхронизация**: лайки, сохранение альбомов, подписка на артистов, создание/переименование/удаление плейлистов, редактирование обложек и порядка треков обратно в Spotify.
- **YouTube Music (без аккаунта Spotify)**: поиск, альбомы, полная дискография исполнителей, плейлисты, настроения и чарты по странам.
- **Подбор аудио и резервные источники**: автоматический матчинг с YouTube, выбор другого совпадения («Неправильный матч?» / ручной поиск / вставка ссылки) и автоматический фоллбэк **Piped / Invidious → SoundCloud**.
- **Единый поиск и ссылки**: карточка Top Result, перехват Android App Links и буфера обмена для ссылок Spotify, YouTube, YouTube Music, MusicBrainz и `shadetube://`.
- **Прокси HTTP CONNECT и SOCKS5h**: поддержка логина/пароля (в Android Keystore), удалённого резолва DNS, обхода локальных адресов, live-применения для OkHttp/Coil/Media3 и встроенная проверка соединения.

### 2. Аудиодвижок, Float32 DSP и умное воспроизведение
- **Media3 `MediaLibraryService`**: One UI 7 медиа-уведомление, управление с экрана блокировки и Bluetooth-гарнитуры, виджет рабочего стола, индикатор кодека/битрейта/частоты и устройства вывода (динамики, Bluetooth LDAC/SSC, USB-C ЦАП).
- **DSP-цепочка `float32 / double64`** (`ShadeTubeAudioProcessorChain` с точным порядком `Sonic → DSP → AudioTrack float32`):
  - **10-полосный графический EQ** (15 пресетов, авто-хедрум).
  - **20-полосный параметрический EQ + AutoEq** (~8 800 профилей наушников) + импорт `ParametricEQ.txt` (Equalizer APO) с **отдельной привязкой к каждому устройству вывода**.
  - **Bauer Crossfeed** (`Light` / `Medium` / `Strong`), нормализация громкости (LUFS + ReplayGain / `R128_TRACK_GAIN`), 5 мс look-ahead лимитер (`-0.3 dBFS`) и изменение скорости `0.5x–3.0x` без смены тональности.
- **Smart Crossfade & AutoMix**: двухдековый движок — альбомы остаются gapless, тишина пропускается, а AutoMix анализирует BPM/биты/фразы, подгоняет темп (±8%) и плавно меняет басовую линию (LR4 160 Гц crossover).
- **SponsorBlock, Приватная сессия и Превью 20 сек**: настраиваемые категории SponsorBlock, режим без записи истории/скробблинга, а также **20-секундное превью по долгому нажатию** на трек/альбом/плейлист/артиста с плавным приглушением основного трека.

### 3. Офлайн, локальные файлы, редактор тегов, подкасты и аудиокниги
- **Загрузки и умный кэш**: сохранение в `Артист/Альбом` (оригинальный M4A или 320 kbps) с вырезкой сегментов SponsorBlock, вшиванием обложек, тегов и текстов `.lrc`; умный LRU-кэш (FNV-1a проверка + защита 1 ГБ свободного места) и автосинхронизация офлайн-копий с исключениями.
- **Локальная библиотека (SAF) и бинарный `TagWriter`**: сканирование выбранных папок (MP3, FLAC, M4A/ALAC, AAC, WAV, WMA, Opus), одиночное и пакетное редактирование тегов (ID3v2.3/2.4, FLAC Vorbis/Picture, MP4 `ilst`/`covr`) с SHA-256 проверкой целостности аудиопотока.
- **Подкасты и аудиокниги**: поиск Apple Podcasts, RSS 2.0, импорт шоу из Spotify через публичные фиды, главы на полосе прогресса (Pod2.0 JSON, ID3 `CHAP`, MP4 `chpl`), синхронизированные стенограммы со спикерами, **Trim Silence** и **Voice Boost** (глобально и на шоу), а также бесплатные аудиокниги **LibriVox**.

### 4. Тексты песен, Video Mode + PiP, визуализатор и метаданные
- **6 провайдеров текстов**: BetterLyrics (TTML), Apple/Paxsenix (TTML), LRCLIB, Spotify Color Lyrics, KuGou (KRC), NetEase (YRC) + локальные `.lrc`/теги; пословное караоке, дуэты, бэк-вокал, романизация (корейский, японский, кириллица), перевод, Tap-синхронизатор с публикацией в LRCLIB (SHA-256 PoW), поиск по тексту (Genius) и экспорт PNG-карточек.
- **Video Mode + Android PiP**: поиск официального клипа, FFT-выравнивание с мастер-аудио (EQ и скорость продолжают работать) и режим **Картинка в картинке (Picture-in-Picture)**.
- **120 Гц Визуализатор**: 4 режима (`Bars`, `Ring`, `Wave`, `Aurora`) в палитре обложки.
- **Контекст трека и артиста**: Кредиты (Spotify + MusicBrainz), О песне (Genius + сэмплы/каверы/ремиксы), ближайшие концерты и предрелизы с обратным отсчётом.

### 5. Умные очереди, правила, аналитика, социальные функции и интеграции
- **Очереди и Радио**: до 10 именованных очередей в Room, Smart Shuffle/Enhance, бесконечное радио, **Radio Builder** (до 5 сидов + ListenBrainz) и **Интернет-радио** (`radio-browser.info` + ICY-метаданные).
- **BPM / Тональность (Camelot `1A..12B`) и Smart Reorder**: оптимизация потока треков по гармонии, темпу и энергии (2-opt + LIS-перестановки).
- **Списки по правилам и фильтры**: конструктор правил (20 полей × 22 оператора × 2 уровня `Все/Любое`), чёрный список, **AI Music Filter** (~11 000 AI-артистов), Skip Explicit и Snooze на 30 дней.
- **Статистика, Wrapped и Карта мира**: топы за 7/30 дней и всё время, годовой **Wrapped**, тепловая карта 7×24, **Карта мира артистов** (`world.bin` Equal Earth), импорт истории (Spotify / Last.fm / ListenBrainz) и локальные миксы **Made For You / Daylist**.
- **Listen Together & Blend**: бессерверное совместное прослушивание через **MQTT 3.1.1 over WSS** с сквозным шифрованием **AES-256-GCM + ECDH P-256** и NTP-синхронизацией часов; локальный Blend.
- **Cast, Wi-Fi веб-пульт, Shazam и Скробблинг**: Chromecast (CASTV2) + DLNA/Sonos, локальный HTTP/SSE веб-пульт с QR-пейрингом, распознавание музыки Shazam (только спектральные отпечатки — сырой звук не покидает телефон), импорт/экспорт плейлистов (M3U/CSV/XSPF/JSON/URL) и скробблинг в Last.fm / ListenBrainz / Discord Gateway.

### 6. Персонализация, 11 языков и автообновления
- **Студия тем**: все 8 пресетов (`AMOLED`, `Dark`, `Nord`, `Sepia`, `Graphite`, `Light`, `Pastel`, `Snow`), редактор и импорт/экспорт `shadetube-theme/1` JSON, live-проверка контраста **WCAG 2.1**, стиль углов (`Sharp`/`Default`/`Round`), выбор шрифтов, компактные строки, масштаб интерфейса **80–150%** и 5-цветный 120 Гц градиент Лиссажу.
- **Настройка Главной**: порядок и скрытие полок + до **48 закреплённых** плейлистов, альбомов и артистов для каждого аккаунта.
- **11 языков**: Русский, English, Türkçe, Українська, Deutsch, Español, Français, Português, Bahasa Indonesia, 日本語, 한국어 с CLDR-плюрализацией и мгновенным переключением.
- **Обновления GitHub Releases**: автопроверка раз в 24 часа, SemVer, скачивание APK с проверкой **SHA-256** и установкой через `FileProvider`.

---

## Стек и архитектура

- **Язык и UI**: Kotlin 2.4, Jetpack Compose (Material 3, Edge-to-Edge, 120 Гц), Coroutines / Flow
- **Медиа и звук**: AndroidX Media3 (`ExoPlayer`, `MediaLibraryService`, кастомный float32/double64 DSP)
- **Хранение и сеть**: Room (SQLite + KSP), DataStore Preferences, Android Keystore, OkHttp 5, Coil 3, `kotlinx.serialization`
- **Тесты**: 80 модульных тестов, покрывающих все 6 фаз и новые модули (DSP/Media3 pipeline, AppUpdaterVerification, AiDjBroadcast & DjPromptParser, NowPlayingLayout & QualityBadgeSpec, PlaybackFailureGuard, MusicSourceRegistry & YouTube Web, SoundCloud, Radio & Autoplay, LocaleSafety & i18n, TagWriter, парсеры RSS/TTML/KRC/YRC, PoW, AudioAligner, Camelot/SmartReorder, RuleLists, AES-GCM/ECDH JamCrypto, Shazam, Theme Studio WCAG, HomeLayout, CLDR i18n, SemVer Updater).

Подробная архитектурная спецификация и чек-лист портирования находятся в [ANDROID_ROADMAP.md](ANDROID_ROADMAP.md).

---

## Установка

1. Перейдите в раздел **[Releases](https://github.com/Mario15987/ShadeTube-Android/releases/latest)**.
2. Для быстрой установки на **Samsung Galaxy S25 Ultra** (или любое устройство Android 10+ `arm64-v8a`) скачайте компактный подписанный R8 APK `ShadeTube-0.16.5-arm64-v8a-release.apk` (~13 МБ) или отладочный `ShadeTube-0.16.5-debug.apk`.
3. Разрешите установку из неизвестных источников и установите APK.

---

## Сборка из исходников

Требования: **JDK 17+**, **Android SDK (API 35 / compileSdk 37.2)**.

```bash
git clone https://github.com/Mario15987/ShadeTube-Android.git
cd ShadeTube-Android

# Запуск всех 80 модульных тестов и сборка Debug APK
./gradlew testDebugUnitTest assembleDebug

# Сборка оптимизированного Release APK (arm64-v8a, R8 + shrinkResources)
# Опционально скопируйте keystore.properties.example -> keystore.properties для подписи
./gradlew assembleRelease
```

---

## Лицензия и благодарности

Проект распространяется под лицензией **BSD 4-Clause License** — подробности в файле [LICENSE](LICENSE).

> **This product includes software developed by shadesofdeath.**  
> Оригинальный десктопный клиент ShadeTube: [github.com/shadesofdeath/ShadeTube](https://github.com/shadesofdeath/ShadeTube)
