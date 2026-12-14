package de.freal.toleo.popular

import org.jsoup.parser.Parser
import java.text.Normalizer

/** One quote from a Wikiquote page: the quoted text and the citation line under it, if any. */
data class WikiQuote(val text: String, val citation: String? = null)

/** A `== heading ==` line: its level (number of `=`), cleaned text, and line index. */
data class Heading(val level: Int, val text: String, val line: Int)

/**
 * Reads quotes out of Wikiquote wikitext. Port of `tools/popular_highlights/highlights.py`, with
 * dialogue handled as its own quote instead of being glued onto the previous bullet.
 *
 * Layout on Wikiquote: `* quote`, `** citation` under it, `:` lines for dialogue (one speaker per
 * line), `----` between dialogue exchanges.
 */
object Wikitext {
    private val HEADING = Regex("""^(={1,6})\s*(.*?)\s*\1\s*$""")
    private val MAIN = Regex("""\{\{\s*(?:main|main article|further|hauptartikel)\s*\|\s*([^}|]+)""", RegexOption.IGNORE_CASE)
    private val TRAILING_SOURCE = Regex("""^(["„“»«].*["“”«»])\s*[-–—]\s+[^"„“”»«]*$""", RegexOption.DOT_MATCHES_ALL)
    private val SPEAKER = Regex("""^\s*\p{Lu}[\p{L}\p{M} .'’-]{0,40}:\s+""")

    /** Sections whose quotes are not from the book itself (or not quotes at all). */
    private val NOT_QUOTES = Regex(
        """^(external links|see also|references|sources|notes|cast|taglines|disputed|misattributed|""" +
            """quotes about.*|about .*|reviews?|criticism|related.*|weblinks|siehe auch|einzelnachweise|quellen|""" +
            """belege|über .*|zitate über .*|falsch zugeschrieben|unbelegt)$""",
        RegexOption.IGNORE_CASE,
    )

    fun clean(raw: String): String {
        var s = raw
        s = s.replace(Regex("""<ref[^>]*/>""", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("""<ref[^>]*>.*?</ref>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), "")
        s = s.replace(Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL), "")
        // Innermost templates first, so nested ones collapse.
        while (true) {
            val t = s.replace(Regex("""\{\{[^{}]*\}\}"""), "")
            if (t == s) break
            s = t
        }
        s = s.replace(Regex("""\[\[(?:File|Image|Datei|Bild):[^\[\]]*(?:\[\[[^\]]*\]\][^\[\]]*)*\]\]""", RegexOption.IGNORE_CASE), "")
        s = s.replace(Regex("""\[\[(?:[^|\]]*\|)?([^\]]*)\]\]"""), "$1")
        s = s.replace(Regex("""\[(?:https?:)?//\S+\s+([^\]]*)\]"""), "$1")
        s = s.replace(Regex("""\[(?:https?:)?//\S+\]"""), "")
        s = s.replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), " ")
        s = s.replace(Regex("""</?[a-zA-Z][^>]*>"""), "")
        s = s.replace("'''", "").replace("''", "")
        s = Parser.unescapeEntities(s, false)
        return s.replace(Regex("""\s+"""), " ").trim()
    }

    fun headings(lines: List<String>): List<Heading> = lines.mapIndexedNotNull { i, line ->
        HEADING.matchEntire(line.trimEnd())?.let { Heading(it.groupValues[1].length, clean(it.groupValues[2]), i) }
    }

    /** Lines under [h], subsections included, up to the next heading of the same or a higher level. */
    fun sectionLines(lines: List<String>, h: Heading): List<String> {
        val end = headings(lines).firstOrNull { it.line > h.line && it.level <= h.level }?.line ?: lines.size
        return lines.subList(h.line + 1, end)
    }

    /** Lines of the whole page, minus sections that hold no quotes from the work (see [NOT_QUOTES]). */
    fun quoteLines(lines: List<String>): List<String> {
        val out = ArrayList<String>()
        var skipBelow = Int.MAX_VALUE // level of the excluded section we're in
        for (line in lines) {
            val h = HEADING.matchEntire(line.trimEnd())
            if (h != null) {
                val level = h.groupValues[1].length
                if (level <= skipBelow) skipBelow = Int.MAX_VALUE
                if (skipBelow == Int.MAX_VALUE && NOT_QUOTES.matches(clean(h.groupValues[2]))) skipBelow = level
                out += line
                continue
            }
            if (skipBelow == Int.MAX_VALUE) out += line
        }
        return out
    }

    fun quotes(lines: List<String>): List<WikiQuote> {
        class Building(val parts: MutableList<String>, var citation: String? = null)
        val out = ArrayList<Building>()
        var open: Building? = null
        for (raw in lines) {
            val line = raw.trimEnd()
            when {
                line.startsWith("**") -> {
                    val q = out.lastOrNull()
                    if (q != null && q.citation == null) q.citation = clean(line.trimStart('*')).ifEmpty { null }
                    open = null
                }
                line.startsWith("*") -> {
                    val text = clean(line.substring(1))
                    open = if (text.isNotEmpty()) Building(mutableListOf(text)).also { out += it } else null
                }
                line.startsWith(":") -> {
                    val text = clean(line.trimStart(':'))
                    if (text.isEmpty()) continue
                    // A dialogue line continues the quote right above it. On its own it starts one only if
                    // it names a speaker; indented lines without one are editors' notes.
                    val cur = open
                    if (cur != null) cur.parts += text
                    else if (SPEAKER.containsMatchIn(text)) open = Building(mutableListOf(text)).also { out += it }
                }
                else -> open = null // blank line, ----, prose, heading: the quote is over
            }
        }
        return out.map { WikiQuote(withoutTrailingSource(it.parts.joinToString("\n")), it.citation) }
    }

    /** `"Quoted text." - Chapter 9` → `"Quoted text."`: some pages put the source on the quote's own line. */
    fun withoutTrailingSource(text: String): String = TRAILING_SOURCE.matchEntire(text)?.groupValues?.get(1) ?: text

    /** Pages a section points to as its main article (`{{main|…}}`). */
    fun mainLinks(lines: List<String>): List<String> =
        lines.flatMap { line -> MAIN.findAll(line).map { it.groupValues[1].trim() }.toList() }.distinct()

    /** [text] with "Name:" speaker labels removed from the start of each line. */
    fun withoutSpeakers(text: String): String = text.lines().joinToString("\n") { it.replaceFirst(SPEAKER, "") }

    /** Folded form for comparing titles and names: lower case, no accents or punctuation, single spaces. */
    fun fold(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFKD)
            .replace(Regex("""[\p{M}'’]"""), "")
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()

    /** [s] without parenthesised parts: "Dune (1965)" → "Dune", "Heaven's River (Bobiverse Book 4)" → "Heaven's River". */
    fun withoutParens(s: String): String = s.replace(Regex("""\s*[(\[][^)\]]*[)\]]"""), " ").trim()

    /**
     * Folded forms a heading or page may carry for [title]: the full title and, as a weaker match,
     * the part before a subtitle ("Born a Crime: Stories from…" → "born a crime").
     */
    fun titleKeys(title: String): Pair<String, String?> {
        val full = fold(withoutParens(title))
        val main = Regex("""\s*(?::|\s[-–—]\s)""").split(withoutParens(title), limit = 2)
            .takeIf { it.size == 2 }?.get(0)?.let(::fold)?.takeIf { it.isNotEmpty() && it != full }
        return full to main
    }
}
