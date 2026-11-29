package de.freal.toleo.kindle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Fixtures mirror the layout of real Bookcision exports, with made-up text. */
class BookcisionTest {
    private val title = "Some Novel: From the bestselling author of Another Novel - Now a major motion picture"

    private val json = """{"asin":"B000000000","title":"$title","authors":"Jane Doe","highlights":[""" +
        """{"text":"Second highlight, with “curly quotes”.","isNoteOnly":false,"location":{"url":"kindle://book?action=open&asin=B000000000&location=823","value":823},"note":"A note"},""" +
        """{"text":"","isNoteOnly":true,"location":{"url":"kindle://book?action=open&asin=B000000000&location=900","value":900},"note":"Loose note"},""" +
        """{"text":"First highlight—with a dash.","isNoteOnly":false,"location":{"url":"kindle://book?action=open&asin=B000000000&location=473","value":473},"note":null}]}"""

    private val xml = """
        <book>
          <title>$title</title>
          <authors>Jane Doe</authors>
          <highlights>
            <highlight isNoteOnly="false">
              <text>First highlight—with a dash.</text>
              <location url="kindle://book?action=open&amp;asin=B000000000&amp;location=473">473</location>
            </highlight>
            <highlight isNoteOnly="false">
              <text>Second highlight &amp; an ampersand.</text>
              <location url="kindle://book?action=open&amp;asin=B000000000&amp;location=823">823</location>
              <note>A note</note>
            </highlight>
          </highlights>
        </book>
    """.trimIndent()

    private val txt = listOf(
        title, "Jane Doe", "",
        "First highlight—with a dash.", "LOCATION: 473", "",
        "Second highlight", "over two lines.", "NOTE: A note", "LOCATION: 823", "",
    ).joinToString("\r\n")

    @Test fun parsesJson() {
        val book = Bookcision.parse("x.json", "﻿$json").single()
        assertEquals(title, book.title)
        assertEquals("Jane Doe", book.author)
        assertEquals(listOf(473, 823), book.highlights.map { it.locationStart })
        assertNull(book.highlights[0].note)
        assertEquals("A note", book.highlights[1].note)
        assertEquals(1, book.looseNotes)
    }

    @Test fun parsesXml() {
        val book = Bookcision.parse("x.xml", xml).single()
        assertEquals(title, book.title)
        assertEquals("Jane Doe", book.author)
        assertEquals(listOf("First highlight—with a dash.", "Second highlight & an ampersand."), book.highlights.map { it.text })
        assertEquals(listOf(473, 823), book.highlights.map { it.locationStart })
        assertEquals("A note", book.highlights[1].note)
    }

    @Test fun parsesTxt() {
        val book = Bookcision.parse("x.txt", txt).single()
        assertEquals(title, book.title)
        assertEquals("Jane Doe", book.author)
        assertEquals(listOf("First highlight—with a dash.", "Second highlight\nover two lines."), book.highlights.map { it.text })
        assertEquals(listOf(473, 823), book.highlights.map { it.locationStart })
        assertEquals("A note", book.highlights[1].note)
    }

    @Test fun acceptsArraysAndAuthorLists() {
        val book = Bookcision.parseJson("""[{"title":"X","authors":["A","B"],"highlights":[{"text":"t","location":7}]}]""").single()
        assertEquals("A, B", book.author)
        assertEquals(7, book.highlights.single().locationStart)
    }

    @Test(expected = Bookcision.UnsupportedFormat::class)
    fun rejectsOtherFiles() {
        Bookcision.parse("notes.txt", "just some text")
    }

    @Test fun mergesBooksAcrossFiles() {
        val a = KindleBook("The Martian", "Andy Weir", listOf(KindleHighlight("One.", null, 10, 10), KindleHighlight("Two.", null, 20, 20)), 0)
        val b = KindleBook("The Martian", "Andy Weir", listOf(KindleHighlight("two", "n", 20, 20), KindleHighlight("Three.", null, 5, 5)), 1)
        val merged = KindleBook.merge(listOf(a, b)).single()
        assertEquals(listOf("Three.", "One.", "Two."), merged.highlights.map { it.text })
        assertEquals(1, merged.looseNotes)
    }
}
