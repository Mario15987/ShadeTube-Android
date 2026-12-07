package app.shadetube.android.ytmusic

import app.shadetube.android.model.Album
import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.MoodSection
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import app.shadetube.android.youtube.InnerTubeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Locale

class YtMusicClient(private val innerTube: InnerTubeClient) {
    private val json = Json { ignoreUnknownKeys = true }

    private val albumCache = TtlCache<Album>(30 * 60_000L, 48)
    private val artistCache = TtlCache<YtmArtistResult>(15 * 60_000L, 32)
    private val playlistCache = TtlCache<YtmPlaylistPage>(15 * 60_000L, 24)
    private val searchCache = TtlCache<SearchResults>(10 * 60_000L, 24)
    private val moodsCache = TtlCache<List<MoodSection>>(60 * 60_000L, 8)
    private val chartsCache = TtlCache<List<Shelf>>(60 * 60_000L, 16)

    suspend fun home(uiLanguage: String = Locale.getDefault().language.ifEmpty { "en" }): List<Shelf> = coroutineScope {
        val feedJob = async {
            val out = mutableListOf<Shelf>()
            var page = YtMusicParser.parseShelves(browse("FEmusic_home", lang = uiLanguage))
            out.addAll(page.shelves)
            repeat(2) {
                if (page.continuation.isEmpty()) return@repeat
                runCatching {
                    page = YtMusicParser.parseShelvesContinuation(
                        send("browse", buildJsonObject {}, lang = uiLanguage, query = continuationQuery(page.continuation)),
                    )
                    out.addAll(page.shelves)
                }
            }
            out
        }
        val exploreJob = async { YtMusicParser.parseShelves(browse("FEmusic_explore", lang = uiLanguage)).shelves }
        val chartsJob = async { YtMusicParser.parseShelves(browse("FEmusic_charts", lang = uiLanguage)).shelves }

        val out = mutableListOf<Shelf>()
        val titles = HashSet<String>()
        var firstErr: Throwable? = null
        var failed = 0

        for (job in listOf(exploreJob, feedJob, chartsJob)) {
            try {
                for (s in job.await()) {
                    if (titles.add(s.title)) out.add(s)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failed++
                if (firstErr == null) firstErr = t
            }
        }
        if (failed == 3 && firstErr != null) throw firstErr
        out
    }

    suspend fun moodsAndGenres(uiLanguage: String = Locale.getDefault().language.ifEmpty { "en" }): List<MoodSection> {
        moodsCache.get(uiLanguage)?.let { return it }
        val sections = YtMusicParser.parseMoods(browse("FEmusic_moods_and_genres", lang = uiLanguage))
        if (sections.isNotEmpty()) moodsCache.put(uiLanguage, sections)
        return sections
    }

    suspend fun moodShelves(
        browseId: String,
        params: String,
        uiLanguage: String = Locale.getDefault().language.ifEmpty { "en" },
    ): List<Shelf> {
        val body = buildJsonObject {
            put("browseId", browseId)
            if (params.isNotEmpty()) put("params", params)
        }
        return YtMusicParser.parseShelves(send("browse", body, lang = uiLanguage)).shelves
    }

    suspend fun charts(
        countryCode: String,
        uiLanguage: String = Locale.getDefault().language.ifEmpty { "en" },
    ): List<Shelf> {
        val key = "${countryCode.uppercase(Locale.ROOT)}|$uiLanguage"
        chartsCache.get(key)?.let { return it }
        val body = buildJsonObject {
            put("browseId", "FEmusic_charts")
            if (countryCode.isNotBlank()) {
                put(
                    "formData",
                    buildJsonObject {
                        put("selectedValues", buildJsonArray { add(JsonPrimitive(countryCode.uppercase(Locale.ROOT))) })
                    },
                )
            }
        }
        val shelves = YtMusicParser.parseShelves(send("browse", body, lang = uiLanguage)).shelves
        if (shelves.isNotEmpty()) chartsCache.put(key, shelves)
        return shelves
    }

    suspend fun search(query: String): SearchResults = coroutineScope {
        searchCache.get(query)?.let { return@coroutineScope it }
        val topJob = async { YtMusicParser.parseSearch(send("search", buildJsonObject { put("query", query) })) }
        val songsJob = async { YtMusicParser.parseSearch(send("search", buildJsonObject { put("query", query); put("params", PARAMS_SONGS) })).tracks }
        val albumsJob = async { YtMusicParser.parseSearch(send("search", buildJsonObject { put("query", query); put("params", PARAMS_ALBUMS) })).albums }
        val artistsJob = async { YtMusicParser.parseSearch(send("search", buildJsonObject { put("query", query); put("params", PARAMS_ARTISTS) })).artists }
        val featuredPlJob = async { YtMusicParser.parseSearch(send("search", buildJsonObject { put("query", query); put("params", PARAMS_FEATURED_PLAYLISTS) })).playlists }
        val communityPlJob = async { YtMusicParser.parseSearch(send("search", buildJsonObject { put("query", query); put("params", PARAMS_COMMUNITY_PLAYLISTS) })).playlists }

        val overview = runCatching { topJob.await() }.getOrElse { if (it is CancellationException) throw it else SearchResults() }
        val tracks = runCatching { songsJob.await() }.getOrElse { if (it is CancellationException) throw it else overview.tracks }
        val albums = runCatching { albumsJob.await() }.getOrElse { if (it is CancellationException) throw it else overview.albums }
        val artists = runCatching { artistsJob.await() }.getOrElse { if (it is CancellationException) throw it else overview.artists }
        val featPl = runCatching { featuredPlJob.await() }.getOrElse { if (it is CancellationException) throw it else emptyList() }
        val commPl = runCatching { communityPlJob.await() }.getOrElse { if (it is CancellationException) throw it else emptyList() }
        val seenPl = HashSet<String>()
        val playlists = (featPl + commPl + overview.playlists).filter { seenPl.add(it.id) }

        val res = SearchResults(
            topResult = overview.topResult,
            tracks = tracks,
            albums = albums,
            artists = artists,
            playlists = playlists,
        )
        searchCache.put(query, res)
        res
    }

    suspend fun album(id: String): Album {
        val browseId = YtMusicParser.rawAlbum(id).ifEmpty { id }
        albumCache.get(browseId)?.let { return it }
        val a = YtMusicParser.parseAlbum(browse(browseId), browseId)
        if (a.name.isEmpty()) throw IllegalStateException("YouTube Music album not found: $browseId")
        albumCache.put(browseId, a)
        return a
    }

    suspend fun artistPage(id: String): ArtistPageData = coroutineScope {
        val channel = YtMusicParser.rawArtist(id).ifEmpty { id }
        artistCache.get(channel)?.let { return@coroutineScope it.page }
        var res = YtMusicParser.parseArtist(browse(channel), channel)
        if (res.page.artist.name.isEmpty()) throw IllegalStateException("YouTube Music artist not found: $channel")
        val selfArtists = listOf(ArtistRef(res.page.artist.id, res.page.artist.name))

        val songsJob = if (res.songsPlaylistId.isNotEmpty()) {
            async {
                runCatching {
                    YtMusicParser.parsePlaylist(browse("VL${res.songsPlaylistId}"), res.songsPlaylistId).tracks
                }.getOrNull()
            }
        } else null

        val albumsJob = if (res.albumsBrowseId.isNotEmpty()) {
            async {
                runCatching {
                    val b = buildJsonObject {
                        put("browseId", res.albumsBrowseId)
                        if (res.albumsParams.isNotEmpty()) put("params", res.albumsParams)
                    }
                    YtMusicParser.parseAlbumsGrid(send("browse", b), selfArtists, forceSingleType = false)
                }.getOrNull()
            }
        } else null

        val singlesJob = if (res.singlesBrowseId.isNotEmpty()) {
            async {
                runCatching {
                    val b = buildJsonObject {
                        put("browseId", res.singlesBrowseId)
                        if (res.singlesParams.isNotEmpty()) put("params", res.singlesParams)
                    }
                    YtMusicParser.parseAlbumsGrid(send("browse", b), selfArtists, forceSingleType = true)
                }.getOrNull()
            }
        } else null

        songsJob?.await()?.let { tracks ->
            if (tracks.size >= res.page.topTracks.size) {
                val top = tracks.take(20).map { t ->
                    if (t.artists.isEmpty()) t.copy(artists = selfArtists) else t
                }
                res = res.copy(page = res.page.copy(topTracks = top))
            }
        }
        albumsJob?.await()?.takeIf { it.size > res.page.albums.size }?.let { fullAlbums ->
            res = res.copy(page = res.page.copy(albums = fullAlbums))
        }
        singlesJob?.await()?.takeIf { it.size > res.page.singles.size }?.let { fullSingles ->
            res = res.copy(page = res.page.copy(singles = fullSingles))
        }

        artistCache.put(channel, res)
        res.page
    }

    suspend fun playlist(id: String): YtmPlaylistPage {
        val raw = YtMusicParser.rawPlaylist(id).ifEmpty { id }
        playlistCache.get(raw)?.let { return it }
        val p = YtMusicParser.parsePlaylist(browse("VL$raw"), raw)
        if (p.playlist.name.isEmpty() && p.tracks.isEmpty()) throw IllegalStateException("YouTube Music playlist not found: $raw")
        playlistCache.put(raw, p)
        return p
    }

    suspend fun playlistMore(previous: YtmPlaylistPage): YtmPlaylistPage {
        if (previous.continuation.isEmpty()) return YtmPlaylistPage(previous.playlist, emptyList())
        val r = if (previous.continuationInUrl) {
            send("browse", buildJsonObject {}, query = continuationQuery(previous.continuation))
        } else {
            send("browse", buildJsonObject { put("continuation", previous.continuation) })
        }
        return YtMusicParser.parsePlaylistContinuation(r).copy(playlist = previous.playlist)
    }

    suspend fun radio(seedId: String, maxTracks: Int = 50): List<Track> {
        val video = YtMusicParser.rawVideo(seedId)
        val albumRaw = YtMusicParser.rawAlbum(seedId)
        val playlistRaw = YtMusicParser.rawPlaylist(seedId)
        val artistRaw = YtMusicParser.rawArtist(seedId)

        var vid = ""
        var plId = ""
        when {
            video.isNotEmpty() -> {
                vid = video
                plId = "RDAMVM$video"
            }
            playlistRaw.isNotEmpty() -> {
                plId = "RDAMPL$playlistRaw"
            }
            albumRaw.isNotEmpty() -> {
                val al = runCatching { album(seedId) }.getOrNull()
                if (al != null && al.releaseId.isNotEmpty()) plId = "RDAMPL${al.releaseId}"
                else if (al != null && al.tracks.isNotEmpty()) {
                    vid = al.tracks.first().videoId
                    plId = "RDAMVM$vid"
                }
            }
            artistRaw.isNotEmpty() -> {
                artistPage(seedId)
                val cached = artistCache.get(artistRaw)
                vid = cached?.radioVideoId.orEmpty()
                plId = cached?.radioPlaylistId.orEmpty()
            }
        }
        if (vid.isEmpty() && plId.isEmpty()) return emptyList()

        val collected = mutableListOf<Track>()
        val seen = HashSet<String>()
        var body = buildJsonObject {
            put("enablePersistentPlaylistPanel", true)
            put("isAudioOnly", true)
            put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
            if (vid.isNotEmpty()) put("videoId", vid)
            if (plId.isNotEmpty()) put("playlistId", plId)
        }
        var cont = ""
        for (page in 0 until 4) {
            val resp = if (page == 0) {
                send("next", body)
            } else {
                if (cont.isEmpty()) break
                send("next", buildJsonObject { put("continuation", cont) }, query = continuationQuery(cont))
            }
            val (tracks, nextCont) = YtMusicParser.parseWatch(resp)
            for (t in tracks) {
                if (seen.add(t.id)) collected.add(t)
            }
            cont = nextCont
            if (collected.size >= maxTracks || cont.isEmpty()) break
        }
        return collected.take(maxTracks)
    }

    private suspend fun browse(browseId: String, lang: String = "en"): JsonObject =
        send("browse", buildJsonObject { put("browseId", browseId) }, lang = lang)

    private suspend fun send(
        endpoint: String,
        body: JsonObject,
        lang: String = "en",
        query: String = "",
    ): JsonObject {
        val version = clientVersion()
        val visitor = innerTube.getMusicVisitorData()
        val payload = buildJsonObject {
            for ((k, v) in body) put(k, v)
            put(
                "context",
                buildJsonObject {
                    put(
                        "client",
                        buildJsonObject {
                            put("clientName", CLIENT_NAME)
                            put("clientVersion", version)
                            put("hl", lang)
                            put("gl", Locale.getDefault().country.ifEmpty { "US" })
                            if (!visitor.isNullOrEmpty()) put("visitorData", visitor)
                        },
                    )
                    put("user", buildJsonObject {})
                },
            )
        }
        var url = "$ENDPOINT_BASE$endpoint?prettyPrint=false&hl=$lang"
        if (query.isNotEmpty()) url += "&$query"

        val headers = linkedMapOf(
            "Referer" to "https://music.youtube.com/",
            "X-YouTube-Client-Name" to CLIENT_NAME_ID,
            "X-YouTube-Client-Version" to version,
        )
        if (!visitor.isNullOrEmpty()) headers["X-Goog-Visitor-Id"] = visitor

        val raw = innerTube.postYoutube(url, payload.toString(), headers)
        if (visitor.isNullOrEmpty()) {
            val head = raw.take(8192)
            val marker = "\"visitorData\":\""
            val at = head.indexOf(marker)
            if (at >= 0) {
                val start = at + marker.length
                val end = head.indexOf('"', start)
                if (end > start) innerTube.setMusicVisitorData(head.substring(start, end))
            }
        }
        return json.parseToJsonElement(raw).jsonObject
    }

    private fun continuationQuery(token: String): String {
        val sb = StringBuilder()
        for (c in token) {
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in charArrayOf('-', '_', '.', '~', '%')) {
                sb.append(c)
            } else {
                val bytes = c.toString().toByteArray(Charsets.UTF_8)
                for (b in bytes) sb.append("%%%02X".format(Locale.US, b))
            }
        }
        val t = sb.toString()
        return "ctoken=$t&continuation=$t&type=next"
    }

    private fun clientVersion(): String {
        val dt = Instant.now().minus(3, ChronoUnit.DAYS).atOffset(ZoneOffset.UTC)
        return if (dt.year < 2025) FALLBACK_VERSION else "1.%04d%02d%02d.01.00".format(Locale.US, dt.year, dt.monthValue, dt.dayOfMonth)
    }

    private class TtlCache<T>(private val ttlMs: Long, private val maxSize: Int) {
        private data class Entry<T>(val atMs: Long, val value: T)
        private val map = object : LinkedHashMap<String, Entry<T>>(maxSize, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry<T>>?): Boolean =
                size > maxSize
        }

        @Synchronized
        fun get(key: String): T? {
            val e = map[key] ?: return null
            if (System.currentTimeMillis() - e.atMs > ttlMs) {
                map.remove(key)
                return null
            }
            return e.value
        }

        @Synchronized
        fun put(key: String, value: T) {
            map[key] = Entry(System.currentTimeMillis(), value)
        }
    }

    companion object {
        private const val ENDPOINT_BASE = "https://music.youtube.com/youtubei/v1/"
        private const val CLIENT_NAME = "WEB_REMIX"
        private const val CLIENT_NAME_ID = "67"
        private const val FALLBACK_VERSION = "1.20251110.01.00"

        private const val PARAMS_SONGS = "EgWKAQIIAWoMEA4QChADEAQQCRAF"
        private const val PARAMS_ALBUMS = "EgWKAQIYAWoMEA4QChADEAQQCRAF"
        private const val PARAMS_ARTISTS = "EgWKAQIgAWoMEA4QChADEAQQCRAF"
        private const val PARAMS_FEATURED_PLAYLISTS = "EgeKAQQoADgBagwQDhAKEAMQBBAJEAU%3D"
        private const val PARAMS_COMMUNITY_PLAYLISTS = "EgeKAQQoAEABagwQDhAKEAMQBBAJEAU%3D"
    }
}
