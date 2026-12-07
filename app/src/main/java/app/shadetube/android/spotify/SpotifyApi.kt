package app.shadetube.android.spotify

import app.shadetube.android.core.HttpClient
import app.shadetube.android.model.Album
import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.Artist
import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.LIKED_SONGS_URI
import app.shadetube.android.model.Page
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.PlaylistTree
import app.shadetube.android.model.PodcastShowRef
import app.shadetube.android.model.PublicUserProfile
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import app.shadetube.android.model.UserProfile
import app.shadetube.android.model.UserSearchRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.math.BigInteger
import java.time.ZoneId
import java.util.Locale

data class LibraryPlaylistsResult(
    val playlists: List<Playlist>,
    val tree: PlaylistTree = PlaylistTree(),
)

class SpotifyApiException(
    val status: Int,
    message: String,
    val retryAfterSec: Int = 0,
) : Exception(message)

class SpotifyApi(
    private val http: HttpClient,
    private val hashRegistry: HashRegistry,
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    private var accessToken: String = ""
    private var spDc: String = ""
    private var username: String = ""
    private var tokenRenewer: (suspend (staleToken: String) -> String)? = null

    fun currentAccessToken(): String = synchronized(lock) { accessToken }

    fun setCredentials(accessToken: String, spDc: String) = synchronized(lock) {
        this.accessToken = accessToken
        this.spDc = spDc
    }

    fun setAccessToken(accessToken: String) = synchronized(lock) {
        this.accessToken = accessToken
    }

    fun clearCredentials() = synchronized(lock) {
        this.accessToken = ""
        this.spDc = ""
        this.username = ""
    }

    fun hasCredentials(): Boolean = synchronized(lock) { accessToken.isNotEmpty() }

    fun setTokenRenewer(renewer: suspend (staleToken: String) -> String) = synchronized(lock) {
        this.tokenRenewer = renewer
    }

    fun currentUsername(): String = synchronized(lock) { username }

    fun setUsername(name: String) = synchronized(lock) { username = name }

    suspend fun query(
        operationName: String,
        variables: JsonObject,
        acceptLanguage: String? = null,
    ): JsonObject {
        var (token, cookie) = synchronized(lock) { accessToken to spDc }
        if (token.isEmpty()) throw SpotifyApiException(401, "Spotify: not authenticated")
        var hash = hashRegistry.hash(operationName)
        if (hash.isEmpty()) throw SpotifyApiException(0, "Spotify $operationName: no persisted-query hash known")

        var healed = false
        var renewed = false
        while (true) {
            val body = buildJsonObject {
                put("variables", variables)
                put("operationName", operationName)
                put(
                    "extensions",
                    buildJsonObject {
                        put(
                            "persistedQuery",
                            buildJsonObject {
                                put("version", 1)
                                put("sha256Hash", hash)
                            },
                        )
                    },
                )
            }
            val headers = linkedMapOf(
                "Authorization" to "Bearer $token",
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "User-Agent" to SpotifyAuth.USER_AGENT,
                "App-Platform" to "WebPlayer",
            )
            if (cookie.isNotEmpty()) headers["Cookie"] = "sp_dc=$cookie;"
            if (!acceptLanguage.isNullOrEmpty()) headers["Accept-Language"] = acceptLanguage

            val resp = http.postJson(ENDPOINT, body.toString(), headers)
            if (resp.statusCode == 401 && !renewed) {
                renewed = true
                val renewer = synchronized(lock) { tokenRenewer }
                val fresh = renewer?.invoke(token).orEmpty()
                if (fresh.isNotEmpty() && fresh != token) {
                    token = fresh
                    continue
                }
            }

            val parsed = if (resp.isSuccess) {
                runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrNull()
            } else {
                null
            }
            val gqlErrors = parsed?.get("errors")?.let { it as? JsonArray }?.takeIf { it.isNotEmpty() }
            if (resp.isSuccess && gqlErrors == null) {
                val data = parsed?.get("data") as? JsonObject
                    ?: throw SpotifyApiException(resp.statusCode, "Spotify $operationName: no data")
                return data
            }

            val detail = gqlErrors?.toString() ?: resp.body
            val kind = HashRegistry.classifyFailure(resp.statusCode, detail)
            if (kind == QueryFailure.HashRejected && !healed) {
                healed = true
                val freshHash = hashRegistry.heal(operationName, hash)
                if (freshHash.isNotEmpty() && freshHash != hash) {
                    hash = freshHash
                    continue
                }
            }

            if (gqlErrors != null) {
                val msg = gqlErrors.firstOrNull()?.obj()?.str("message").orEmpty()
                throw SpotifyApiException(resp.statusCode, "Spotify $operationName: $msg")
            }
            val retryAfter = resp.header("Retry-After")?.trim()?.toIntOrNull()?.coerceIn(0, 86400) ?: 0
            throw SpotifyApiException(resp.statusCode, "Spotify $operationName HTTP ${resp.statusCode}", retryAfter)
        }
    }

    private suspend fun spclientGet(url: String): JsonObject {
        var (token, cookie) = synchronized(lock) { accessToken to spDc }
        if (token.isEmpty()) throw SpotifyApiException(401, "Spotify: not authenticated")
        val headers = linkedMapOf(
            "Authorization" to "Bearer $token",
            "Accept" to "application/json",
            "User-Agent" to SpotifyAuth.USER_AGENT,
            "App-Platform" to "WebPlayer",
            "Origin" to "https://open.spotify.com",
            "Referer" to "https://open.spotify.com/",
        )
        if (cookie.isNotEmpty()) headers["Cookie"] = "sp_dc=$cookie;"
        var resp = http.get(url, headers)
        if (resp.statusCode == 401) {
            val renewer = synchronized(lock) { tokenRenewer }
            val fresh = renewer?.invoke(token).orEmpty()
            if (fresh.isNotEmpty() && fresh != token) {
                headers["Authorization"] = "Bearer $fresh"
                resp = http.get(url, headers)
            }
        }
        if (!resp.isSuccess) {
            throw SpotifyApiException(resp.statusCode, "Spotify spclient HTTP ${resp.statusCode}")
        }
        if (resp.body.isBlank()) return buildJsonObject {}
        return runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrDefault(buildJsonObject {})
    }

    private suspend fun spclientPost(url: String, body: JsonObject): JsonObject {
        var (token, cookie) = synchronized(lock) { accessToken to spDc }
        if (token.isEmpty()) throw SpotifyApiException(401, "Spotify: not authenticated")
        val headers = linkedMapOf(
            "Authorization" to "Bearer $token",
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "User-Agent" to SpotifyAuth.USER_AGENT,
            "App-Platform" to "WebPlayer",
            "Origin" to "https://open.spotify.com",
            "Referer" to "https://open.spotify.com/",
        )
        if (cookie.isNotEmpty()) headers["Cookie"] = "sp_dc=$cookie;"
        var resp = http.postJson(url, body.toString(), headers)
        if (resp.statusCode == 401) {
            val renewer = synchronized(lock) { tokenRenewer }
            val fresh = renewer?.invoke(token).orEmpty()
            if (fresh.isNotEmpty() && fresh != token) {
                headers["Authorization"] = "Bearer $fresh"
                resp = http.postJson(url, body.toString(), headers)
            }
        }
        if (!resp.isSuccess) {
            throw SpotifyApiException(resp.statusCode, "Spotify spclient POST HTTP ${resp.statusCode}")
        }
        if (resp.body.isBlank()) return buildJsonObject {}
        return runCatching { json.parseToJsonElement(resp.body).jsonObject }.getOrDefault(buildJsonObject {})
    }

    suspend fun me(): UserProfile {
        val data = query("profileAttributes", buildJsonObject {})
        val p = data.obj("me")?.obj("profile") ?: return UserProfile()
        val sources = p.obj("avatar")?.arr("sources")
        val avatarUrl = sources?.lastOrNull()?.obj()?.str("url").orEmpty()
        val u = UserProfile(
            id = p.str("uri"),
            name = p.str("name"),
            username = p.str("username"),
            imageUrl = avatarUrl,
        )
        if (u.username.isNotEmpty()) setUsername(u.username)
        return u
    }

    suspend fun home(acceptLanguage: String = defaultAcceptLanguage()): List<Shelf> {
        val vars = buildJsonObject {
            put("homeEndUserIntegration", "INTEGRATION_WEB_PLAYER")
            put("timeZone", runCatching { ZoneId.systemDefault().id }.getOrDefault("UTC"))
            put("sp_t", "")
            put("facet", "")
            put("sectionItemsLimit", 12)
            put("includeEpisodeContentRatingsV2", false)
        }
        val data = query("home", vars, acceptLanguage)
        return parseHome(data)
    }

    suspend fun libraryPlaylists(): List<Playlist> = libraryPlaylistsWithTree().playlists

    /**
     * Upstream `spclient.wg.spotify.com/inspiredby-mix/v2/seed_to_playlist/<seedUri>` radio resolver.
     * Supports `spotify:track:*`, `spotify:artist:*`, `spotify:album:*`, `spotify:playlist:*`.
     * Returns the generated `spotify:playlist:...` URI, or null if Spotify serves no radio (404 / empty).
     */
    suspend fun radioPlaylist(seedUri: String): String? {
        if (!seedUri.startsWith("spotify:") || !seedUri.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == ':' }) {
            return null
        }
        val url = "https://spclient.wg.spotify.com/inspiredby-mix/v2/seed_to_playlist/$seedUri?response-format=json"
        val jsonObj = try {
            spclientGet(url)
        } catch (e: SpotifyApiException) {
            if (e.status == 404) return null
            throw e
        }
        val items = jsonObj.arr("mediaItems") ?: return null
        for (el in items) {
            val uri = el.obj()?.str("uri").orEmpty()
            if (uri.startsWith("spotify:playlist:")) return uri
        }
        return null
    }

    suspend fun libraryPlaylistsWithTree(): LibraryPlaylistsResult {
        val meUser = currentUsername()
        val out = mutableListOf<Playlist>()
        val seen = HashSet<String>()

        var offset = 0
        for (page in 0 until 20) {
            val data = try {
                query("libraryV3", libraryVariables("Playlists", offset, flatten = true))
            } catch (e: Exception) {
                if (page == 0) throw e
                break
            }
            val lib = data.obj("me")?.obj("libraryV3") ?: break
            val items = lib.arr("items") ?: break
            if (items.isEmpty()) break

            for (el in items) {
                val entry = el.obj() ?: continue
                val addedSec = isoToUnixSec(entry.obj("addedAt")?.str("isoString").orEmpty())
                val wrap = entry.obj("item") ?: continue
                val d = wrap.obj("data") ?: continue
                val tn = wrap.str("__typename")
                val p = if (tn.contains("PseudoPlaylist") || d.str("__typename") == "PseudoPlaylist") {
                    val uri = d.str("uri")
                    Playlist(
                        id = uri,
                        name = if (uri == LIKED_SONGS_URI) "Liked Songs" else d.str("name"),
                        totalTracks = d.int("count"),
                        images = imagesFrom(d.obj("image")?.arr("sources")),
                        ownerId = meUser,
                        addedAtSec = addedSec,
                    )
                } else {
                    if (d.str("__typename") != "Playlist") continue
                    playlistFrom(d, meUser).copy(countKnown = false, addedAtSec = addedSec)
                }
                if (p.id.isNotEmpty() && seen.add(p.id)) {
                    out.add(p)
                }
            }
            offset += items.size
            if (offset >= lib.int("totalCount")) break
        }

        // Fill playlist track counts & parse folder hierarchy from rootlist
        var tree = PlaylistTree()
        runCatching {
            val user = currentUsername().ifEmpty { me().username }
            if (user.isNotEmpty()) {
                val url = "$PLAYLIST_SERVICE/user/${HttpClient.urlEncode(user)}/rootlist" +
                    "?decorate=revision%2Clength%2Cattributes%2Ctimestamp%2Cowner%2Ccapabilities&bustCache=${System.currentTimeMillis()}"
                val root = spclientGet(url)
                val contents = root.obj("contents")
                val items = contents?.arr("items")
                val metas = contents?.arr("metaItems")
                if (items != null) {
                    val uris = items.mapNotNull { it.obj()?.str("uri")?.takeIf { u -> u.isNotEmpty() } }
                    tree = PlaylistTreeParser.parse(uris)
                }
                if (items != null && metas != null) {
                    val lengths = mutableMapOf<String, Int>()
                    val rows = items.indices.filter { idx ->
                        metas.size == items.size || items[idx].obj()?.str("uri")?.startsWith("spotify:playlist:") == true
                    }
                    if (rows.size == metas.size) {
                        for (k in rows.indices) {
                            val uri = items[rows[k]].obj()?.str("uri").orEmpty()
                            val metaObj = metas[k].obj()
                            if (uri.startsWith("spotify:playlist:") && metaObj != null) {
                                lengths[uri] = metaObj.int("length")
                            }
                        }
                    }
                    for (i in out.indices) {
                        val len = lengths[out[i].id]
                        if (len != null) {
                            out[i] = out[i].copy(totalTracks = len, countKnown = true)
                        }
                    }
                }
            }
        }
        return LibraryPlaylistsResult(out, tree)
    }

    suspend fun libraryAlbums(): List<Album> = libraryPaged("Albums") { albumFrom(it, withTracks = false) }

    suspend fun libraryArtists(): List<Artist> = libraryPaged("Artists") { artistFrom(it) }

    private suspend fun <T> libraryPaged(filter: String, parse: (JsonObject) -> T): List<T> {
        val out = mutableListOf<T>()
        val seen = HashSet<String>()
        var offset = 0
        for (page in 0 until 20) {
            val data = try {
                query("libraryV3", libraryVariables(filter, offset, flatten = false))
            } catch (e: Exception) {
                if (page == 0) throw e
                break
            }
            val lib = data.obj("me")?.obj("libraryV3") ?: break
            val items = lib.arr("items") ?: break
            if (items.isEmpty()) break
            for (el in items) {
                val d = el.obj()?.obj("item")?.obj("data") ?: continue
                val uri = d.str("uri")
                if (uri.isEmpty() || !seen.add(uri)) continue
                out.add(parse(d))
            }
            offset += items.size
            if (offset >= lib.int("totalCount")) break
        }
        return out
    }

    suspend fun savedTracks(offset: Int = 0, limit: Int = 50): Pair<Page<Track>, Playlist> {
        val vars = buildJsonObject {
            put("offset", offset)
            put("limit", limit)
            put("order", JsonNull)
        }
        val data = query("fetchLibraryTracks", vars)
        val tracksObj = data.obj("me")?.obj("library")?.obj("tracks")
        val total = tracksObj?.int("totalCount") ?: 0
        val items = tracksObj?.arr("items")
        val list = mutableListOf<Track>()
        if (items != null) {
            for (el in items) {
                val tw = el.obj()?.obj("track") ?: continue
                val d = tw.obj("data") ?: continue
                var t = trackFrom(d)
                if (t.id.isEmpty()) t = t.copy(id = tw.str("_uri"))
                if (t.id.isNotEmpty()) list.add(t)
            }
        }
        val raw = items?.size ?: 0
        val nextOffset = offset + raw
        val page = Page(
            items = list,
            offset = offset,
            total = total,
            nextOffset = nextOffset,
            hasMore = raw > 0 && nextOffset < total,
        )
        val meta = Playlist(id = LIKED_SONGS_URI, name = "Liked Songs", totalTracks = total)
        return page to meta
    }

    suspend fun playlistTracks(uri: String, offset: Int = 0, limit: Int = 100): Pair<Page<Track>, Playlist> {
        if (uri == LIKED_SONGS_URI) return savedTracks(offset, limit)
        val vars = buildJsonObject {
            put("uri", uri)
            put("offset", offset)
            put("limit", limit)
            put("enableWatchFeedEntrypoint", false)
        }
        val data = query("fetchPlaylist", vars)
        val pv2 = data.obj("playlistV2")
        val content = pv2?.obj("content")
        val meta = if (pv2 != null) {
            val base = playlistFrom(pv2, currentUsername())
            base.copy(
                id = base.id.ifEmpty { uri },
                description = plainText(base.description),
                totalTracks = content?.int("totalCount") ?: 0,
                countKnown = content != null,
            )
        } else {
            Playlist(id = uri, name = "")
        }

        val list = mutableListOf<Track>()
        val total = content?.int("totalCount") ?: 0
        val items = content?.arr("items")
        if (items != null) {
            for (el in items) {
                val itObj = el.obj() ?: continue
                val d = itObj.obj("itemV2")?.obj("data") ?: continue
                if (d.str("__typename") != "Track") continue
                val t = trackFrom(d).copy(uid = itObj.str("uid"))
                if (t.id.isNotEmpty()) list.add(t)
            }
            val raw = items.size
            val nextOffset = offset + raw
            return Page(list, offset, total, nextOffset, raw > 0 && nextOffset < total) to meta
        }
        return Page(list, offset, total, offset + list.size, false) to meta
    }

    suspend fun album(uri: String): Album {
        val vars = buildJsonObject {
            put("uri", uri)
            put("offset", 0)
            put("limit", 50)
        }
        val data = query("getAlbum", vars)
        val a = data.obj("albumUnion") ?: throw SpotifyApiException(404, "Album not found")
        return albumFrom(a, withTracks = true)
    }

    suspend fun artistPage(uri: String): ArtistPageData {
        val vars = buildJsonObject {
            put("uri", uri)
            put("locale", "")
            put("preReleaseV2", true)
        }
        val data = query("queryArtistOverview", vars)
        val a = data.obj("artistUnion") ?: throw SpotifyApiException(404, "Artist not found")
        if (a.str("__typename") == "NotFound") throw SpotifyApiException(404, "Artist not found")

        val profile = a.obj("profile")
        val artistId = a.str("uri").ifEmpty { uri }
        val artistName = profile?.str("name").orEmpty()
        val avatarImages = imagesFrom(a.obj("visuals")?.obj("avatarImage")?.arr("sources"))
        val artist = Artist(
            id = artistId,
            name = artistName,
            images = avatarImages,
            listenCount = a.obj("stats")?.long("monthlyListeners") ?: 0L,
        )
        val owner = ArtistRef(artistId, artistName)

        val stats = a.obj("stats")
        val verified = a.obj("onPlatformReputationTrait")?.obj("verification")?.bool("isVerified")
            ?: profile?.bool("verified") ?: false
        val banner = sizedImages(a.obj("headerImage")?.obj("data")?.arr("sources"))
            .ifEmpty { sizedImages(a.obj("visuals")?.obj("headerImage")?.arr("sources")) }
        val bio = biographyText(profile?.obj("biography")?.str("text").orEmpty())

        val disc = a.obj("discography")
        val topTracks = buildList {
            disc?.obj("topTracks")?.arr("items")?.forEach { el ->
                val itObj = el.obj() ?: return@forEach
                val d = itObj.obj("track") ?: itObj.obj("data") ?: return@forEach
                if (d.str("uri").isNotEmpty()) add(trackFrom(d))
            }
        }
        val popular = overviewReleases(disc?.obj("popularReleasesAlbums"), owner)
        var albums = overviewReleases(disc?.obj("albums"), owner)
        var singles = overviewReleases(disc?.obj("singles"), owner)
        if (albums.isEmpty() && singles.isEmpty()) {
            albums = popular.filter { it.primaryType != "Single" && it.primaryType != "EP" }
            singles = popular.filter { it.primaryType == "Single" || it.primaryType == "EP" }
        }

        val related = a.obj("relatedContent")
        val similar = buildList {
            related?.obj("relatedArtists")?.arr("items")?.forEach { el ->
                val d = el.obj()?.obj("data") ?: el.obj() ?: return@forEach
                if (d.str("uri").isNotEmpty()) add(artistFrom(d))
            }
        }
        val playlists = mutableListOf<Playlist>()
        val seenPl = HashSet<String>()
        for (group in listOf("featuringV2", "discoveredOnV2")) {
            related?.obj(group)?.arr("items")?.forEach { el ->
                val d = el.obj()?.obj("data") ?: return@forEach
                if (d.str("__typename") == "Playlist" && d.str("uri").isNotEmpty()) {
                    val p = playlistFrom(d).copy(description = plainText(d.str("description")), countKnown = false)
                    if (seenPl.add(p.id)) playlists.add(p)
                }
            }
        }

        return ArtistPageData(
            artist = artist,
            banner = banner,
            monthlyListeners = stats?.long("monthlyListeners") ?: 0L,
            followers = stats?.long("followers") ?: 0L,
            verified = verified,
            bio = bio,
            topTracks = topTracks,
            albums = albums,
            singles = singles,
            similar = similar,
            playlists = playlists,
        )
    }

    suspend fun search(queryText: String, limit: Int = 15): SearchResults = coroutineScope {
        val vars = buildJsonObject {
            put("searchTerm", queryText)
            put("offset", 0)
            put("limit", limit)
            put("numberOfTopResults", 5)
            put("includeAudiobooks", false)
            put("includeArtistHasConcertsField", false)
            put("includePreReleases", false)
            put("includeLocalConcertsField", false)
            put("includeAuthors", false)
        }
        val mainJob = async { query("searchDesktop", vars) }
        val podcastsJob = async { runCatching { searchPodcasts(queryText, 8) }.getOrDefault(emptyList()) }
        val usersJob = async { runCatching { searchUsers(queryText, 8) }.getOrDefault(emptyList()) }

        val data = mainJob.await()
        val s = data.obj("searchV2") ?: return@coroutineScope SearchResults()

        val tracks = collectSearch(s.obj("tracksV2"), "Track") { trackFrom(it) }
        val albums = collectSearch(s.obj("albumsV2"), "Album") { albumFrom(it, withTracks = false) }
        val artists = collectSearch(s.obj("artists"), "Artist") { artistFrom(it) }
        val playlists = collectSearch(s.obj("playlists"), "Playlist") {
            playlistFrom(it).copy(description = plainText(it.str("description")), countKnown = false)
        }
        val podcasts = collectSearch(s.obj("podcasts"), "Podcast") { podcastFrom(it) }
            .ifEmpty { podcastsJob.await() }
        val profiles = collectSearch(s.obj("users"), "User") { userSearchFrom(it) }
            .ifEmpty { usersJob.await() }

        var topResult = ""
        val topArr = s.obj("topResultsV2")?.arr("itemsV2")
        val firstTop = topArr?.firstOrNull()?.obj()?.obj("item")?.obj("data")
        if (firstTop != null) {
            val tn = firstTop.str("__typename")
            if (tn in setOf("Artist", "Track", "Album", "Playlist", "Podcast", "User")) {
                topResult = firstTop.str("uri")
            }
        }
        SearchResults(topResult, tracks, albums, artists, playlists, podcasts, profiles)
    }

    private suspend fun searchPodcasts(queryText: String, limit: Int): List<PodcastShowRef> {
        val vars = buildJsonObject {
            put("searchTerm", queryText)
            put("offset", 0)
            put("limit", limit)
            put("numberOfTopResults", 0)
            put("includeAudiobooks", false)
        }
        val data = query("searchPodcasts", vars)
        return collectSearch(data.obj("searchV2")?.obj("podcasts"), "Podcast") { podcastFrom(it) }
    }

    private suspend fun searchUsers(queryText: String, limit: Int): List<UserSearchRef> {
        val vars = buildJsonObject {
            put("searchTerm", queryText)
            put("offset", 0)
            put("limit", limit)
            put("numberOfTopResults", 0)
            put("includeAudiobooks", false)
        }
        val data = query("searchUsers", vars)
        return collectSearch(data.obj("searchV2")?.obj("users"), "User") { userSearchFrom(it) }
    }

    suspend fun publicUserProfile(usernameOrUri: String): PublicUserProfile {
        val user = usernameOrUri.removePrefix("spotify:user:")
        val enc = HttpClient.urlEncode(user)
        val profileObj = spclientGet(
            "$SPCLIENT_BASE/user-profile-view/v3/profile/$enc?playlist_limit=20&artist_limit=0&episode_limit=0&market=from_token",
        )
        val name = profileObj.str("name").ifEmpty { user }
        val imageUrl = profileObj.str("image_url")
        val followers = profileObj.long("followers_count")
        val following = profileObj.long("following_count")
        val playlists = mutableListOf<Playlist>()
        profileObj.arr("public_playlists")?.forEach { el ->
            val p = el.obj() ?: return@forEach
            val uri = p.str("uri")
            val title = p.str("name")
            if (uri.startsWith("spotify:playlist:") && title.isNotEmpty()) {
                val img = p.str("image_url").let { u ->
                    when {
                        u.startsWith("spotify:image:") -> "https://i.scdn.co/image/${u.removePrefix("spotify:image:")}"
                        u.startsWith("http") -> u
                        else -> ""
                    }
                }
                playlists.add(
                    Playlist(
                        id = uri,
                        name = title,
                        images = if (img.isNotEmpty()) listOf(ImageRef(img)) else emptyList(),
                        ownerId = user,
                        ownerName = p.str("owner_name").ifEmpty { name },
                        countKnown = false,
                    ),
                )
            }
        }
        return PublicUserProfile(
            id = "spotify:user:$user",
            username = user,
            name = name,
            imageUrl = imageUrl,
            followersCount = followers,
            followingCount = following,
            publicPlaylists = playlists,
        )
    }

    suspend fun trackById(uriOrId: String): Track? {
        val base62 = uriOrId.substringAfterLast(':')
        val gid = base62ToHex32(base62) ?: return null
        val obj = runCatching {
            spclientGet("$SPCLIENT_BASE/metadata/4/track/$gid?market=from_token")
        }.getOrNull() ?: return null
        val name = obj.str("name")
        if (name.isEmpty()) return null
        val artists = obj.arr("artist")?.mapNotNull { el ->
            val a = el.obj() ?: return@mapNotNull null
            val n = a.str("name")
            val agid = a.str("gid")
            val aid = hex32ToBase62(agid)?.let { "spotify:artist:$it" }.orEmpty()
            if (n.isEmpty()) null else ArtistRef(aid, n)
        }.orEmpty()
        val albumObj = obj.obj("album")
        val albumId = albumObj?.str("gid")?.let(::hex32ToBase62)?.let { "spotify:album:$it" }.orEmpty()
        val covers = albumObj?.obj("cover_group")?.arr("image")?.mapNotNull { el ->
            val im = el.obj() ?: return@mapNotNull null
            val fid = im.str("file_id")
            if (fid.isEmpty()) null else ImageRef("https://i.scdn.co/image/$fid", im.int("width"), im.int("height"))
        }.orEmpty()
        return Track(
            id = "spotify:track:$base62",
            name = name,
            artists = artists,
            album = AlbumRef(albumId, albumObj?.str("name").orEmpty(), covers),
            durationMs = obj.int("duration"),
            trackNumber = obj.int("number"),
            explicit = obj.bool("explicit") ?: false,
        )
    }

    // ---- Two-way Playlist Editing (Pathfinder + spclient proto4 JSON) ----

    suspend fun createPlaylist(name: String, description: String = ""): String {
        val user = currentUsername().ifEmpty { me().username }
        if (user.isEmpty() || name.isBlank()) throw SpotifyApiException(400, "Cannot create playlist: missing user or name")
        val createBody = buildJsonObject {
            put(
                "ops",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("kind", "UPDATE_LIST_ATTRIBUTES")
                            put(
                                "updateListAttributes",
                                buildJsonObject {
                                    put(
                                        "newAttributes",
                                        buildJsonObject {
                                            put(
                                                "values",
                                                buildJsonObject {
                                                    put("name", name.trim())
                                                    if (description.isNotBlank()) put("description", description.trim())
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }
        val created = spclientPost("$PLAYLIST_SERVICE/playlist", createBody)
        val uri = created.str("uri")
        if (!uri.startsWith("spotify:playlist:")) {
            throw SpotifyApiException(500, "Spotify createPlaylist returned no URI")
        }
        // Attach to top of user rootlist
        val addBody = listChangesPayload(
            buildJsonObject {
                put("kind", "ADD")
                put(
                    "add",
                    buildJsonObject {
                        put("addFirst", true)
                        put(
                            "items",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("uri", uri)
                                        put(
                                            "attributes",
                                            buildJsonObject {
                                                put("timestamp", System.currentTimeMillis().toString())
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    },
                )
            },
        )
        spclientPost("$PLAYLIST_SERVICE/user/${HttpClient.urlEncode(user)}/rootlist/changes", addBody)
        return uri
    }

    suspend fun updatePlaylistDetails(
        uri: String,
        name: String? = null,
        description: String? = null,
        coverJpegBytes: ByteArray? = null,
        removeCover: Boolean = false,
    ): Boolean {
        if (!uri.startsWith("spotify:playlist:")) return false
        val id = uri.substringAfterLast(':')
        var registeredPicture: String? = null
        if (coverJpegBytes != null && coverJpegBytes.isNotEmpty()) {
            val (token, _) = synchronized(lock) { accessToken to spDc }
            if (token.isEmpty()) return false
            val upResp = http.postBytes(
                IMAGE_UPLOAD_URL,
                coverJpegBytes,
                "image/jpeg",
                mapOf(
                    "Authorization" to "Bearer $token",
                    "Accept" to "application/json",
                    "User-Agent" to SpotifyAuth.USER_AGENT,
                    "Origin" to "https://open.spotify.com",
                    "Referer" to "https://open.spotify.com/",
                ),
            )
            if (!upResp.isSuccess) return false
            val uploadToken = runCatching {
                json.parseToJsonElement(upResp.body).jsonObject.str("uploadToken")
            }.getOrDefault("")
            if (uploadToken.isEmpty()) return false
            val regResp = spclientPost(
                "$PLAYLIST_SERVICE/playlist/$id/register-image",
                buildJsonObject { put("uploadToken", uploadToken) },
            )
            registeredPicture = regResp.str("picture").takeIf { it.isNotEmpty() } ?: return false
        }

        val noValue = mutableListOf<String>()
        val values = buildJsonObject {
            if (!name.isNullOrBlank()) put("name", name.trim())
            if (description != null) {
                if (description.isBlank()) noValue.add("LIST_DESCRIPTION") else put("description", description.trim())
            }
            if (registeredPicture != null) put("picture", registeredPicture)
        }
        if (removeCover && registeredPicture == null) {
            noValue.add("LIST_PICTURE")
        }
        val body = listChangesPayload(
            buildJsonObject {
                put("kind", "UPDATE_LIST_ATTRIBUTES")
                put(
                    "updateListAttributes",
                    buildJsonObject {
                        put(
                            "newAttributes",
                            buildJsonObject {
                                put("values", values)
                                if (noValue.isNotEmpty()) {
                                    put("noValue", buildJsonArray { noValue.forEach { add(JsonPrimitive(it)) } })
                                }
                            },
                        )
                    },
                )
            },
        )
        return try {
            spclientPost("$PLAYLIST_SERVICE/playlist/$id/changes", body)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    suspend fun deleteOrUnfollowPlaylist(uri: String): Boolean {
        if (!uri.startsWith("spotify:playlist:")) return false
        val user = currentUsername().ifEmpty { runCatching { me().username }.getOrDefault("") }
        if (user.isEmpty()) return false
        val body = listChangesPayload(
            buildJsonObject {
                put("kind", "REM")
                put(
                    "rem",
                    buildJsonObject {
                        put("itemsAsKey", true)
                        put(
                            "items",
                            buildJsonArray {
                                add(buildJsonObject { put("uri", uri) })
                            },
                        )
                    },
                )
            },
        )
        return try {
            spclientPost("$PLAYLIST_SERVICE/user/${HttpClient.urlEncode(user)}/rootlist/changes", body)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    suspend fun addToPlaylist(
        playlistUri: String,
        trackUris: List<String>,
        moveType: String = "BOTTOM_OF_PLAYLIST",
        fromUid: String? = null,
    ): Boolean {
        if (trackUris.isEmpty() || !playlistUri.startsWith("spotify:playlist:")) return false
        return try {
            val vars = buildJsonObject {
                put("playlistUri", playlistUri)
                put("playlistItemUris", buildJsonArray { trackUris.forEach { add(JsonPrimitive(toUri("track", it))) } })
                put(
                    "newPosition",
                    buildJsonObject {
                        put("moveType", moveType)
                        if (fromUid != null) put("fromUid", fromUid) else put("fromUid", JsonNull)
                    },
                )
            }
            query("addToPlaylist", vars)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    suspend fun removeFromPlaylist(playlistUri: String, uids: List<String>): Boolean {
        val clean = uids.filter { it.isNotEmpty() }
        if (clean.isEmpty() || !playlistUri.startsWith("spotify:playlist:")) return false
        return try {
            val vars = buildJsonObject {
                put("playlistUri", playlistUri)
                put("uids", buildJsonArray { clean.forEach { add(JsonPrimitive(it)) } })
            }
            query("removeFromPlaylist", vars)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    suspend fun moveItemsInPlaylist(
        playlistUri: String,
        uids: List<String>,
        moveType: String,
        fromUid: String? = null,
    ): Boolean {
        val clean = uids.filter { it.isNotEmpty() }
        if (clean.isEmpty() || !playlistUri.startsWith("spotify:playlist:")) return false
        return try {
            val vars = buildJsonObject {
                put("playlistUri", playlistUri)
                put("uids", buildJsonArray { clean.forEach { add(JsonPrimitive(it)) } })
                put(
                    "newPosition",
                    buildJsonObject {
                        put("moveType", moveType)
                        if (fromUid != null) put("fromUid", fromUid) else put("fromUid", JsonNull)
                    },
                )
            }
            query("moveItemsInPlaylist", vars)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun listChangesPayload(op: JsonObject): JsonObject = buildJsonObject {
        put(
            "deltas",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("ops", buildJsonArray { add(op) })
                        put(
                            "info",
                            buildJsonObject {
                                put("source", buildJsonObject { put("client", "WEBPLAYER") })
                            },
                        )
                    },
                )
            },
        )
    }

    suspend fun tracksSaved(ids: List<String>): List<Boolean> {
        if (ids.isEmpty()) return emptyList()
        return try {
            val vars = buildJsonObject {
                put("uris", buildJsonArray { ids.forEach { add(JsonPrimitive(toUri("track", it))) } })
            }
            val data = query("areEntitiesInLibrary", vars)
            val lookup = data.arr("lookup") ?: return List(ids.size) { false }
            List(ids.size) { i ->
                val e = lookup.getOrNull(i)?.obj()
                e?.obj("data")?.bool("saved") ?: e?.bool("saved") ?: false
            }
        } catch (_: Exception) {
            List(ids.size) { false }
        }
    }

    suspend fun setTracksSaved(ids: List<String>, saved: Boolean): Boolean =
        mutateLibrary("track", ids, saved)

    suspend fun setAlbumsSaved(ids: List<String>, saved: Boolean): Boolean =
        mutateLibrary("album", ids, saved)

    suspend fun setArtistsFollowed(ids: List<String>, follow: Boolean): Boolean =
        mutateLibrary("artist", ids, follow)

    private suspend fun mutateLibrary(kind: String, ids: List<String>, add: Boolean): Boolean {
        if (ids.isEmpty()) return true
        return try {
            val vars = buildJsonObject {
                put("libraryItemUris", buildJsonArray { ids.forEach { add(JsonPrimitive(toUri(kind, it))) } })
            }
            query(if (add) "addToLibrary" else "removeFromLibrary", vars)
            true
        } catch (_: Exception) {
            false
        }
    }

    // ---- Parsers ----

    private fun parseHome(data: JsonObject): List<Shelf> {
        val sections = data.obj("home")?.obj("sectionContainer")?.obj("sections")?.arr("items") ?: return emptyList()
        val out = mutableListOf<Shelf>()
        for (el in sections) {
            val s = el.obj() ?: continue
            val sd = s.obj("data") ?: continue
            val title = labelText(sd["title"])
            if (title.isEmpty()) continue
            val sub = labelText(sd["subtitle"])
            val label = if (sub.length <= 28) sub else ""
            val seen = HashSet<String>()
            val items = mutableListOf<CardItem>()
            s.obj("sectionItems")?.arr("items")?.forEach { itemEl ->
                val card = homeCard(itemEl.obj() ?: return@forEach)
                if (card != null && seen.add(card.id)) items.add(card)
            }
            if (items.isNotEmpty()) {
                out.add(Shelf(id = s.str("uri"), title = title, label = label, items = items))
            }
        }
        return out
    }

    private fun homeCard(item: JsonObject): CardItem? {
        val content = item.obj("content") ?: return null
        val d = content.obj("data")
        val uri = item.str("uri").ifEmpty { content.str("uri") }
        var tn = d?.str("__typename").orEmpty()
        if (tn.isEmpty() && d != null) {
            val wrapTn = content.str("__typename")
            val idx = wrapTn.indexOf("ResponseWrapper")
            if (idx > 0) tn = wrapTn.substring(0, idx)
        }
        val dUri = d?.str("uri").orEmpty()
        if (isLikedSongsUri(uri) || isLikedSongsUri(dUri)) {
            return CardItem(
                kind = CardKind.PLAYLIST,
                id = LIKED_SONGS_URI,
                title = "Liked Songs",
                subtitle = "Playlist",
                images = imagesFrom(d?.obj("image")?.arr("sources")),
            )
        }
        if (d == null) return null
        return when (tn) {
            "Playlist" -> {
                val p = playlistFrom(d)
                val id = p.id.ifEmpty { uri }
                val sub = plainText(p.description).ifEmpty { d.obj("ownerV2")?.obj("data")?.str("name").orEmpty() }
                if (id.startsWith("spotify:") && p.name.isNotEmpty()) {
                    CardItem(CardKind.PLAYLIST, id, p.name, sub, p.images)
                } else null
            }
            "Album" -> {
                val a = albumFrom(d, withTracks = false)
                val id = a.id.ifEmpty { uri }
                if (id.startsWith("spotify:") && a.name.isNotEmpty()) {
                    CardItem(CardKind.ALBUM, id, a.name, a.artistLine, a.images, artists = a.artists)
                } else null
            }
            "Artist" -> {
                val ar = artistFrom(d)
                val id = ar.id.ifEmpty { uri }
                if (id.startsWith("spotify:") && ar.name.isNotEmpty()) {
                    CardItem(CardKind.ARTIST, id, ar.name, "Artist", ar.images)
                } else null
            }
            "Track" -> {
                val t = trackFrom(d).let { if (it.id.isEmpty()) it.copy(id = uri) else it }
                if (t.id.startsWith("spotify:") && t.name.isNotEmpty()) {
                    CardItem(CardKind.TRACK, t.id, t.name, t.artistLine, t.album.images, track = t)
                } else null
            }
            else -> null
        }
    }

    private fun <T> collectSearch(page: JsonObject?, typeName: String, parse: (JsonObject) -> T): List<T> {
        val items = page?.arr("items") ?: return emptyList()
        val out = mutableListOf<T>()
        for (el in items) {
            val itObj = el.obj() ?: continue
            val inner = itObj.obj("item") ?: itObj
            val d = inner.obj("data") ?: continue
            val tn = d.str("__typename")
            if (typeName.isNotEmpty() && tn.isNotEmpty() && tn != typeName) continue
            if (d.str("uri").isEmpty()) continue
            out.add(parse(d))
        }
        return out
    }

    private fun overviewReleases(group: JsonObject?, owner: ArtistRef): List<Album> {
        val items = group?.arr("items") ?: return emptyList()
        val out = mutableListOf<Album>()
        val seen = HashSet<String>()
        fun addRelease(d: JsonObject) {
            val uri = d.str("uri")
            if (!uri.startsWith("spotify:album:") || !seen.add(uri)) return
            val base = albumFrom(d, withTracks = false)
            if (base.name.isEmpty()) return
            val kind = when (base.primaryType) {
                "SINGLE" -> "Single"
                "EP" -> "EP"
                "COMPILATION" -> "Compilation"
                "ALBUM" -> "Album"
                else -> base.primaryType
            }
            val date = releaseDateOf(d.obj("date")).ifEmpty { base.releaseDate }
            val artists = base.artists.ifEmpty { if (owner.name.isNotEmpty()) listOf(owner) else emptyList() }
            out.add(base.copy(primaryType = kind, releaseDate = date, totalTracks = d.obj("tracks")?.int("totalCount") ?: 0, artists = artists))
        }
        for (el in items) {
            val itObj = el.obj() ?: continue
            val rels = itObj.obj("releases")?.arr("items")
            if (rels != null) {
                rels.firstOrNull()?.obj()?.let(::addRelease)
            } else {
                addRelease(itObj)
            }
        }
        return out
    }

    private fun libraryVariables(filter: String, offset: Int, flatten: Boolean): JsonObject = buildJsonObject {
        put("order", JsonNull)
        put("textFilter", "")
        put("features", buildJsonArray {
            listOf("LIKED_SONGS", "YOUR_EPISODES_V2", "PRERELEASES", "PRERELEASES_V2", "EVENTS").forEach { add(JsonPrimitive(it)) }
        })
        put("filters", buildJsonArray { add(JsonPrimitive(filter)) })
        put("limit", 50)
        put("offset", offset)
        put("flatten", flatten)
        put("expandedFolders", buildJsonArray {})
        put("folderUri", JsonNull)
        put("includeFoldersWhenFlattening", true)
    }

    private fun imagesFrom(sources: JsonArray?): List<ImageRef> {
        if (sources == null) return emptyList()
        return sources.mapNotNull { el ->
            val obj = el.obj() ?: return@mapNotNull null
            val url = obj.str("url")
            if (url.isEmpty()) null else ImageRef(url, obj.int("width"), obj.int("height"))
        }
    }

    private fun sizedImages(sources: JsonArray?): List<ImageRef> {
        if (sources == null) return emptyList()
        return sources.mapNotNull { el ->
            val obj = el.obj() ?: return@mapNotNull null
            val url = obj.str("url")
            if (url.isEmpty()) null else ImageRef(
                url = url,
                width = obj.int("width").takeIf { it > 0 } ?: obj.int("maxWidth"),
                height = obj.int("height").takeIf { it > 0 } ?: obj.int("maxHeight"),
            )
        }
    }

    private fun artistRefsFrom(el: JsonElement?): List<ArtistRef> {
        val items = when (el) {
            is JsonObject -> el.arr("items")
            is JsonArray -> el
            else -> null
        } ?: return emptyList()
        return items.mapNotNull { entry ->
            val a = entry.obj() ?: return@mapNotNull null
            val d = a.obj("data") ?: a
            val name = d.obj("profile")?.str("name")?.ifEmpty { null } ?: d.str("name")
            if (name.isEmpty()) null else ArtistRef(d.str("uri"), name)
        }
    }

    private fun trackFrom(d: JsonObject, albumCtx: AlbumRef? = null): Track {
        val duration = d.obj("trackDuration")?.int("totalMilliseconds")
            ?: d.obj("duration")?.int("totalMilliseconds") ?: 0
        var artists = artistRefsFrom(d["artists"])
        val albumObj = d.obj("albumOfTrack")
        val albumRef = if (albumObj != null) {
            if (artists.isEmpty()) artists = artistRefsFrom(albumObj["artists"])
            AlbumRef(
                id = albumObj.str("uri"),
                name = albumObj.str("name"),
                images = imagesFrom(albumObj.obj("coverArt")?.arr("sources")),
            )
        } else {
            albumCtx ?: AlbumRef()
        }
        return Track(
            id = d.str("uri"),
            name = d.str("name"),
            artists = artists,
            album = albumRef,
            durationMs = duration,
            trackNumber = d.int("trackNumber"),
            explicit = d.obj("contentRating")?.str("label") == "EXPLICIT",
            playable = d.obj("playability")?.bool("playable") ?: true,
        )
    }

    private fun playlistFrom(d: JsonObject, meUser: String = ""): Playlist {
        val imgItems = d.obj("images")?.arr("items")
        val images = imgItems?.firstOrNull()?.obj()?.arr("sources")?.let(::imagesFrom).orEmpty()
        val owner = d.obj("ownerV2")?.obj("data")
        var ownerId = owner?.str("username").orEmpty()
        if (ownerId.isEmpty()) ownerId = owner?.str("id").orEmpty()
        if (ownerId.isEmpty()) {
            val ou = owner?.str("uri").orEmpty()
            if (ou.startsWith("spotify:user:")) ownerId = ou.substring(13)
        }
        val canEdit = d.obj("currentUserCapabilities")?.bool("canEditItems")
        val isListenLater = d.str("format") == "listen-later"
        val owned = !isListenLater && meUser.isNotEmpty() && ownerId == meUser
        val editable = !isListenLater && (canEdit ?: owned)
        return Playlist(
            id = d.str("uri"),
            name = d.str("name"),
            description = d.str("description"),
            images = images,
            ownerId = ownerId,
            ownerName = owner?.str("name").orEmpty(),
            owned = owned,
            editable = editable,
        )
    }

    private fun artistFrom(d: JsonObject): Artist {
        val name = d.obj("profile")?.str("name")?.ifEmpty { null } ?: d.str("name")
        val images = imagesFrom(d.obj("visuals")?.obj("avatarImage")?.arr("sources"))
        return Artist(id = d.str("uri"), name = name, images = images)
    }

    private fun podcastFrom(d: JsonObject): PodcastShowRef {
        val images = imagesFrom(d.obj("coverArt")?.arr("sources"))
        return PodcastShowRef(
            id = d.str("uri"),
            name = d.str("name"),
            publisher = d.obj("publisher")?.str("name").orEmpty(),
            description = plainText(d.str("description")),
            images = images,
        )
    }

    private fun userSearchFrom(d: JsonObject): UserSearchRef {
        val uri = d.str("uri")
        val username = d.str("username").ifEmpty { uri.removePrefix("spotify:user:") }
        val name = d.str("displayName").ifEmpty { d.str("name").ifEmpty { username } }
        val images = imagesFrom(d.obj("avatar")?.arr("sources"))
            .ifEmpty { imagesFrom(d.obj("image")?.arr("sources")) }
        return UserSearchRef(id = uri, username = username, name = name, images = images)
    }

    private fun isoToUnixSec(iso: String): Long {
        if (iso.length < 19) return 0L
        return runCatching { java.time.Instant.parse(iso).epochSecond }.getOrDefault(0L)
    }

    private fun base62ToHex32(base62: String): String? {
        if (base62.isEmpty()) return null
        val base = BigInteger.valueOf(62L)
        var acc = BigInteger.ZERO
        for (c in base62) {
            val digit = BASE62_ALPHABET.indexOf(c)
            if (digit < 0) return null
            acc = acc.multiply(base).add(BigInteger.valueOf(digit.toLong()))
        }
        val hex = acc.toString(16)
        return if (hex.length > 32) null else hex.padStart(32, '0')
    }

    private fun hex32ToBase62(hex: String): String? {
        if (hex.length != 32) return null
        val n = runCatching { BigInteger(hex, 16) }.getOrNull() ?: return null
        val base = BigInteger.valueOf(62L)
        var cur = n
        val sb = StringBuilder()
        while (cur > BigInteger.ZERO) {
            val (q, r) = cur.divideAndRemainder(base)
            sb.append(BASE62_ALPHABET[r.toInt()])
            cur = q
        }
        return sb.reverse().toString().padStart(22, '0')
    }

    private fun albumFrom(a: JsonObject, withTracks: Boolean): Album {
        val id = a.str("uri")
        val name = a.str("name")
        val images = imagesFrom(a.obj("coverArt")?.arr("sources"))
        val artists = artistRefsFrom(a["artists"])
        val date = a.obj("date")?.let { dt ->
            val iso = dt.str("isoString")
            if (iso.length >= 10) iso.substring(0, 10) else dt.int("year").takeIf { it > 0 }?.toString().orEmpty()
        }.orEmpty()

        val tracks = mutableListOf<Track>()
        var totalTracks = 0
        if (withTracks) {
            val tv2 = a.obj("tracksV2")
            if (tv2 != null) {
                totalTracks = tv2.int("totalCount")
                val ctx = AlbumRef(id, name, images)
                tv2.arr("items")?.forEach { el ->
                    val tObj = el.obj()?.obj("track") ?: return@forEach
                    var t = trackFrom(tObj, ctx)
                    if (t.artists.isEmpty()) t = t.copy(artists = artists)
                    tracks.add(t)
                }
            }
        }
        if (totalTracks == 0) totalTracks = tracks.size
        return Album(
            id = id,
            name = name,
            artists = artists,
            images = images,
            primaryType = a.str("type").ifEmpty { "Album" },
            releaseDate = date,
            label = a.str("label"),
            totalTracks = totalTracks,
            tracks = tracks,
        )
    }

    private fun releaseDateOf(date: JsonObject?): String {
        if (date == null) return ""
        val prec = date.str("precision")
        val iso = date.str("isoString")
        if (iso.length >= 10) {
            return when (prec) {
                "YEAR" -> iso.substring(0, 4)
                "MONTH" -> iso.substring(0, 7)
                else -> iso.substring(0, 10)
            }
        }
        val y = date.int("year")
        if (y <= 0) return ""
        val m = date.int("month")
        val d = date.int("day")
        return when {
            m in 1..12 && d in 1..31 && prec != "YEAR" && prec != "MONTH" -> "%04d-%02d-%02d".format(Locale.US, y, m, d)
            m in 1..12 && prec != "YEAR" -> "%04d-%02d".format(Locale.US, y, m)
            else -> "%04d".format(Locale.US, y)
        }
    }

    private fun labelText(el: JsonElement?): String {
        if (el is JsonPrimitive && el.isString) return el.content
        val o = el as? JsonObject ?: return ""
        val t = o.str("transformedLabel").ifEmpty { o.str("text") }
        if (t.isNotEmpty()) return t
        val base = o.str("translatedBaseText")
        return if ('{' in base) "" else base
    }

    private fun isLikedSongsUri(uri: String): Boolean {
        if (uri == LIKED_SONGS_URI) return true
        return uri.startsWith("spotify:user:") && uri.endsWith(":collection") &&
            uri.length > "spotify:user::collection".length
    }

    private fun biographyText(raw: String): String =
        raw.split('\n').map(::plainText).filter { it.isNotEmpty() }.joinToString("\n")

    private fun plainText(html: String): String {
        if (html.isEmpty()) return ""
        val out = StringBuilder(html.length)
        var i = 0
        while (i < html.length) {
            val ch = html[i]
            if (ch == '<') {
                val end = html.indexOf('>', i)
                if (end >= 0) {
                    i = end + 1
                    continue
                }
            }
            if (ch == '&') {
                val end = html.indexOf(';', i)
                if (end >= 0 && end - i in 2..10) {
                    val ent = html.substring(i + 1, end)
                    val rep = when {
                        ent == "amp" -> "&"
                        ent == "quot" -> "\""
                        ent == "apos" -> "'"
                        ent == "lt" -> "<"
                        ent == "gt" -> ">"
                        ent == "nbsp" -> " "
                        ent.startsWith("#x", ignoreCase = true) ->
                            ent.substring(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
                        ent.startsWith("#") ->
                            ent.substring(1).toIntOrNull(10)?.let { String(Character.toChars(it)) }
                        else -> null
                    }
                    if (rep != null) {
                        out.append(rep)
                        i = end + 1
                        continue
                    }
                }
            }
            out.append(ch)
            i++
        }
        return out.toString().trim().replace(WHITESPACE_REGEX, " ")
    }

    private fun toUri(kind: String, idOrUri: String): String =
        if (idOrUri.startsWith("spotify:")) idOrUri else "spotify:$kind:$idOrUri"

    private fun defaultAcceptLanguage(): String {
        val loc = Locale.getDefault()
        val tag = loc.toLanguageTag().ifEmpty { "en-US" }
        val lang = loc.language.ifEmpty { "en" }
        return "$tag,$lang;q=0.9,en;q=0.5"
    }

    companion object {
        private const val ENDPOINT = "https://api-partner.spotify.com/pathfinder/v2/query"
        private const val SPCLIENT_BASE = "https://spclient.wg.spotify.com"
        private const val PLAYLIST_SERVICE = "$SPCLIENT_BASE/playlist/v2"
        private const val IMAGE_UPLOAD_URL = "https://image-upload.spotify.com/v4/playlist"
        private const val BASE62_ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}

private fun JsonElement.obj(): JsonObject? = this as? JsonObject
private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
private fun JsonObject.int(key: String, def: Int = 0): Int = (this[key] as? JsonPrimitive)?.intOrNull ?: def
private fun JsonObject.long(key: String, def: Long = 0L): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: def
private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
