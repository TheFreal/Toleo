package de.freal.toleo.popular

import android.content.Context
import de.freal.toleo.position.PositionMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.security.MessageDigest

/** A Wikiquote quote placed in this book. Shown as a popular highlight; never synced to the cloud. */
@Serializable
data class PopularHighlight(
    val id: String,
    /** The book's own text at the match. */
    val text: String,
    /** The quote as Wikiquote has it, which may differ in punctuation or edition. */
    val quote: String,
    val citation: String? = null,
    val locatorJson: String,
    /** Tolino positions, so it can be turned into an own highlight. */
    val start: String,
    val end: String,
    val progression: Double,
    val score: Double,
)

/** Everything known about one book's popular highlights, cached per book. */
@Serializable
data class PopularBook(
    val version: Int = CACHE_VERSION,
    val fetchedAt: Long,
    val lang: String,
    val sources: List<WikiquoteSource> = emptyList(),
    /** Quotes Wikiquote had for the book; [items] are those found in this file. */
    val quoteCount: Int = 0,
    val items: List<PopularHighlight> = emptyList(),
) {
    /** Found books are checked again monthly, books without quotes weekly. */
    fun isStale(now: Long = System.currentTimeMillis()): Boolean =
        version != CACHE_VERSION || now - fetchedAt > if (sources.isEmpty()) WEEK else 4 * WEEK

    companion object {
        /** Bump when finding or matching changes enough that cached results should be redone. */
        const val CACHE_VERSION = 1
        private const val WEEK = 7L * 24 * 3600 * 1000
    }
}

/**
 * Kindle-style popular highlights from Wikiquote: finds the book's quotes ([WikiquoteFinder]),
 * places them in the EPUB with the fuzzy matcher, and caches the result in a file per book.
 * Kept out of the annotation table so they never reach the tolino cloud.
 */
class PopularHighlights(context: Context, http: OkHttpClient) {
    private val dir = File(context.filesDir, "popular")
    private val finder = WikiquoteFinder(MediaWikiApi(http))
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun cached(publicationId: String): PopularBook? = withContext(Dispatchers.IO) {
        val f = file(publicationId)
        if (!f.exists()) null else runCatching { json.decodeFromString<PopularBook>(f.readText()) }.getOrNull()
    }

    /** Asks Wikiquote again and re-matches. Throws on network errors, leaving the cache as it was. */
    suspend fun refresh(publicationId: String, title: String, authors: List<String>, lang: String, mapper: PositionMapper): PopularBook {
        val found = finder.find(title, authors, lang)
        // Matching runs an alignment per quote over the whole book; keep it off the main thread.
        val placed = withContext(Dispatchers.Default) {
            matchQuotes(found.quotes) { q ->
                mapper.locateQuote(q)?.let { (range, m) -> Located(m.doc, m.start, m.end, m.score, m.alternatives, range) }
            }
        }
        val items = placed.map { (q, l) ->
            val range = l.value
            PopularHighlight(
                id = "popular:" + sha1("${l.doc}:${l.start}:${l.end}"),
                text = range.locator.text.highlight ?: q.text,
                quote = q.text,
                citation = q.citation,
                locatorJson = range.locator.toJSON().toString(),
                start = range.start,
                end = range.end,
                progression = range.progression,
                score = l.score,
            )
        }
        val book = PopularBook(fetchedAt = System.currentTimeMillis(), lang = found.lang, sources = found.sources, quoteCount = found.quotes.size, items = items)
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            val f = file(publicationId)
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(json.encodeToString(PopularBook.serializer(), book))
            tmp.renameTo(f)
        }
        return book
    }

    private fun file(publicationId: String) = File(dir, sha1(publicationId) + ".json")

    private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)

    companion object {
        /** Wikiquote language for a book: the primary subtag of its language, English if unknown. */
        fun languageOf(tags: List<String?>): String =
            tags.firstNotNullOfOrNull { t -> t?.substringBefore('-')?.substringBefore('_')?.lowercase()?.takeIf { it.matches(Regex("[a-z]{2,3}")) } } ?: "en"
    }
}
