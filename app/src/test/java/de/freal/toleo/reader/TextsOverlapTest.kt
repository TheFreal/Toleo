package de.freal.toleo.reader

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextsOverlapTest {
    private val quote = "As you can see, this plan provides many opportunities for me to die in a fiery explosion."

    @Test fun containedEitherWay() {
        assertTrue(textsOverlap("this plan provides many opportunities", quote))
        assertTrue(textsOverlap("Then I said: $quote And left.", quote))
    }

    @Test fun partialOverlapAtTheEdges() {
        assertTrue(textsOverlap("I wrote it down. As you can see, this plan", quote))
        assertTrue(textsOverlap("in a fiery explosion. Great.", quote))
        assertTrue(textsOverlap("As you  can\nsee,", quote))
    }

    @Test fun unrelatedOrTooShort() {
        assertFalse(textsOverlap("Something else entirely.", quote))
        assertFalse(textsOverlap("explosion. Next", quote)) // shares only "explosion."
        assertFalse(textsOverlap(null, quote))
    }
}
