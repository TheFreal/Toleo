package de.freal.toleo.popular

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WikitextTest {
    private val page = """
        '''[[w:Andy Weir|Andy Weir]]''' (born 1972) is an American novelist.
        {{Wikipedia}}

        == Quotes ==
        === ''[[w:The Martian (Weir novel)|The Martian]]'' (2014) ===
        : ''All page numbers are from the trade paperback edition''
        * As you can see, this plan provides many opportunities for me to die in a fiery explosion.<ref>p. 12</ref>
        ** Chapter 1
        * I'm pretty much [[fuck]]ed.
        ** Chapter 1
        * The ''[[w:Hermes|Hermes]]'' is {{nowrap|{{small|a}} ship}} with &quot;quotes&quot;.

        :'''Teddy''': It just goes to show.
        :'''Venkat''': Love of science is universal.
        ----
        :'''Mindy''': It's not like we can do anything.

        === ''Project Hail Mary'' (2021) ===
        * I penetrated the fabric of space-time itself.

        == Quotes about Weir ==
        * He is a great writer.

        == External links ==
        * [https://example.org Official site]
    """.trimIndent().lines()

    @Test fun cleanMarkup() {
        assertEquals("The Hermes is ship with \"quotes\".", Wikitext.clean("The ''[[w:Hermes|Hermes]]'' is {{nowrap|{{small|a}}}} ship with &quot;quotes&quot;."))
        assertEquals("site", Wikitext.clean("[https://example.org site]"))
        assertEquals("a b", Wikitext.clean("a<br/>b<!-- hidden -->"))
        assertEquals("caption-free", Wikitext.clean("[[File:X.jpg|thumb|A [[link]] caption]]caption-free"))
    }

    @Test fun headings() {
        val hs = Wikitext.headings(page)
        assertEquals(listOf("Quotes", "The Martian (2014)", "Project Hail Mary (2021)", "Quotes about Weir", "External links"), hs.map { it.text })
        assertEquals(listOf(2, 3, 3, 2, 2), hs.map { it.level })
    }

    @Test fun sectionQuotes() {
        val martian = Wikitext.headings(page)[1]
        val qs = Wikitext.quotes(Wikitext.sectionLines(page, martian))
        assertEquals(5, qs.size)
        assertEquals("As you can see, this plan provides many opportunities for me to die in a fiery explosion.", qs[0].text)
        assertEquals("Chapter 1", qs[0].citation)
        assertEquals("I'm pretty much fucked.", qs[1].text)
        assertNull(qs[2].citation)
        // Dialogue is one quote per exchange; the editors' note above the quotes is not a quote.
        assertEquals("Teddy: It just goes to show.\nVenkat: Love of science is universal.", qs[3].text)
        assertEquals("Mindy: It's not like we can do anything.", qs[4].text)
    }

    @Test fun wholePageSkipsQuotesAboutAndLinks() {
        val qs = Wikitext.quotes(Wikitext.quoteLines(page)).map { it.text }
        assert("He is a great writer." !in qs)
        assert("Official site" !in qs)
        assert("I penetrated the fabric of space-time itself." in qs)
    }

    @Test fun speakersAndTrailingSource() {
        assertEquals("It just goes to show.\nLove of science.", Wikitext.withoutSpeakers("Teddy: It just goes to show.\nVenkat Kapoor: Love of science."))
        assertEquals("\"Das Urteil kommt nicht mit einemmal.\"", Wikitext.withoutTrailingSource("\"Das Urteil kommt nicht mit einemmal.\" - Der Prozess, Kapitel 9"))
        assertEquals("Plain - not a source", Wikitext.withoutTrailingSource("Plain - not a source"))
    }

    @Test fun mainLinks() {
        assertEquals(listOf("Dune"), Wikitext.mainLinks(listOf("{{Main|Dune}}", "* {{main article|Dune}}")))
    }

    @Test fun titleKeys() {
        assertEquals("born a crime stories from a south african childhood" to "born a crime", Wikitext.titleKeys("Born A Crime: Stories from a South African Childhood"))
        assertEquals("heavens river" to null, Wikitext.titleKeys("Heaven's River (Bobiverse Book 4)"))
        assertEquals("the martian", Wikitext.fold(Wikitext.withoutParens("The Martian (2014)")))
    }
}
