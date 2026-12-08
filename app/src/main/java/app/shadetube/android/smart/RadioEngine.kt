package app.shadetube.android.smart

import androidx.media3.common.Player
import app.shadetube.android.catalog.CatalogRepository
import app.shadetube.android.model.LIKED_SONGS_URI
import app.shadetube.android.model.Track
import app.shadetube.android.offline.LocalLibraryScanner
import app.shadetube.android.offline.PodcastRepository
import app.shadetube.android.soundcloud.SoundCloudParser
import app.shadetube.android.sources.LocalFilesMusicSource
import app.shadetube.android.spotify.SpotifySession
import app.shadetube.android.youtube.YouTubeWebParser
import app.shadetube.android.ytmusic.YtMusicParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class PlaybackRadioSeedKind { TRACK, ARTIST, ALBUM, PLAYLIST }

data class PlaybackRadioSeed(
    val kind: PlaybackRadioSeedKind,
    val id: String,
    val name: String,
    val seedTrack: Track? = null,
    val seedTracks: List<Track> = emptyList(),
)

data class RadioResult(
    val seed: PlaybackRadioSeed,
    val tracks: List<Track>,
    val sourceLabel: String,
)

/**
 * Pure, JVM-testable seed validation and Autoplay (endless queue) decision helpers
 * matching upstream `src/app/Radio.cpp`.
 */
object RadioPolicy {
    const val MAX_AUTOPLAY_SEEDS_PER_QUEUE = 8
    const val AUTOPLAY_TRIGGER_REMAINING = 1

    private val SPOTIFY_SEED_PREFIXES = listOf(
        "spotify:track:",
        "spotify:album:",
        "spotify:artist:",
        "spotify:playlist:",
    )

    fun normalizeRadioSeed(id: String): String? {
        if (id.isBlank()) return null
        if (id == LIKED_SONGS_URI) return id
        if (isYtmSeed(id)) return id
        if (isRegularYouTubeSeed(id)) return id
        if (isSoundCloudSeed(id)) return id
        if (isLocalSeed(id)) return id
        for (prefix in SPOTIFY_SEED_PREFIXES) {
            if (id.startsWith(prefix)) {
                val rest = id.removePrefix(prefix)
                if (rest.isNotEmpty() && rest.length <= 64 && rest.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }) {
                    return id
                }
            }
        }
        return null
    }

    fun isSoundCloudSeed(id: String): Boolean = SoundCloudParser.isSoundCloudId(id)

    fun isRegularYouTubeSeed(id: String): Boolean = YouTubeWebParser.isYouTubeId(id)

    fun isLocalSeed(id: String): Boolean =
        id.startsWith(LocalLibraryScanner.LOCAL_TRACK_PREFIX) ||
            id.startsWith(LocalFilesMusicSource.LOCAL_ARTIST_PREFIX) ||
            id.startsWith(LocalFilesMusicSource.LOCAL_ALBUM_PREFIX)

    fun isYtmSeed(id: String): Boolean =
        id.startsWith(YtMusicParser.TRACK_PREFIX) ||
            id.startsWith(YtMusicParser.ALBUM_PREFIX) ||
            id.startsWith(YtMusicParser.ARTIST_PREFIX) ||
            id.startsWith(YtMusicParser.PLAYLIST_PREFIX)

    fun isEligibleTrackForAutoplay(trackId: String): Boolean {
        if (trackId.isBlank()) return false
        if (trackId.startsWith(PodcastRepository.PODCAST_TRACK_PREFIX)) return false
        if (trackId.startsWith(RadioAndStationsRepository.RADIO_TRACK_PREFIX)) return false
        return true
    }

    /**
     * Returns true when Autoplay should proactively refill similar tracks:
     * - Autoplay setting enabled
     * - Repeat mode is OFF
     * - Queue has a valid current track that is not a podcast/audiobook/live internet radio
     * - Not already fetching and within per-queue seed budget
     * - Remaining tracks after currentIndex <= 1 (or playback reached STATE_ENDED)
     */
    fun shouldTriggerAutoplay(
        autoplayEnabled: Boolean,
        repeatMode: Int,
        queueSize: Int,
        currentIndex: Int,
        currentTrackId: String?,
        inFlight: Boolean,
        triedSeedsCount: Int,
        playbackEnded: Boolean = false,
    ): Boolean {
        if (!autoplayEnabled) return false
        if (repeatMode != Player.REPEAT_MODE_OFF) return false
        if (queueSize <= 0 || currentTrackId == null) return false
        if (!isEligibleTrackForAutoplay(currentTrackId)) return false
        if (inFlight || triedSeedsCount >= MAX_AUTOPLAY_SEEDS_PER_QUEUE) return false
        if (playbackEnded) return true
        if (currentIndex !in 0 until queueSize) return false
        val remaining = (queueSize - 1 - currentIndex).coerceAtLeast(0)
        return remaining <= AUTOPLAY_TRIGGER_REMAINING
    }

    /**
     * Picks the best untried seed track from the queue (current track first, then walking
     * backwards from the end of the queue), skipping blocked/ineligible tracks.
     */
    fun pickNextAutoplaySeed(
        queue: List<Track>,
        currentIndex: Int,
        triedSeeds: Set<String>,
        isBlocked: (Track) -> Boolean,
    ): Track? {
        fun eligible(t: Track?): Boolean {
            if (t == null || !t.playable || !isEligibleTrackForAutoplay(t.id)) return false
            if (t.id in triedSeeds) return false
            return !isBlocked(t)
        }
        val cur = queue.getOrNull(currentIndex)
        if (eligible(cur)) return cur
        for (i in queue.lastIndex downTo 0) {
            val cand = queue[i]
            if (eligible(cand)) return cand
        }
        return null
    }

    /**
     * Interleaves multiple candidate lists round-robin to preserve artist & seed variety.
     */
    fun interleaveLists(lists: List<List<Track>>, limit: Int): List<Track> {
        val out = ArrayList<Track>(limit)
        val seen = HashSet<String>()
        var idx = 0
        while (out.size < limit) {
            var progressed = false
            for (list in lists) {
                if (idx < list.size) {
                    progressed = true
                    val t = list[idx]
                    if (t.id.isEmpty() || seen.add(t.id)) {
                        out.add(t)
                        if (out.size >= limit) break
                    }
                }
            }
            if (!progressed) break
            idx++
        }
        return out
    }
}

/**
 * Full-featured Radio & Autoplay recommendation engine supporting Track, Artist, Album, and Playlist seeds.
 * Combines Spotify's native `inspiredby-mix` radio, YouTube Music's `next` automix radio,
 * artist similarity expansion, and search fallback — strictly filtered through [ContentFilterManager]
 * (Blacklist, 30-day Snooze, Skip Explicit, AI Music Filter, Blocked Genres) and respecting Private Session.
 */
class RadioEngine(
    private val catalog: CatalogRepository,
    private val spotifySession: SpotifySession,
    private val contentFilters: ContentFilterManager,
) {
    suspend fun buildRadio(
        seed: PlaybackRadioSeed,
        accountId: String,
        excludeIds: Set<String> = emptySet(),
        privateSession: Boolean = false,
        limit: Int = 35,
    ): RadioResult = withContext(Dispatchers.IO) {
        val raw = mutableListOf<Track>()
        val ownerProvider = catalog.registry.ownerForEntity(seed.id)
        var sourceLabel = when {
            RadioPolicy.isSoundCloudSeed(seed.id) -> "SoundCloud"
            RadioPolicy.isRegularYouTubeSeed(seed.id) -> "YouTube"
            RadioPolicy.isLocalSeed(seed.id) -> "Local"
            RadioPolicy.isYtmSeed(seed.id) -> "YouTube Music"
            else -> "Spotify"
        }

        // First delegate to the modular MusicSource that owns this entity (YouTube, Local, SoundCloud, etc.)
        if (ownerProvider != null && (RadioPolicy.isRegularYouTubeSeed(seed.id) || RadioPolicy.isLocalSeed(seed.id))) {
            val providerTracks = runCatching { ownerProvider.radio(seed, limit + 15) }.getOrDefault(emptyList())
            if (providerTracks.isNotEmpty()) {
                raw.addAll(providerTracks)
                sourceLabel = "${ownerProvider.id.displayName} Radio"
            }
        }

        when (seed.kind) {
            PlaybackRadioSeedKind.TRACK -> {
                val track = seed.seedTrack
                if (RadioPolicy.isSoundCloudSeed(seed.id)) {
                    val scTracks = runCatching { catalog.soundCloud.relatedTracks(seed.id, limit = limit + 15) }
                        .getOrDefault(emptyList())
                    if (scTracks.isNotEmpty()) {
                        raw.addAll(scTracks)
                        sourceLabel = "SoundCloud Radio"
                    }
                }
                val spotifyTracks = fetchSpotifyRadioIfSignedIn(seed.id, limit + 15)
                if (spotifyTracks.isNotEmpty()) {
                    raw.addAll(spotifyTracks)
                    sourceLabel = "Spotify Radio"
                }
                if (raw.size < limit) {
                    val ytmSeed = when {
                        RadioPolicy.isYtmSeed(seed.id) -> seed.id
                        track != null && track.videoId.isNotEmpty() -> "${YtMusicParser.TRACK_PREFIX}${track.videoId}"
                        else -> ""
                    }
                    if (ytmSeed.isNotEmpty()) {
                        val ytmTracks = runCatching { catalog.ytMusic.radio(ytmSeed, maxTracks = limit + 10) }.getOrDefault(emptyList())
                        if (ytmTracks.isNotEmpty()) {
                            raw.addAll(ytmTracks)
                            if (sourceLabel == "Spotify") sourceLabel = "YouTube Music Radio"
                        }
                    }
                }
                // Artist similarity & search fallback
                if (raw.size < limit && track != null) {
                    val firstArtist = track.artists.firstOrNull()
                    if (firstArtist != null && firstArtist.id.isNotEmpty()) {
                        if (raw.size < 10) {
                            raw.addAll(fetchSpotifyRadioIfSignedIn(firstArtist.id, limit))
                        }
                        if (raw.size < limit) {
                            raw.addAll(expandFromArtistId(firstArtist.id, limit - raw.size))
                        }
                    }
                    if (raw.size < limit) {
                        val q = "${track.artists.firstOrNull()?.name.orEmpty()} ${track.name}".trim()
                        if (RadioPolicy.isSoundCloudSeed(seed.id)) {
                            raw.addAll(runCatching { catalog.soundCloud.searchTracks(q, limit = limit - raw.size) }.getOrDefault(emptyList()))
                        }
                        if (raw.size < limit) {
                            raw.addAll(searchFallback(q, limit - raw.size))
                        }
                    }
                }
            }

            PlaybackRadioSeedKind.ARTIST -> {
                if (RadioPolicy.isSoundCloudSeed(seed.id)) {
                    val page = runCatching { catalog.soundCloud.artistPage(seed.id) }.getOrNull()
                    if (page != null) {
                        sourceLabel = "SoundCloud Radio"
                        val perSeed = mutableListOf<List<Track>>()
                        if (page.topTracks.isNotEmpty()) perSeed.add(page.topTracks.take(10))
                        for (t in page.topTracks.take(2)) {
                            val rel = runCatching { catalog.soundCloud.relatedTracks(t.id, limit = 15) }.getOrDefault(emptyList())
                            if (rel.isNotEmpty()) perSeed.add(rel)
                        }
                        for (sim in page.similar.take(3)) {
                            val simPage = runCatching { catalog.soundCloud.artistPage(sim.id) }.getOrNull()
                            if (simPage != null && simPage.topTracks.isNotEmpty()) {
                                perSeed.add(simPage.topTracks.take(6))
                            }
                        }
                        if (perSeed.isNotEmpty()) raw.addAll(RadioPolicy.interleaveLists(perSeed, limit + 10))
                    }
                }
                val sp = fetchSpotifyRadioIfSignedIn(seed.id, limit + 15)
                if (sp.isNotEmpty()) {
                    raw.addAll(sp)
                    sourceLabel = "Spotify Radio"
                }
                if (raw.size < limit && RadioPolicy.isYtmSeed(seed.id)) {
                    val yt = runCatching { catalog.ytMusic.radio(seed.id, maxTracks = limit + 10) }.getOrDefault(emptyList())
                    if (yt.isNotEmpty()) {
                        raw.addAll(yt)
                        sourceLabel = "YouTube Music Radio"
                    }
                }
                if (raw.size < limit) {
                    raw.addAll(expandFromArtistId(seed.id, limit - raw.size))
                }
                if (raw.size < limit && seed.name.isNotBlank()) {
                    raw.addAll(searchFallback("${seed.name} radio", limit - raw.size))
                }
            }

            PlaybackRadioSeedKind.ALBUM -> {
                val sp = fetchSpotifyRadioIfSignedIn(seed.id, limit + 15)
                if (sp.isNotEmpty()) {
                    raw.addAll(sp)
                    sourceLabel = "Spotify Radio"
                }
                if (raw.size < limit && RadioPolicy.isYtmSeed(seed.id)) {
                    val yt = runCatching { catalog.ytMusic.radio(seed.id, maxTracks = limit + 10) }.getOrDefault(emptyList())
                    if (yt.isNotEmpty()) {
                        raw.addAll(yt)
                        sourceLabel = "YouTube Music Radio"
                    }
                }
                if (raw.size < limit) {
                    val albumTracks = seed.seedTracks.ifEmpty {
                        runCatching { catalog.album(seed.id).tracks }.getOrDefault(emptyList())
                    }
                    val cleanSeeds = contentFilters.filterTracksForRecommendations(accountId, albumTracks)
                    val perSeedLists = mutableListOf<List<Track>>()
                    for (t in cleanSeeds.take(2)) {
                        val sub = fetchTrackSubRadio(t, 20)
                        if (sub.isNotEmpty()) perSeedLists.add(sub)
                    }
                    if (perSeedLists.isNotEmpty()) {
                        raw.addAll(RadioPolicy.interleaveLists(perSeedLists, limit))
                    }
                    val primaryArtistId = albumTracks.firstOrNull()?.artists?.firstOrNull()?.id.orEmpty()
                    if (raw.size < limit && primaryArtistId.isNotEmpty()) {
                        raw.addAll(expandFromArtistId(primaryArtistId, limit - raw.size))
                    }
                }
                if (raw.size < limit && seed.name.isNotBlank()) {
                    raw.addAll(searchFallback(seed.name, limit - raw.size))
                }
            }

            PlaybackRadioSeedKind.PLAYLIST -> {
                if (RadioPolicy.isYtmSeed(seed.id)) {
                    val yt = runCatching { catalog.ytMusic.radio(seed.id, maxTracks = limit + 15) }.getOrDefault(emptyList())
                    if (yt.isNotEmpty()) {
                        raw.addAll(yt)
                        sourceLabel = "YouTube Music Radio"
                    }
                } else if (seed.id.startsWith("spotify:playlist:")) {
                    val sp = fetchSpotifyRadioIfSignedIn(seed.id, limit + 15)
                    if (sp.isNotEmpty()) {
                        raw.addAll(sp)
                        sourceLabel = "Spotify Radio"
                    }
                }
                // Upstream behavior: playlists typically don't have a direct Spotify radio URI,
                // so pick up to 3 diverse unblocked tracks from the playlist and interleave their radios!
                if (raw.size < limit) {
                    val playlistTracks = seed.seedTracks.ifEmpty {
                        runCatching { catalog.playlistTracks(seed.id, offset = 0, limit = 30).first.items }
                            .getOrDefault(emptyList())
                    }
                    val cleanSeeds = contentFilters.filterTracksForRecommendations(accountId, playlistTracks)
                    val diverseSeeds = pickDiverseSeedTracks(cleanSeeds, maxSeeds = 3)
                    val perSeedLists = mutableListOf<List<Track>>()
                    for (t in diverseSeeds) {
                        val sub = fetchTrackSubRadio(t, 20)
                        if (sub.isNotEmpty()) perSeedLists.add(sub)
                    }
                    if (perSeedLists.isNotEmpty()) {
                        raw.addAll(RadioPolicy.interleaveLists(perSeedLists, limit + 10))
                    }
                    // Also expand from playlist's artists if still light
                    if (raw.size < limit) {
                        val artistIds = diverseSeeds.mapNotNull { it.artists.firstOrNull()?.id?.takeIf { id -> id.isNotEmpty() } }.distinct()
                        for (aid in artistIds.take(2)) {
                            if (raw.size >= limit) break
                            raw.addAll(expandFromArtistId(aid, limit - raw.size))
                        }
                    }
                }
                if (raw.size < limit && seed.name.isNotBlank()) {
                    raw.addAll(searchFallback("${seed.name} mix", limit - raw.size))
                }
            }
        }

        // Private session: never persists radio history or user profiling side effects (pure ephemeral result).
        @Suppress("UNUSED_VARIABLE")
        val ephemeral = privateSession

        val filtered = contentFilters.filterTracksForRecommendations(
            accountId = accountId,
            candidates = raw,
            excludeIds = excludeIds,
        ).take(limit)

        RadioResult(seed = seed, tracks = filtered, sourceLabel = sourceLabel)
    }

    suspend fun fetchAutoplayRecommendations(
        queue: List<Track>,
        currentIndex: Int,
        triedSeeds: MutableSet<String>,
        accountId: String,
        privateSession: Boolean,
        limit: Int = 15,
    ): Pair<Track?, List<Track>> = withContext(Dispatchers.IO) {
        val existingIds = queue.map { it.id }.toSet()
        // Precompute blocked status once for seed selection
        val unblockedIds = contentFilters.filterTracksForRecommendations(accountId, queue).map { it.id }.toSet()
        while (triedSeeds.size < RadioPolicy.MAX_AUTOPLAY_SEEDS_PER_QUEUE) {
            val seedTrack = RadioPolicy.pickNextAutoplaySeed(
                queue = queue,
                currentIndex = currentIndex,
                triedSeeds = triedSeeds,
                isBlocked = { it.id !in unblockedIds },
            ) ?: return@withContext (null to emptyList())

            triedSeeds.add(seedTrack.id)
            val res = buildRadio(
                seed = PlaybackRadioSeed(
                    kind = PlaybackRadioSeedKind.TRACK,
                    id = seedTrack.id,
                    name = seedTrack.name,
                    seedTrack = seedTrack,
                ),
                accountId = accountId,
                excludeIds = existingIds,
                privateSession = privateSession,
                limit = limit,
            )
            if (res.tracks.isNotEmpty()) {
                return@withContext (seedTrack to res.tracks)
            }
        }
        null to emptyList()
    }

    private suspend fun fetchSpotifyRadioIfSignedIn(seedUri: String, limit: Int): List<Track> {
        if (!spotifySession.isSignedIn || !seedUri.startsWith("spotify:")) return emptyList()
        val radioPlaylistUri = runCatching { spotifySession.api.radioPlaylist(seedUri) }.getOrNull()
        if (radioPlaylistUri.isNullOrEmpty()) return emptyList()
        return runCatching {
            spotifySession.api.playlistTracks(radioPlaylistUri, offset = 0, limit = limit).first.items
        }.getOrDefault(emptyList())
    }

    private suspend fun fetchTrackSubRadio(track: Track, limit: Int): List<Track> {
        if (RadioPolicy.isRegularYouTubeSeed(track.id) || RadioPolicy.isLocalSeed(track.id)) {
            val owner = catalog.registry.ownerForEntity(track.id)
            if (owner != null) {
                val sub = runCatching {
                    owner.radio(PlaybackRadioSeed(PlaybackRadioSeedKind.TRACK, track.id, track.name, seedTrack = track), limit)
                }.getOrDefault(emptyList())
                if (sub.isNotEmpty()) return sub
            }
        }
        if (SoundCloudParser.isTrackId(track.id)) {
            val sc = runCatching { catalog.soundCloud.relatedTracks(track.id, limit = limit) }.getOrDefault(emptyList())
            if (sc.isNotEmpty()) return sc
        }
        val sp = fetchSpotifyRadioIfSignedIn(track.id, limit)
        if (sp.isNotEmpty()) return sp
        val ytmSeed = when {
            RadioPolicy.isYtmSeed(track.id) -> track.id
            track.videoId.isNotEmpty() -> "${YtMusicParser.TRACK_PREFIX}${track.videoId}"
            else -> ""
        }
        if (ytmSeed.isNotEmpty()) {
            val yt = runCatching { catalog.ytMusic.radio(ytmSeed, maxTracks = limit) }.getOrDefault(emptyList())
            if (yt.isNotEmpty()) return yt
        }
        val firstArtistId = track.artists.firstOrNull()?.id.orEmpty()
        if (firstArtistId.isNotEmpty()) {
            return expandFromArtistId(firstArtistId, limit)
        }
        return emptyList()
    }

    private suspend fun expandFromArtistId(artistId: String, limit: Int): List<Track> {
        if (artistId.isEmpty() || limit <= 0) return emptyList()
        val page = runCatching { catalog.artistPage(artistId) }.getOrNull() ?: return emptyList()
        val lists = mutableListOf<List<Track>>()
        if (page.topTracks.isNotEmpty()) lists.add(page.topTracks.take(8))
        for (sim in page.similar.take(4)) {
            if (sim.id.isEmpty()) continue
            val simPage = runCatching { catalog.artistPage(sim.id) }.getOrNull()
            if (simPage != null && simPage.topTracks.isNotEmpty()) {
                lists.add(simPage.topTracks.take(5))
            }
        }
        return RadioPolicy.interleaveLists(lists, limit)
    }

    private suspend fun searchFallback(query: String, limit: Int): List<Track> {
        if (query.isBlank() || limit <= 0) return emptyList()
        val (_, sr) = runCatching { catalog.search(query) }.getOrNull() ?: return emptyList()
        return sr.tracks.take(limit)
    }

    private fun pickDiverseSeedTracks(tracks: List<Track>, maxSeeds: Int): List<Track> {
        val picked = mutableListOf<Track>()
        val usedArtists = HashSet<String>()
        for (t in tracks) {
            val artistKey = t.artists.firstOrNull()?.name?.lowercase(java.util.Locale.ROOT).orEmpty()
            if (artistKey.isEmpty() || usedArtists.add(artistKey)) {
                picked.add(t)
                if (picked.size >= maxSeeds) return picked
            }
        }
        for (t in tracks) {
            if (picked.size >= maxSeeds) break
            if (picked.none { it.id == t.id }) picked.add(t)
        }
        return picked
    }
}
