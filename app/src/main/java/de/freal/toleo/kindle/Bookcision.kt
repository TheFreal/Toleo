package de.freal.toleo.kindle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

/**
 * Parses Bookcision exports of the Kindle Notebook page (read.amazon.com/notebook), in its txt,
 * xml and json formats. The Notebook shows the current state of a book's annotations, so there
 * are no deleted or superseded highlights. It only covers books bought from Amazon.
 *
 * Layouts, from real exports (Project Hail Mary, 2026-11-29):
 * - json: `{"asin", "title", "authors", "highlights": [{"text", "isNoteOnly", "location": {"url", "value"}, "note"}]}`
 * - xml: `<book><title/><authors/><highlights><highlight isNoteOnly="false"><text/><location url="…">473</location></highlight>…`
 * - txt: title line, author line, blank line, then per highlight its text and a `LOCATION: 473` line, blank-line separated.
 *
 * None of the samples carried a note. Notes are read from json `note`, an xml `<note>` element and
 * a txt `NOTE:` line; the latter two are assumed from the json field names.
 */
object Bookcision {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    class UnsupportedFormat(name: String) : Exception("$name: not a Bookcision txt, xml or json export")

    /** Reads one export file. The format is taken from the content, so the file extension doesn't matter. */
    fun parse(fileName: String?, raw: String): List<KindleBook> {
        val text = raw.trimStart('﻿', ' ', '\n', '\r', '\t')
        val books = when {
            text.startsWith("{") || text.startsWith("[") -> parseJson(text)
            text.startsWith("<") -> parseXml(text)
            LOCATION_LINE.containsMatchIn(text) -> listOfNotNull(parseTxt(text))
            else -> throw UnsupportedFormat(fileName ?: "File")
        }
        return books.filter { it.highlights.isNotEmpty() }
    }

    // ---------------------------------------------------------------- json

    fun parseJson(raw: String): List<KindleBook> {
        val books = when (val root = json.parseToJsonElement(raw.trimStart('﻿'))) {
            is JsonArray -> root.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(root)
            else -> emptyList()
        }
        return books.mapNotNull(::jsonBook)
    }

    private fun jsonBook(o: JsonObject): KindleBook? {
        val authors = when (val a = o["authors"] ?: o["author"]) {
            is JsonArray -> a.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString(", ")
            is JsonPrimitive -> a.contentOrNull
            else -> null
        }
        return book(
            o.str("title"),
            authors,
            (o["highlights"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { h ->
                Raw(h.str("text"), h.str("note"), (h["isNoteOnly"] as? JsonPrimitive)?.booleanOrNull == true, jsonLocation(h["location"]))
            },
        )
    }

    private fun jsonLocation(e: JsonElement?): Int? = when (e) {
        null, JsonNull -> null
        is JsonPrimitive -> e.intOrNull ?: e.contentOrNull?.trim()?.toIntOrNull()
        is JsonObject -> jsonLocation(e["value"])
        else -> null
    }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    // ---------------------------------------------------------------- xml

    fun parseXml(raw: String): List<KindleBook> {
        val doc = Jsoup.parse(raw, "", Parser.xmlParser())
        return doc.getElementsByTag("book").mapNotNull { b ->
            book(
                b.child("title"),
                b.child("authors") ?: b.child("author"),
                b.getElementsByTag("highlight").map { h ->
                    val loc = h.getElementsByTag("location").firstOrNull()
                    Raw(
                        h.child("text"),
                        h.child("note"),
                        h.attr("isNoteOnly").equals("true", ignoreCase = true),
                        loc?.text()?.trim()?.toIntOrNull() ?: loc?.attr("url")?.let(::urlLocation),
                    )
                },
            )
        }
    }

    private fun Element.child(tag: String) = children().firstOrNull { it.normalName() == tag }?.wholeText()

    private fun urlLocation(url: String) = Regex("""[?&]location=(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull()

    // ---------------------------------------------------------------- txt

    private val LOCATION_LINE = Regex("""^LOCATION:\s*(\d+)\s*$""", RegexOption.MULTILINE)
    private val NOTE_LINE = Regex("""^NOTE:\s*(.*)$""")

    fun parseTxt(raw: String): KindleBook? {
        val lines = raw.trimStart('﻿').replace("\r\n", "\n").replace('\r', '\n').lines()
        val head = lines.takeWhile { it.isNotBlank() }
        val title = head.getOrNull(0)
        val author = head.getOrNull(1)
        val highlights = mutableListOf<Raw>()
        val text = StringBuilder()
        var note: String? = null
        for (line in lines.drop(head.size)) {
            val loc = LOCATION_LINE.matchEntire(line.trimEnd())
            val noteMatch = NOTE_LINE.matchEntire(line.trimEnd())
            when {
                loc != null -> {
                    highlights += Raw(text.toString(), note, text.isBlank(), loc.groupValues[1].toInt())
                    text.clear()
                    note = null
                }
                noteMatch != null -> note = noteMatch.groupValues[1]
                line.isBlank() && text.isEmpty() -> Unit
                else -> {
                    if (text.isNotEmpty()) text.append('\n')
                    text.append(line)
                }
            }
        }
        return book(title, author, highlights)
    }

    // ---------------------------------------------------------------- shared

    private class Raw(val text: String?, val note: String?, val noteOnly: Boolean, val location: Int?)

    private fun book(title: String?, author: String?, raw: List<Raw>): KindleBook? {
        val t = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        var loose = 0
        val highlights = raw.mapNotNull { h ->
            val text = h.text?.trim().orEmpty()
            val note = h.note?.trim()?.takeIf { it.isNotEmpty() }
            if (h.noteOnly || text.isEmpty()) {
                if (note != null) loose++
                return@mapNotNull null
            }
            KindleHighlight(text, note, h.location, h.location)
        }
        return KindleBook(t, author?.trim()?.takeIf { it.isNotEmpty() }, highlights.sortedBy { it.locationStart ?: Int.MAX_VALUE }, loose)
    }
}
