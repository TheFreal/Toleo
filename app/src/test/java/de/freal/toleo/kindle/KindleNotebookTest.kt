package de.freal.toleo.kindle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KindleNotebookTest {
    private val bookcision = """
        {"asin":"B00EMXBDMA","title":"The Martian","authors":"Andy Weir","highlights":[
          {"text":"I'm pretty much fucked.","isNoteOnly":false,"location":{"url":"kindle://book?action=open&asin=B00EMXBDMA&location=40","value":40},"note":"Great opening"},
          {"text":"","isNoteOnly":true,"location":{"value":90},"note":"loose"},
          {"text":"I'm going to have to science the shit out of this.","isNoteOnly":false,"location":{"value":20},"note":null}
        ]}
    """.trimIndent()

    @Test fun parsesBookcisionExport() {
        assertTrue(KindleNotebook.looksLikeJson("﻿  $bookcision"))
        val book = KindleNotebook.parse(bookcision).single()
        assertEquals("The Martian", book.title)
        assertEquals("Andy Weir", book.author)
        assertEquals(1, book.looseNotes)
        assertEquals(listOf(20, 40), book.highlights.map { it.locationStart })
        assertEquals("Great opening", book.highlights[1].note)
        assertNull(book.highlights[0].note)
    }

    @Test fun acceptsArraysAndAuthorLists() {
        val book = KindleNotebook.parse("""[{"title":"X","authors":["A","B"],"highlights":[{"text":"t","location":7}]}]""").single()
        assertEquals("A, B", book.author)
        assertEquals(7, book.highlights.single().locationStart)
    }
}
