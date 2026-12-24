package de.freal.toleo.backup

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.content.edit
import androidx.room.withTransaction
import de.freal.toleo.AppContainer
import de.freal.toleo.BuildConfig
import de.freal.toleo.db.AnnotationEntity
import de.freal.toleo.db.BookEntity
import de.freal.toleo.db.PositionEntity
import de.freal.toleo.db.TagEntity
import de.freal.toleo.library.LibraryRepository
import de.freal.toleo.stats.ActivityEvent
import de.freal.toleo.stats.ActivityLog
import de.freal.toleo.stats.EventType
import de.freal.toleo.stats.ReadingSession
import de.freal.toleo.sync.SyncStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** `manifest.json`: what a backup is and holds. */
@Serializable
data class BackupManifest(
    val format: Int,
    val appVersion: String,
    val created: Long,
    val sessions: Int,
    val highlights: Int,
    val localBooks: Int,
)

/** `library.json`: reading state, as the rows of the library database. */
@Serializable
private data class LibraryBackup(
    val books: List<BookEntity>,
    val positions: List<PositionEntity>,
    val annotations: List<AnnotationEntity>,
    val tags: List<TagEntity>,
)

/** One stored preference; exactly one field is set. */
@Serializable
private data class PrefValue(
    val bool: Boolean? = null,
    val int: Int? = null,
    val long: Long? = null,
    val float: Float? = null,
    val string: String? = null,
    val strings: Set<String>? = null,
)

data class RestoreResult(
    val sessions: Int,
    val highlights: Int,
    val localBooks: Int,
    /** False when the cloud couldn't be reached, so the library restored into may be incomplete. */
    val synced: Boolean,
)

/**
 * Saves Toleo's data to a ZIP file and brings it back, on this phone or a new one:
 *
 * - `sessions.jsonl` and `events.jsonl`: the reading history and the activity log, one JSON object a line
 * - `library.json`: positions, highlights, notes, bookmarks, shelves and hidden books
 * - `settings.json`: reader, PDF and library settings
 * - `books/`: books opened from files, which exist nowhere else
 *
 * Left out are the sign-in and the shop login, which are secrets (and tied to this phone's keystore), and
 * downloads of cloud books, which can be downloaded again.
 *
 * Restoring adds to what is here and never replaces anything newer, so doing it twice is harmless; only
 * the settings are overwritten.
 */
class Backup(private val container: AppContainer) {
    private val context: Context = container.appContext
    private val db = container.db
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun save(target: Uri) = withContext(Dispatchers.IO) {
        ActivityLog.log(EventType.BACKUP_SAVED)
        ActivityLog.flush()
        // Complete it here first, so a failure half way doesn't leave a broken file where the user looks for a backup.
        val tmp = tempFile()
        try {
            val library = readLibrary()
            val sessions = ActivityLog.dao.sessions()
            val localBooks = container.library.localBooks()
            ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
                zip.text(
                    MANIFEST,
                    json.encodeToString(
                        BackupManifest.serializer(),
                        BackupManifest(
                            format = FORMAT,
                            appVersion = BuildConfig.VERSION_NAME,
                            created = System.currentTimeMillis(),
                            sessions = sessions.size,
                            highlights = library.annotations.count { !it.deleted },
                            localBooks = localBooks.size,
                        ),
                    ),
                )
                zip.text(LIBRARY, json.encodeToString(LibraryBackup.serializer(), library))
                zip.text(SETTINGS, json.encodeToString(settingsSerializer, readSettings()))
                zip.lines(SESSIONS) { line -> sessions.forEach { line(json.encodeToString(ReadingSession.serializer(), it)) } }
                zip.lines(EVENTS) { line ->
                    var last: ActivityEvent? = null
                    while (true) {
                        val page = ActivityLog.dao.eventsAfter(last?.time ?: Long.MIN_VALUE, last?.id.orEmpty(), PAGE_SIZE)
                        page.forEach { line(json.encodeToString(ActivityEvent.serializer(), it)) }
                        last = page.lastOrNull() ?: break
                    }
                }
                for ((book, file) in localBooks) {
                    zip.putNextEntry(ZipEntry(bookEntry(book.publicationId)))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            // "wt" also cuts off the rest of an older, longer file being overwritten.
            val out = context.contentResolver.openOutputStream(target, "wt") ?: error("Cannot write to that file")
            out.use { o -> tmp.inputStream().use { it.copyTo(o) } }
        } finally {
            tmp.delete()
        }
    }

    /** What the backup in [source] holds; throws with a readable message if it isn't one Toleo can restore. */
    suspend fun inspect(source: Uri): BackupManifest = withZip(source) { it.manifest() }

    suspend fun restore(source: Uri): RestoreResult = withZip(source) { zip ->
        zip.manifest()
        // Read everything before changing anything, so a damaged file changes nothing.
        val library = json.decodeFromString(LibraryBackup.serializer(), zip.text(LIBRARY))
        val settings = json.decodeFromString(settingsSerializer, zip.text(SETTINGS))
        zip.eachChunk(SESSIONS, ReadingSession.serializer()) {}
        zip.eachChunk(EVENTS, ActivityEvent.serializer()) {}

        var sessions = 0
        zip.eachChunk(SESSIONS, ReadingSession.serializer()) { rows -> sessions += ActivityLog.dao.restoreSessions(rows).count { it != -1L } }
        zip.eachChunk(EVENTS, ActivityEvent.serializer()) { rows -> ActivityLog.dao.restoreEvents(rows) }

        // Get the cloud's state first: only then is it known which highlights it still has.
        val synced = runCatching { container.library.refreshInventory() }.isSuccess && container.sync.sync() is SyncStatus.Done
        var localBooks = 0
        for (book in library.books.filter { isLocalOnly(it.publicationId) }) {
            val entry = zip.getEntry(bookEntry(book.publicationId)) ?: continue
            if (zip.getInputStream(entry).use { container.library.restoreLocal(book, it) }) localBooks++
        }
        val highlights = restoreLibrary(library, synced)
        writeSettings(settings)

        ActivityLog.log(EventType.BACKUP_RESTORED, null, "sessions" to sessions, "highlights" to highlights)
        RestoreResult(sessions, highlights, localBooks, synced)
    }

    // ---------------------------------------------------------------- library

    private suspend fun readLibrary(): LibraryBackup = db.withTransaction {
        LibraryBackup(db.books().all(), db.positions().all(), db.annotations().all(), db.tags().all())
    }

    /**
     * Merges [backup] into the books that are in this library; others may belong to another account.
     * Returns the number of highlights and bookmarks added.
     */
    private suspend fun restoreLibrary(backup: LibraryBackup, synced: Boolean): Int = db.withTransaction {
        val here = db.books().all().associateBy { it.publicationId }
        var added = 0
        for (old in backup.books) {
            val book = here[old.publicationId] ?: continue
            old.lastOpened?.let { if (it > (book.lastOpened ?: 0)) db.books().setLastOpened(book.publicationId, it) }
            old.lastReadAt?.let { if (it > (book.lastReadAt ?: 0)) db.books().setLastReadAt(book.publicationId, it) }
            if (book.dismissedAt == null && book.pinnedAt == null) db.books().setShelfState(book.publicationId, old.dismissedAt, old.pinnedAt)
            if (old.hidden && !book.hidden) db.books().setHidden(book.publicationId, true)
        }
        for (p in backup.positions.filter { it.publicationId in here }) {
            val local = isLocalOnly(p.publicationId)
            mergePosition(p, db.positions().get(p.publicationId), synced && !local, local)?.let { db.positions().upsert(it) }
        }
        for (a in backup.annotations.filter { it.publicationId in here }) {
            val existing = db.annotations().get(a.id)
                ?: a.serverId?.let { db.annotations().byServerId(a.publicationId, it) }
                ?: db.annotations().byTransientId(a.transientId)
            val merged = mergeAnnotation(a, existing, synced && !isLocalOnly(a.publicationId)) ?: continue
            db.annotations().upsert(merged)
            if (existing == null) added++
        }
        // The cloud has the tags of cloud books, except those that weren't sent yet.
        for (t in backup.tags.filter { it.publicationId in here && !it.deleted && (it.dirty || isLocalOnly(it.publicationId)) }) {
            if (db.tags().byName(t.publicationId, t.name) == null) db.tags().upsert(t.copy(id = 0, serverId = null, itemRevision = null))
        }
        added
    }

    private fun isLocalOnly(id: String) = id.startsWith(LibraryRepository.LOCAL_PREFIX)

    // ---------------------------------------------------------------- settings

    private fun prefs(name: String): SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    private fun readSettings(): Map<String, Map<String, PrefValue>> = SETTINGS_FILES.associateWith { name ->
        prefs(name).all.mapNotNull { (key, value) ->
            val stored = when (value) {
                is Boolean -> PrefValue(bool = value)
                is Int -> PrefValue(int = value)
                is Long -> PrefValue(long = value)
                is Float -> PrefValue(float = value)
                is String -> PrefValue(string = value)
                is Set<*> -> PrefValue(strings = value.filterIsInstance<String>().toSet())
                else -> return@mapNotNull null
            }
            key to stored
        }.toMap()
    }

    private fun writeSettings(settings: Map<String, Map<String, PrefValue>>) {
        // Only the files saved above: a backup must not be able to touch the stored session.
        for (name in SETTINGS_FILES) prefs(name).edit {
            settings[name].orEmpty().forEach { (key, v) ->
                v.bool?.let { putBoolean(key, it) }
                v.int?.let { putInt(key, it) }
                v.long?.let { putLong(key, it) }
                v.float?.let { putFloat(key, it) }
                v.string?.let { putString(key, it) }
                v.strings?.let { putStringSet(key, it) }
            }
        }
    }

    // ---------------------------------------------------------------- file

    private fun tempFile() = File(context.cacheDir, "backup-" + UUID.randomUUID() + ".zip")

    private suspend fun <T> withZip(source: Uri, block: suspend (ZipFile) -> T): T = withContext(Dispatchers.IO) {
        val tmp = tempFile()
        try {
            val input = context.contentResolver.openInputStream(source) ?: error("Cannot read that file")
            input.use { i -> tmp.outputStream().use { i.copyTo(it) } }
            val zip = runCatching { ZipFile(tmp) }.getOrElse { error("That file isn't a Toleo backup") }
            zip.use { block(it) }
        } finally {
            tmp.delete()
        }
    }

    private fun ZipFile.manifest(): BackupManifest {
        val manifest = runCatching { json.decodeFromString(BackupManifest.serializer(), text(MANIFEST)) }
            .getOrElse { error("That file isn't a Toleo backup") }
        check(manifest.format <= FORMAT) { "This backup was made by a newer version of Toleo. Update the app first." }
        return manifest
    }

    private fun ZipFile.text(name: String): String {
        val entry = getEntry(name) ?: error("The backup is incomplete: $name is missing")
        return getInputStream(entry).use { it.readBytes().decodeToString() }
    }

    private suspend fun <T> ZipFile.eachChunk(name: String, serializer: KSerializer<T>, use: suspend (List<T>) -> Unit) {
        val entry = getEntry(name) ?: error("The backup is incomplete: $name is missing")
        getInputStream(entry).bufferedReader().useLines { lines ->
            for (chunk in lines.filter { it.isNotBlank() }.chunked(PAGE_SIZE)) use(chunk.map { json.decodeFromString(serializer, it) })
        }
    }

    private fun ZipOutputStream.text(name: String, content: String) {
        putNextEntry(ZipEntry(name))
        write(content.encodeToByteArray())
        closeEntry()
    }

    private suspend fun ZipOutputStream.lines(name: String, produce: suspend ((String) -> Unit) -> Unit) {
        putNextEntry(ZipEntry(name))
        produce { write((it + "\n").encodeToByteArray()) }
        closeEntry()
    }

    private fun bookEntry(publicationId: String) = "books/$publicationId.epub"

    private companion object {
        const val FORMAT = 1
        const val PAGE_SIZE = 500
        const val MANIFEST = "manifest.json"
        const val LIBRARY = "library.json"
        const val SETTINGS = "settings.json"
        const val SESSIONS = "sessions.jsonl"
        const val EVENTS = "events.jsonl"

        /** The preference files in a backup. Never `toleo_session` or `toleo_shop_access`, which hold secrets. */
        val SETTINGS_FILES = listOf("reader", "pdf_reader", "library")

        val settingsSerializer = kotlinx.serialization.serializer<Map<String, Map<String, PrefValue>>>()
    }
}
