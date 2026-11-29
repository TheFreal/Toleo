package de.freal.toleo.kindle

/** One highlight from a Kindle export, with the note the reader attached to it, if any. */
data class KindleHighlight(
    val text: String,
    val note: String?,
    /** Kindle location range; only used to order highlights and attach notes. */
    val locationStart: Int?,
    val locationEnd: Int?,
    /**
     * Likely stale: My Clippings.txt is append-only, so a highlight that was later deleted, moved or
     * re-extracted at a shifted position after a book update stays in it. Such entries overlap a
     * later clipping at the same location without being part of it. They start unticked in the review.
     */
    val suspicious: Boolean = false,
)

data class KindleBook(
    val title: String,
    val author: String?,
    val highlights: List<KindleHighlight>,
    /** Notes that couldn't be tied to a highlight; Tolino needs a text range for a note. */
    val looseNotes: Int,
)

/**
 * Parses a Kindle `My Clippings.txt` (Kindle device, `documents/My Clippings.txt`).
 *
 * Entries are separated by `==========` lines; each has a `Title (Author)` line, a metadata
 * line (`- Your Highlight on page 12 | Location 170-172 | Added on …`, or the German
 * `- Ihre Markierung bei Position 170-172 | Hinzugefügt am …`), a blank line, and the text.
 * Bookmarks carry no text and are dropped. When a highlight is resized, Kindle appends a new
 * entry and keeps the old one, so of two overlapping clippings where one contains the other,
 * only the later one is kept. Other overlaps are flagged [KindleHighlight.suspicious]. A note
 * is attached to the highlight whose location range ends at or
 * contains the note's location.
 */
object KindleClippings {
    private enum class Kind { HIGHLIGHT, NOTE, BOOKMARK }

    private class Entry(val title: String, val author: String?, val kind: Kind, val start: Int?, val end: Int?, val text: String)

    private val SEPARATOR = Regex("""^=+\s*$""", RegexOption.MULTILINE)
    private val LOCATION = Regex(
        """(?:location|loc\.|position|pos\.|emplacement|posición|posizione|locatie|posição)\s*(\d+)(?:\s*-\s*(\d+))?""",
        RegexOption.IGNORE_CASE,
    )
    private val PAGE = Regex("""(?:page|seite|página|pagina|pagina's)\s*(\d+)(?:\s*-\s*(\d+))?""", RegexOption.IGNORE_CASE)
    private val NOTE = Regex("""\b(note|notiz|nota|notitie|remarque)\b""", RegexOption.IGNORE_CASE)
    private val BOOKMARK = Regex("""(bookmark|lesezeichen|signet|marcador|segnalibro|bladwijzer)""", RegexOption.IGNORE_CASE)

    fun parse(raw: String): List<KindleBook> {
        val entries = raw.replace("﻿", "").replace("\r\n", "\n").replace('\r', '\n')
            .split(SEPARATOR)
            .mapNotNull(::parseEntry)
        return entries.groupBy { it.title to it.author }.map { (key, list) -> buildBook(key.first, key.second, list) }
            .filter { it.highlights.isNotEmpty() }
    }

    private fun parseEntry(block: String): Entry? {
        val lines = block.trim('\n', ' ').lines()
        if (lines.size < 2) return null
        val (title, author) = splitTitle(lines[0].trim())
        val meta = lines[1].trim()
        if (!meta.startsWith("-")) return null
        val kind = when {
            BOOKMARK.containsMatchIn(meta) -> Kind.BOOKMARK
            NOTE.containsMatchIn(meta) -> Kind.NOTE
            else -> Kind.HIGHLIGHT
        }
        val loc = LOCATION.find(meta) ?: PAGE.find(meta)
        val start = loc?.groupValues?.get(1)?.toIntOrNull()
        val end = loc?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.let { expandRange(loc.groupValues[1], it) } ?: start
        val text = lines.drop(2).joinToString("\n").trim()
        if (text.isEmpty() && kind != Kind.BOOKMARK) return null
        return Entry(title, author, kind, start, end, text)
    }

    /** Kindle sometimes shortens ranges: "1234-56" means 1234-1256. */
    private fun expandRange(start: String, end: String): Int? {
        val s = start.toIntOrNull() ?: return null
        val e = end.toIntOrNull() ?: return null
        if (e >= s || end.length >= start.length) return e
        return (start.dropLast(end.length) + end).toIntOrNull()
    }

    /** "Title (Author)" → title, author. Titles may contain parentheses themselves; the author is the last group. */
    fun splitTitle(line: String): Pair<String, String?> {
        if (!line.endsWith(")")) return line to null
        var depth = 0
        for (i in line.indices.reversed()) {
            when (line[i]) {
                ')' -> depth++
                '(' -> if (--depth == 0) {
                    val title = line.substring(0, i).trim()
                    val author = line.substring(i + 1, line.length - 1).trim()
                    return if (title.isEmpty()) line to null else title to author.ifEmpty { null }
                }
            }
        }
        return line to null
    }

    private fun buildBook(title: String, author: String?, entries: List<Entry>): KindleBook {
        val raw = entries.filter { it.kind == Kind.HIGHLIGHT }
        // Drop superseded versions of resized highlights: entries are in the order they were made,
        // so of two overlapping clippings where one contains the other, the later one is current.
        val highlights = raw.filterIndexed { i, h ->
            raw.withIndex().none { (j, other) ->
                j > i && overlaps(h, other) && (other.text.contains(h.text) || h.text.contains(other.text))
            }
        }.toMutableList()
        val notes = mutableMapOf<Int, MutableList<String>>()
        var loose = 0
        for (n in entries.filter { it.kind == Kind.NOTE }) {
            val at = n.start
            val target = if (at == null) -1 else
                highlights.indexOfFirst { it.end == at }.takeIf { it >= 0 }
                    ?: highlights.indexOfFirst { it.start != null && it.end != null && at in it.start..it.end }
            if (target < 0) loose++ else notes.getOrPut(target) { mutableListOf() } += n.text
        }
        return KindleBook(
            title = title,
            author = author,
            highlights = highlights.mapIndexed { i, h ->
                val stale = highlights.withIndex().any { (j, other) -> j > i && overlaps(h, other) && !other.text.contains(h.text) }
                KindleHighlight(h.text, notes[i]?.joinToString("\n\n"), h.start, h.end, suspicious = stale)
            }.sortedBy { it.locationStart ?: Int.MAX_VALUE },
            looseNotes = loose,
        )
    }

    private fun overlaps(a: Entry, b: Entry): Boolean {
        if (a.start == null || b.start == null) return true
        return a.start <= (b.end ?: b.start) && b.start <= (a.end ?: a.start)
    }
}
