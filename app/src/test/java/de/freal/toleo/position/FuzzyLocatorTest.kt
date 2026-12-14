package de.freal.toleo.position

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FuzzyLocatorTest {
    private val chapter1 = """
        <html xmlns="http://www.w3.org/1999/xhtml"><head><title>One</title></head>
        <body>
          <h1>Chapter 1</h1>
          <p>It is a truth universally acknowledged, that a single man in possession of a good fortune, must be in want of a wife.</p>
          <p>However little known the feelings or views of such a man may be on his first entering a neighbourhood, this truth is so well fixed in the minds of the surrounding families, that he is considered the rightful property of some one or other of their daughters.</p>
        </body></html>
    """.trimIndent()

    private val chapter2 = """
        <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Two</title></head>
        <body>
          <h1>Chapter 2</h1>
          <p>Mr. Bennet was among the earliest of those who waited on Mr. Bingley. He had always intended to visit him, though to the last always assuring his wife that he should not go; and till the evening after the visit was paid she had no knowledge of it.</p>
          <p>“I hope Mr. Bingley will like it, Lizzy.”</p>
        </body></html>
    """.trimIndent()

    private val indexes = listOf(TextIndex(chapter1), TextIndex(chapter2))
    private val locator = FuzzyLocator(indexes.map { it.text to it.nodeStarts })

    private fun found(m: FuzzyMatch) = indexes[m.doc].slice(m.start, m.end)

    @Test fun exactQuote() {
        val m = locator.locate("a single man in possession of a good fortune, must be in want of a wife.")!!
        assertEquals(0, m.doc)
        assertEquals("a single man in possession of a good fortune, must be in want of a wife.", found(m))
        assertEquals(1.0, m.score, 1e-9)
    }

    @Test fun differentPunctuationAndCase() {
        val m = locator.locate("i hope mr bingley will like it, lizzy")!!
        assertEquals(1, m.doc)
        assertEquals("I hope Mr. Bingley will like it, Lizzy.”", found(m))
    }

    @Test fun editionDifferences() {
        // "neighborhood" spelling and a dropped word.
        val m = locator.locate("However little known the feelings or views of such a man may be on his entering a neighborhood")!!
        assertEquals(0, m.doc)
        assertTrue(found(m).startsWith("However little known"))
        assertTrue(m.score >= FuzzyLocator.DEFAULT_THRESHOLD)
    }

    @Test fun ellipsisSpansFragments() {
        val m = locator.locate("Mr. Bennet was among the earliest … she had no knowledge of it.")!!
        assertEquals(1, m.doc)
        assertTrue(found(m).startsWith("Mr. Bennet was among the earliest"))
        assertTrue(found(m).endsWith("no knowledge of it."))
    }

    @Test fun headingDoesNotRunIntoParagraph() {
        // Flat text is "Chapter 1It is…": words must not fuse across the text node boundary.
        assertNotNull(locator.locate("Chapter 1 It is a truth universally acknowledged"))
    }

    @Test fun unrelatedTextIsRejected() {
        assertNull(locator.locate("I'm going to have to science the shit out of this."))
    }

    @Test fun matchConvertsToTolinoPath() {
        val m = locator.locate("this truth is so well fixed in the minds of the surrounding families")!!
        val idx = indexes[m.doc]
        val (steps, offset) = idx.pathFor(m.start)!!
        assertEquals(m.start, idx.resolve(steps, offset))
    }
}
