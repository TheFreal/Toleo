package de.freal.toleo.kindle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KindleClippingsTest {
    private val english = "﻿" + """
        The Martian (Weir, Andy)
        - Your Highlight on page 3 | Location 40-41 | Added on Sunday, 1 January 2023 10:00:00

        I'm pretty much fucked.
        ==========
        The Martian (Weir, Andy)
        - Your Highlight on page 3 | Location 40-43 | Added on Sunday, 1 January 2023 10:01:00

        I'm pretty much fucked. That's my considered opinion.
        ==========
        The Martian (Weir, Andy)
        - Your Note on page 3 | Location 43 | Added on Sunday, 1 January 2023 10:02:00

        Great opening
        ==========
        The Martian (Weir, Andy)
        - Your Bookmark on page 9 | Location 120 | Added on Sunday, 1 January 2023 10:03:00


        ==========
        The Martian (Weir, Andy)
        - Your Note on page 90 | Location 1500 | Added on Sunday, 1 January 2023 10:04:00

        Orphan note
        ==========
        Gödel, Escher, Bach (20th anniversary ed.) (Hofstadter, Douglas R.)
        - Your Highlight on Location 1234-56 | Added on Monday, 2 January 2023 09:00:00

        Meaning lies as much in the mind of the reader as in the Haiku.
        ==========
    """.trimIndent().replace("\n", "\r\n")

    private val german = """
        Der Process (Kafka, Franz)
        - Ihre Markierung bei Position 12-14 | Hinzugefügt am Montag, 2. Januar 2023 09:00:00

        Jemand mußte Josef K. verleumdet haben, denn ohne daß er etwas Böses getan hätte, wurde er eines Morgens verhaftet.
        ==========
        Der Process (Kafka, Franz)
        - Ihre Notiz bei Position 14 | Hinzugefügt am Montag, 2. Januar 2023 09:01:00

        Berühmter erster Satz
        ==========
    """.trimIndent()

    @Test fun parsesEnglishClippings() {
        val books = KindleClippings.parse(english)
        assertEquals(2, books.size)
        val martian = books.first { it.title == "The Martian" }
        assertEquals("Weir, Andy", martian.author)
        // The shorter first version of the edited highlight is dropped; the bookmark is ignored.
        assertEquals(1, martian.highlights.size)
        val h = martian.highlights.single()
        assertEquals("I'm pretty much fucked. That's my considered opinion.", h.text)
        assertEquals("Great opening", h.note)
        assertEquals(40, h.locationStart)
        assertEquals(43, h.locationEnd)
        assertEquals(1, martian.looseNotes)
    }

    @Test fun titleWithParenthesesKeepsThem() {
        val geb = KindleClippings.parse(english).first { it.author == "Hofstadter, Douglas R." }
        assertEquals("Gödel, Escher, Bach (20th anniversary ed.)", geb.title)
        // Shortened range "1234-56" is 1234-1256.
        assertEquals(1256, geb.highlights.single().locationEnd)
    }

    @Test fun parsesGermanClippings() {
        val book = KindleClippings.parse(german).single()
        assertEquals("Der Process", book.title)
        assertEquals("Kafka, Franz", book.author)
        assertEquals("Berühmter erster Satz", book.highlights.single().note)
        assertEquals(0, book.looseNotes)
    }

    @Test fun titleWithoutAuthor() {
        val (title, author) = KindleClippings.splitTitle("Some Document")
        assertEquals("Some Document", title)
        assertNull(author)
    }

    @Test fun shiftedClippingIsFlagged() {
        val raw = """
            Book (A, B)
            - Your Highlight on Location 100-102 | Added on Monday, 2 January 2023 09:00:00

            ered opinion. Six days into what should be
            ==========
            Book (A, B)
            - Your Highlight on Location 100-103 | Added on Monday, 2 January 2023 09:05:00

            That's my considered opinion.
            ==========
            Book (A, B)
            - Your Highlight on Location 300-301 | Added on Monday, 2 January 2023 09:10:00

            A later, unrelated highlight.
            ==========
            Book (A, B)
            - Your Highlight on Location 500-502 | Added on Monday, 2 January 2023 09:20:00

            I shrank this one
            ==========
            Book (A, B)
            - Your Highlight on Location 500-501 | Added on Monday, 2 January 2023 09:21:00

            I shrank
            ==========
        """.trimIndent()
        val hl = KindleClippings.parse(raw).single().highlights
        assertEquals(listOf("ered opinion. Six days into what should be", "That's my considered opinion.", "A later, unrelated highlight.", "I shrank"), hl.map { it.text })
        assertEquals(listOf(true, false, false, false), hl.map { it.suspicious })
    }
}
