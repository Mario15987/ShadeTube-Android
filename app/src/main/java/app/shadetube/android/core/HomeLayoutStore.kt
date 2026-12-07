package app.shadetube.android.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class HomePin(
    val kind: String, // "playlist" | "album" | "artist" | "liked" | "smart"
    val id: String,
    val name: String,
    val subtitle: String = "",
    val image: String = "",
    val at: Long = System.currentTimeMillis() / 1000L,
) {
    fun same(k: String, i: String): Boolean = kind == k && id == i
}

@Serializable
data class HomeLayout(
    val order: List<String> = emptyList(),
    val hidden: List<String> = emptyList(),
    val pins: List<HomePin> = emptyList(),
) {
    fun isHidden(id: String): Boolean = id in hidden
    fun isPinned(kind: String, id: String): Boolean = pins.any { it.same(kind, id) }
    fun customized(): Boolean = order.isNotEmpty() || hidden.isNotEmpty()
}

/**
 * Pure layout logic matching upstream `src/app/HomeLayout.{h,cpp}`:
 * - Preserves user shelf order for seen shelves
 * - Places newly introduced shelves right after their natural predecessor
 * - Preserves order slots for temporarily absent shelves (e.g. seasonal/new releases)
 * - Supports hiding shelves and pinning up to 48 items to the top "Pinned" shelf
 */
object HomeLayoutLogic {
    const val PINNED_SHELF_ID = "pinned"
    const val MAX_ORDER = 200
    const val MAX_HIDDEN = 100
    const val MAX_PINS = 48

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    fun arrange(natural: List<String>, layout: HomeLayout): List<String> {
        if (natural.isEmpty()) return emptyList()
        val naturalUnique = natural.distinct()
        if (layout.order.isEmpty()) return naturalUnique

        val present = naturalUnique.toSet()
        val known = layout.order.filter { it in present }.toMutableList()
        val placed = known.toMutableSet()

        // Any shelf never seen before is inserted right after its natural predecessor
        for (i in naturalUnique.indices) {
            val id = naturalUnique[i]
            if (id in placed) continue
            var insertAt = 0
            for (prevIdx in i - 1 downTo 0) {
                val pred = naturalUnique[prevIdx]
                val predPos = known.indexOf(pred)
                if (predPos >= 0) {
                    insertAt = predPos + 1
                    break
                }
            }
            known.add(insertAt.coerceIn(0, known.size), id)
            placed.add(id)
        }
        return known
    }

    fun move(layout: HomeLayout, shown: List<String>, id: String, to: Int): HomeLayout {
        val from = shown.indexOf(id)
        if (from < 0 || shown.size < 2) return layout
        val clampedTo = to.coerceIn(0, shown.lastIndex)
        if (from == clampedTo) return layout

        val reorderedShown = shown.toMutableList()
        val moved = reorderedShown.removeAt(from)
        reorderedShown.add(clampedTo, moved)

        // Preserve any saved off-screen shelf IDs after the same neighbor as before
        val shownSet = shown.toSet()
        val merged = reorderedShown.toMutableList()
        val prevOrder = layout.order
        for (idx in prevOrder.indices) {
            val off = prevOrder[idx]
            if (off in shownSet || off in merged) continue
            var anchorPos = -1
            for (k in idx - 1 downTo 0) {
                val p = merged.indexOf(prevOrder[k])
                if (p >= 0) {
                    anchorPos = p
                    break
                }
            }
            if (anchorPos >= 0) merged.add(anchorPos + 1, off) else merged.add(off)
        }
        return layout.copy(order = merged.take(MAX_ORDER))
    }

    fun setHidden(layout: HomeLayout, id: String, hide: Boolean): HomeLayout {
        val cur = layout.hidden.toMutableList()
        val changed = if (hide) {
            if (id in cur || cur.size >= MAX_HIDDEN) false else cur.add(id)
        } else {
            cur.remove(id)
        }
        return if (changed) layout.copy(hidden = cur) else layout
    }

    fun pin(layout: HomeLayout, item: HomePin): HomeLayout {
        if (layout.isPinned(item.kind, item.id) || layout.pins.size >= MAX_PINS) return layout
        return layout.copy(pins = listOf(item) + layout.pins)
    }

    fun unpin(layout: HomeLayout, kind: String, id: String): HomeLayout {
        val next = layout.pins.filterNot { it.same(kind, id) }
        return if (next.size == layout.pins.size) layout else layout.copy(pins = next)
    }

    fun reset(layout: HomeLayout): HomeLayout = layout.copy(order = emptyList(), hidden = emptyList())

    fun toJson(layout: HomeLayout): String = json.encodeToString(HomeLayout.serializer(), layout)

    fun fromJson(text: String): HomeLayout {
        val parsed = runCatching { json.decodeFromString(HomeLayout.serializer(), text) }.getOrNull()
            ?: return HomeLayout()
        return HomeLayout(
            order = parsed.order.distinct().take(MAX_ORDER),
            hidden = parsed.hidden.distinct().take(MAX_HIDDEN),
            pins = parsed.pins.distinctBy { "${it.kind}:${it.id}" }.take(MAX_PINS),
        )
    }
}

class HomeLayoutStore(context: Context) {
    private val dir = File(context.filesDir, "home_layouts").apply { mkdirs() }
    private var accountKey: String = "guest"

    private val _layout = MutableStateFlow(loadForAccount(accountKey))
    val layout: StateFlow<HomeLayout> = _layout.asStateFlow()

    fun switchAccount(accountId: String?) {
        val next = sanitizeAccountKey(accountId)
        if (next == accountKey) return
        accountKey = next
        _layout.value = loadForAccount(next)
    }

    fun update(transform: (HomeLayout) -> HomeLayout) {
        val next = transform(_layout.value)
        if (next == _layout.value) return
        _layout.value = next
        saveForAccount(accountKey, next)
    }

    fun togglePin(pin: HomePin): Boolean {
        val already = _layout.value.isPinned(pin.kind, pin.id)
        update { cur ->
            if (already) HomeLayoutLogic.unpin(cur, pin.kind, pin.id)
            else HomeLayoutLogic.pin(cur, pin)
        }
        return !already
    }

    private fun fileFor(key: String): File = File(dir, "home_layout_$key.json")

    private fun loadForAccount(key: String): HomeLayout {
        val file = fileFor(key)
        if (!file.exists()) return HomeLayout()
        return runCatching { HomeLayoutLogic.fromJson(file.readText(Charsets.UTF_8)) }.getOrDefault(HomeLayout())
    }

    private fun saveForAccount(key: String, layout: HomeLayout) {
        runCatching {
            val file = fileFor(key)
            val tmp = File(dir, "${file.name}.tmp")
            tmp.writeText(HomeLayoutLogic.toJson(layout), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(HomeLayoutLogic.toJson(layout), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun sanitizeAccountKey(raw: String?): String {
        val clean = raw.orEmpty().replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32)
        return clean.ifEmpty { "guest" }
    }
}
