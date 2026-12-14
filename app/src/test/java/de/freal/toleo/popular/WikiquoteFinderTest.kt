package de.freal.toleo.popular

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WikiquoteFinderTest {
    /** Serves pages from memory, with redirects and categories, and records what was asked. */
    private class FakeApi(
        val pages: Map<String, String>,
        val categories: Map<String, List<String>> = emptyMap(),
        val redirects: Map<String, String> = emptyMap(),
        val searchHits: List<String> = emptyList(),
    ) : WikiquoteApi {
        val fetched = mutableListOf<String>()

        override suspend fun pages(lang: String, titles: List<String>) = titles.groupBy { redirects[it] ?: it }.map { (title, asked) ->
            PageMeta(title, asked.toSet(), missing = title !in pages, disambiguation = false, categories = categories[title].orEmpty())
        }

        override suspend fun wikitext(lang: String, page: String): String? {
            fetched += page
            return pages[redirects[page] ?: page]
        }

        override suspend fun search(lang: String, query: String, limit: Int) = searchHits
    }

    private val weir = """
        '''Andy Weir''' is a novelist.
        == Quotes ==
        === ''The Egg'' (2009) ===
        * You were on your way home when you died.
        === ''[[w:The Martian|The Martian]]'' (2014) ===
        * As you can see, this plan provides many opportunities for me to die in a fiery explosion.
        * You started my training by buying me a beer. For breakfast.
        === ''Project Hail Mary'' (2021) ===
        * I penetrated the fabric of space-time itself.
    """.trimIndent()

    private val hailMaryFilm = """
        '''Project Hail Mary''' is a 2026 film directed by Phil Lord, based on the novel by Andy Weir.
        == Ryland Grace ==
        * Science!
        == Cast ==
        * Ryan Gosling
    """.trimIndent()

    private val herbert = """
        '''Frank Herbert''' was a writer.
        == Quotes ==
        === ''Dune'' (1965) ===
        {{main|Dune}}
        * A popular man arouses the jealousy of the powerful.
        === ''Dune Messiah'' (1969) ===
        * Something from the sequel.
    """.trimIndent()

    private val dune = """
        '''Dune''' (1965) is a novel by Frank Herbert.
        == Frank Herbert novels ==
        === ''Dune'' (1965) ===
        ==== Book 1: Dune ====
        * A beginning is the time for taking the most delicate care that the balances are correct.
        * A popular man arouses the jealousy of the powerful.
        ==== Book 2: Muad'Dib ====
        * The mystery of life isn't a problem to solve, but a reality to experience.
        === ''Dune Messiah'' (1969) ===
        * Something from the sequel.
        == See also ==
        * Dune (2021 film)
    """.trimIndent()

    private fun find(api: WikiquoteApi, title: String, vararg authors: String) = runBlocking { WikiquoteFinder(api).find(title, authors.toList(), "en") }

    @Test fun authorSection() {
        val f = find(FakeApi(mapOf("Andy Weir" to weir)), "The Martian", "Andy Weir")
        assertEquals(listOf(WikiquoteSource("Andy Weir", "The Martian (2014)")), f.sources)
        assertEquals(2, f.quotes.size)
    }

    @Test fun lastFirstName() {
        val f = find(FakeApi(mapOf("Andy Weir" to weir)), "The Martian", "Weir, Andy")
        assertEquals("Andy Weir", f.sources.single().page)
    }

    @Test fun filmPageOfTheSameNameIsSkipped() {
        val api = FakeApi(mapOf("Andy Weir" to weir, "Project Hail Mary" to hailMaryFilm), categories = mapOf("Project Hail Mary" to listOf("2026 films")))
        val f = find(api, "Project Hail Mary", "Andy Weir")
        assertEquals(listOf("Andy Weir"), f.sources.map { it.page })
        assertEquals(listOf("I penetrated the fabric of space-time itself."), f.quotes.map { it.text })
    }

    @Test fun bookPageSectionAndAuthorSectionPooled() {
        val api = FakeApi(mapOf("Frank Herbert" to herbert, "Dune" to dune), redirects = mapOf("Dune (novel)" to "Dune"))
        val f = find(api, "Dune", "Frank Herbert")
        assertEquals(setOf(WikiquoteSource("Dune", "Dune (1965)"), WikiquoteSource("Frank Herbert", "Dune (1965)")), f.sources.toSet())
        val texts = f.quotes.map { it.text }
        // The line on both pages counts once; the sequel's quotes and the "See also" list are left out.
        assertEquals(3, texts.size)
        assertEquals(1, texts.count { it.startsWith("A popular man") })
        assertTrue(texts.none { "sequel" in it || "film" in it })
        assertEquals("Dune is fetched once although the author page also points to it", 1, api.fetched.count { it == "Dune" })
    }

    @Test fun bookPageMustMentionTheAuthor() {
        val other = "'''The Martian''' is a song by someone else.\n* Mars is red and far away from here."
        val f = find(FakeApi(mapOf("The Martian" to other)), "The Martian", "Andy Weir")
        assertTrue(f.sources.isEmpty())
    }

    @Test fun searchWhenNothingByName() {
        val api = FakeApi(mapOf("A. Weir" to weir), searchHits = listOf("A. Weir"))
        val f = find(api, "The Martian (Special Edition)", "Andy Weir")
        assertEquals(listOf(WikiquoteSource("A. Weir", "The Martian (2014)")), f.sources)
    }

    @Test fun nothingFound() {
        val f = find(FakeApi(emptyMap()), "Heaven's River (Bobiverse Book 4)", "Dennis E. Taylor")
        assertTrue(f.sources.isEmpty())
        assertTrue(f.quotes.isEmpty())
    }
}
