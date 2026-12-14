package de.freal.toleo.popular

import de.freal.toleo.position.FuzzyLocator
import de.freal.toleo.position.TextIndex
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class QuoteMatchingTest {
    private val chapter = """
        <html xmlns="http://www.w3.org/1999/xhtml"><head><title>Ch</title></head><body>
          <p>“It just goes to show,” Teddy said. “Love of science is universal.”</p>
          <p>Don't panic. The ship was very quiet tonight.</p>
          <p>Nobody spoke for a long while after that, and the hours went by one after another without a sound from anyone aboard.</p>
          <p>Later he wrote that the ship was very quiet tonight.</p>
          <p>As you can see, this plan provides many opportunities for me to die in a fiery explosion.</p>
        </body></html>
    """.trimIndent()

    private val index = TextIndex(chapter)
    private val locator = FuzzyLocator(listOf(index.text to index.nodeStarts))

    private fun match(vararg quotes: String) = runBlocking {
        matchQuotes(quotes.map { WikiQuote(it) }) { q ->
            locator.locate(q)?.let { Located(it.doc, it.start, it.end, it.score, it.alternatives, Unit) }
        }.map { (q, l) -> q.text to index.slice(l.start, l.end) }
    }

    @Test fun speakerLabelsAreRetriedWithout() {
        val m = match("Teddy: It just goes to show. Love of science is universal.")
        assertEquals(1, m.size)
        assertEquals("It just goes to show,” Teddy said. “Love of science is universal.”", m.single().second)
    }

    @Test fun shortAmbiguousQuotesAreDropped() {
        // Too short, and a short phrase that occurs twice.
        assertEquals(emptyList<Pair<String, String>>(), match("Don't panic.", "the ship was very quiet tonight"))
    }

    @Test fun overlappingMatchesBecomeOne() {
        val m = match(
            "As you can see, this plan provides many opportunities for me to die in a fiery explosion.",
            "this plan provides many opportunities for me to die",
        )
        assertEquals(1, m.size)
        assertEquals("As you can see, this plan provides many opportunities for me to die in a fiery explosion.", m.single().second)
    }
}
