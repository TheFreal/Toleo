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

/**
 * Parses a JSON export of the Kindle Notebook page (read.amazon.com/notebook), as written by
 * Bookcision: one object per book, or an array of them, shaped like
 * `{"title", "authors", "highlights": [{"text", "note", "isNoteOnly", "location": {"value"}}]}`.
 *
 * The Notebook shows the current state of a book's annotations, so unlike My Clippings.txt it
 * holds no deleted or superseded highlights. It only covers books bought from Amazon.
 * Fields are read leniently (authors as string or list, location as number or object) since
 * the format isn't documented.
 */
object KindleNotebook {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun looksLikeJson(raw: String) = raw.trimStart('﻿', ' ', '\n', '\r', '\t').let { it.startsWith("{") || it.startsWith("[") }

    fun parse(raw: String): List<KindleBook> {
        val root = json.parseToJsonElement(raw.trimStart('﻿'))
        val books = when (root) {
            is JsonArray -> root.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(root)
            else -> emptyList()
        }
        return books.mapNotNull(::book).filter { it.highlights.isNotEmpty() }
    }

    private fun book(o: JsonObject): KindleBook? {
        val title = o.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val authors = when (val a = o["authors"] ?: o["author"]) {
            is JsonArray -> a.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString(", ")
            is JsonPrimitive -> a.contentOrNull
            else -> null
        }?.trim()?.takeIf { it.isNotEmpty() }
        var loose = 0
        val highlights = (o["highlights"] as? JsonArray).orEmpty().mapNotNull { el ->
            val h = el as? JsonObject ?: return@mapNotNull null
            val text = h.str("text")?.trim().orEmpty()
            val note = h.str("note")?.trim()?.takeIf { it.isNotEmpty() }
            val noteOnly = (h["isNoteOnly"] as? JsonPrimitive)?.booleanOrNull == true
            if (noteOnly || text.isEmpty()) {
                if (note != null) loose++
                return@mapNotNull null
            }
            val loc = location(h["location"])
            KindleHighlight(text, note, loc, loc)
        }
        return KindleBook(title, authors, highlights.sortedBy { it.locationStart ?: Int.MAX_VALUE }, loose)
    }

    private fun location(e: JsonElement?): Int? = when (e) {
        null, JsonNull -> null
        is JsonPrimitive -> e.intOrNull ?: e.contentOrNull?.toIntOrNull()
        is JsonObject -> location(e["value"])
        else -> null
    }

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
}
