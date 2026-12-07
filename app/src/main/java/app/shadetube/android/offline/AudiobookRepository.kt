package app.shadetube.android.offline

import app.shadetube.android.core.HttpClient
import app.shadetube.android.db.PodcastDao
import app.shadetube.android.db.PodcastEpisodeEntity
import app.shadetube.android.db.PodcastShowEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.util.Locale

data class LibriVoxBook(
    val id: String,
    val title: String,
    val author: String,
    val description: String,
    val language: String,
    val genres: List<String>,
    val totalTime: String,
    val rssUrl: String,
    val archiveIdentifier: String,
    val coverUrl: String,
)

/**
 * LibriVox Free Public-Domain Audiobooks client:
 * - Search, Popular, Recent, Genre, and 28-Language catalog filters via LibriVox API & Internet Archive
 * - Full chapter list with per-chapter reader credits
 * - Persists into PodcastDao (isAudiobook = true) to reuse resume position, offline chapter downloads, and Speech DSP
 */
class AudiobookRepository(
    private val http: HttpClient,
    private val podcastDao: PodcastDao,
) {
    private val json = Json { ignoreUnknownKeys = true }

    val savedAudiobooks: Flow<List<PodcastShowEntity>> = podcastDao.observeSubscribed(isAudiobook = true)

    suspend fun searchBooks(
        query: String = "",
        language: String = "",
        genre: String = "",
        sortPopular: Boolean = true,
        limit: Int = 30,
    ): List<LibriVoxBook> = withContext(Dispatchers.IO) {
        // Primary: Internet Archive LibriVox collection supports combined query + language + genre + popularity sort
        val iaResults = searchInternetArchive(query, language, genre, sortPopular, limit)
        if (iaResults.isNotEmpty()) return@withContext iaResults

        // Fallback: Direct LibriVox API
        searchLibriVoxDirect(query, genre, limit)
    }

    private suspend fun searchInternetArchive(
        query: String,
        language: String,
        genre: String,
        sortPopular: Boolean,
        limit: Int,
    ): List<LibriVoxBook> {
        val clauses = mutableListOf("collection:librivoxaudio", "mediatype:audio")
        if (query.isNotBlank()) {
            val escaped = query.trim().replace("\"", "")
            clauses.add("(title:(\"$escaped\") OR creator:(\"$escaped\") OR description:(\"$escaped\"))")
        }
        if (language.isNotBlank() && !language.equals("All", ignoreCase = true)) {
            clauses.add("language:(\"${language.trim()}\")")
        }
        if (genre.isNotBlank() && !genre.equals("All", ignoreCase = true)) {
            clauses.add("subject:(\"${genre.trim()}\")")
        }
        val sortParam = if (sortPopular) "downloads desc" else "addeddate desc"
        val qParam = HttpClient.urlEncode(clauses.joinToString(" AND "))
        val url = "https://archive.org/advancedsearch.php?q=$qParam" +
            "&fl[]=identifier&fl[]=title&fl[]=creator&fl[]=description&fl[]=language&fl[]=subject&fl[]=runtime" +
            "&sort[]=${HttpClient.urlEncode(sortParam)}&rows=$limit&page=1&output=json"

        val resp = runCatching { http.get(url) }.getOrNull() ?: return emptyList()
        if (!resp.isSuccess) return emptyList()
        return parseArchiveSearchJson(resp.body)
    }

    private suspend fun searchLibriVoxDirect(query: String, genre: String, limit: Int): List<LibriVoxBook> {
        val params = mutableListOf("format=json", "extended=1", "limit=$limit")
        if (query.isNotBlank()) params.add("title=^${HttpClient.urlEncode(query.trim())}")
        if (genre.isNotBlank() && !genre.equals("All", ignoreCase = true)) {
            params.add("genre=${HttpClient.urlEncode(genre.trim())}")
        }
        val url = "https://librivox.org/api/feed/audiobooks/?${params.joinToString("&")}"
        val resp = runCatching { http.get(url) }.getOrNull() ?: return emptyList()
        if (!resp.isSuccess) return emptyList()
        return parseLibriVoxApiJson(resp.body)
    }

    /**
     * Fetches book chapters with per-chapter reader credits from Internet Archive metadata (or LibriVox RSS),
     * saves show + episodes to Room, and returns the persisted PodcastShowEntity.
     */
    suspend fun loadBookChapters(book: LibriVoxBook, saveToLibrary: Boolean = false): Result<Pair<PodcastShowEntity, List<PodcastEpisodeEntity>>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val feedKey = if (book.archiveIdentifier.isNotEmpty()) {
                    "librivox:${book.archiveIdentifier}"
                } else {
                    book.rssUrl.ifEmpty { "librivox:${book.id}" }
                }
                val prevShow = podcastDao.getShow(feedKey)
                val showEntity = PodcastShowEntity(
                    feedUrl = feedKey,
                    title = book.title,
                    author = book.author,
                    description = book.description,
                    imageUrl = book.coverUrl.ifEmpty { prevShow?.imageUrl.orEmpty() },
                    appleId = book.archiveIdentifier,
                    isAudiobook = true,
                    subscribed = saveToLibrary || (prevShow?.subscribed == true),
                    trimSilence = prevShow?.trimSilence ?: -1,
                    voiceBoost = prevShow?.voiceBoost ?: -1,
                    savedSilenceMs = prevShow?.savedSilenceMs ?: 0L,
                    updatedAtSec = System.currentTimeMillis() / 1000L,
                )
                podcastDao.upsertShow(showEntity)

                val episodes = if (book.archiveIdentifier.isNotEmpty()) {
                    fetchArchiveChapters(feedKey, book.archiveIdentifier, showEntity.imageUrl)
                } else if (book.rssUrl.isNotEmpty()) {
                    val rssResp = http.getLimited(book.rssUrl, maxBytes = 4 * 1024 * 1024)
                    if (!rssResp.isSuccess) emptyList()
                    else PodcastParsers.parseRssFeed(rssResp.body, feedKey).episodes.mapIndexed { idx, ep ->
                        val epId = PodcastRepository.episodeIdFor(feedKey, ep.guid)
                        val prev = podcastDao.getEpisode(epId)
                        PodcastEpisodeEntity(
                            episodeId = epId,
                            feedUrl = feedKey,
                            guid = ep.guid,
                            title = ep.title,
                            description = ep.description,
                            audioUrl = ep.audioUrl,
                            imageUrl = ep.imageUrl.ifEmpty { showEntity.imageUrl },
                            publishedAtSec = (100_000L - idx), // preserve chapter order
                            durationMs = ep.durationMs,
                            positionMs = prev?.positionMs ?: 0L,
                            played = prev?.played ?: false,
                            localFilePath = prev?.localFilePath.orEmpty(),
                        )
                    }
                } else {
                    emptyList()
                }
                if (episodes.isNotEmpty()) {
                    podcastDao.upsertEpisodes(episodes)
                }
                showEntity to episodes
            }
        }

    private suspend fun fetchArchiveChapters(
        feedKey: String,
        identifier: String,
        coverUrl: String,
    ): List<PodcastEpisodeEntity> {
        val metaUrl = "https://archive.org/metadata/${HttpClient.urlEncode(identifier)}"
        val resp = http.getLimited(metaUrl, maxBytes = 4 * 1024 * 1024)
        if (!resp.isSuccess) return emptyList()
        val root = runCatching { json.parseToJsonElement(resp.body) as? JsonObject }.getOrNull() ?: return emptyList()
        val files = root["files"] as? JsonArray ?: return emptyList()

        // Prefer 128kbps MP3 originals (avoid duplicate 64kbps re-encodes when originals exist)
        data class RawChapter(
            val name: String,
            val title: String,
            val track: Int,
            val durationMs: Int,
            val reader: String,
            val bitrateKbps: Int,
        )

        val candidates = mutableListOf<RawChapter>()
        for (el in files) {
            val obj = el as? JsonObject ?: continue
            val name = (obj["name"] as? JsonPrimitive)?.content.orEmpty()
            val format = (obj["format"] as? JsonPrimitive)?.content.orEmpty()
            if (!name.endsWith(".mp3", ignoreCase = true)) continue
            if (name.contains("_64kb.mp3", ignoreCase = true) && !format.contains("128")) continue
            val title = (obj["title"] as? JsonPrimitive)?.content.orEmpty().ifEmpty {
                name.substringBeforeLast('.').replace('_', ' ')
            }
            val trackNum = (obj["track"] as? JsonPrimitive)?.content?.substringBefore('/')?.toIntOrNull() ?: 9999
            val lengthSec = (obj["length"] as? JsonPrimitive)?.doubleOrNull
                ?: PodcastParsers.parseDurationMs((obj["length"] as? JsonPrimitive)?.content.orEmpty()) / 1000.0
            val reader = (obj["creator"] as? JsonPrimitive)?.content.orEmpty()
                .ifEmpty { (obj["artist"] as? JsonPrimitive)?.content.orEmpty() }
            val br = (obj["bitrate"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 128
            candidates.add(RawChapter(name, title, trackNum, (lengthSec * 1000.0).toInt(), reader, br))
        }
        val sorted = candidates.sortedWith(compareBy<RawChapter> { it.track }.thenBy { it.name })
        return sorted.mapIndexed { idx, ch ->
            val audioUrl = "https://archive.org/download/${HttpClient.urlEncode(identifier)}/${HttpClient.urlEncode(ch.name)}"
            val epId = PodcastRepository.episodeIdFor(feedKey, ch.name)
            val prev = podcastDao.getEpisode(epId)
            PodcastEpisodeEntity(
                episodeId = epId,
                feedUrl = feedKey,
                guid = ch.name,
                title = ch.title,
                audioUrl = audioUrl,
                imageUrl = coverUrl,
                publishedAtSec = (1_000_000L - idx), // ensures DESC query returns chapters 1..N in order
                durationMs = ch.durationMs,
                positionMs = prev?.positionMs ?: 0L,
                played = prev?.played ?: false,
                localFilePath = prev?.localFilePath.orEmpty(),
                readerName = ch.reader,
            )
        }
    }

    companion object {
        val LANGUAGES = listOf(
            "All", "English", "Russian", "German", "French", "Spanish", "Italian",
            "Portuguese", "Dutch", "Polish", "Ukrainian", "Japanese", "Chinese",
            "Korean", "Turkish", "Arabic", "Greek", "Latin", "Swedish", "Norwegian",
            "Danish", "Finnish", "Czech", "Hungarian", "Romanian", "Hebrew", "Esperanto", "Hindi", "Indonesian",
        )

        val GENRES = listOf(
            "All", "Fiction", "Science Fiction", "Fantasy", "Mystery", "History",
            "Philosophy", "Poetry", "Biography", "Adventure", "Horror", "Classics", "Children's Fiction",
        )

        fun parseArchiveSearchJson(body: String): List<LibriVoxBook> {
            val json = Json { ignoreUnknownKeys = true }
            val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
            val response = root["response"] as? JsonObject ?: return emptyList()
            val docs = response["docs"] as? JsonArray ?: return emptyList()
            return docs.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = (obj["identifier"] as? JsonPrimitive)?.content.orEmpty()
                val title = (obj["title"] as? JsonPrimitive)?.content.orEmpty()
                if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
                val author = extractStringOrFirst(obj["creator"]).ifEmpty { "LibriVox" }
                val desc = PodcastParsers.stripHtml(extractStringOrFirst(obj["description"]))
                val lang = extractStringOrFirst(obj["language"]).ifEmpty { "English" }
                val genres = when (val s = obj["subject"]) {
                    is JsonArray -> s.mapNotNull { (it as? JsonPrimitive)?.content }.take(4)
                    is JsonPrimitive -> listOf(s.content)
                    else -> emptyList()
                }
                val runtime = (obj["runtime"] as? JsonPrimitive)?.content.orEmpty()
                LibriVoxBook(
                    id = id,
                    title = title,
                    author = author,
                    description = desc,
                    language = lang,
                    genres = genres,
                    totalTime = runtime,
                    rssUrl = "",
                    archiveIdentifier = id,
                    coverUrl = "https://archive.org/services/img/$id",
                )
            }
        }

        fun parseLibriVoxApiJson(body: String): List<LibriVoxBook> {
            val json = Json { ignoreUnknownKeys = true }
            val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
            val books = root["books"] as? JsonArray ?: return emptyList()
            return books.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = (obj["id"] as? JsonPrimitive)?.content.orEmpty()
                val title = (obj["title"] as? JsonPrimitive)?.content.orEmpty()
                if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
                val authors = (obj["authors"] as? JsonArray)?.mapNotNull { a ->
                    val ao = a as? JsonObject ?: return@mapNotNull null
                    val fn = (ao["first_name"] as? JsonPrimitive)?.content.orEmpty()
                    val ln = (ao["last_name"] as? JsonPrimitive)?.content.orEmpty()
                    "$fn $ln".trim().ifEmpty { null }
                }.orEmpty().joinToString(", ").ifEmpty { "LibriVox" }
                val rss = (obj["url_rss"] as? JsonPrimitive)?.content.orEmpty()
                val iarchive = (obj["url_iarchive"] as? JsonPrimitive)?.content.orEmpty()
                    .substringAfterLast('/').trim()
                val genres = (obj["genres"] as? JsonArray)?.mapNotNull { g ->
                    ((g as? JsonObject)?.get("name") as? JsonPrimitive)?.content
                }.orEmpty()
                LibriVoxBook(
                    id = id,
                    title = title,
                    author = authors,
                    description = PodcastParsers.stripHtml((obj["description"] as? JsonPrimitive)?.content.orEmpty()),
                    language = (obj["language"] as? JsonPrimitive)?.content.orEmpty().ifEmpty { "English" },
                    genres = genres,
                    totalTime = (obj["totaltime"] as? JsonPrimitive)?.content.orEmpty(),
                    rssUrl = rss,
                    archiveIdentifier = iarchive,
                    coverUrl = if (iarchive.isNotEmpty()) "https://archive.org/services/img/$iarchive" else "",
                )
            }
        }

        private fun extractStringOrFirst(el: kotlinx.serialization.json.JsonElement?): String = when (el) {
            is JsonPrimitive -> el.content
            is JsonArray -> (el.firstOrNull() as? JsonPrimitive)?.content.orEmpty()
            else -> ""
        }
    }
}
