package de.freal.toleo.popular

/** Where a quote landed in the book: resource [doc], flat range [start, end), plus whatever the caller attached. */
data class Located<T>(
    val doc: Int,
    val start: Int,
    val end: Int,
    val score: Double,
    /** Other places that scored nearly as well. */
    val alternatives: Int,
    val value: T,
)

/**
 * Decides which Wikiquote quotes become popular highlights, given [locate] (the fuzzy matcher).
 *
 * - Dialogue with "Name:" speaker labels is tried again without them, since the book's prose has
 *   "…," Teddy said instead.
 * - Quotes under [MIN_WORDS] words are dropped, and short ones that also fit elsewhere in the book
 *   are dropped as ambiguous: "Don't panic." should not light up every occurrence's first hit.
 * - Two quotes landing on overlapping text (the same line quoted twice, or a passage and an excerpt
 *   of it) become one highlight, the best scoring.
 */
suspend fun <T> matchQuotes(quotes: List<WikiQuote>, locate: suspend (String) -> Located<T>?): List<Pair<WikiQuote, Located<T>>> {
    val found = ArrayList<Pair<WikiQuote, Located<T>>>()
    for (q in quotes) {
        val words = WORD.findAll(q.text).count()
        if (words < MIN_WORDS) continue
        val bare = Wikitext.withoutSpeakers(q.text)
        val hit = locate(q.text) ?: bare.takeIf { it != q.text }?.let { locate(it) } ?: continue
        if (words < UNAMBIGUOUS_WORDS && hit.alternatives > 0) continue
        found += q to hit
    }
    val kept = ArrayList<Pair<WikiQuote, Located<T>>>()
    for (c in found.sortedWith(compareByDescending<Pair<WikiQuote, Located<T>>> { it.second.score }.thenByDescending { it.second.end - it.second.start })) {
        val (_, l) = c
        if (kept.none { (_, k) -> k.doc == l.doc && k.start < l.end && l.start < k.end }) kept += c
    }
    return kept.sortedWith(compareBy({ it.second.doc }, { it.second.start }))
}

private val WORD = Regex("""[\p{L}\p{N}]+""")
private const val MIN_WORDS = 4
private const val UNAMBIGUOUS_WORDS = 8
