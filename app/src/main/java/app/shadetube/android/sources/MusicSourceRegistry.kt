package app.shadetube.android.sources

import app.shadetube.android.core.CatalogPreference
import app.shadetube.android.core.SettingsRepository
import app.shadetube.android.model.PlaybackVariant
import app.shadetube.android.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Central extensible registry of [MusicSource] providers.
 * Adding a new music source requires only implementing [MusicSource] and calling [register].
 */
class MusicSourceRegistry(
    private val settingsRepository: SettingsRepository,
) {
    private val providers = CopyOnWriteArrayList<MusicSource>()

    fun register(source: MusicSource) {
        providers.removeAll { it.id == source.id }
        providers.add(source)
    }

    fun allRegistered(): List<MusicSource> = providers.toList()

    fun get(id: MusicSourceId): MusicSource? = providers.firstOrNull { it.id == id }

    fun ownerForEntity(uri: String): MusicSource? {
        if (uri.isBlank()) return null
        return providers.firstOrNull { it.ownsEntityId(uri) }
    }

    fun isEnabled(id: MusicSourceId): Boolean {
        val s = settingsRepository.settings.value
        return id in s.enabledSources
    }

    fun orderedPriority(): List<MusicSourceId> =
        MusicSourcePolicy.normalizePriority(settingsRepository.settings.value.sourcePriority)

    fun orderedEnabledSources(includeUnavailable: Boolean = false): List<MusicSource> {
        val s = settingsRepository.settings.value
        val byId = providers.associateBy { it.id }
        return MusicSourcePolicy.orderedEnabled(
            priority = s.sourcePriority,
            enabled = s.enabledSources,
            availabilityCheck = { id ->
                val src = byId[id] ?: return@orderedEnabled false
                includeUnavailable || src.isAvailable()
            },
        ).mapNotNull { byId[it] }
    }

    /**
     * Picks the active catalog source based on explicit [CatalogPreference] + per-source enablement
     * + user's configured priority order.
     */
    fun activeCatalogSource(): MusicSourceId {
        val s = settingsRepository.settings.value
        val enabledAvailable = orderedEnabledSources(includeUnavailable = false)
        val availableIds = enabledAvailable.map { it.id }

        val explicit = when (s.catalogPreference) {
            CatalogPreference.YTMUSIC -> MusicSourceId.YTMUSIC
            CatalogPreference.YOUTUBE -> MusicSourceId.YOUTUBE
            CatalogPreference.SOUNDCLOUD -> MusicSourceId.SOUNDCLOUD
            CatalogPreference.LOCAL -> MusicSourceId.LOCAL
            CatalogPreference.AUTO -> null
        }
        if (explicit != null && explicit in availableIds) return explicit

        return availableIds.firstOrNull() ?: MusicSourceId.YTMUSIC
    }

    /**
     * Searches playable alternative variants across streamable sources (or one specific source),
     * ordered according to the user's configured source priority.
     * When [includeAllPickable] is true, all registered stream-capable sources are queried
     * (enabled sources first) so the user can always rescue a failing track from any available source.
     */
    suspend fun searchVariants(
        track: Track,
        manualQuery: String = "",
        filterSource: MusicSourceId? = null,
        perSourceLimit: Int = 10,
        includeAllPickable: Boolean = false,
    ): List<PlaybackVariant> = withContext(Dispatchers.IO) {
        val targetSources = if (filterSource != null) {
            listOfNotNull(get(filterSource)?.takeIf { it.id.supportsStreamFallback })
        } else if (includeAllPickable) {
            val enabled = orderedEnabledSources(includeUnavailable = false).filter { it.id.supportsStreamFallback }
            val byId = providers.associateBy { it.id }
            val rest = orderedPriority()
                .filter { it.supportsStreamFallback }
                .mapNotNull { byId[it] }
                .filter { src -> enabled.none { it.id == src.id } }
            enabled + rest
        } else {
            orderedEnabledSources(includeUnavailable = false).filter { it.id.supportsStreamFallback }
        }
        if (targetSources.isEmpty()) return@withContext emptyList()

        coroutineScope {
            val jobs = targetSources.map { src ->
                async {
                    runCatching { src.findVariants(track, manualQuery, perSourceLimit) }
                        .getOrDefault(emptyList())
                }
            }
            val combined = mutableListOf<PlaybackVariant>()
            val seenKeys = HashSet<String>()
            for (job in jobs) {
                for (v in job.await()) {
                    val key = "${v.sourceId}|${v.mediaId}"
                    if (seenKeys.add(key)) combined.add(v)
                }
            }
            combined
        }
    }
}
