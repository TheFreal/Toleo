package de.freal.toleo.stats

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.math.roundToInt

/** "2 h 5 min", "12 min", "40 s". */
fun formatDuration(ms: Long): String {
    val minutes = ms / 60_000
    return when {
        minutes >= 60 -> "${minutes / 60} h" + if (minutes % 60 > 0) " ${minutes % 60} min" else ""
        minutes > 0 -> "$minutes min"
        else -> "${ms / 1000} s"
    }
}

fun formatPercent(progress: Double): String = "${(progress * 100).roundToInt()}\u00A0%"

/** One line for the activity log. [title] is the event's book, if it has one and it is known. */
fun ActivityEvent.describe(title: String?): String {
    val fields: JsonObject? = detail?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
    fun field(name: String) = (fields?.get(name) as? JsonPrimitive)?.contentOrNull
    val book = "“${title ?: field("title") ?: "a book"}”"
    val time = durationMs?.let(::formatDuration)
    val at = progress?.let { " at ${formatPercent(it)}" }.orEmpty()
    return when (runCatching { EventType.valueOf(type) }.getOrNull()) {
        EventType.APP_OPENED -> "Opened Toleo"
        EventType.APP_CLOSED -> "Left Toleo" + time?.let { " after $it" }.orEmpty()
        EventType.SCREEN -> "Screen: ${field("screen")}"
        EventType.WIDGET_OPENED -> "Opened $book from the widget"
        EventType.SIGNED_IN -> "Signed in"
        EventType.SIGNED_OUT -> "Signed out"
        EventType.READING_STARTED -> "Started reading $book$at"
        EventType.PAGE -> "Page of $book$at for $time" +
            wordsPerMinute(chars ?: 0, durationMs ?: 0)?.let { ", $it words/min" }.orEmpty()
        EventType.READING_ENDED -> "Stopped reading $book$at after $time"
        EventType.JUMP -> "Jumped within $book"
        EventType.SEARCH -> "Searched $book for “${field("query")}”"
        EventType.HIGHLIGHT_ADDED -> "Highlighted in $book$at"
        EventType.BOOKMARK_ADDED -> "Bookmarked $book$at"
        EventType.ANNOTATION_EDITED -> "Edited a highlight in $book"
        EventType.ANNOTATION_DELETED -> "Deleted a highlight or bookmark in $book"
        EventType.KINDLE_IMPORT -> "Imported ${field("imported")} Kindle highlights into $book"
        EventType.DOWNLOADED -> "Downloaded $book"
        EventType.DOWNLOAD_REMOVED -> "Removed the download of $book"
        EventType.UPLOADED -> "Uploaded $book"
        EventType.IMPORTED -> "Opened $book from a file"
        EventType.DETAILS_EDITED -> "Edited the details of $book"
        EventType.DELETED -> "Deleted $book from the cloud"
        EventType.FINISHED -> "Finished $book"
        EventType.UNFINISHED -> "Marked $book as unread"
        EventType.COLLECTIONS_CHANGED -> "Changed collections of ${field("books")} books"
        EventType.SHELF_ADDED -> "Added $book to “Also reading”"
        EventType.SHELF_DISMISSED -> "Dismissed $book from “Also reading”"
        EventType.HIDDEN -> "Hid $book"
        EventType.UNHIDDEN -> "Showed $book in the library again"
        EventType.SYNCED -> "Synced"
        EventType.SYNC_FAILED -> "Sync failed: ${field("error")}"
        EventType.BACKUP_SAVED -> "Saved a backup"
        EventType.BACKUP_RESTORED -> "Restored a backup"
        null -> type
    }
}
