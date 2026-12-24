package de.freal.toleo.stats

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What the activity log records. The names are stored, so rename none of them. */
enum class EventType {
    APP_OPENED, APP_CLOSED, SCREEN, WIDGET_OPENED, SIGNED_IN, SIGNED_OUT,
    READING_STARTED, PAGE, READING_ENDED, JUMP, SEARCH,
    HIGHLIGHT_ADDED, BOOKMARK_ADDED, ANNOTATION_EDITED, ANNOTATION_DELETED, KINDLE_IMPORT,
    DOWNLOADED, DOWNLOAD_REMOVED, UPLOADED, IMPORTED, DETAILS_EDITED, DELETED,
    FINISHED, UNFINISHED, COLLECTIONS_CHANGED, SHELF_ADDED, SHELF_DISMISSED, HIDDEN, UNHIDDEN,
    SYNCED, SYNC_FAILED, BACKUP_SAVED, BACKUP_RESTORED,
}

/** Where a [ReadingRecorder] puts what it measures. */
interface ActivitySink {
    fun save(session: ReadingSession)
    fun add(event: ActivityEvent)
}

/**
 * The on-device activity log. Process-wide, so any part of the app can log with one line. Nothing here
 * leaves the phone except in a backup the user saves.
 *
 * Writes are queued and done in order in the background; logging never blocks or throws.
 */
object ActivityLog : ActivitySink {
    private val writes = Channel<suspend (ActivityDao) -> Unit>(Channel.UNLIMITED)
    private var database: ActivityDatabase? = null

    /** Ids replaced while the app runs: the reader may still log under a local book's old one. */
    private val moved = ConcurrentHashMap<String, String>()

    val dao: ActivityDao get() = checkNotNull(database) { "ActivityLog.start wasn't called" }.activity()

    /** Opens the log; called once, when the process starts. */
    fun start(context: Context) {
        if (database != null) return
        database = ActivityDatabase.create(context.applicationContext)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (write in writes) runCatching { write(dao) }.onFailure { Log.w("ActivityLog", "write failed", it) }
        }
    }

    fun log(type: EventType, publicationId: String? = null, vararg detail: Pair<String, Any?>) =
        add(newEvent(type, System.currentTimeMillis(), publicationId, detail = detailJson(*detail)))

    override fun add(event: ActivityEvent) {
        writes.trySend { it.add(event.copy(publicationId = event.publicationId?.let(::currentId))) }
    }

    override fun save(session: ReadingSession) {
        writes.trySend { it.save(session.copy(publicationId = currentId(session.publicationId))) }
    }

    /** A local book became the cloud book [to]; its history goes with it. */
    fun move(from: String, to: String) {
        moved[from] = to
        writes.trySend { it.moveSessions(from, to); it.moveEvents(from, to) }
    }

    /** Waits until everything logged so far is stored. */
    suspend fun flush() {
        val done = CompletableDeferred<Unit>()
        writes.trySend { done.complete(Unit) }
        done.await()
    }

    private fun currentId(id: String) = moved[id] ?: id
}

internal fun newEvent(
    type: EventType,
    time: Long,
    publicationId: String?,
    sessionId: String? = null,
    durationMs: Long? = null,
    chars: Long? = null,
    progress: Double? = null,
    detail: String? = null,
) = ActivityEvent(UUID.randomUUID().toString(), time, type.name, publicationId, sessionId, durationMs, chars, progress, detail)

/** [detail] as a JSON object, without the nulls; null if nothing is left. */
internal fun detailJson(vararg detail: Pair<String, Any?>): String? {
    val fields = detail.mapNotNull { (key, value) ->
        when (value) {
            null -> null
            is JsonElement -> key to value
            is Number -> key to JsonPrimitive(value)
            is Boolean -> key to JsonPrimitive(value)
            else -> key to JsonPrimitive(value.toString())
        }
    }
    return if (fields.isEmpty()) null else JsonObject(fields.toMap()).toString()
}
