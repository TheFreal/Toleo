package de.freal.toleo.position

import java.text.Normalizer

/** Where a quote was found: resource [doc], flat range [start, end), and how well it matched. */
data class FuzzyMatch(
    val doc: Int,
    val start: Int,
    val end: Int,
    val score: Double,
    /** Book-level progression of [start], by characters. */
    val progression: Double,
    /** Other places that scored nearly as well (repeated phrases). */
    val alternatives: Int,
)

/**
 * Locates a quote in a book's flat text when its exact characters may differ: another edition,
 * curly vs straight quotes, dashes, hyphenation, Kindle's whitespace. Port of the matcher in
 * `tools/popular_highlights/highlights.py`.
 *
 * Text is compared as word sequences (case-folded, accents and punctuation dropped). Candidate
 * starts come from shared 3-gram votes; each is aligned with a longest common subsequence and
 * scored `2·matched / (quote words + span words)`. An ellipsis splits a quote into fragments
 * that must appear in order, within [gap] words of each other.
 *
 * @param docs one entry per spine resource, in reading order: flat text and the offsets where
 *   its text nodes start (see [TextIndex.nodeStarts]).
 */
class FuzzyLocator(docs: List<Pair<String, IntArray>>) {
    private class Tok(val word: String, val start: Int, val end: Int)

    private class Doc(val text: String, val toks: List<Tok>, val offset: Int)

    private val docs: List<Doc>
    private val length: Int

    /** 3-gram → packed (doc shl 32 or word index). */
    private val grams = HashMap<String, MutableList<Long>>()

    init {
        var total = 0
        this.docs = docs.mapIndexed { di, (text, breaks) ->
            val toks = tokens(text, breaks)
            for (i in 0..toks.size - GRAM) {
                grams.getOrPut(key(toks, i)) { ArrayList(2) }.add((di.toLong() shl 32) or i.toLong())
            }
            Doc(text, toks, total).also { total += text.length }
        }
        length = maxOf(total, 1)
    }

    fun locate(quote: String, threshold: Double = DEFAULT_THRESHOLD, gap: Int = 400): FuzzyMatch? {
        val frags = quote.split(ELLIPSIS).map { f -> tokens(f, IntArray(0)).map { it.word } }.filter { it.isNotEmpty() }
        val long = frags.filter { it.size >= GRAM }.ifEmpty { frags }
        if (long.isEmpty()) return null
        val weight = long.sumOf { it.size }.toDouble()

        class Chain(val score: Double, val doc: Int, val a: Int, val b: Int)
        val chains = mutableListOf<Chain>()
        for (first in findFragment(long[0]).take(5)) {
            var total = first.score * long[0].size
            var end = first.b
            var ok = true
            for (f in long.drop(1)) {
                val next = findFragment(f).firstOrNull { it.doc == first.doc && it.a in end..end + gap }
                if (next == null) { ok = false; break }
                total += next.score * f.size
                end = next.b
            }
            if (ok) chains += Chain(total / weight, first.doc, first.a, end)
        }
        val good = chains.filter { it.score >= threshold }.sortedByDescending { it.score }
        val best = good.firstOrNull() ?: return null
        val d = docs[best.doc]
        val start = d.toks[best.a].start
        var end = d.toks[best.b - 1].end
        // Take closing punctuation and quotes along so the highlight looks finished.
        while (end < d.text.length && d.text[end] in TRAILING) end++
        val others = good.drop(1).count { (it.doc != best.doc || it.a != best.a) && it.score >= best.score - 0.05 }
        return FuzzyMatch(best.doc, start, end, best.score, (d.offset + start).toDouble() / length, others)
    }

    private class Found(val score: Double, val doc: Int, val a: Int, val b: Int)

    /** All alignments of a fragment, best first. */
    private fun findFragment(frag: List<String>): List<Found> {
        val found = HashMap<Long, Found>()
        for ((di, s) in candidates(frag)) {
            val f = align(frag, di, s) ?: continue
            val k = (di.toLong() shl 32) or f.a.toLong()
            if ((found[k]?.score ?: -1.0) < f.score) found[k] = f
        }
        return found.values.sortedByDescending { it.score }
    }

    /** Likely (doc, word start) positions, by votes on shared 3-grams. */
    private fun candidates(frag: List<String>, limit: Int = 8): List<Pair<Int, Int>> {
        val votes = HashMap<Long, Int>()
        if (frag.size < GRAM) {
            docs.forEachIndexed { di, d ->
                for (i in 0..d.toks.size - frag.size) {
                    if (frag.indices.all { d.toks[i + it].word == frag[it] }) votes[(di.toLong() shl 32) or i.toLong()] = frag.size
                }
            }
            return votes.entries.sortedByDescending { it.value }.take(limit)
                .map { (k, _) -> (k ushr 32).toInt() to (k and 0xffffffffL).toInt() }
        }
        for (j in 0..frag.size - GRAM) {
            val hits = grams[frag.subList(j, j + GRAM).joinToString(" ")] ?: continue
            for (packed in hits) {
                val di = (packed ushr 32).toInt()
                val i = (packed and 0xffffffffL).toInt()
                // Bucket nearby starts so small insertions and deletions still pile up.
                val bucket = (di.toLong() shl 32) or (maxOf(i - j, 0) / BUCKET).toLong()
                votes[bucket] = (votes[bucket] ?: 0) + 1
            }
        }
        return votes.entries.sortedByDescending { it.value }.take(limit)
            .map { (k, _) -> (k ushr 32).toInt() to (k and 0xffffffffL).toInt() * BUCKET }
    }

    /**
     * Longest-common-subsequence alignment of [frag] against a window of doc [di] around [start],
     * placed on the tightest span: a quote starting with "a" must not grab an earlier "a".
     */
    private fun align(frag: List<String>, di: Int, start: Int): Found? {
        val toks = docs[di].toks
        val lo = maxOf(start - 8, 0)
        val hi = minOf(start + frag.size + 12, toks.size)
        if (hi <= lo) return null
        val w = List(hi - lo) { toks[lo + it].word }
        val n = frag.size
        val m = w.size

        // Prefix table, walked backwards taking the latest match for each word: latest possible first match.
        val pre = Array(n + 1) { IntArray(m + 1) }
        for (i in 1..n) for (j in 1..m) {
            pre[i][j] = if (frag[i - 1] == w[j - 1]) pre[i - 1][j - 1] + 1 else maxOf(pre[i - 1][j], pre[i][j - 1])
        }
        val matched = pre[n][m]
        if (matched == 0) return null
        var i = n
        var j = m
        var first = -1
        while (i > 0 && j > 0) {
            when {
                frag[i - 1] == w[j - 1] && pre[i][j] == pre[i - 1][j - 1] + 1 -> { first = j - 1; i--; j-- }
                pre[i][j - 1] == pre[i][j] -> j--
                else -> i--
            }
        }

        // Suffix table from there on, walked forwards taking the earliest match: earliest possible last match.
        val len = m - first
        val suf = Array(n + 1) { IntArray(len + 1) }
        for (a in n - 1 downTo 0) for (b in len - 1 downTo 0) {
            suf[a][b] = if (frag[a] == w[first + b]) suf[a + 1][b + 1] + 1 else maxOf(suf[a + 1][b], suf[a][b + 1])
        }
        i = 0
        j = 0
        var last = first
        while (i < n && j < len) {
            when {
                frag[i] == w[first + j] && suf[i][j] == suf[i + 1][j + 1] + 1 -> { last = first + j; i++; j++ }
                suf[i][j + 1] == suf[i][j] -> j++
                else -> i++
            }
        }
        val a = lo + first
        val b = lo + last + 1
        return Found(2.0 * matched / (n + (b - a)), di, a, b)
    }

    companion object {
        const val DEFAULT_THRESHOLD = 0.8
        private const val GRAM = 3
        private const val BUCKET = 4
        private const val TRAILING = ".,;:!?\"'”’»«)—–-"
        private val WORD = Regex("""[\p{L}\p{N}_'’]+""")
        private val ELLIPSIS = Regex("""\s*(?:\[\s*(?:\.\s*){3}]|\[…]|(?:\.\s*){3,}|…)\s*""")

        private fun key(toks: List<Tok>, i: Int) = "${toks[i].word} ${toks[i + 1].word} ${toks[i + 2].word}"

        fun normalize(word: String): String =
            Normalizer.normalize(word.lowercase(), Normalizer.Form.NFKD).filter { it.isLetterOrDigit() }

        private fun tokens(text: String, breaks: IntArray): List<Tok> {
            val bounds = (breaks.toSortedSet() + 0).sorted() + text.length
            val out = ArrayList<Tok>()
            for (k in 0 until bounds.size - 1) {
                val lo = bounds[k]
                val hi = bounds[k + 1]
                if (hi <= lo) continue
                for (m in WORD.findAll(text.substring(lo, hi))) {
                    val w = normalize(m.value)
                    if (w.isNotEmpty()) out += Tok(w, lo + m.range.first, lo + m.range.last + 1)
                }
            }
            return out
        }
    }
}
