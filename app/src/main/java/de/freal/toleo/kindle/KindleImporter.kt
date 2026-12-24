package de.freal.toleo.kindle

import de.freal.toleo.db.AnnotationEntity
import de.freal.toleo.db.AnnotationType
import de.freal.toleo.db.BookEntity
import de.freal.toleo.db.DrmStatus
import de.freal.toleo.db.ToleoDatabase
import de.freal.toleo.library.LibraryRepository
import de.freal.toleo.library.ReadingRepository
import de.freal.toleo.library.ReadiumServices
import de.freal.toleo.position.FuzzyLocator
import de.freal.toleo.position.PositionMapper
import de.freal.toleo.stats.ActivityLog
import de.freal.toleo.stats.EventType
import java.io.File

/** Outcome for one Kindle book. */
data class ImportReport(
    val kindleTitle: String,
    val publicationId: String,
    val imported: Int,
    val alreadyThere: Int,
    /** Highlights whose text wasn't found in this edition. */
    val notFound: List<String>,
    val looseNotes: Int,
    val error: String? = null,
)

/**
 * One-time import of Kindle highlights into the tolino cloud.
 *
 * Kindle locations don't correspond to anything in an EPUB, so each highlight is placed by
 * fuzzy-matching its text against the book ([PositionMapper.locateQuote]). Matches are stored
 * as ordinary dirty highlights; [de.freal.toleo.sync.SyncEngine] then pushes them as
 * `comments` add patches, the same way highlights made in the reader go out.
 */
class KindleImporter(
    private val db: ToleoDatabase,
    private val library: LibraryRepository,
    private val reading: ReadingRepository,
    private val readium: ReadiumServices,
) {
    /** Books a Kindle book can be imported into: cloud EPUBs that aren't known to be DRM-locked. */
    suspend fun candidates(): List<BookEntity> = db.books().all()
        .filter { it.inCloud && it.format == "EPUB" && !it.publicationId.startsWith(LibraryRepository.LOCAL_PREFIX) }
        .filter { it.drm != DrmStatus.ADOBE && it.drm != DrmStatus.LCP }
        .sortedBy { it.title.lowercase() }

    suspend fun importBook(
        kindle: KindleBook,
        target: BookEntity,
        color: Int = AnnotationEntity.DEFAULT_HIGHLIGHT,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportReport {
        fun failed(msg: String) = ImportReport(kindle.title, target.publicationId, 0, 0, emptyList(), kindle.looseNotes, msg)

        val file = target.localPath?.let(::File)?.takeIf { it.exists() }
            ?: runCatching { library.download(target.publicationId) }.getOrElse { return failed("Download failed: ${it.message}") }
        val drm = db.books().get(target.publicationId)?.drm
        if (drm == DrmStatus.ADOBE || drm == DrmStatus.LCP) return failed("The book is DRM-protected, so its text can't be read")

        val publication = readium.open(file).getOrElse { return failed("Can't open the book: ${it.message}") }
        try {
            val mapper = PositionMapper(publication)
            val existing = db.annotations().forPublication(target.publicationId)
                .filter { it.type == AnnotationType.HIGHLIGHT }
                .map { key(it.text.orEmpty()) }
                .toMutableSet()
            var imported = 0
            var already = 0
            val notFound = mutableListOf<String>()
            kindle.highlights.forEachIndexed { i, h ->
                onProgress(i, kindle.highlights.size)
                val located = runCatching { mapper.locateQuote(h.text, FuzzyLocator.DEFAULT_THRESHOLD) }.getOrNull()
                if (located == null) {
                    notFound += h.text
                    return@forEachIndexed
                }
                val (range, _) = located
                val k = key(range.locator.text.highlight.orEmpty())
                if (!existing.add(k)) {
                    already++
                    return@forEachIndexed
                }
                reading.addHighlight(target.publicationId, range.locator, range.start, range.end, range.progression, color, h.note)
                imported++
            }
            onProgress(kindle.highlights.size, kindle.highlights.size)
            ActivityLog.log(EventType.KINDLE_IMPORT, target.publicationId, "imported" to imported, "title" to target.title)
            return ImportReport(kindle.title, target.publicationId, imported, already, notFound, kindle.looseNotes)
        } finally {
            publication.close()
        }
    }

    private fun key(text: String) = text.split(Regex("\\s+")).joinToString("") { FuzzyLocator.normalize(it) }

    companion object {
        /**
         * Best library book for a Kindle title, or null if nothing is close. Compares title words
         * (subtitles dropped) and adds a bonus for a shared author surname.
         */
        fun bestMatch(kindle: KindleBook, books: List<BookEntity>): BookEntity? {
            val want = words(mainTitle(kindle.title))
            if (want.isEmpty()) return null
            val authorWords = words(kindle.author.orEmpty())
            return books.map { b ->
                val have = words(mainTitle(b.title))
                val inter = (want intersect have).size.toDouble()
                val union = (want union have).size.toDouble().coerceAtLeast(1.0)
                val authorBonus = if (authorWords.isNotEmpty() && (authorWords intersect words(b.authors)).isNotEmpty()) 0.25 else 0.0
                b to inter / union + authorBonus
            }.filter { it.second >= 0.6 }.maxByOrNull { it.second }?.first
        }

        private fun mainTitle(t: String) = t.substringBefore(':').substringBefore(" - ").substringBefore(" – ")
            .replace(Regex("""\(.*?\)|\[.*?]"""), " ")

        private fun words(s: String): Set<String> =
            s.split(Regex("""[^\p{L}\p{N}]+""")).map(FuzzyLocator::normalize).filter { it.length > 1 && it !in STOP }.toSet()

        private val STOP = setOf("the", "a", "an", "of", "and", "der", "die", "das", "und", "ein", "eine", "le", "la", "les")
    }
}
