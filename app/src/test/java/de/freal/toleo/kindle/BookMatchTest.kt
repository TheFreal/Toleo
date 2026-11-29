package de.freal.toleo.kindle

import de.freal.toleo.db.BookEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookMatchTest {
    private fun book(id: String, title: String, authors: String) = BookEntity(
        publicationId = id, deliverableId = null, identifier = null, resellerId = null, title = title, subtitle = null,
        authors = authors, publisher = null, language = null, issued = null, format = "EPUB", purchased = true,
        isUpload = false, coverUrl = null,
    )

    private val library = listOf(
        book("1", "Der Marsianer: Rettet Mark Watney", "Andy Weir"),
        book("2", "The Martian", "Andy Weir"),
        book("3", "Project Hail Mary", "Andy Weir"),
        book("4", "Der Process", "Franz Kafka"),
    )

    private fun kindle(title: String, author: String?) = KindleBook(title, author, emptyList(), 0)

    @Test fun matchesSameTitle() {
        assertEquals("2", KindleImporter.bestMatch(kindle("The Martian", "Weir, Andy"), library)?.publicationId)
    }

    @Test fun dropsSubtitlesAndEditionNotes() {
        assertEquals("4", KindleImporter.bestMatch(kindle("Der Process (Reclam)", "Kafka, Franz"), library)?.publicationId)
    }

    @Test fun noMatchForMissingBook() {
        assertNull(KindleImporter.bestMatch(kindle("Artemis", "Weir, Andy"), library))
    }
}
