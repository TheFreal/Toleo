package de.freal.toleo.popular

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Discovery against the real Wikiquote, for books in the library. Off by default (network, and
 * the pages change); run with `./gradlew testDebugUnitTest -Pwikiquote.live --tests '*WikiquoteLive*'`.
 */
class WikiquoteLiveTest {
    private val finder = WikiquoteFinder(MediaWikiApi(OkHttpClient()))

    @Before fun live() = assumeTrue(System.getProperty("wikiquote.live") == "true")

    private fun find(title: String, vararg authors: String, lang: String = "en") = runBlocking {
        finder.find(title, authors.toList(), lang).also { f ->
            println("$title → ${f.sources.map { it.label }} · ${f.quotes.size} quotes")
            f.quotes.take(3).forEach { println("    ${it.text.take(90).replace('\n', ' ')}") }
        }
    }

    @Test fun authorSection() {
        val f = find("The Martian", "Andy Weir")
        assertEquals(listOf(WikiquoteSource("Andy Weir", "The Martian (2014)")), f.sources)
        assertTrue(f.quotes.size >= 8)
    }

    @Test fun nestedAuthorSection() {
        val f = find("All Systems Red", "Martha Wells")
        assertEquals("Martha Wells", f.sources.single().page)
        assertTrue(f.quotes.isNotEmpty())
    }

    @Test fun subtitleAndCase() {
        val f = find("Born A Crime: Stories from a South African Childhood", "Trevor Noah")
        assertEquals("Trevor Noah", f.sources.single().page)
    }

    @Test fun ownPageAndAuthorSection() {
        val f = find("Dune", "Frank Herbert")
        assertTrue(f.sources.toString(), f.sources.any { it.page == "Dune" })
        assertTrue(f.sources.toString(), f.sources.any { it.page == "Frank Herbert" })
        // Only the first novel's section of the Dune page, not its sequels.
        assertTrue(f.sources.none { it.section?.contains("Messiah") == true })
    }

    @Test fun skipsFilmPage() {
        val f = find("Project Hail Mary", "Andy Weir")
        assertEquals(listOf("Andy Weir"), f.sources.map { it.page })
    }

    @Test fun lastFirstAuthor() {
        val f = find("The Martian", "Weir, Andy")
        assertEquals("Andy Weir", f.sources.single().page)
    }

    @Test fun german() {
        val f = find("Der Prozess", "Franz Kafka", lang = "de")
        assertTrue(f.sources.toString(), f.sources.isNotEmpty())
    }

    @Test fun notOnWikiquote() {
        val f = find("Heaven's River (Bobiverse Book 4)", "Dennis E. Taylor")
        println(f.sources)
        val g = find("Exo: Jumper Book 4", "Steven Gould")
        println(g.sources)
    }
}
