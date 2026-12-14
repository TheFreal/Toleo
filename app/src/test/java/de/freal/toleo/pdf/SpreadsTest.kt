package de.freal.toleo.pdf

import org.junit.Assert.assertEquals
import org.junit.Test

class SpreadsTest {
    @Test
    fun singlePagesAreOneEach() {
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), spreads(3, twoPages = false))
    }

    @Test
    fun coverStandsAloneAndTheRestPairUp() {
        assertEquals(listOf(listOf(0), listOf(1, 2), listOf(3, 4)), spreads(5, twoPages = true))
    }

    @Test
    fun oddLastPageStandsAlone() {
        assertEquals(listOf(listOf(0), listOf(1, 2), listOf(3)), spreads(4, twoPages = true))
    }

    @Test
    fun emptyAndOnePageDocuments() {
        assertEquals(emptyList<List<Int>>(), spreads(0, twoPages = true))
        assertEquals(listOf(listOf(0)), spreads(1, twoPages = true))
    }

    @Test
    fun spreadOfFindsThePage() {
        val s = spreads(6, twoPages = true)
        assertEquals(0, spreadOf(s, 0))
        assertEquals(1, spreadOf(s, 2))
        assertEquals(3, spreadOf(s, 5))
        // A page from a different layout that no longer exists falls back to the start.
        assertEquals(0, spreadOf(s, 99))
    }
}
