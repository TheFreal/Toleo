package de.freal.toleo.reader

/** One full-text search hit: the text around the match, the chapter it is in, and where to go. */
data class SearchHit(
    val id: Int,
    val before: String,
    val match: String,
    val after: String,
    val chapter: String?,
    val locatorJson: String,
)

/** The search tab's state; [query] is what was last searched, [hits] grow while the search runs. */
data class SearchUi(
    val query: String = "",
    val running: Boolean = false,
    val hits: List<SearchHit> = emptyList(),
    /** True when the search stopped at [BookSearch.MAX_HITS]. */
    val truncated: Boolean = false,
    val error: String? = null,
)

object BookSearch {
    const val MAX_HITS = 300
    private const val BEFORE_CHARS = 50
    private const val AFTER_CHARS = 80
    private val space = Regex("\\s+")

    /** Context before the match: whitespace collapsed, cut at a word start to about [BEFORE_CHARS], with "…" when cut. */
    fun trimBefore(text: String?): String {
        val t = space.replace(text.orEmpty(), " ").trimStart()
        if (t.length <= BEFORE_CHARS) return t
        val cut = t.substring(t.length - BEFORE_CHARS)
        val word = cut.indexOf(' ')
        return "…" + if (word in 0 until cut.length - 1) cut.substring(word + 1) else cut
    }

    /** Context after the match: whitespace collapsed, cut at a word end to about [AFTER_CHARS], with "…" when cut. */
    fun trimAfter(text: String?): String {
        val t = space.replace(text.orEmpty(), " ").trimEnd()
        if (t.length <= AFTER_CHARS) return t
        val cut = t.substring(0, AFTER_CHARS)
        val word = cut.lastIndexOf(' ')
        return (if (word > 0) cut.substring(0, word) else cut) + "…"
    }

    /**
     * The chapter holding [href]: the title of the first contents entry that points into the same
     * resource, or null if none does. [toc] pairs each entry's href with its title, in book order.
     */
    fun chapterFor(href: String, toc: List<Pair<String, String>>): String? {
        val resource = href.substringBefore('#')
        return toc.firstOrNull { it.first.substringBefore('#') == resource }?.second
    }
}
