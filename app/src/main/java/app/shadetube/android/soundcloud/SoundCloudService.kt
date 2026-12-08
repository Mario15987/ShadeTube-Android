package app.shadetube.android.soundcloud

import app.shadetube.android.core.HttpClient
import app.shadetube.android.core.HttpResult
import app.shadetube.android.core.SecureStore
import app.shadetube.android.model.Album
import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import app.shadetube.android.model.formatDurationMs
import app.shadetube.android.soundcloud.SoundCloudParser.str
import app.shadetube.android.youtube.AltSourceClient
import app.shadetube.android.youtube.AudioStreamInfo
import app.shadetube.android.youtube.ResolvedTrack
import app.shadetube.android.youtube.TrackMatcher
import app.shadetube.android.youtube.TrackQuery
import app.shadetube.android.youtube.VideoSearchItem
import app.shadetube.android.youtube.YouTubeMatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Request
import java.util.Locale
import kotlin.math.abs

sealed interface SoundCloudResolvedEntity {
    data class TrackEntity(val track: Track) : SoundCloudResolvedEntity
    data class PlaylistEntity(val uri: String) : SoundCloudResolvedEntity
    data class AlbumEntity(val uri: String) : SoundCloudResolvedEntity
    data class ArtistEntity(val uri: String) : SoundCloudResolvedEntity
}

sealed interface SoundCloudStreamResult {
    data class Playable(
        val resolved: ResolvedTrack,
        val isPreview: Boolean,
    ) : SoundCloudStreamResult

    data class Unavailable(
        val reason: SoundCloudUnavailableReason,
        val message: String,
    ) : SoundCloudStreamResult
}

/**
 * Full-featured SoundCloud v2 catalog, recommendation, URL resolver, and audio streaming service.
 *
 * - Routes every HTTP call through [HttpClient] (automatically obeying HTTP/SOCKS5h proxy settings).
 * - Automatically discovers & caches a valid anonymous `client_id` (12h TTL, auto-refreshes on 401/403).
 * - Supports optional user-supplied `client_id` and `oauth_token` encrypted in [SecureStore] (Android Keystore).
 */
class SoundCloudService(
    private val http: HttpClient,
    private val secureStore: SecureStore,
    private val altSource: AltSourceClient,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val clientIdMutex = Mutex()
    private var scrapedClientId: String = ""
    private var scrapedAtMs: Long = 0L

    fun getCustomClientId(): String = secureStore.getSecret(KEY_SC_CLIENT_ID).orEmpty().trim()
    fun getOAuthToken(): String = secureStore.getSecret(KEY_SC_OAUTH_TOKEN).orEmpty().trim()

    fun saveCredentials(clientId: String, oauthToken: String) {
        val cleanId = clientId.trim()
        val cleanToken = oauthToken.trim().removePrefix("OAuth ").removePrefix("Bearer ").trim()
        if (cleanId.isEmpty()) secureStore.removeSecret(KEY_SC_CLIENT_ID)
        else secureStore.putSecret(KEY_SC_CLIENT_ID, cleanId)

        if (cleanToken.isEmpty()) secureStore.removeSecret(KEY_SC_OAUTH_TOKEN)
        else secureStore.putSecret(KEY_SC_OAUTH_TOKEN, cleanToken)
    }

    // ==================== HOME / CHARTS ====================

    suspend fun home(): List<Shelf> = withContext(Dispatchers.IO) {
        coroutineScope {
            val trendingDeferred = async { fetchCharts("soundcloud:genres:all-music", limit = 16) }
            val electronicDeferred = async { fetchCharts("soundcloud:genres:electronic", limit = 14) }
            val hipHopDeferred = async { fetchCharts("soundcloud:genres:hiphoprap", limit = 14) }
            val ambientDeferred = async { fetchCharts("soundcloud:genres:ambient", limit = 14) }
            val setsDeferred = async { searchCollections("dj mix set", albumsOnly = false, limit = 12) }

            buildList {
                val trending = trendingDeferred.await()
                if (trending.isNotEmpty()) {
                    add(tracksToShelf("sc_trending", "SoundCloud Trending", "CHARTS", trending))
                }
                val sets = setsDeferred.await().map { it.playlist }
                if (sets.isNotEmpty()) {
                    add(
                        Shelf(
                            id = "sc_sets",
                            title = "Sets & Mixes",
                            label = "SOUNDCLOUD",
                            items = sets.map { pl ->
                                val dur = if (pl.durationMs > 0L) " • ${formatDurationMs(pl.durationMs.toInt().coerceAtLeast(0))}" else ""
                                CardItem(
                                    kind = CardKind.PLAYLIST,
                                    id = pl.id,
                                    title = pl.name,
                                    subtitle = "${pl.ownerName}$dur",
                                    images = pl.images,
                                )
                            },
                        ),
                    )
                }
                val electronic = electronicDeferred.await()
                if (electronic.isNotEmpty()) {
                    add(tracksToShelf("sc_electronic", "Electronic & Club", "SOUNDCLOUD", electronic))
                }
                val hipHop = hipHopDeferred.await()
                if (hipHop.isNotEmpty()) {
                    add(tracksToShelf("sc_hiphop", "Hip-Hop & Rap", "SOUNDCLOUD", hipHop))
                }
                val ambient = ambientDeferred.await()
                if (ambient.isNotEmpty()) {
                    add(tracksToShelf("sc_ambient", "Ambient & Lo-Fi", "SOUNDCLOUD", ambient))
                }
            }
        }
    }

    suspend fun fetchCharts(genreUrn: String = "soundcloud:genres:all-music", limit: Int = 20): List<Track> =
        withContext(Dispatchers.IO) {
            val encGenre = HttpClient.urlEncode(genreUrn)
            val body = apiGet("/charts?kind=top&genre=$encGenre&limit=$limit") ?: return@withContext emptyList()
            SoundCloudParser.parseTracksCollectionJson(body)
        }

    // ==================== SEARCH ====================

    suspend fun search(query: String, limit: Int = 20): SearchResults = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isEmpty()) return@withContext SearchResults()
        coroutineScope {
            val tracksDef = async { searchTracks(clean, limit) }
            val artistsDef = async { searchUsers(clean, limit.coerceAtMost(15)) }
            val playlistsDef = async { searchCollections(clean, albumsOnly = false, limit = limit.coerceAtMost(15)) }
            val albumsDef = async { searchCollections(clean, albumsOnly = true, limit = limit.coerceAtMost(15)) }

            val tracks = tracksDef.await()
            val artists = artistsDef.await()
            val playlists = playlistsDef.await().map { it.playlist }
            val albums = albumsDef.await().map { it.album }
            SoundCloudParser.buildSearchResults(tracks, artists, playlists, albums)
        }
    }

    suspend fun searchTracks(query: String, limit: Int = 20): List<Track> = withContext(Dispatchers.IO) {
        val enc = HttpClient.urlEncode(query.trim())
        val body = apiGet("/search/tracks?q=$enc&limit=$limit") ?: return@withContext emptyList()
        SoundCloudParser.parseTracksCollectionJson(body)
    }

    private suspend fun searchUsers(query: String, limit: Int): List<app.shadetube.android.model.Artist> {
        val enc = HttpClient.urlEncode(query.trim())
        val body = apiGet("/search/users?q=$enc&limit=$limit") ?: return emptyList()
        return SoundCloudParser.parseUsersCollectionJson(body)
    }

    private suspend fun searchCollections(query: String, albumsOnly: Boolean, limit: Int): List<SoundCloudCollection> {
        val enc = HttpClient.urlEncode(query.trim())
        val ep = if (albumsOnly) "/search/albums" else "/search/playlists_without_albums"
        val body = apiGet("$ep?q=$enc&limit=$limit") ?: return emptyList()
        return SoundCloudParser.parseCollectionsJson(body)
    }

    // ==================== ENTITIES (TRACK / PLAYLIST / ALBUM / ARTIST) ====================

    suspend fun trackById(uriOrId: String): Track? = withContext(Dispatchers.IO) {
        val numId = SoundCloudParser.extractNumericId(uriOrId) ?: return@withContext null
        val body = apiGet("/tracks/$numId") ?: return@withContext null
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return@withContext null
        SoundCloudParser.parseTrack(obj)
    }

    suspend fun hydrateTracksByIds(ids: List<Long>): List<Track> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyList()
        val out = mutableListOf<Track>()
        for (chunk in ids.distinct().chunked(50)) {
            val joined = chunk.joinToString(",")
            val body = apiGet("/tracks?ids=$joined") ?: continue
            out.addAll(SoundCloudParser.parseTracksCollectionJson(body))
        }
        out
    }

    suspend fun playlist(uri: String): Pair<Playlist, List<Track>> = withContext(Dispatchers.IO) {
        val numId = SoundCloudParser.extractNumericId(uri)
            ?: throw IllegalArgumentException("Invalid SoundCloud playlist ID: $uri")
        val body = apiGet("/playlists/$numId?representation=full")
            ?: throw IllegalStateException("SoundCloud playlist unavailable")
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw IllegalStateException("Failed to parse SoundCloud playlist")
        val col = SoundCloudParser.parseCollection(obj)
            ?: throw IllegalStateException("SoundCloud playlist is empty or private")
        val fullTracks = hydrateCollectionTracks(col)
        val totalDuration = col.playlist.durationMs.takeIf { it > 0L }
            ?: fullTracks.sumOf { it.durationMs.toLong() }
        val updatedPl = col.playlist.copy(
            id = if (SoundCloudParser.isAlbumId(uri)) SoundCloudParser.albumId(numId) else SoundCloudParser.playlistId(numId),
            totalTracks = maxOf(col.playlist.totalTracks, fullTracks.size),
            durationMs = totalDuration,
        )
        updatedPl to fullTracks
    }

    suspend fun album(uri: String): Album = withContext(Dispatchers.IO) {
        val numId = SoundCloudParser.extractNumericId(uri)
            ?: throw IllegalArgumentException("Invalid SoundCloud album ID: $uri")
        val body = apiGet("/playlists/$numId?representation=full")
            ?: throw IllegalStateException("SoundCloud album unavailable")
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw IllegalStateException("Failed to parse SoundCloud album")
        val col = SoundCloudParser.parseCollection(obj)
            ?: throw IllegalStateException("SoundCloud album is empty or private")
        val fullTracks = hydrateCollectionTracks(col).mapIndexed { idx, t ->
            t.copy(trackNumber = idx + 1)
        }
        col.album.copy(
            id = SoundCloudParser.albumId(numId),
            totalTracks = maxOf(col.album.totalTracks, fullTracks.size),
            tracks = fullTracks,
        )
    }

    suspend fun artistPage(uri: String): ArtistPageData = withContext(Dispatchers.IO) {
        val numId = SoundCloudParser.extractNumericId(uri)
            ?: throw IllegalArgumentException("Invalid SoundCloud artist ID: $uri")
        coroutineScope {
            val userDef = async { apiGet("/users/$numId") }
            val tracksDef = async { apiGet("/users/$numId/tracks?limit=30") }
            val albumsDef = async { apiGet("/users/$numId/albums?limit=20") }
            val playlistsDef = async { apiGet("/users/$numId/playlists_without_albums?limit=20") }
            val relatedDef = async { apiGet("/users/$numId/relatedartists?limit=12") }

            val userBody = userDef.await() ?: throw IllegalStateException("SoundCloud artist unavailable")
            val userObj = runCatching { json.parseToJsonElement(userBody).jsonObject }.getOrNull()
                ?: throw IllegalStateException("Failed to parse SoundCloud artist")
            val meta = SoundCloudParser.parseUser(userObj)
                ?: throw IllegalStateException("SoundCloud artist not found")

            val tracks = tracksDef.await()?.let(SoundCloudParser::parseTracksCollectionJson).orEmpty()
            val albums = albumsDef.await()?.let(SoundCloudParser::parseCollectionsJson).orEmpty().map { it.album }
            val playlists = playlistsDef.await()?.let(SoundCloudParser::parseCollectionsJson).orEmpty().map { it.playlist }
            val similar = relatedDef.await()?.let(SoundCloudParser::parseUsersCollectionJson).orEmpty()

            ArtistPageData(
                artist = meta.artist,
                banner = meta.banner,
                followers = meta.followers,
                verified = meta.verified,
                bio = meta.bio,
                topTracks = tracks,
                albums = albums,
                similar = similar,
                playlists = playlists,
            )
        }
    }

    // ==================== RELATED TRACKS (RADIO / AUTOPLAY / AI DJ) ====================

    suspend fun relatedTracks(trackUriOrId: String, limit: Int = 25): List<Track> = withContext(Dispatchers.IO) {
        val numId = SoundCloudParser.extractNumericId(trackUriOrId) ?: return@withContext emptyList()
        val body = apiGet("/tracks/$numId/related?limit=$limit") ?: return@withContext emptyList()
        SoundCloudParser.parseTracksCollectionJson(body)
    }

    // ==================== LINK RESOLUTION ====================

    suspend fun resolveUrl(rawUrl: String): SoundCloudResolvedEntity? = withContext(Dispatchers.IO) {
        var targetUrl = rawUrl.trim()
        if (targetUrl.isEmpty()) return@withContext null

        // Unwrap SoundCloud short links (on.soundcloud.com / snd.sc) via HTTP redirect
        val lower = targetUrl.lowercase(Locale.ROOT)
        if ("on.soundcloud.com/" in lower || "snd.sc/" in lower) {
            targetUrl = followRedirect(targetUrl) ?: targetUrl
        }
        // Normalize mobile subdomain
        targetUrl = targetUrl.replace("://m.soundcloud.com/", "://soundcloud.com/", ignoreCase = true)

        val enc = HttpClient.urlEncode(targetUrl)
        val body = apiGet("/resolve?url=$enc") ?: return@withContext null
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return@withContext null
        val kind = obj.str("kind").lowercase(Locale.ROOT)
        return@withContext when (kind) {
            "track" -> SoundCloudParser.parseTrack(obj)?.let { SoundCloudResolvedEntity.TrackEntity(it) }
            "playlist" -> SoundCloudParser.parseCollection(obj)?.let { col ->
                if (col.isAlbum) SoundCloudResolvedEntity.AlbumEntity(col.id)
                else SoundCloudResolvedEntity.PlaylistEntity(col.id)
            }
            "user" -> SoundCloudParser.parseUser(obj)?.let { SoundCloudResolvedEntity.ArtistEntity(it.artist.id) }
            else -> null
        }
    }

    // ==================== DIRECT PLAYBACK STREAMING ====================

    suspend fun resolveDirectStream(
        track: Track,
        allowPreviews: Boolean,
    ): SoundCloudStreamResult = withContext(Dispatchers.IO) {
        val numId = SoundCloudParser.extractNumericId(track.id)
            ?: return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.DELETED_OR_PRIVATE,
                "Invalid SoundCloud track ID",
            )
        val cid = getClientId(forceRefresh = false)
        if (cid.isEmpty()) {
            return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.NETWORK_ERROR,
                "SoundCloud client_id unavailable (check network/proxy or set custom Client ID)",
            )
        }

        val trackResp = apiGetWithStatus("/tracks/$numId")
        if (trackResp.statusCode == 404 || trackResp.statusCode == 410) {
            return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.DELETED_OR_PRIVATE,
                "SoundCloud track was removed or is private",
            )
        }
        if (trackResp.statusCode == 403 || trackResp.statusCode == 451) {
            return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.GEO_BLOCKED,
                "SoundCloud track is region-blocked",
            )
        }
        if (!trackResp.isSuccess) {
            return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.NETWORK_ERROR,
                "SoundCloud API error (HTTP ${trackResp.statusCode})",
            )
        }

        val obj = runCatching { json.parseToJsonElement(trackResp.body).jsonObject }.getOrNull()
            ?: return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.NO_STREAM,
                "Invalid SoundCloud track response",
            )

        val availability = SoundCloudParser.evaluateAvailability(obj)
        if (availability == SoundCloudAvailability.GEO_BLOCKED) {
            return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.GEO_BLOCKED,
                "Region-blocked on SoundCloud",
            )
        }
        if (availability == SoundCloudAvailability.UNAVAILABLE) {
            return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.DELETED_OR_PRIVATE,
                "Track unavailable for streaming on SoundCloud",
            )
        }
        if (availability == SoundCloudAvailability.PREVIEW_ONLY && !allowPreviews) {
            return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.PREVIEW_ONLY,
                "SoundCloud Go+ preview only (30s)",
            )
        }

        val transcoding = SoundCloudParser.pickBestProgressiveTranscoding(obj, allowSnipped = allowPreviews)
            ?: return@withContext SoundCloudStreamResult.Unavailable(
                if (availability == SoundCloudAvailability.PREVIEW_ONLY) {
                    SoundCloudUnavailableReason.PREVIEW_ONLY
                } else {
                    SoundCloudUnavailableReason.NO_STREAM
                },
                if (availability == SoundCloudAvailability.PREVIEW_ONLY) {
                    "SoundCloud Go+ preview only (30s)"
                } else {
                    "No progressive audio stream available on SoundCloud"
                },
            )

        val resolvedUrl = resolveTranscodingUrl(transcoding.url, obj.str("track_authorization"))
            ?: return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.NO_STREAM,
                "Failed to resolve SoundCloud stream URL",
            )

        val contentLen = altSource.probeStream(resolvedUrl, transcoding.codec)
        if (contentLen < 0L) {
            return@withContext SoundCloudStreamResult.Unavailable(
                SoundCloudUnavailableReason.NETWORK_ERROR,
                "SoundCloud media CDN refused stream",
            )
        }

        val now = System.currentTimeMillis()
        val durMs = if (transcoding.snipped) {
            obj.int("duration").takeIf { it > 0 } ?: 30_000
        } else {
            obj.int("full_duration").takeIf { it > 0 } ?: obj.int("duration")
        }
        val match = YouTubeMatch(
            videoId = track.id,
            title = obj.str("title").ifEmpty { track.name },
            channel = (obj["user"] as? JsonObject)?.str("username").orEmpty().ifEmpty { track.artistLine },
            durationSec = durMs / 1000,
            score = 100.0,
            manual = false,
            thumbnailUrl = SoundCloudParser.artworkImages(obj.str("artwork_url")).firstOrNull()?.url
                ?: track.album.images.firstOrNull()?.url.orEmpty(),
        )
        val stream = AudioStreamInfo(
            url = resolvedUrl,
            contentLength = contentLen,
            mimeType = transcoding.mimeType.ifEmpty { "audio/mpeg" },
            codec = transcoding.codec,
            bitrateKbps = if (transcoding.quality == "hq") 256 else 128,
            itag = 0,
            expiresAtMs = now + 25 * 60_000L,
            source = if (transcoding.snipped) "soundcloud_preview" else SoundCloudParser.SOURCE_TAG,
            fetchedAtMs = now,
        )
        SoundCloudStreamResult.Playable(
            resolved = ResolvedTrack(match, stream),
            isPreview = transcoding.snipped,
        )
    }

    // ==================== FALLBACK RESOLVER FOR SPOTIFY / YTM TRACKS ====================

    suspend fun resolveFallbackForTrack(
        track: Track,
        matcher: TrackMatcher,
        allowPreviews: Boolean = false,
    ): ResolvedTrack? = withContext(Dispatchers.IO) {
        val query = "${track.artists.firstOrNull()?.name.orEmpty()} ${track.name}".trim()
        if (query.isEmpty()) return@withContext null
        val enc = HttpClient.urlEncode(query)
        val body = apiGet("/search/tracks?q=$enc&limit=20") ?: return@withContext null
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return@withContext null
        val collection = root["collection"] as? JsonArray ?: return@withContext null

        val candidates = mutableListOf<Pair<JsonObject, VideoSearchItem>>()
        for (el in collection) {
            val o = el as? JsonObject ?: continue
            val avail = SoundCloudParser.evaluateAvailability(o)
            if (avail == SoundCloudAvailability.GEO_BLOCKED || avail == SoundCloudAvailability.UNAVAILABLE) continue
            if (avail == SoundCloudAvailability.PREVIEW_ONLY && !allowPreviews) continue
            val trans = SoundCloudParser.pickBestProgressiveTranscoding(o, allowSnipped = allowPreviews) ?: continue
            val durMs = o.int("duration")
            if (!trans.snipped && track.durationMs > 0 && abs(durMs - track.durationMs) > 4_000) continue
            val title = o.str("title")
            val user = (o["user"] as? JsonObject)?.str("username").orEmpty()
            val id = o.long("id")
            if (id <= 0L || title.isEmpty()) continue
            candidates.add(
                o to VideoSearchItem(
                    videoId = SoundCloudParser.trackId(id),
                    title = title,
                    channelTitle = user,
                    durationSec = durMs / 1000,
                    thumbnailUrl = SoundCloudParser.artworkImages(o.str("artwork_url")).firstOrNull()?.url.orEmpty(),
                ),
            )
        }
        if (candidates.isEmpty()) return@withContext null

        val trackQuery = TrackQuery(
            title = track.name,
            artists = track.artists.map { it.name },
            durationMs = track.durationMs.takeIf { it > 0 },
            album = track.album.name,
        )
        val ranked = matcher.rank(trackQuery, candidates.map { it.second })
        val byVid = candidates.associate { it.second.videoId to it.first }

        for (cand in ranked) {
            if (cand.score < 70.0) break
            val obj = byVid[cand.video.videoId] ?: continue
            val trans = SoundCloudParser.pickBestProgressiveTranscoding(obj, allowSnipped = allowPreviews) ?: continue
            val streamUrl = resolveTranscodingUrl(trans.url, obj.str("track_authorization")) ?: continue
            val len = altSource.probeStream(streamUrl, trans.codec)
            if (len < 0L) continue

            val now = System.currentTimeMillis()
            return@withContext ResolvedTrack(
                match = YouTubeMatch(
                    videoId = cand.video.videoId,
                    title = cand.video.title,
                    channel = cand.video.channelTitle,
                    durationSec = cand.video.durationSec ?: 0,
                    score = cand.score,
                    manual = false,
                    thumbnailUrl = cand.video.thumbnailUrl,
                ),
                stream = AudioStreamInfo(
                    url = streamUrl,
                    contentLength = len,
                    mimeType = trans.mimeType.ifEmpty { "audio/mpeg" },
                    codec = trans.codec,
                    bitrateKbps = if (trans.quality == "hq") 256 else 128,
                    itag = 0,
                    expiresAtMs = now + 25 * 60_000L,
                    source = if (trans.snipped) "soundcloud_preview" else SoundCloudParser.SOURCE_TAG,
                    fetchedAtMs = now,
                ),
            )
        }
        null
    }

    // ==================== CONNECTION DIAGNOSTICS ====================

    suspend fun testConnection(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val customCid = getCustomClientId()
        val cid = getClientId(forceRefresh = customCid.isEmpty())
        if (cid.isEmpty()) {
            return@withContext false to "Could not acquire SoundCloud client_id (check network/proxy)"
        }
        val resp = apiGetWithStatus("/charts?kind=top&genre=soundcloud%3Agenres%3Aall-music&limit=3")
        val mode = if (customCid.isNotEmpty()) "custom Client ID" else "auto Client ID"
        val auth = if (getOAuthToken().isNotEmpty()) " + OAuth" else ""
        if (resp.isSuccess) {
            val count = SoundCloudParser.parseTracksCollectionJson(resp.body).size
            true to "SoundCloud OK ($mode$auth, $count chart tracks)"
        } else {
            false to "SoundCloud HTTP ${resp.statusCode} ($mode$auth)"
        }
    }

    // ==================== INTERNALS ====================

    private suspend fun hydrateCollectionTracks(col: SoundCloudCollection): List<Track> {
        if (col.missingTrackIds.isEmpty()) return col.tracks
        val fetched = hydrateTracksByIds(col.missingTrackIds)
        val byId = (col.tracks + fetched).associateBy { SoundCloudParser.extractNumericId(it.id) }
        val ordered = col.orderedTrackIds.mapNotNull { id -> byId[id] }
        return ordered.ifEmpty { col.tracks + fetched }
    }

    private suspend fun resolveTranscodingUrl(transcodingUrl: String, trackAuth: String): String? {
        val cid = getClientId(forceRefresh = false).ifEmpty { return null }
        val sep = if ('?' in transcodingUrl) '&' else '?'
        val url = buildString {
            append(transcodingUrl).append(sep).append("client_id=").append(HttpClient.urlEncode(cid))
            if (trackAuth.isNotEmpty()) append("&track_authorization=").append(HttpClient.urlEncode(trackAuth))
        }
        val resp = try {
            http.getLimited(url, buildHeaders(), maxBytes = 64 * 1024, timeoutMs = 8_000L)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (!resp.isSuccess) return null
        return runCatching { json.parseToJsonElement(resp.body).jsonObject.str("url") }
            .getOrDefault("")
            .takeIf { it.isNotEmpty() }
    }

    private suspend fun apiGet(pathAndQuery: String): String? {
        val resp = apiGetWithStatus(pathAndQuery)
        return if (resp.isSuccess) resp.body else null
    }

    private suspend fun apiGetWithStatus(pathAndQuery: String): HttpResult {
        var cid = getClientId(forceRefresh = false)
        if (cid.isEmpty()) {
            return HttpResult(statusCode = 0, body = "")
        }
        val first = doApiRequest(pathAndQuery, cid)
        if ((first.statusCode == 401 || first.statusCode == 403) && getCustomClientId().isEmpty()) {
            cid = getClientId(forceRefresh = true)
            if (cid.isNotEmpty()) {
                return doApiRequest(pathAndQuery, cid)
            }
        }
        return first
    }

    private suspend fun doApiRequest(pathAndQuery: String, cid: String): HttpResult {
        val sep = if ('?' in pathAndQuery) '&' else '?'
        val fullUrl = "$API_BASE$pathAndQuery${sep}client_id=${HttpClient.urlEncode(cid)}"
        return try {
            http.getLimited(
                url = fullUrl,
                headers = buildHeaders(),
                maxBytes = 4 * 1024 * 1024,
                timeoutMs = 10_000L,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            HttpResult(statusCode = 0, body = "")
        }
    }

    private fun buildHeaders(): Map<String, String> {
        val token = getOAuthToken()
        return if (token.isNotEmpty()) {
            mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json",
                "Authorization" to "OAuth $token",
            )
        } else {
            mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json",
            )
        }
    }

    private suspend fun getClientId(forceRefresh: Boolean): String {
        val custom = getCustomClientId()
        if (custom.isNotEmpty()) return custom

        return clientIdMutex.withLock {
            val now = System.currentTimeMillis()
            if (!forceRefresh && scrapedClientId.isNotEmpty() && now - scrapedAtMs < CLIENT_ID_TTL_MS) {
                return@withLock scrapedClientId
            }
            try {
                val page = http.getLimited(
                    "https://soundcloud.com/",
                    mapOf("User-Agent" to USER_AGENT),
                    maxBytes = 1 shl 20,
                    timeoutMs = 8_000L,
                )
                if (!page.isSuccess) return@withLock scrapedClientId
                val scripts = SCRIPT_REGEX.findAll(page.body).map { it.value }.toList().asReversed()
                for (scriptUrl in scripts.take(12)) {
                    val js = runCatching {
                        http.getLimited(
                            scriptUrl,
                            mapOf("User-Agent" to USER_AGENT),
                            maxBytes = 2 shl 20,
                            timeoutMs = 8_000L,
                        )
                    }.getOrNull() ?: continue
                    if (!js.isSuccess) continue
                    val m = CLIENT_ID_REGEX.find(js.body)
                    if (m != null) {
                        scrapedClientId = m.groupValues[1]
                        scrapedAtMs = now
                        return@withLock scrapedClientId
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            scrapedClientId
        }
    }

    private fun followRedirect(url: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .build()
            http.callFactory.newCall(req).execute().use { resp ->
                resp.request.url.toString()
            }
        }.getOrNull()
    }

    private fun tracksToShelf(id: String, title: String, label: String, tracks: List<Track>): Shelf =
        Shelf(
            id = id,
            title = title,
            label = label,
            items = tracks.map { t ->
                CardItem(
                    kind = CardKind.TRACK,
                    id = t.id,
                    title = t.name,
                    subtitle = t.artistLine,
                    images = t.album.images,
                    track = t,
                    artists = t.artists,
                )
            },
        )

    private fun JsonObject.int(key: String): Int =
        with(SoundCloudParser) { this@int.int(key) }

    private fun JsonObject.long(key: String): Long =
        with(SoundCloudParser) { this@long.long(key) }

    companion object {
        private const val API_BASE = "https://api-v2.soundcloud.com"
        private const val KEY_SC_CLIENT_ID = "soundcloud_client_id"
        private const val KEY_SC_OAUTH_TOKEN = "soundcloud_oauth_token"
        private const val CLIENT_ID_TTL_MS = 12L * 3600L * 1000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        private val SCRIPT_REGEX = Regex("""https://a-v2\.sndcdn\.com/assets/[^"'\s]+\.js""")
        private val CLIENT_ID_REGEX = Regex("""client_id\s*[:=]\s*["']([A-Za-z0-9]{32})["']""")
    }
}
