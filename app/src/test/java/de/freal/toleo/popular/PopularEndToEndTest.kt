package de.freal.toleo.popular

import de.freal.toleo.position.FuzzyLocator
import de.freal.toleo.position.TextIndex
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/**
 * Finds and places Wikiquote quotes in real EPUBs, the way the reader does minus Readium:
 * `./gradlew testDebugUnitTest -Pwikiquote.live -Ppopular.epubs=/path/to/dir --tests '*PopularEndToEnd*' -i`
 */
class PopularEndToEndTest {
    @Test fun books() = runBlocking {
        val dir = System.getProperty("popular.epubs")?.let(::File)
        assumeTrue(System.getProperty("wikiquote.live") == "true" && dir?.isDirectory == true)
        val finder = WikiquoteFinder(MediaWikiApi(OkHttpClient()))
        for (f in dir!!.listFiles { x -> x.extension == "epub" }!!.sorted()) {
            val book = runCatching { read(f) }.getOrNull() ?: continue
            val found = finder.find(book.title, book.authors, PopularHighlights.languageOf(listOf(book.lang)))
            val locator = FuzzyLocator(book.docs.map { it.text to it.nodeStarts })
            val placed = matchQuotes(found.quotes) { q -> locator.locate(q)?.let { Located(it.doc, it.start, it.end, it.score, it.alternatives, Unit) } }
            println("${book.title} / ${book.authors}: ${placed.size} of ${found.quotes.size} placed, from ${found.sources.map { it.label }}")
            placed.forEach { (q, l) -> println("    %.2f  %s".format(l.score, book.docs[l.doc].slice(l.start, l.end).take(80).replace('\n', ' '))) }
        }
    }

    private class Book(val title: String, val authors: List<String>, val lang: String?, val docs: List<TextIndex>)

    private fun read(f: File): Book = ZipFile(f).use { z ->
        fun text(name: String) = z.getInputStream(z.getEntry(name)).readBytes().decodeToString()
        if (z.getEntry("META-INF/encryption.xml") != null) error("encrypted")
        val opfPath = Regex("full-path=\"([^\"]+)\"").find(text("META-INF/container.xml"))!!.groupValues[1]
        val opf = text(opfPath)
        val base = opfPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        fun dc(tag: String) = Regex("<dc:$tag[^>]*>([^<]*)<").findAll(opf).map { it.groupValues[1].trim() }.toList()
        val manifest = Regex("<item\\b[^>]*>").findAll(opf).associate { m ->
            fun attr(a: String) = Regex("\\b$a=\"([^\"]*)\"").find(m.value)?.groupValues?.get(1)
            attr("id") to attr("href")
        }
        val docs = Regex("<itemref\\b[^>]*idref=\"([^\"]+)\"").findAll(opf).mapNotNull { m ->
            val href = manifest[m.groupValues[1]] ?: return@mapNotNull null
            runCatching { TextIndex(text(base + java.net.URLDecoder.decode(href, "UTF-8"))) }.getOrNull()
        }.toList()
        Book(dc("title").first(), dc("creator"), dc("language").firstOrNull(), docs)
    }
}
