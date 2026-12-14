package de.freal.toleo.kindle

/** One Kindle highlight, with the note attached to it, if any. */
data class KindleHighlight(
    val text: String,
    val note: String?,
    /** Kindle location; only used for ordering. */
    val locationStart: Int?,
    val locationEnd: Int?,
)

data class KindleBook(
    val title: String,
    val author: String?,
    val highlights: List<KindleHighlight>,
    /** Notes without highlighted text; tolino needs a text range for a note, so they are skipped. */
    val looseNotes: Int,
) {
    companion object {
        /**
         * Combines books read from several files: the same title and author become one book, and a
         * highlight that appears in more than one file is kept once.
         */
        fun merge(books: List<KindleBook>): List<KindleBook> =
            books.groupBy { key(it.title) to key(it.author.orEmpty()) }.values.map { group ->
                val seen = HashSet<String>()
                group.first().copy(
                    highlights = group.flatMap { it.highlights }.filter { seen.add(key(it.text)) }
                        .sortedBy { it.locationStart ?: Int.MAX_VALUE },
                    looseNotes = group.sumOf { it.looseNotes },
                )
            }

        private fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
    }
}
