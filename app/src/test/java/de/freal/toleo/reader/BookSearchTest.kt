package de.freal.toleo.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookSearchTest {
    @Test fun shortContextIsKeptButWhitespaceCollapsed() {
        assertEquals("said the ",BookSearch.trimBefore("\n  said\n\tthe "))
        assertEquals(" and left.", BookSearch.trimAfter(" and\n left.\n"))
    }

    @Test fun longContextBeforeIsCutAtAWordStart() {
        val before = "It was the best of times, it was the worst of times, it was the age of wisdom, "
        val trimmed = BookSearch.trimBefore(before)
        assert(trimmed.startsWith("…")) { trimmed }
        assert(trimmed.endsWith("age of wisdom, ")) { trimmed }
        assert(trimmed.length <= 51) { trimmed }
        assertEquals(' ', before[before.length - (trimmed.length - 1) - 1]) // the cut falls just after a space
    }

    @Test fun longContextAfterIsCutAtAWordEnd() {
        val after = " it was the epoch of belief, it was the epoch of incredulity, it was the season of Light, it was the season of Darkness"
        val trimmed = BookSearch.trimAfter(after)
        assert(trimmed.endsWith("…")) { trimmed }
        assert(after.startsWith(trimmed.dropLast(1))) { trimmed }
        assertEquals(' ', after[trimmed.length - 1]) // nothing of a word is cut off
    }

    @Test fun chapterIsTheFirstContentsEntryInTheSameFile() {
        val toc = listOf(
            "OEBPS/title.xhtml" to "Title",
            "OEBPS/ch1.xhtml" to "Chapter 1",
            "OEBPS/ch1.xhtml#part2" to "Chapter 1, part 2",
            "OEBPS/ch2.xhtml#start" to "Chapter 2",
        )
        assertEquals("Chapter 1", BookSearch.chapterFor("OEBPS/ch1.xhtml", toc))
        assertEquals("Chapter 2", BookSearch.chapterFor("OEBPS/ch2.xhtml", toc))
        assertNull(BookSearch.chapterFor("OEBPS/notes.xhtml", toc))
    }
}
