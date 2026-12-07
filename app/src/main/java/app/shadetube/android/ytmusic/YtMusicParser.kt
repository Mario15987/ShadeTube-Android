package app.shadetube.android.ytmusic

import app.shadetube.android.model.Album
import app.shadetube.android.model.AlbumRef
import app.shadetube.android.model.Artist
import app.shadetube.android.model.ArtistPageData
import app.shadetube.android.model.ArtistRef
import app.shadetube.android.model.CardItem
import app.shadetube.android.model.CardKind
import app.shadetube.android.model.ImageRef
import app.shadetube.android.model.MoodCategory
import app.shadetube.android.model.MoodSection
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.SearchResults
import app.shadetube.android.model.Shelf
import app.shadetube.android.model.Track
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class YtmPlaylistPage(
    val playlist: Playlist,
    val tracks: List<Track>,
    val continuation: String = "",
    val continuationInUrl: Boolean = true,
)

data class YtmShelvesPage(
    val shelves: List<Shelf>,
    val continuation: String = "",
)

data class YtmSearchPage(
    val results: SearchResults,
    val continuation: String = "",
)

data class YtmArtistResult(
    val page: ArtistPageData,
    val songsPlaylistId: String = "",
    val albumsBrowseId: String = "",
    val albumsParams: String = "",
    val singlesBrowseId: String = "",
    val singlesParams: String = "",
    val radioVideoId: String = "",
    val radioPlaylistId: String = "",
)

object YtMusicParser {
    const val TRACK_PREFIX = "yt:"
    const val ALBUM_PREFIX = "ytm:album:"
    const val ARTIST_PREFIX = "ytm:artist:"
    const val PLAYLIST_PREFIX = "ytm:playlist:"

    fun isTrackId(id: String): Boolean = id.startsWith(TRACK_PREFIX) && id.length == TRACK_PREFIX.length + 11
    fun albumId(browseId: String): String = "$ALBUM_PREFIX$browseId"
    fun artistId(channelId: String): String = "$ARTIST_PREFIX$channelId"
    fun playlistId(id: String): String = "$PLAYLIST_PREFIX${id.removePrefix("VL")}"
    fun trackId(videoId: String): String = "$TRACK_PREFIX$videoId"
    fun rawAlbum(id: String): String = if (id.startsWith(ALBUM_PREFIX)) id.removePrefix(ALBUM_PREFIX) else ""
    fun rawArtist(id: String): String = if (id.startsWith(ARTIST_PREFIX)) id.removePrefix(ARTIST_PREFIX) else ""
    fun rawPlaylist(id: String): String = if (id.startsWith(PLAYLIST_PREFIX)) id.removePrefix(PLAYLIST_PREFIX) else ""
    fun rawVideo(id: String): String = if (isTrackId(id)) id.removePrefix(TRACK_PREFIX) else ""

    private enum class Kind { NONE, SONG, VIDEO, ALBUM, ARTIST, PLAYLIST, OTHER }

    private data class Target(
        var browseId: String = "",
        var pageType: String = "",
        var params: String = "",
        var videoId: String = "",
        var playlistId: String = "",
        var videoType: String = "",
    )

    private data class Run(val text: String, val to: Target = Target())

    private data class ParsedItem(
        var kind: Kind = Kind.NONE,
        var title: String = "",
        var to: Target = Target(),
        var type: String = "",
        var artists: List<ArtistRef> = emptyList(),
        var album: AlbumRef = AlbumRef(),
        var durationMs: Int = 0,
        var year: String = "",
        var subtitle: String = "",
        var count: Long = 0L,
        var countWord: String = "",
        var owner: String = "",
        var images: List<ImageRef> = emptyList(),
        var explicit: Boolean = false,
        var playable: Boolean = true,
        var index: Int = 0,
    )

    private val TYPE_WORDS = setOf(
        "Song", "Video", "Album", "Single", "EP", "Artist", "Playlist",
        "Episode", "Podcast", "Profile", "Station", "Chart", "Audiobook",
    )

    fun parseSearch(response: JsonObject): SearchResults {
        val hits = mutableListOf<Pair<String, JsonObject>>()
        findAll(response, setOf("musicResponsiveListItemRenderer", "musicCardShelfRenderer"), hits)

        val items = mutableListOf<ParsedItem>()
        var topCardIndex = -1
        for ((key, node) in hits) {
            if (key == "musicCardShelfRenderer") {
                if (topCardIndex < 0) topCardIndex = items.size
                items.add(cardItem(node))
                val inner = mutableListOf<Pair<String, JsonObject>>()
                findAll(node, setOf("musicResponsiveListItemRenderer"), inner)
                for ((_, row) in inner) items.add(listItem(row))
            } else {
                items.add(listItem(node))
            }
        }

        val tracks = mutableListOf<Track>()
        val albums = mutableListOf<Album>()
        val artists = mutableListOf<Artist>()
        val playlists = mutableListOf<Playlist>()
        val seen = HashSet<String>()
        var topResult = ""

        for (i in items.indices) {
            val it = items[i]
            var id = ""
            when (it.kind) {
                Kind.SONG -> toTrack(it)?.let { t ->
                    id = t.id
                    if (seen.add(t.id)) tracks.add(t)
                }
                Kind.ALBUM -> if (it.to.browseId.isNotEmpty()) {
                    val a = toAlbum(it)
                    id = a.id
                    if (seen.add(a.id)) albums.add(a)
                }
                Kind.ARTIST -> if (it.to.browseId.isNotEmpty()) {
                    val ar = toArtist(it)
                    id = ar.id
                    if (seen.add(ar.id)) artists.add(ar)
                }
                Kind.PLAYLIST -> if (it.to.browseId.isNotEmpty()) {
                    val pl = toPlaylist(it)
                    id = pl.id
                    if (seen.add(pl.id)) playlists.add(pl)
                }
                else -> {}
            }
            if (i == topCardIndex) topResult = id
        }
        return SearchResults(topResult, tracks, albums, artists, playlists)
    }

    fun parseSearchPage(response: JsonObject): YtmSearchPage {
        val results = parseSearch(response)
        var cont = ""
        val contShelf = findFirst(response, "musicShelfContinuation")
        if (contShelf != null) {
            cont = continuationOf(contShelf["continuations"]).first
        }
        if (cont.isEmpty()) {
            for (shelf in findAllKey(response, "musicShelfRenderer")) {
                cont = continuationOf(shelf["continuations"]).first
                if (cont.isNotEmpty()) break
            }
        }
        return YtmSearchPage(results, cont)
    }

    fun parseShelves(response: JsonObject): YtmShelvesPage {
        val shelves = mutableListOf<Shelf>()
        shelvesIn(response, shelves)
        val list = findFirst(response, "sectionListRenderer")
        val cont = continuationOf(list?.get("continuations")).first
        return YtmShelvesPage(shelves, cont)
    }

    fun parseShelvesContinuation(response: JsonObject): YtmShelvesPage {
        val contObj = findFirst(response, "sectionListContinuation") ?: return YtmShelvesPage(emptyList())
        val shelves = mutableListOf<Shelf>()
        shelvesIn(contObj, shelves)
        val cont = continuationOf(contObj["continuations"]).first
        return YtmShelvesPage(shelves, cont)
    }

    fun parseAlbum(response: JsonObject, browseId: String): Album {
        val id = albumId(browseId)
        val header = headerOf(response, listOf("musicResponsiveHeaderRenderer", "musicDetailHeaderRenderer"))
        var title = ""
        var type = ""
        var releaseDate = ""
        var artists: List<ArtistRef> = emptyList()
        var imgs: List<ImageRef> = emptyList()
        var releaseId = canonicalList(response)

        if (header != null) {
            title = textOf(header["title"]).trim()
            val sub = ParsedItem()
            readSubtitle(sub, runsOf(header["subtitle"]))
            type = sub.type
            releaseDate = sub.year
            val strap = ParsedItem()
            readSubtitle(strap, runsOf(header["straplineTextOne"]))
            artists = strap.artists.ifEmpty { sub.artists }
            imgs = parseImages(header["thumbnail"])
            if (releaseId.isEmpty()) {
                releaseId = findFirst(header, "watchPlaylistEndpoint")?.s("playlistId").orEmpty()
            }
        }
        if (title.isEmpty()) {
            title = findFirst(response, "microformatDataRenderer")?.s("title").orEmpty()
        }
        val albumRef = AlbumRef(id, title, imgs)
        val tracks = mutableListOf<Track>()
        for (shelf in findAllKey(response, "musicShelfRenderer")) {
            for (it in rowsOf(shelf["contents"])) {
                toTrack(it, albumRef, artists)?.let(tracks::add)
            }
        }
        val numbered = tracks.mapIndexed { idx, t ->
            if (t.trackNumber <= 0) t.copy(trackNumber = idx + 1) else t
        }
        return Album(
            id = id,
            name = title,
            artists = artists,
            images = imgs,
            primaryType = primaryType(type),
            releaseDate = releaseDate,
            totalTracks = numbered.size,
            tracks = numbered,
            releaseId = releaseId,
        )
    }

    fun parseArtist(response: JsonObject, channelId: String): YtmArtistResult {
        val aId = artistId(channelId)
        val header = headerOf(
            response,
            listOf("musicImmersiveHeaderRenderer", "musicVisualHeaderRenderer", "musicResponsiveHeaderRenderer"),
        )
        var name = ""
        var imgs: List<ImageRef> = emptyList()
        var banner: List<ImageRef> = emptyList()
        var monthlyListeners = 0L
        var followers = 0L
        var bio = ""
        var radioVideoId = ""
        var radioPlaylistId = ""

        if (header != null) {
            name = textOf(header["title"]).trim()
            imgs = parseImages(header["thumbnail"], square = true)
                .ifEmpty { parseImages(header["foregroundThumbnail"], square = true) }
            val wide = parseImages(header["thumbnail"])
            if (wide.isNotEmpty() && wide.last().width > wide.last().height * 13 / 10) {
                banner = wide
            }
            monthlyListeners = parseCount(textOf(header["monthlyListenerCount"]))
            followers = parseCount(
                textOf(header.o("subscriptionButton")?.o("subscribeButtonRenderer")?.get("subscriberCountText")),
            )
            val descRuns = runsOf(header["description"])
            val rawBio = descRuns.joinToString("") { it.text }
            val wikiIdx = rawBio.indexOf("\n\nFrom Wikipedia")
            bio = (if (wikiIdx >= 0) rawBio.substring(0, wikiIdx) else rawBio).trim()
            val radio = targetOf(header.o("startRadioButton")?.o("buttonRenderer")?.get("navigationEndpoint"))
            radioVideoId = radio.videoId
            radioPlaylistId = radio.playlistId
        }
        if (name.isEmpty()) {
            name = findFirst(response, "microformatDataRenderer")?.s("title").orEmpty()
        }
        val selfArtists = listOf(ArtistRef(aId, name))

        var songsPlaylistId = ""
        val topTracks = mutableListOf<Track>()
        findFirst(response, "musicShelfRenderer")?.let { shelf ->
            val titleRuns = runsOf(shelf["title"])
            if (titleRuns.isNotEmpty() && titleRuns[0].to.browseId.isNotEmpty()) {
                songsPlaylistId = rawPlaylist(playlistId(titleRuns[0].to.browseId))
            }
            for (it in rowsOf(shelf["contents"])) {
                toTrack(it, null, selfArtists)?.let(topTracks::add)
            }
        }

        val albums = mutableListOf<Album>()
        val singles = mutableListOf<Album>()
        val similar = mutableListOf<Artist>()
        val playlists = mutableListOf<Playlist>()
        val seenPlaylists = HashSet<String>()
        var albumShelves = 0
        var albumsBrowseId = ""
        var albumsParams = ""
        var singlesBrowseId = ""
        var singlesParams = ""

        for (shelf in findAllKey(response, "musicCarouselShelfRenderer")) {
            val head = shelf.o("header")?.o("musicCarouselShelfBasicHeaderRenderer")
            val title = textOf(head?.get("title")).lowercase(Locale.ROOT)
            val moreTarget = targetOf(
                head?.o("moreContentButton")?.o("buttonRenderer")?.get("navigationEndpoint")
                    ?: head?.o("title")?.a("runs")?.firstOrNull()?.o()?.get("navigationEndpoint"),
            )
            val rows = rowsOf(shelf["contents"])
            if (rows.isEmpty()) continue
            val albumCount = rows.count { it.kind == Kind.ALBUM }
            val artistCount = rows.count { it.kind == Kind.ARTIST }
            val playlistCount = rows.count { it.kind == Kind.PLAYLIST }
            val singleCount = rows.count { it.type == "Single" || it.type == "EP" }

            when {
                albumCount > 0 && albumCount >= rows.size / 2 -> {
                    val singleTitle = "single" in title || title == "eps"
                    val appears = "appears" in title
                    val target = when {
                        appears -> null
                        singleTitle -> singles
                        "album" in title -> albums
                        title.isEmpty() || albumShelves < 2 -> if (singleCount == albumCount) singles else albums
                        else -> null
                    }
                    if (!appears) albumShelves++
                    if (target != null) {
                        if (moreTarget.browseId.isNotEmpty()) {
                            if (target === singles && singlesBrowseId.isEmpty()) {
                                singlesBrowseId = moreTarget.browseId
                                singlesParams = moreTarget.params
                            } else if (target === albums && albumsBrowseId.isEmpty()) {
                                albumsBrowseId = moreTarget.browseId
                                albumsParams = moreTarget.params
                            }
                        }
                        for (it in rows) {
                            if (it.kind != Kind.ALBUM) continue
                            var a = toAlbum(it, selfArtists)
                            if (target === singles && a.primaryType == "Album") a = a.copy(primaryType = "Single")
                            target.add(a)
                        }
                    }
                }
                artistCount > 0 && artistCount >= rows.size / 2 && similar.isEmpty() -> {
                    rows.filter { it.kind == Kind.ARTIST }.forEach { similar.add(toArtist(it)) }
                }
                playlistCount > 0 && playlistCount >= rows.size / 2 -> {
                    rows.filter { it.kind == Kind.PLAYLIST }.forEach {
                        val p = toPlaylist(it)
                        if (seenPlaylists.add(p.id)) playlists.add(p)
                    }
                }
            }
        }

        val page = ArtistPageData(
            artist = Artist(aId, name, imgs, monthlyListeners),
            banner = banner,
            monthlyListeners = monthlyListeners,
            followers = followers,
            bio = bio,
            topTracks = topTracks,
            albums = albums,
            singles = singles,
            similar = similar,
            playlists = playlists,
        )
        return YtmArtistResult(
            page = page,
            songsPlaylistId = songsPlaylistId,
            albumsBrowseId = albumsBrowseId,
            albumsParams = albumsParams,
            singlesBrowseId = singlesBrowseId,
            singlesParams = singlesParams,
            radioVideoId = radioVideoId,
            radioPlaylistId = radioPlaylistId,
        )
    }

    fun parseAlbumsGrid(response: JsonObject, fallbackArtists: List<ArtistRef>, forceSingleType: Boolean = false): List<Album> {
        val out = mutableListOf<Album>()
        val seen = HashSet<String>()
        for (grid in findAllKey(response, "gridRenderer")) {
            for (it in rowsOf(grid["items"])) {
                if (it.kind != Kind.ALBUM || it.to.browseId.isEmpty()) continue
                var a = toAlbum(it, fallbackArtists)
                if (forceSingleType && a.primaryType == "Album") a = a.copy(primaryType = "Single")
                if (seen.add(a.id)) out.add(a)
            }
        }
        return out
    }

    fun parseMoods(response: JsonObject): List<MoodSection> {
        val sections = mutableListOf<MoodSection>()
        for (grid in findAllKey(response, "gridRenderer")) {
            val sectionTitle = textOf(grid.o("header")?.o("gridHeaderRenderer")?.get("title")).trim()
            val items = mutableListOf<MoodCategory>()
            grid.a("items")?.forEach { el ->
                val btn = el.o()?.o("musicNavigationButtonRenderer") ?: return@forEach
                val label = textOf(btn["buttonText"]).trim()
                val target = targetOf(btn["clickCommand"])
                val color = (btn.o("solid")?.get("leftStripeColor") as? JsonPrimitive)?.longOrNull ?: 0L
                if (label.isNotEmpty() && target.browseId.isNotEmpty()) {
                    items.add(
                        MoodCategory(
                            title = label,
                            params = target.params,
                            browseId = target.browseId,
                            accentArgb = color,
                        ),
                    )
                }
            }
            if (items.isNotEmpty()) {
                sections.add(MoodSection(title = sectionTitle.ifEmpty { "Moods & Genres" }, items = items))
            }
        }
        return sections
    }

    fun parsePlaylist(response: JsonObject, id: String): YtmPlaylistPage {
        val header = headerOf(response, listOf("musicResponsiveHeaderRenderer", "musicDetailHeaderRenderer"))
        var name = ""
        var desc = ""
        var imgs: List<ImageRef> = emptyList()
        var ownerName = ""
        var totalTracks = 0
        var countKnown = false

        if (header != null) {
            name = textOf(header["title"]).trim()
            desc = textOf(header.o("description")?.o("musicDescriptionShelfRenderer")?.get("description")).trim()
                .ifEmpty { textOf(header["description"]).trim() }
            imgs = parseImages(header["thumbnail"])
            ownerName = textOf(header["straplineTextOne"]).trim()
                .ifEmpty { textOf(header.o("facepile")?.o("avatarStackViewModel")?.get("text")).trim() }
            val sub = ParsedItem()
            readSubtitle(sub, runsOf(header["subtitle"]))
            if (ownerName.isEmpty()) ownerName = sub.artists.firstOrNull()?.name ?: sub.owner

            for (seg in segments(runsOf(header["secondSubtitle"]))) {
                val s = seg.joinToString("") { it.text }.trim()
                val sp = s.indexOf(' ')
                if (sp > 0 && isTrackCount(s.substring(sp + 1).lowercase(Locale.ROOT))) {
                    totalTracks = parseCount(s).toInt()
                    countKnown = true
                }
            }
        }
        if (name.isEmpty()) {
            name = findFirst(response, "microformatDataRenderer")?.s("title").orEmpty()
        }

        val tracks = mutableListOf<Track>()
        var cont = ""
        var contInUrl = true
        val shelves = findAllKey(response, "musicPlaylistShelfRenderer")
            .ifEmpty { findAllKey(response, "musicShelfRenderer") }
        for (shelf in shelves) {
            for (it in rowsOf(shelf["contents"])) {
                toTrack(it)?.let(tracks::add)
            }
            if (cont.isEmpty()) {
                val c = continuationOf(shelf["contents"]).takeIf { it.first.isNotEmpty() }
                    ?: continuationOf(shelf["continuations"])
                cont = c.first
                contInUrl = c.second
            }
        }
        if (!countKnown && cont.isEmpty()) {
            totalTracks = tracks.size
            countKnown = true
        }
        val playlist = Playlist(
            id = playlistId(id),
            name = name,
            description = desc,
            images = imgs,
            ownerName = ownerName,
            totalTracks = totalTracks,
            countKnown = countKnown,
        )
        return YtmPlaylistPage(playlist, tracks, cont, contInUrl)
    }

    fun parsePlaylistContinuation(response: JsonObject): YtmPlaylistPage {
        var list: JsonElement? = null
        for (a in findAllKey(response, "appendContinuationItemsAction")) {
            list = a["continuationItems"]
            if (list != null) break
        }
        if (list == null) list = findFirst(response, "musicPlaylistShelfContinuation")?.get("contents")
        if (list == null) list = findFirst(response, "musicShelfContinuation")?.get("contents")
        val tracks = rowsOf(list).mapNotNull { toTrack(it) }
        var c = continuationOf(list)
        if (c.first.isEmpty()) {
            for (k in listOf("musicPlaylistShelfContinuation", "musicShelfContinuation")) {
                findFirst(response, k)?.let {
                    val found = continuationOf(it["continuations"])
                    if (found.first.isNotEmpty()) c = found
                }
            }
        }
        return YtmPlaylistPage(Playlist(id = "", name = ""), tracks, c.first, c.second)
    }

    fun parseWatch(response: JsonObject): Pair<List<Track>, String> {
        val panel = findFirst(response, "playlistPanelRenderer") ?: return emptyList<Track>() to ""
        val seen = HashSet<String>()
        val tracks = rowsOf(panel["contents"]).mapNotNull { toTrack(it) }.filter { seen.add(it.id) }
        val cont = continuationOf(panel["continuations"]).first
        return tracks to cont
    }

    // ---- Helpers ----

    private fun shelvesIn(root: JsonElement, out: MutableList<Shelf>) {
        val hits = mutableListOf<Pair<String, JsonObject>>()
        findAll(root, setOf("musicCarouselShelfRenderer", "gridRenderer", "musicShelfRenderer"), hits)
        for ((key, node) in hits) {
            when (key) {
                "musicCarouselShelfRenderer" -> {
                    val h = node.o("header")?.o("musicCarouselShelfBasicHeaderRenderer")
                    addShelf(out, textOf(h?.get("title")), textOf(h?.get("strapline")), node["contents"])
                }
                "gridRenderer" -> {
                    addShelf(out, textOf(node.o("header")?.o("gridHeaderRenderer")?.get("title")), "", node["items"])
                }
                else -> {
                    addShelf(out, textOf(node["title"]), "", node["contents"])
                }
            }
        }
    }

    private fun addShelf(out: MutableList<Shelf>, title: String, label: String, list: JsonElement?) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        val seen = HashSet<String>()
        val items = mutableListOf<CardItem>()
        for (it in rowsOf(list)) {
            val card = toCard(it) ?: continue
            if (seen.add(card.id)) items.add(card)
        }
        if (items.isNotEmpty()) {
            out.add(Shelf(id = cleanTitle, title = cleanTitle, label = label.trim(), items = items))
        }
    }

    private fun rowsOf(list: JsonElement?): List<ParsedItem> {
        val arr = list as? JsonArray ?: return emptyList()
        val out = mutableListOf<ParsedItem>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            obj.o("musicResponsiveListItemRenderer")?.let { out.add(listItem(it)) }
                ?: obj.o("musicTwoRowItemRenderer")?.let { out.add(twoRowItem(it)) }
                ?: obj.o("playlistPanelVideoRenderer")?.let { out.add(panelItem(it)) }
                ?: obj.o("playlistPanelVideoWrapperRenderer")?.o("primaryRenderer")?.o("playlistPanelVideoRenderer")
                    ?.let { out.add(panelItem(it)) }
        }
        return out
    }

    private fun listItem(r: JsonObject): ParsedItem {
        val it = ParsedItem()
        val cols = mutableListOf<List<Run>>()
        r.a("flexColumns")?.forEach { c ->
            cols.add(runsOf(c.o()?.o("musicResponsiveListItemFlexColumnRenderer")?.get("text")))
        }
        if (cols.isNotEmpty()) {
            it.title = cols[0].joinToString("") { r0 -> r0.text }.trim()
            for (run in cols[0]) {
                if (run.to.videoId.isNotEmpty() && it.to.videoId.isEmpty()) {
                    it.to.videoId = run.to.videoId
                    it.to.playlistId = run.to.playlistId
                    it.to.videoType = run.to.videoType
                }
                if (run.to.browseId.isNotEmpty() && it.to.browseId.isEmpty()) {
                    it.to.browseId = run.to.browseId
                    it.to.pageType = run.to.pageType
                }
            }
        }
        val nav = targetOf(r["navigationEndpoint"])
        if (nav.browseId.isNotEmpty() || nav.videoId.isNotEmpty()) {
            if (nav.browseId.isNotEmpty()) {
                it.to.browseId = nav.browseId
                it.to.pageType = nav.pageType
                it.to.params = nav.params
            }
            if (it.to.videoId.isEmpty() && nav.videoId.isNotEmpty()) {
                it.to.videoId = nav.videoId
                it.to.videoType = nav.videoType
                it.to.playlistId = nav.playlistId
            }
        }
        if (it.to.videoId.isEmpty()) it.to.videoId = r.o("playlistItemData")?.s("videoId").orEmpty()
        val play = targetOf(
            r.o("overlay")?.o("musicItemThumbnailOverlayRenderer")?.o("content")?.o("musicPlayButtonRenderer")
                ?.get("playNavigationEndpoint"),
        )
        if (play.videoId.isNotEmpty()) {
            if (it.to.videoId.isEmpty()) it.to.videoId = play.videoId
            if (it.to.videoType.isEmpty() && play.videoId == it.to.videoId) it.to.videoType = play.videoType
        }

        val restRuns = mutableListOf<Run>()
        for (c in cols.drop(1)) {
            if (c.isEmpty()) continue
            if (restRuns.isNotEmpty()) restRuns.add(Run(" \u2022 "))
            restRuns.addAll(c)
        }
        readSubtitle(it, restRuns)

        r.a("fixedColumns")?.forEach { c ->
            val t = textOf(c.o()?.o("musicResponsiveListItemFixedColumnRenderer")?.get("text"))
            val ms = parseDurationMs(t)
            if (ms > 0 && it.durationMs == 0) it.durationMs = ms
        }
        it.index = textOf(r["index"]).trim().toIntOrNull() ?: 0
        it.images = parseImages(r["thumbnail"])
        it.explicit = hasExplicitBadge(r["badges"]) || hasExplicitBadge(r["subtitleBadges"])
        it.playable = r.s("musicItemRendererDisplayPolicy") != "MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT"
        it.kind = classify(it)
        return it
    }

    private fun twoRowItem(r: JsonObject): ParsedItem {
        val it = ParsedItem()
        val titleRuns = runsOf(r["title"])
        it.title = titleRuns.joinToString("") { r0 -> r0.text }.trim()
        it.to = targetOf(r["navigationEndpoint"])
        if (it.to.browseId.isEmpty() && it.to.videoId.isEmpty() && titleRuns.isNotEmpty()) {
            it.to = titleRuns[0].to
        }
        readSubtitle(it, runsOf(r["subtitle"]))
        it.images = parseImages(r["thumbnailRenderer"])
        it.explicit = hasExplicitBadge(r["subtitleBadges"])
        it.kind = classify(it)
        return it
    }

    private fun cardItem(r: JsonObject): ParsedItem {
        val it = ParsedItem()
        val titleRuns = runsOf(r["title"])
        it.title = titleRuns.joinToString("") { r0 -> r0.text }.trim()
        if (titleRuns.isNotEmpty()) it.to = titleRuns[0].to
        if (it.to.browseId.isEmpty() && it.to.videoId.isEmpty()) it.to = targetOf(r["onTap"])
        readSubtitle(it, runsOf(r["subtitle"]))
        it.images = parseImages(r["thumbnail"])
        it.kind = classify(it)
        return it
    }

    private fun panelItem(r: JsonObject): ParsedItem {
        val it = ParsedItem()
        it.title = textOf(r["title"]).trim()
        it.to = targetOf(r["navigationEndpoint"])
        if (it.to.videoId.isEmpty()) it.to.videoId = r.s("videoId")
        readSubtitle(it, runsOf(r["longBylineText"]))
        if (it.artists.isEmpty()) it.artists = artistsOf(runsOf(r["shortBylineText"]))
        val ms = parseDurationMs(textOf(r["lengthText"]))
        if (ms > 0) it.durationMs = ms
        it.images = parseImages(r["thumbnail"])
        it.explicit = hasExplicitBadge(r["badges"])
        it.playable = r["unplayableText"] == null
        it.kind = if (it.to.videoId.isEmpty()) Kind.NONE else classify(it)
        return it
    }

    private fun classify(it: ParsedItem): Kind {
        val t = it.to
        if (isAlbumTarget(t)) return Kind.ALBUM
        if (t.pageType == "MUSIC_PAGE_TYPE_ARTIST") return Kind.ARTIST
        if (t.pageType == "MUSIC_PAGE_TYPE_PLAYLIST" || (t.pageType.isEmpty() && t.browseId.startsWith("VL"))) {
            return Kind.PLAYLIST
        }
        if (t.pageType.isNotEmpty()) return Kind.OTHER
        if (t.videoId.isNotEmpty()) {
            if (t.videoType == "MUSIC_VIDEO_TYPE_PODCAST_EPISODE" || it.type == "Episode" || it.type == "Podcast") {
                return Kind.OTHER
            }
            if (t.videoType == "MUSIC_VIDEO_TYPE_ATV") return Kind.SONG
            if (t.videoType.isNotEmpty() || it.type == "Video") return Kind.VIDEO
            return Kind.SONG
        }
        if (t.browseId.length == 24 && t.browseId.startsWith("UC")) return Kind.ARTIST
        return Kind.NONE
    }

    private fun toTrack(
        it: ParsedItem,
        album: AlbumRef? = null,
        fallbackArtists: List<ArtistRef>? = null,
    ): Track? {
        if (it.to.videoId.length != 11 || (it.kind != Kind.SONG && it.kind != Kind.VIDEO)) return null
        val artists = it.artists.ifEmpty { fallbackArtists.orEmpty() }
        var albumRef = album ?: it.album
        if (it.images.isNotEmpty() && (album == null || album.images.isEmpty())) {
            albumRef = albumRef.copy(images = it.images)
        }
        return Track(
            id = trackId(it.to.videoId),
            name = it.title,
            artists = artists,
            album = albumRef,
            durationMs = it.durationMs,
            trackNumber = it.index,
            explicit = it.explicit,
            playable = it.playable,
            videoId = it.to.videoId,
        )
    }

    private fun toAlbum(it: ParsedItem, fallbackArtists: List<ArtistRef>? = null): Album = Album(
        id = albumId(it.to.browseId),
        name = it.title,
        artists = it.artists.ifEmpty { fallbackArtists.orEmpty() },
        images = it.images,
        primaryType = primaryType(it.type),
        releaseDate = it.year,
    )

    private fun toArtist(it: ParsedItem): Artist = Artist(
        id = artistId(it.to.browseId),
        name = it.title,
        images = it.images,
        listenCount = if ("audience" in it.countWord || "listener" in it.countWord) it.count else 0L,
    )

    private fun toPlaylist(it: ParsedItem): Playlist {
        val owner = it.artists.firstOrNull()?.name ?: it.owner
        val known = isTrackCount(it.countWord)
        return Playlist(
            id = playlistId(it.to.browseId),
            name = it.title,
            images = it.images,
            ownerName = owner,
            totalTracks = if (known) it.count.toInt() else 0,
            countKnown = known,
        )
    }

    private fun toCard(it: ParsedItem): CardItem? {
        val card = when (it.kind) {
            Kind.SONG, Kind.VIDEO -> {
                val t = toTrack(it) ?: return null
                CardItem(
                    kind = CardKind.TRACK,
                    id = t.id,
                    title = it.title,
                    subtitle = it.subtitle.ifEmpty { t.artistLine },
                    images = it.images,
                    track = t,
                )
            }
            Kind.ALBUM -> CardItem(
                kind = CardKind.ALBUM,
                id = albumId(it.to.browseId),
                title = it.title,
                subtitle = it.subtitle,
                images = it.images,
                artists = it.artists,
            )
            Kind.ARTIST -> CardItem(
                kind = CardKind.ARTIST,
                id = artistId(it.to.browseId),
                title = it.title,
                subtitle = it.subtitle,
                images = it.images,
            )
            Kind.PLAYLIST -> CardItem(
                kind = CardKind.PLAYLIST,
                id = playlistId(it.to.browseId),
                title = it.title,
                subtitle = it.subtitle,
                images = it.images,
            )
            else -> return null
        }
        return if (card.title.isEmpty() || card.id.isEmpty()) null else card
    }

    private fun readSubtitle(it: ParsedItem, runs: List<Run>) {
        val shown = mutableListOf<String>()
        val plain = mutableListOf<List<Run>>()
        val segs = segments(runs)
        for ((i, seg) in segs.withIndex()) {
            val all = seg.joinToString("") { it.text }.trim()
            if (all.isEmpty()) continue
            shown.add(all)
            val linked = seg.any { it.to.browseId.isNotEmpty() }
            if (i == 0 && !linked && all in TYPE_WORDS) {
                it.type = all
                continue
            }
            val albumRun = seg.firstOrNull { isAlbumTarget(it.to) }
            if (albumRun != null) {
                if (it.album.id.isEmpty()) it.album = AlbumRef(albumId(albumRun.to.browseId), albumRun.text.trim())
                continue
            }
            if (seg.any { isArtistTarget(it.to) }) {
                if (it.artists.isEmpty()) it.artists = artistsOf(seg)
                continue
            }
            val ms = parseDurationMs(all)
            if (ms > 0) {
                if (it.durationMs == 0) it.durationMs = ms
                continue
            }
            if (all.length == 4 && all.all { c -> c in '0'..'9' } && (all[0] == '1' || all[0] == '2')) {
                it.year = all
                continue
            }
            if (all[0] in '0'..'9' && ' ' in all) {
                val n = parseCount(all)
                if (n > 0L) {
                    it.count = n
                    it.countWord = all.substringAfter(' ').trim().lowercase(Locale.ROOT)
                    continue
                }
            }
            plain.add(seg)
        }
        if (plain.isNotEmpty()) {
            if (it.artists.isEmpty()) it.artists = artistsOf(plain[0])
            it.owner = plain[0].joinToString("") { r -> r.text }.trim()
        }
        it.subtitle = shown.joinToString(" \u2022 ")
    }

    private fun segments(runs: List<Run>): List<List<Run>> {
        val out = mutableListOf(mutableListOf<Run>())
        for (r in runs) {
            if (r.text.trim() == "\u2022") {
                if (out.last().isNotEmpty()) out.add(mutableListOf())
            } else {
                out.last().add(r)
            }
        }
        if (out.last().isEmpty()) out.removeAt(out.lastIndex)
        return out
    }

    private fun artistsOf(seg: List<Run>): List<ArtistRef> {
        val out = mutableListOf<ArtistRef>()
        for (r in seg) {
            val t = r.text.trim().lowercase(Locale.ROOT)
            if (t in setOf(",", "&", "and", "x")) continue
            val name = r.text.trim()
            if (name.isEmpty()) continue
            when {
                isArtistTarget(r.to) && r.to.pageType != "MUSIC_PAGE_TYPE_USER_CHANNEL" ->
                    out.add(ArtistRef(artistId(r.to.browseId), name))
                isArtistTarget(r.to) -> out.add(ArtistRef("", name))
                else -> {
                    for (part in r.text.split(", ", " & ")) {
                        val p = part.trim()
                        if (p.isNotEmpty() && p.lowercase(Locale.ROOT) !in setOf(",", "&", "and", "x")) {
                            out.add(ArtistRef("", p))
                        }
                    }
                }
            }
        }
        return out
    }

    private fun targetOf(epEl: JsonElement?): Target {
        val t = Target()
        val ep = epEl as? JsonObject ?: return t
        var b = ep.o("browseEndpoint")
        var w = ep.o("watchEndpoint")
        val wp = ep.o("watchPlaylistEndpoint")
        if (b == null && w == null && wp == null) {
            for (v in ep.values) {
                val vo = v as? JsonObject ?: continue
                if (b == null) b = vo.o("browseEndpoint")
                if (w == null) w = vo.o("watchEndpoint")
            }
        }
        if (b != null) {
            t.browseId = b.s("browseId")
            t.params = b.s("params")
            t.pageType = b.o("browseEndpointContextSupportedConfigs")
                ?.o("browseEndpointContextMusicConfig")?.s("pageType").orEmpty()
        }
        if (w != null) {
            t.videoId = w.s("videoId")
            t.playlistId = w.s("playlistId")
            t.videoType = w.o("watchEndpointMusicSupportedConfigs")
                ?.o("watchEndpointMusicConfig")?.s("musicVideoType").orEmpty()
        }
        if (wp != null && t.playlistId.isEmpty()) {
            t.playlistId = wp.s("playlistId")
        }
        return t
    }

    private fun runsOf(node: JsonElement?): List<Run> {
        val obj = node as? JsonObject ?: return emptyList()
        val runs = obj.a("runs") ?: return textOf(node).takeIf { it.isNotEmpty() }?.let { listOf(Run(it)) } ?: emptyList()
        return runs.mapNotNull { el ->
            val ro = el as? JsonObject ?: return@mapNotNull null
            Run(ro.s("text"), targetOf(ro["navigationEndpoint"]))
        }
    }

    private fun isArtistTarget(t: Target): Boolean =
        t.pageType == "MUSIC_PAGE_TYPE_ARTIST" || t.pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL" ||
            (t.pageType.isEmpty() && t.browseId.length == 24 && t.browseId.startsWith("UC"))

    private fun isAlbumTarget(t: Target): Boolean =
        t.pageType == "MUSIC_PAGE_TYPE_ALBUM" || t.browseId.startsWith("MPREb_")

    private fun hasExplicitBadge(el: JsonElement?): Boolean {
        if (el == null) return false
        return findAllPrimitiveValues(el, "iconType").any { it == "MUSIC_EXPLICIT_BADGE" }
    }

    private fun primaryType(type: String): String = when (type) {
        "Single" -> "Single"
        "EP" -> "EP"
        else -> "Album"
    }

    private fun isTrackCount(word: String): Boolean =
        listOf("song", "track", "video", "episode").any { it in word }

    private fun parseImages(node: JsonElement?, square: Boolean = false): List<ImageRef> {
        if (node == null) return emptyList()
        val thumbs = (findFirstRaw(node, "thumbnails") as? JsonArray)
            ?: (findFirstRaw(node, "sources") as? JsonArray)
            ?: return emptyList()
        val list = thumbs.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            var url = obj.s("url")
            if (url.isEmpty()) return@mapNotNull null
            if (url.startsWith("//")) url = "https:$url"
            ImageRef(url, obj.i("width"), obj.i("height"))
        }.sortedBy { it.width }.toMutableList()
        if (list.isEmpty()) return list

        val big = list.last()
        if ("googleusercontent.com" !in big.url && "ggpht.com" !in big.url) return list
        val whMatch = WH_REGEX.find(big.url)
        val szMatch = SZ_REGEX.find(big.url)
        val base: String
        val bw: Int
        val bh: Int
        val rest: String
        val sForm: Boolean
        when {
            whMatch != null -> {
                base = big.url.substring(0, whMatch.range.first)
                bw = whMatch.groupValues[1].toIntOrNull() ?: return list
                bh = whMatch.groupValues[2].toIntOrNull() ?: return list
                rest = whMatch.groupValues[3]
                sForm = false
            }
            szMatch != null -> {
                base = big.url.substring(0, szMatch.range.first)
                bw = szMatch.groupValues[1].toIntOrNull() ?: return list
                bh = bw
                rest = szMatch.groupValues[2]
                sForm = true
            }
            else -> return list
        }
        if (bw <= 0 || bh <= 0) return list
        fun sized(w: Int, h: Int): ImageRef {
            if (sForm) return ImageRef("$base=s$w$rest", w, w)
            val r = if (square && "-p" !in rest) "-p$rest" else rest
            return ImageRef("$base=w$w-h$h$r", w, h)
        }
        if (square && bw != bh) {
            return listOf(120, 240, 544, 1080).map { sized(it, it) }
        }
        for (w in listOf(544, 1080)) {
            if (w <= big.width) continue
            val h = (w.toDouble() * bh / bw).roundToInt()
            list.add(sized(w, h))
        }
        return list
    }

    private fun continuationOf(node: JsonElement?): Pair<String, Boolean> {
        if (node == null) return "" to true
        findFirstRaw(node, "continuationCommand")?.o()?.s("token")?.takeIf { it.isNotEmpty() }?.let {
            return it to false
        }
        for (k in listOf("nextContinuationData", "nextRadioContinuationData")) {
            findFirstRaw(node, k)?.o()?.s("continuation")?.takeIf { it.isNotEmpty() }?.let {
                return it to true
            }
        }
        return "" to true
    }

    private fun headerOf(response: JsonObject, keys: List<String>): JsonObject? {
        for (k in keys) {
            findFirst(response, k)?.let { return it }
        }
        return null
    }

    private fun canonicalList(response: JsonObject): String {
        val url = findFirst(response, "microformatDataRenderer")?.s("urlCanonical").orEmpty()
        val at = url.indexOf("list=")
        if (at < 0) return ""
        return url.substring(at + 5).substringBefore('&')
    }

    private fun textOf(node: JsonElement?): String {
        if (node == null) return ""
        if (node is JsonPrimitive && node.isString) return node.content
        val obj = node as? JsonObject ?: return ""
        obj.a("runs")?.let { runs -> return runs.joinToString("") { it.o()?.s("text").orEmpty() } }
        return obj.s("simpleText").ifEmpty { obj.s("content") }
    }

    private fun parseDurationMs(s: String): Int {
        val t = s.trim()
        if (t.isEmpty() || t.length > 9) return 0
        val parts = t.split(':')
        if (parts.size !in 2..3) return 0
        var sec = 0
        for (p in parts) {
            val n = p.toIntOrNull() ?: return 0
            sec = sec * 60 + n
        }
        return sec * 1000
    }

    private fun parseCount(s: String): Long {
        val m = Regex("""^([\d,.]+)\s*([KMB])?""").find(s.trim()) ?: return 0L
        val num = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: return 0L
        val mult = when (m.groupValues[2]) {
            "K" -> 1e3
            "M" -> 1e6
            "B" -> 1e9
            else -> 1.0
        }
        return (num * mult).roundToLong()
    }

    private fun findAll(
        j: JsonElement,
        keys: Set<String>,
        out: MutableList<Pair<String, JsonObject>>,
        depth: Int = 0,
    ) {
        if (depth > 80) return
        when (j) {
            is JsonObject -> {
                for ((k, v) in j) {
                    if (k in keys && v is JsonObject) {
                        out.add(k to v)
                    } else if (v is JsonObject || v is JsonArray) {
                        findAll(v, keys, out, depth + 1)
                    }
                }
            }
            is JsonArray -> {
                for (el in j) {
                    if (el is JsonObject || el is JsonArray) findAll(el, keys, out, depth + 1)
                }
            }
            else -> {}
        }
    }

    private fun findAllKey(j: JsonElement, key: String, depth: Int = 0): List<JsonObject> {
        if (depth > 80) return emptyList()
        val out = mutableListOf<JsonObject>()
        when (j) {
            is JsonObject -> {
                for ((k, v) in j) {
                    if (k == key && v is JsonObject) out.add(v)
                    else if (v is JsonObject || v is JsonArray) out.addAll(findAllKey(v, key, depth + 1))
                }
            }
            is JsonArray -> {
                for (el in j) {
                    if (el is JsonObject || el is JsonArray) out.addAll(findAllKey(el, key, depth + 1))
                }
            }
            else -> {}
        }
        return out
    }

    private fun findAllPrimitiveValues(j: JsonElement, key: String, depth: Int = 0): List<String> {
        if (depth > 80) return emptyList()
        val out = mutableListOf<String>()
        when (j) {
            is JsonObject -> {
                for ((k, v) in j) {
                    if (k == key && v is JsonPrimitive && v.isString) out.add(v.content)
                    else if (v is JsonObject || v is JsonArray) out.addAll(findAllPrimitiveValues(v, key, depth + 1))
                }
            }
            is JsonArray -> {
                for (el in j) {
                    if (el is JsonObject || el is JsonArray) out.addAll(findAllPrimitiveValues(el, key, depth + 1))
                }
            }
            else -> {}
        }
        return out
    }

    private fun findFirst(j: JsonElement, key: String): JsonObject? = findFirstRaw(j, key) as? JsonObject

    private fun findFirstRaw(j: JsonElement, key: String, depth: Int = 0): JsonElement? {
        if (depth > 80) return null
        when (j) {
            is JsonObject -> {
                j[key]?.let { return it }
                for (v in j.values) {
                    if (v is JsonObject || v is JsonArray) findFirstRaw(v, key, depth + 1)?.let { return it }
                }
            }
            is JsonArray -> {
                for (el in j) {
                    if (el is JsonObject || el is JsonArray) findFirstRaw(el, key, depth + 1)?.let { return it }
                }
            }
            else -> {}
        }
        return null
    }

    private val WH_REGEX = Regex("""=w(\d{1,4})-h(\d{1,4})([^/=]*)$""")
    private val SZ_REGEX = Regex("""=s(\d{1,4})([^/=]*)$""")
}

private fun JsonElement.o(): JsonObject? = this as? JsonObject
private fun JsonObject.o(key: String): JsonObject? = this[key] as? JsonObject
private fun JsonObject.a(key: String): JsonArray? = this[key] as? JsonArray
private fun JsonObject.s(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
private fun JsonObject.i(key: String): Int = (this[key] as? JsonPrimitive)?.intOrNull ?: 0
