package de.freal.toleo.popular

import kotlinx.serialization.Serializable

/** Where quotes came from: a page, and the section of it when only part of the page is about the book. */
@Serializable
data class WikiquoteSource(val page: String, val section: String? = null) {
    fun url(lang: String) = "https://$lang.wikiquote.org/wiki/" + java.net.URLEncoder.encode(page.replace(' ', '_'), "UTF-8")
        .replace("%2F", "/").replace("%3A", ":") + (section?.let { "#" + it.replace(' ', '_') } ?: "")

    val label: String get() = if (section == null) page else "$page › $section"
}

data class FoundQuotes(val lang: String, val sources: List<WikiquoteSource>, val quotes: List<WikiQuote>)

/**
 * Finds a book's quotes on Wikiquote from its title and authors. A book may have:
 *
 * - its own page ("Dune"), sometimes split by work, in which case only the book's section counts;
 * - a section on the author's page ("Andy Weir" › "The Martian (2014)"), sometimes pointing to a
 *   main article with `{{main|…}}`;
 * - both. Quotes from all of them are pooled; the matcher drops what isn't in the book anyway.
 *
 * When neither the title nor the author resolves to a page, the site search is asked. Film and TV
 * pages ("Project Hail Mary" is the 2026 film) and disambiguation pages are skipped.
 */
class WikiquoteFinder(private val api: WikiquoteApi) {

    suspend fun find(title: String, authors: List<String>, lang: String): FoundQuotes {
        val names = authors.map(::displayName).filter { it.isNotBlank() && !UNKNOWN.matches(it) }.distinct()
        val surnames = names.mapNotNull { n -> n.split(' ').lastOrNull { it.isNotBlank() }?.let(Wikitext::fold) }
        val bare = Wikitext.withoutParens(title).trim()
        val (fullKey, mainKey) = Wikitext.titleKeys(title)

        val sources = ArrayList<WikiquoteSource>()
        val quotes = ArrayList<WikiQuote>()
        val seen = HashSet<String>()

        fun mentionsAuthor(text: String) = surnames.isEmpty() || Wikitext.fold(text).let { t -> surnames.any { " $it " in " $t " } }

        /**
         * Takes the sections of [page] whose heading names the book, or, if [wholePage] and none
         * does, every quote on it. Returns pages the sections name as their main article.
         */
        suspend fun take(page: String, wholePage: Boolean): List<String> {
            if (!seen.add(page)) return emptyList()
            val text = api.wikitext(lang, page) ?: return emptyList()
            if (!mentionsAuthor(text)) return emptyList()
            val lines = text.lines()
            val heads = Wikitext.headings(lines)
            fun key(h: Heading) = Wikitext.fold(Wikitext.withoutParens(h.text))
            val matching = heads.filter { key(it) == fullKey }.ifEmpty { mainKey?.let { m -> heads.filter { key(it) == m } }.orEmpty() }
            if (matching.isNotEmpty()) {
                val main = ArrayList<String>()
                var takenUntil = -1
                for (h in matching) {
                    if (h.line < takenUntil) continue // a subsection of one already taken
                    val section = Wikitext.sectionLines(lines, h)
                    takenUntil = h.line + 1 + section.size
                    val found = Wikitext.quotes(Wikitext.quoteLines(section))
                    if (found.isNotEmpty()) {
                        sources += WikiquoteSource(page, h.text)
                        quotes += found
                    }
                    main += Wikitext.mainLinks(section)
                }
                return main
            }
            if (wholePage) {
                val found = Wikitext.quotes(Wikitext.quoteLines(lines))
                if (found.isNotEmpty()) {
                    sources += WikiquoteSource(page)
                    quotes += found
                }
            }
            return emptyList()
        }

        fun exists(p: PageMeta) = !p.missing && !p.disambiguation
        // Only for pages taken as the book's own: an author may well be a "television personality".
        fun bookPage(p: PageMeta) = exists(p) && !isScreenWork(p)

        // 1. The title and the authors as page names, in one request.
        val bookTitles = listOfNotNull(bare, mainKey?.let { mainTitle(bare) }).flatMap { t ->
            listOf(t, "$t (novel)", "$t (book)") + if (lang == "de") listOf("$t (Roman)", "$t (Buch)") else emptyList()
        }.distinct()
        val metas = api.pages(lang, bookTitles + names)
        val follow = ArrayList<String>()
        for (p in metas.filter { bookPage(it) && it.requested.any { r -> r in bookTitles } }) follow += take(p.title, wholePage = true)
        for (p in metas.filter { exists(it) && it.requested.any { r -> r in names } }) follow += take(p.title, wholePage = false)

        // 2. Main articles the author's sections point to.
        if (follow.isNotEmpty()) {
            for (p in api.pages(lang, follow).filter(::bookPage)) take(p.title, wholePage = true)
        }

        // 3. Nothing yet: ask the search, and check each hit the same way.
        if (quotes.isEmpty()) {
            val query = (listOf(bare) + names.take(1)).joinToString(" ")
            val hits = api.search(lang, query).filterNot { it in seen || it.startsWith("List of") }
            for (p in api.pages(lang, hits).filter(::exists)) {
                val named = Wikitext.fold(Wikitext.withoutParens(p.title)).let { it == fullKey || it == mainKey }
                if (named && isScreenWork(p)) continue
                take(p.title, wholePage = named)
            }
        }

        return FoundQuotes(lang, sources, dedupe(quotes))
    }

    companion object {
        private val UNKNOWN = Regex("""(?i)unknown|unbekannt|anonymous|anonym|various""")
        private val SCREEN = Regex("""(?i)\b(films|movies|television series|tv series|miniseries|video games|filme|fernsehserien|computerspiele)\b""")
        private val SCREEN_TITLE = Regex("""(?i)\((?:\d{4} )?(film|movie|tv series|miniseries|video game|fernsehserie|spielfilm)\)""")

        /** "Weir, Andy" → "Andy Weir"; other names as given. */
        fun displayName(author: String): String {
            val a = author.trim()
            val parts = a.split(',').map { it.trim() }
            return if (parts.size == 2 && parts.all { it.isNotEmpty() }) "${parts[1]} ${parts[0]}" else a
        }

        private fun mainTitle(title: String) = Regex("""\s*(?::|\s[-–—]\s)""").split(title, limit = 2)[0].trim()

        private fun isScreenWork(p: PageMeta) = SCREEN_TITLE.containsMatchIn(p.title) || p.categories.any { SCREEN.containsMatchIn(it) }

        /** The same quote listed on the author's page and the book's own page counts once (the longer one). */
        fun dedupe(quotes: List<WikiQuote>): List<WikiQuote> {
            val out = ArrayList<WikiQuote>()
            val folded = ArrayList<String>()
            for (q in quotes.sortedByDescending { it.text.length }) {
                val f = Wikitext.fold(q.text)
                if (f.isEmpty() || folded.any { f in it }) continue
                out += q
                folded += f
            }
            // Back to page order.
            return quotes.filter { it in out }.distinct()
        }
    }
}
