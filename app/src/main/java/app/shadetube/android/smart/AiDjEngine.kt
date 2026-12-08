package app.shadetube.android.smart

import app.shadetube.android.catalog.ActiveCatalogSource
import app.shadetube.android.catalog.CatalogRepository
import app.shadetube.android.model.Track
import app.shadetube.android.soundcloud.SoundCloudParser
import app.shadetube.android.sources.MusicSourceId
import app.shadetube.android.stats.ListeningStatsRepository
import app.shadetube.android.stats.StatsWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalTime
import java.util.Locale

enum class DjSourceMode {
    ALL_ENABLED,
    SOUNDCLOUD_ONLY,
    PRIMARY_ONLY,
}

data class DjSetResult(
    val title: String,
    val moodSummary: String,
    val tracks: List<Track>,
    val sourcesUsed: Set<String>,
)

/**
 * Pure, JVM-testable helper logic for the adaptive AI DJ (daypart chart selection,
 * source blending, and private-session history isolation).
 */
object AiDjPolicy {
    fun soundCloudGenreForHour(hourOfDay: Int): Pair<String, String> = when (hourOfDay) {
        in 5..11 -> "soundcloud:genres:ambient" to "Morning Flow"
        in 12..17 -> "soundcloud:genres:all-music" to "Afternoon Energy"
        in 18..22 -> "soundcloud:genres:electronic" to "Evening Club"
        else -> "soundcloud:genres:ambient" to "Late Night Chill"
    }

    fun resolveSourceMode(requested: DjSourceMode, soundCloudEnabled: Boolean): DjSourceMode {
        if (!soundCloudEnabled && requested == DjSourceMode.SOUNDCLOUD_ONLY) return DjSourceMode.PRIMARY_ONLY
        if (!soundCloudEnabled && requested == DjSourceMode.ALL_ENABLED) return DjSourceMode.PRIMARY_ONLY
        return requested
    }

    fun blendAndOrder(
        primaryTracks: List<Track>,
        soundCloudTracks: List<Track>,
        mode: DjSourceMode,
        limit: Int,
    ): List<Track> {
        val raw = when (mode) {
            DjSourceMode.SOUNDCLOUD_ONLY -> soundCloudTracks.take(limit)
            DjSourceMode.PRIMARY_ONLY -> primaryTracks.take(limit)
            DjSourceMode.ALL_ENABLED -> {
                val pools = listOfNotNull(
                    primaryTracks.takeIf { it.isNotEmpty() },
                    soundCloudTracks.takeIf { it.isNotEmpty() },
                )
                RadioPolicy.interleaveLists(pools, limit)
            }
        }
        return if (raw.size >= 3) {
            SmartReorderEngine.reorder(raw, emptyMap(), SmartReorderArc.FLOW)
        } else {
            raw
        }
    }
}

/**
 * Adaptive AI DJ engine combining user listening taste, time-of-day mood, harmonic Smart Reorder,
 * Spotify / YouTube Music Radio, and SoundCloud discovery/related tracks — strictly enforcing
 * Blacklist, 30-day Snooze, Skip Explicit, AI Music Filter, Blocked Genres, and Private Session.
 */
class AiDjEngine(
    private val catalog: CatalogRepository,
    private val radioEngine: RadioEngine,
    private val statsRepo: ListeningStatsRepository,
    private val contentFilters: ContentFilterManager,
) {
    suspend fun buildDjSet(
        accountId: String,
        currentQueue: List<Track>,
        vibePrompt: String = "",
        sourceMode: DjSourceMode = DjSourceMode.ALL_ENABLED,
        soundCloudEnabled: Boolean = true,
        privateSession: Boolean = false,
        limit: Int = 30,
    ): DjSetResult = withContext(Dispatchers.IO) {
        val effectiveMode = AiDjPolicy.resolveSourceMode(sourceMode, soundCloudEnabled)
        val hour = LocalTime.now().hour
        val (scGenreUrn, daypartLabel) = AiDjPolicy.soundCloudGenreForHour(hour)
        val cleanPrompt = vibePrompt.trim()

        // Respect Private Session: never read persistent listening history when privateSession is ON
        val recentTopArtists: List<String> = if (!privateSession) {
            runCatching {
                statsRepo.computeSummary(accountId, StatsWindow.DAYS_30).topArtists.take(4).map { it.title }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val queueAnchors = currentQueue.filter { it.playable }.take(4)
        val primaryPool = mutableListOf<Track>()
        val scPool = mutableListOf<Track>()

        // 1. Primary catalog / RadioEngine pool (Spotify / YTM / active)
        if (effectiveMode != DjSourceMode.SOUNDCLOUD_ONLY) {
            if (cleanPrompt.isNotEmpty()) {
                val (_, sr) = runCatching { catalog.search(cleanPrompt) }.getOrNull() ?: (null to null)
                primaryPool.addAll(sr?.tracks.orEmpty().take(12))
            }
            val anchor = queueAnchors.firstOrNull { !SoundCloudParser.isTrackId(it.id) } ?: queueAnchors.firstOrNull()
            if (anchor != null) {
                val radioRes = runCatching {
                    radioEngine.buildRadio(
                        seed = PlaybackRadioSeed(PlaybackRadioSeedKind.TRACK, anchor.id, anchor.name, seedTrack = anchor),
                        accountId = accountId,
                        privateSession = privateSession,
                        limit = 16,
                    )
                }.getOrNull()
                if (radioRes != null) primaryPool.addAll(radioRes.tracks)
            }
            for (artist in recentTopArtists.take(2)) {
                if (primaryPool.size >= limit) break
                val (_, sr) = runCatching { catalog.search(artist) }.getOrNull() ?: (null to null)
                primaryPool.addAll(sr?.tracks.orEmpty().take(6))
            }
            // Also pull regular YouTube related/search tracks when YouTube source is enabled and pool is light
            if (primaryPool.size < limit && catalog.isSourceEnabled(MusicSourceId.YOUTUBE)) {
                val ytAnchor = queueAnchors.firstOrNull { it.isRegularYouTube && it.videoId.isNotEmpty() }
                if (ytAnchor != null) {
                    val ytRel = runCatching { catalog.youtubeWeb.relatedVideos(ytAnchor.videoId, limit = 12) }.getOrDefault(emptyList())
                    primaryPool.addAll(ytRel)
                } else if (cleanPrompt.isNotEmpty()) {
                    val (_, ytSr) = runCatching { catalog.search(cleanPrompt, sourceOverride = ActiveCatalogSource.YOUTUBE) }.getOrNull() ?: (null to null)
                    primaryPool.addAll(ytSr?.tracks.orEmpty().take(8))
                }
            }
            // Include local library tracks when Local source is active or pool is still light
            if (primaryPool.size < limit && catalog.isSourceEnabled(MusicSourceId.LOCAL)) {
                val qLocal = cleanPrompt.ifEmpty { recentTopArtists.firstOrNull().orEmpty() }
                if (qLocal.isNotEmpty()) {
                    val (_, locSr) = runCatching { catalog.search(qLocal, sourceOverride = ActiveCatalogSource.LOCAL) }.getOrNull() ?: (null to null)
                    primaryPool.addAll(locSr?.tracks.orEmpty().take(6))
                }
            }
        }

        // 2. SoundCloud pool (native related tracks + prompt/taste search + time-of-day SoundCloud charts)
        if (effectiveMode != DjSourceMode.PRIMARY_ONLY && soundCloudEnabled) {
            val scAnchor = queueAnchors.firstOrNull { SoundCloudParser.isTrackId(it.id) }
            if (scAnchor != null) {
                val rel = runCatching { catalog.soundCloud.relatedTracks(scAnchor.id, limit = 18) }.getOrDefault(emptyList())
                scPool.addAll(rel)
            }
            if (cleanPrompt.isNotEmpty()) {
                val found = runCatching { catalog.soundCloud.searchTracks(cleanPrompt, limit = 15) }.getOrDefault(emptyList())
                scPool.addAll(found)
                // Expand from first found SoundCloud track's related graph for genuine DJ variety
                found.firstOrNull()?.let { first ->
                    val rel = runCatching { catalog.soundCloud.relatedTracks(first.id, limit = 12) }.getOrDefault(emptyList())
                    scPool.addAll(rel)
                }
            } else {
                val tasteQueries = buildList {
                    addAll(recentTopArtists.take(2))
                    queueAnchors.firstOrNull()?.artists?.firstOrNull()?.name?.takeIf { it.isNotBlank() }?.let(::add)
                }.distinct()
                for (q in tasteQueries.take(2)) {
                    val found = runCatching { catalog.soundCloud.searchTracks(q, limit = 8) }.getOrDefault(emptyList())
                    scPool.addAll(found)
                }
                if (scPool.size < limit) {
                    val chartTracks = runCatching { catalog.soundCloud.fetchCharts(scGenreUrn, limit = 16) }.getOrDefault(emptyList())
                    scPool.addAll(chartTracks)
                }
            }
        }

        val filteredPrimary = contentFilters.filterTracksForRecommendations(accountId, primaryPool)
        val filteredSc = contentFilters.filterTracksForRecommendations(accountId, scPool)
        val blended = AiDjPolicy.blendAndOrder(filteredPrimary, filteredSc, effectiveMode, limit)

        // Final deduplicated filter pass
        val finalTracks = contentFilters.filterTracksForRecommendations(accountId, blended).take(limit)
        val sources = finalTracks.map { it.effectiveSource.lowercase(Locale.ROOT) }.toSet()

        val label = if (cleanPrompt.isNotEmpty()) {
            "AI DJ • $cleanPrompt"
        } else {
            "AI DJ • $daypartLabel"
        }
        val summary = buildList {
            add(daypartLabel)
            if (cleanPrompt.isNotEmpty()) add(cleanPrompt)
            if ("soundcloud" in sources) add("SoundCloud")
            if (privateSession) add("Private")
        }.joinToString(" • ")

        DjSetResult(
            title = label,
            moodSummary = summary,
            tracks = finalTracks,
            sourcesUsed = sources,
        )
    }
}
