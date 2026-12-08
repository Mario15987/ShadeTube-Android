package app.shadetube.android.stats

import android.content.Context
import app.shadetube.android.core.HttpClient
import app.shadetube.android.db.ListeningPlayDao
import app.shadetube.android.db.ListeningPlayEntity
import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.Track
import app.shadetube.android.model.bestUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class StatsWindow(val days: Int) { DAYS_7(7), DAYS_30(30), ALL_TIME(0) }

data class RankedStatItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val imageUrl: String,
    val playCount: Int,
    val totalMs: Long,
)

data class ListeningStatsSummary(
    val totalPlays: Int = 0,
    val totalMs: Long = 0L,
    val uniqueTracks: Int = 0,
    val uniqueArtists: Int = 0,
    val topTracks: List<RankedStatItem> = emptyList(),
    val topArtists: List<RankedStatItem> = emptyList(),
    val topAlbums: List<RankedStatItem> = emptyList(),
    val heatmap7x24: Array<IntArray> = Array(7) { IntArray(24) }, // [dayOfWeek 0..6][hour 0..23]
)

data class WrappedSummary(
    val year: Int,
    val totalPlays: Int,
    val totalMinutes: Long,
    val topArtist: RankedStatItem?,
    val topTrack: RankedStatItem?,
    val topAlbum: RankedStatItem?,
    val topTracks: List<RankedStatItem>,
    val peakHour: Int,
    val listeningPersonality: String,
)

data class LocalSmartMix(
    val id: String,
    val title: String,
    val subtitle: String,
    val tracks: List<Track>,
)

// ==================== EQUAL EARTH WORLD MAP (assets/maps/world.bin + countries.tsv) ====================

data class MapPoint(val x: Float, val y: Float)

data class MapCountry(
    val code: String,
    val label: MapPoint,
    val rings: List<List<MapPoint>>,
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
) {
    val isPoint: Boolean get() = rings.isEmpty()
}

class WorldMapAtlas(
    val countries: List<MapCountry>,
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
    private val namesByCode: Map<String, Map<String, String>>,
) {
    fun countryName(code: String, lang: String = Locale.getDefault().language): String {
        val row = namesByCode[code.uppercase(Locale.ROOT)] ?: return code
        return row[lang.lowercase(Locale.ROOT)] ?: row["en"] ?: code
    }

    companion object {
        fun projectEqualEarth(lonDeg: Double, latDeg: Double): MapPoint {
            val a1 = 1.340264
            val a2 = -0.081106
            val a3 = 0.000893
            val a4 = 0.003796
            val m = sqrt(3.0) / 2.0
            val lambda = lonDeg.coerceIn(-180.0, 180.0) * Math.PI / 180.0
            val phi = latDeg.coerceIn(-90.0, 90.0) * Math.PI / 180.0
            val theta = asin(m * sin(phi))
            val t2 = theta * theta
            val t6 = t2 * t2 * t2
            val x = lambda * cos(theta) / (m * (a1 + 3 * a2 * t2 + t6 * (7 * a3 + 9 * a4 * t2)))
            val y = theta * (a1 + a2 * t2 + t6 * (a3 + a4 * t2))
            return MapPoint(x.toFloat(), (-y).toFloat())
        }

        fun loadFromAssets(context: Context): WorldMapAtlas? = runCatching {
            val bin = context.assets.open("maps/world.bin").use { it.readBytes() }
            val tsv = context.assets.open("maps/countries.tsv").bufferedReader().use { it.readText() }
            parse(bin, tsv)
        }.getOrNull()

        fun parse(bytes: ByteArray, countriesTsv: String): WorldMapAtlas? {
            if (bytes.size < 8) return null
            if (String(bytes, 0, 4, Charsets.ISO_8859_1) != "STWM" || bytes[4] != 1.toByte()) return null
            var pos = 5
            fun uv(): Long {
                var v = 0L
                var shift = 0
                while (shift < 64 && pos < bytes.size) {
                    val b = bytes[pos++].toInt() and 0xFF
                    v = v or ((b and 0x7F).toLong() shl shift)
                    if ((b and 0x80) == 0) return v
                    shift += 7
                }
                return 0L
            }
            fun sv(): Long {
                val v = uv()
                return (v ushr 1) xor -(v and 1L)
            }

            val units = uv()
            val count = uv().toInt()
            if (units <= 0 || count <= 0 || count > 1000) return null
            val perUnit = 1.0 / units.toDouble()

            var gMinX = Float.MAX_VALUE; var gMinY = Float.MAX_VALUE
            var gMaxX = -Float.MAX_VALUE; var gMaxY = -Float.MAX_VALUE
            val list = ArrayList<MapCountry>(count)

            for (i in 0 until count) {
                if (pos + 2 > bytes.size) break
                val rawCode = String(bytes, pos, 2, Charsets.ISO_8859_1)
                pos += 2
                val code = if (rawCode == "--") "" else rawCode
                val lx = sv(); val ly = sv()
                val label = projectEqualEarth(lx * perUnit, ly * perUnit)
                val ringCount = uv().toInt()
                var cMinX = Float.MAX_VALUE; var cMinY = Float.MAX_VALUE
                var cMaxX = -Float.MAX_VALUE; var cMaxY = -Float.MAX_VALUE
                val rings = ArrayList<List<MapPoint>>(ringCount)

                for (r in 0 until ringCount) {
                    val ptCount = uv().toInt()
                    val ring = ArrayList<MapPoint>(ptCount)
                    var x = 0L; var y = 0L
                    for (j in 0 until ptCount) {
                        x += sv(); y += sv()
                        val p = projectEqualEarth(x * perUnit, y * perUnit)
                        if (p.x < cMinX) cMinX = p.x
                        if (p.y < cMinY) cMinY = p.y
                        if (p.x > cMaxX) cMaxX = p.x
                        if (p.y > cMaxY) cMaxY = p.y
                        ring.add(p)
                    }
                    rings.add(ring)
                }
                if (rings.isEmpty()) {
                    cMinX = label.x; cMaxX = label.x; cMinY = label.y; cMaxY = label.y
                }
                if (cMinX < gMinX) gMinX = cMinX; if (cMinY < gMinY) gMinY = cMinY
                if (cMaxX > gMaxX) gMaxX = cMaxX; if (cMaxY > gMaxY) gMaxY = cMaxY
                list.add(MapCountry(code, label, rings, cMinX, cMinY, cMaxX, cMaxY))
            }

            // Parse countries.tsv: header "code\ttr\ten\t..."
            val names = mutableMapOf<String, Map<String, String>>()
            val lines = countriesTsv.lines().filter { it.isNotBlank() }
            if (lines.size >= 2) {
                val headers = lines.first().split('\t')
                for (l in lines.drop(1)) {
                    val cols = l.split('\t')
                    if (cols.isEmpty()) continue
                    val cc = cols[0].trim().uppercase(Locale.ROOT)
                    val map = mutableMapOf<String, String>()
                    for (idx in 1 until minOf(headers.size, cols.size)) {
                        val v = cols[idx].trim()
                        if (v.isNotEmpty()) map[headers[idx].trim().lowercase(Locale.ROOT)] = v
                    }
                    names[cc] = map
                }
            }

            return WorldMapAtlas(list, gMinX, gMinY, gMaxX, gMaxY, names)
        }
    }
}

/**
 * Full Listening Analytics, Yearly Wrapped, 7x24 Heatmap, Artist World Map,
 * History Import (Spotify ZIP/JSON, Last.fm, ListenBrainz), and Local Made For You (Daily Mixes & Daylist).
 */
class ListeningStatsRepository(
    private val context: Context,
    private val http: HttpClient,
    private val playDao: ListeningPlayDao,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val artistCountryCacheFile = java.io.File(context.cacheDir, "artist_countries.json")
    private val artistCountries = mutableMapOf<String, String>().apply {
        if (artistCountryCacheFile.exists()) {
            runCatching { putAll(json.decodeFromString<Map<String, String>>(artistCountryCacheFile.readText())) }
        }
    }

    val atlas: WorldMapAtlas? by lazy { WorldMapAtlas.loadFromAssets(context) }

    /**
     * Records a listening play if it passes ShadeTube's stream threshold (>=30s or >=50% for tracks <60s)
     * and Private Session is OFF.
     */
    suspend fun recordPlayIfQualified(
        accountId: String,
        track: Track,
        listenedMs: Long,
        privateSession: Boolean,
    ) = withContext(Dispatchers.IO) {
        if (privateSession) return@withContext
        val dur = track.durationMs.toLong()
        val qualified = listenedMs >= 30_000L || (dur in 5_000L..60_000L && listenedMs >= dur / 2L)
        if (!qualified) return@withContext
        playDao.insert(
            ListeningPlayEntity(
                accountId = accountId,
                trackId = track.id,
                songKey = normalizeSongKey(track.artistLine, track.name),
                title = track.name,
                artistName = track.artistLine,
                artistId = track.artists.firstOrNull()?.id.orEmpty(),
                albumName = track.album.name,
                albumId = track.album.id,
                imageUrl = track.album.images.bestUrl(320).orEmpty(),
                durationMs = track.durationMs,
                startedAtSec = (System.currentTimeMillis() - listenedMs) / 1000L,
                listenedMs = listenedMs,
                source = track.effectiveSource.ifEmpty { "live" },
            ),
        )
    }

    suspend fun computeSummary(accountId: String, window: StatsWindow): ListeningStatsSummary = withContext(Dispatchers.IO) {
        val plays = if (window == StatsWindow.ALL_TIME) {
            playDao.allForAccount(accountId)
        } else {
            val since = System.currentTimeMillis() / 1000L - window.days.toLong() * 86_400L
            playDao.since(accountId, since)
        }
        aggregatePlays(plays)
    }

    suspend fun computeYearlyWrapped(accountId: String, year: Int): WrappedSummary = withContext(Dispatchers.IO) {
        val zone = ZoneId.systemDefault()
        val startSec = LocalDateTime.of(year, 1, 1, 0, 0).atZone(zone).toEpochSecond()
        val endSec = LocalDateTime.of(year + 1, 1, 1, 0, 0).atZone(zone).toEpochSecond()
        val plays = playDao.allForAccount(accountId).filter { it.startedAtSec in startSec until endSec }
        val agg = aggregatePlays(plays)
        val hourTotals = IntArray(24)
        for (d in 0 until 7) for (h in 0 until 24) hourTotals[h] += agg.heatmap7x24[d][h]
        val peakHour = hourTotals.indices.maxByOrNull { hourTotals[it] } ?: 20
        val personality = when {
            peakHour in 0..4 || peakHour >= 22 -> "Night Owl"
            peakHour in 5..10 -> "Early Riser"
            agg.uniqueArtists > agg.totalPlays / 3 -> "Explorer"
            else -> "Loyalist"
        }
        WrappedSummary(
            year = year,
            totalPlays = agg.totalPlays,
            totalMinutes = agg.totalMs / 60_000L,
            topArtist = agg.topArtists.firstOrNull(),
            topTrack = agg.topTracks.firstOrNull(),
            topAlbum = agg.topAlbums.firstOrNull(),
            topTracks = agg.topTracks.take(5),
            peakHour = peakHour,
            listeningPersonality = personality,
        )
    }

    /**
     * Resolves ISO-2 country codes for the user's top artists via MusicBrainz (with local disk cache)
     * and returns play counts per country for rendering on the Equal Earth World Map.
     */
    suspend fun computeArtistWorldMapCounts(accountId: String): Map<String, Int> = withContext(Dispatchers.IO) {
        val summary = computeSummary(accountId, StatsWindow.ALL_TIME)
        val counts = mutableMapOf<String, Int>()
        var dirty = false
        for (artist in summary.topArtists.take(40)) {
            val key = artist.title.lowercase(Locale.ROOT)
            var cc = artistCountries[key]
            if (cc == null) {
                cc = lookupArtistCountryMusicBrainz(artist.title).orEmpty()
                artistCountries[key] = cc
                dirty = true
            }
            if (cc.length == 2) {
                counts[cc] = (counts[cc] ?: 0) + artist.playCount
            }
        }
        if (dirty) {
            runCatching { artistCountryCacheFile.writeText(json.encodeToString(kotlinx.serialization.serializer(), artistCountries)) }
        }
        counts
    }

    private suspend fun lookupArtistCountryMusicBrainz(artistName: String): String? {
        val url = "https://musicbrainz.org/ws/2/artist/?query=${HttpClient.urlEncode("artist:\"$artistName\"")}&limit=1&fmt=json"
        val resp = runCatching {
            http.getLimited(url, mapOf("User-Agent" to "ShadeTube/0.16.0"), maxBytes = 64 * 1024, timeoutMs = 6_000L)
        }.getOrNull() ?: return null
        if (!resp.isSuccess) return null
        val root = runCatching { json.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: return null
        val first = (root["artists"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        return (first["country"] as? JsonPrimitive)?.content?.uppercase(Locale.ROOT)?.takeIf { it.length == 2 }
    }

    /**
     * Generates Local Made For You collections purely from local Room history:
     * - Daylist (current local daypart)
     * - Daily Mixes 1..3 (artist co-occurrence clusters)
     * - Month Favorites, Rediscover, All-Time Best
     */
    suspend fun buildLocalMadeForYou(accountId: String): List<LocalSmartMix> = withContext(Dispatchers.IO) {
        val allPlays = playDao.allForAccount(accountId)
        if (allPlays.isEmpty()) return@withContext emptyList()
        val mixes = mutableListOf<LocalSmartMix>()
        val zone = ZoneId.systemDefault()
        val nowHour = LocalDateTime.now(zone).hour
        val (daypartName, hourRange) = daypartForHour(nowHour)

        // 1. Daylist for current time of day
        val daypartPlays = allPlays.filter {
            LocalDateTime.ofInstant(Instant.ofEpochSecond(it.startedAtSec), zone).hour in hourRange
        }
        if (daypartPlays.size >= 3) {
            val topDay = toTracksFromRanked(aggregatePlays(daypartPlays).topTracks, allPlays, 25)
            mixes.add(LocalSmartMix("daylist", "Daylist • $daypartName", "${topDay.size} tracks for this hour", topDay))
        }

        // 2. Daily Mixes 1..3 grouped by top artists
        val aggAll = aggregatePlays(allPlays)
        val topArtists = aggAll.topArtists.take(9)
        topArtists.chunked(3).forEachIndexed { idx, group ->
            val names = group.map { it.title }.toSet()
            val mixPlays = allPlays.filter { it.artistName in names }
            val tracks = toTracksFromRanked(aggregatePlays(mixPlays).topTracks, allPlays, 25)
            if (tracks.isNotEmpty()) {
                mixes.add(
                    LocalSmartMix(
                        id = "daily_mix_${idx + 1}",
                        title = "Daily Mix ${idx + 1}",
                        subtitle = group.joinToString(", ") { it.title },
                        tracks = tracks,
                    ),
                )
            }
        }

        // 3. Rediscover (played heavily > 60 days ago, not played in last 30 days)
        val nowSec = System.currentTimeMillis() / 1000L
        val recentKeys = allPlays.filter { it.startedAtSec >= nowSec - 30L * 86_400L }.map { it.songKey }.toSet()
        val olderPlays = allPlays.filter { it.startedAtSec < nowSec - 60L * 86_400L && it.songKey !in recentKeys }
        if (olderPlays.size >= 3) {
            val rediscover = toTracksFromRanked(aggregatePlays(olderPlays).topTracks, olderPlays, 25)
            mixes.add(LocalSmartMix("rediscover", "Rediscover", "Favorites you haven't played recently", rediscover))
        }

        // 4. All-Time Best
        val allTime = toTracksFromRanked(aggAll.topTracks, allPlays, 50)
        if (allTime.isNotEmpty()) {
            mixes.add(LocalSmartMix("all_time_best", "All-Time Best", "${aggAll.totalPlays} total streams", allTime))
        }
        mixes
    }

    // ==================== HISTORY IMPORTER (Spotify ZIP/JSON, Last.fm, ListenBrainz) ====================

    suspend fun importHistoryStream(accountId: String, fileName: String, input: InputStream): Result<Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                val imported = mutableListOf<ListeningPlayEntity>()
                if (fileName.endsWith(".zip", ignoreCase = true)) {
                    ZipInputStream(input).use { zis ->
                        while (true) {
                            val entry = zis.nextEntry ?: break
                            if (!entry.isDirectory && (entry.name.endsWith(".json", true) || entry.name.endsWith(".jsonl", true))) {
                                val text = zis.readBytes().toString(Charsets.UTF_8)
                                imported.addAll(parseHistoryPayload(accountId, entry.name, text))
                            }
                        }
                    }
                } else {
                    val text = input.bufferedReader().use { it.readText() }
                    imported.addAll(parseHistoryPayload(accountId, fileName, text))
                }
                if (imported.isNotEmpty()) {
                    imported.chunked(500).forEach { chunk -> playDao.insertAll(chunk) }
                }
                imported.size
            }
        }

    private fun toTracksFromRanked(
        ranked: List<RankedStatItem>,
        plays: List<ListeningPlayEntity>,
        limit: Int,
    ): List<Track> {
        val sampleByKey = plays.associateBy { it.songKey }
        return ranked.take(limit).mapNotNull { item ->
            val p = sampleByKey[item.id] ?: return@mapNotNull null
            Track(
                id = p.trackId,
                name = p.title,
                artists = listOf(ArtistRef(id = p.artistId, name = p.artistName)),
                album = AlbumRef(
                    id = p.albumId,
                    name = p.albumName,
                    images = if (p.imageUrl.isNotEmpty()) listOf(ImageRef(url = p.imageUrl)) else emptyList(),
                ),
                durationMs = p.durationMs,
                playable = true,
            )
        }
    }

    companion object {
        fun normalizeSongKey(artist: String, title: String): String =
            "${artist.trim().lowercase(Locale.ROOT)}|${title.trim().lowercase(Locale.ROOT)}"

        fun daypartForHour(hour: Int): Pair<String, IntRange> = when (hour) {
            in 5..8 -> "Early Morning" to 5..8
            in 9..11 -> "Morning" to 9..11
            in 12..14 -> "Midday" to 12..14
            in 15..17 -> "Afternoon" to 15..17
            in 18..21 -> "Evening" to 18..21
            else -> "Late Night" to (0..4)
        }

        fun aggregatePlays(plays: List<ListeningPlayEntity>): ListeningStatsSummary {
            if (plays.isEmpty()) return ListeningStatsSummary()
            val zone = ZoneId.systemDefault()
            val heatmap = Array(7) { IntArray(24) }
            val trackMap = mutableMapOf<String, Pair<ListeningPlayEntity, Pair<Int, Long>>>()
            val artistMap = mutableMapOf<String, Triple<String, Int, Long>>()
            val albumMap = mutableMapOf<String, Pair<ListeningPlayEntity, Pair<Int, Long>>>()
            var totalMs = 0L

            for (p in plays) {
                totalMs += p.listenedMs
                val ldt = LocalDateTime.ofInstant(Instant.ofEpochSecond(p.startedAtSec), zone)
                val dow = (ldt.dayOfWeek.value - 1).coerceIn(0, 6)
                heatmap[dow][ldt.hour]++

                val curT = trackMap[p.songKey]
                trackMap[p.songKey] = p to ((curT?.second?.first ?: 0) + 1 to (curT?.second?.second ?: 0L) + p.listenedMs)

                val aKey = p.artistName.lowercase(Locale.ROOT)
                val curA = artistMap[aKey]
                artistMap[aKey] = Triple(p.artistName, (curA?.second ?: 0) + 1, (curA?.third ?: 0L) + p.listenedMs)

                if (p.albumName.isNotEmpty()) {
                    val alKey = "${aKey}|${p.albumName.lowercase(Locale.ROOT)}"
                    val curAl = albumMap[alKey]
                    albumMap[alKey] = p to ((curAl?.second?.first ?: 0) + 1 to (curAl?.second?.second ?: 0L) + p.listenedMs)
                }
            }

            val topTracks = trackMap.entries.sortedByDescending { it.value.second.first }.take(50).map { (k, v) ->
                RankedStatItem(k, v.first.title, v.first.artistName, v.first.imageUrl, v.second.first, v.second.second)
            }
            val topArtists = artistMap.entries.sortedByDescending { it.value.second }.take(50).map { (k, v) ->
                RankedStatItem(k, v.first, "", "", v.second, v.third)
            }
            val topAlbums = albumMap.entries.sortedByDescending { it.value.second.first }.take(30).map { (k, v) ->
                RankedStatItem(k, v.first.albumName, v.first.artistName, v.first.imageUrl, v.second.first, v.second.second)
            }

            return ListeningStatsSummary(
                totalPlays = plays.size,
                totalMs = totalMs,
                uniqueTracks = trackMap.size,
                uniqueArtists = artistMap.size,
                topTracks = topTracks,
                topArtists = topArtists,
                topAlbums = topAlbums,
                heatmap7x24 = heatmap,
            )
        }

        fun parseHistoryPayload(accountId: String, fileName: String, text: String): List<ListeningPlayEntity> {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return emptyList()
            val out = mutableListOf<ListeningPlayEntity>()
            val json = Json { ignoreUnknownKeys = true }

            // ListenBrainz JSONL
            if (fileName.endsWith(".jsonl", true) || (!trimmed.startsWith("[") && trimmed.startsWith("{"))) {
                for (line in trimmed.lineSequence()) {
                    val obj = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: continue
                    val ts = (obj["listened_at"] as? JsonPrimitive)?.longOrNull ?: continue
                    val meta = obj["track_metadata"] as? JsonObject ?: continue
                    val title = (meta["track_name"] as? JsonPrimitive)?.content.orEmpty()
                    val artist = (meta["artist_name"] as? JsonPrimitive)?.content.orEmpty()
                    val album = (meta["release_name"] as? JsonPrimitive)?.content.orEmpty()
                    if (title.isNotEmpty() && artist.isNotEmpty()) {
                        out.add(
                            ListeningPlayEntity(
                                accountId = accountId,
                                trackId = "lb:${normalizeSongKey(artist, title).hashCode()}",
                                songKey = normalizeSongKey(artist, title),
                                title = title,
                                artistName = artist,
                                albumName = album,
                                startedAtSec = ts,
                                listenedMs = 180_000L,
                                source = "listenbrainz",
                            ),
                        )
                    }
                }
                return out
            }

            // Spotify Extended or Account Streaming History JSON array
            val arr = runCatching { json.parseToJsonElement(trimmed) as? JsonArray }.getOrNull() ?: return emptyList()
            val accFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                // Extended format: master_metadata_track_name, ms_played, ts (ISO-8601)
                val extTrack = (obj["master_metadata_track_name"] as? JsonPrimitive)?.content.orEmpty()
                if (extTrack.isNotEmpty()) {
                    val artist = (obj["master_metadata_album_artist_name"] as? JsonPrimitive)?.content.orEmpty()
                    val album = (obj["master_metadata_album_album_name"] as? JsonPrimitive)?.content.orEmpty()
                    val uri = (obj["spotify_track_uri"] as? JsonPrimitive)?.content.orEmpty()
                    val msPlayed = (obj["ms_played"] as? JsonPrimitive)?.longOrNull ?: 0L
                    val tsStr = (obj["ts"] as? JsonPrimitive)?.content.orEmpty()
                    val tsSec = runCatching { Instant.parse(tsStr).epochSecond }.getOrDefault(0L)
                    if (msPlayed >= 30_000L && tsSec > 0L) {
                        out.add(
                            ListeningPlayEntity(
                                accountId = accountId,
                                trackId = uri.ifEmpty { "sp_imp:${normalizeSongKey(artist, extTrack).hashCode()}" },
                                songKey = normalizeSongKey(artist, extTrack),
                                title = extTrack,
                                artistName = artist,
                                albumName = album,
                                startedAtSec = tsSec,
                                listenedMs = msPlayed,
                                source = "spotify",
                            ),
                        )
                    }
                    continue
                }
                // Account Data format: trackName, artistName, msPlayed, endTime ("YYYY-MM-DD HH:mm")
                val accTrack = (obj["trackName"] as? JsonPrimitive)?.content.orEmpty()
                if (accTrack.isNotEmpty()) {
                    val artist = (obj["artistName"] as? JsonPrimitive)?.content.orEmpty()
                    val msPlayed = (obj["msPlayed"] as? JsonPrimitive)?.longOrNull ?: 0L
                    val endTime = (obj["endTime"] as? JsonPrimitive)?.content.orEmpty()
                    val tsSec = runCatching {
                        LocalDateTime.parse(endTime, accFmt).atZone(ZoneId.of("UTC")).toEpochSecond()
                    }.getOrDefault(0L)
                    if (msPlayed >= 30_000L && tsSec > 0L) {
                        out.add(
                            ListeningPlayEntity(
                                accountId = accountId,
                                trackId = "sp_imp:${normalizeSongKey(artist, accTrack).hashCode()}",
                                songKey = normalizeSongKey(artist, accTrack),
                                title = accTrack,
                                artistName = artist,
                                startedAtSec = tsSec,
                                listenedMs = msPlayed,
                                source = "spotify",
                            ),
                        )
                    }
                }
            }
            return out
        }
    }
}
