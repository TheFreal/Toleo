package de.freal.toleo.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.provider.OpenableColumns
import androidx.room.withTransaction
import de.freal.toleo.db.BookEntity
import de.freal.toleo.db.DrmStatus
import de.freal.toleo.db.TagEntity
import de.freal.toleo.db.ToleoDatabase
import de.freal.toleo.stats.ActivityLog
import de.freal.toleo.stats.EventType
import de.freal.toleo.sync.SyncWorker
import de.freal.toleo.tolino.RemoteBookRef
import de.freal.toleo.tolino.TolinoApi
import de.freal.toleo.tolino.TolinoException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A picked file waiting in the cache for its details to be confirmed. [meta] is what the form starts
 * with, or null when the details can't be edited (copy-protected EPUBs). PDFs start with their file name.
 */
class UploadDraft(val file: File, val name: String, val isPdf: Boolean, val meta: EpubMeta?)

/** A finished upload; [warning] says what didn't work out although the book itself is in the cloud. */
class UploadResult(val book: BookEntity, val warning: String?)

class LibraryRepository(
    private val context: Context,
    private val db: ToleoDatabase,
    private val api: TolinoApi,
) {
    private val booksDir = File(context.filesDir, "books").apply { mkdirs() }
    private val coversDir = File(context.filesDir, "covers").apply { mkdirs() }

    /** Files picked for upload wait here, not in the cache, which the system may clear while an upload waits for the network. */
    private val stagedDir = File(context.noBackupFilesDir, "staged").apply { mkdirs() }

    /** publicationId → download progress 0..1 for running downloads. */
    private val _downloads = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloads: StateFlow<Map<String, Float>> = _downloads

    fun observeLibrary() = db.books().observeLibrary()

    /**
     * Books deleted from the cloud in this session, with the time. The inventory can still list a book
     * for a while after deleting it, and a refresh in that window mustn't bring it back.
     */
    private val recentlyDeleted = ConcurrentHashMap<String, Long>()

    suspend fun refreshInventory() {
        val now = System.currentTimeMillis()
        recentlyDeleted.entries.removeIf { now - it.value > DELETE_GRACE_MS }
        val remote = api.inventory().filterNot { recentlyDeleted.containsKey(it.publicationId) }
        val existing = db.books().all().associateBy { it.publicationId }
        db.books().upsert(
            remote.mapIndexed { i, r ->
                val old = existing[r.publicationId]
                val remoteAuthors = r.authors.joinToString(", ")
                // Details edited here win until the cloud lists the same title and authors.
                val keepEdited = old != null && old.detailsEdited && (r.title != old.title || remoteAuthors != old.authors)
                BookEntity(
                    publicationId = r.publicationId,
                    deliverableId = r.deliverableId,
                    identifier = r.identifier,
                    resellerId = r.resellerId,
                    title = if (keepEdited) old!!.title else r.title,
                    subtitle = r.subtitle,
                    authors = if (keepEdited) old!!.authors else remoteAuthors,
                    publisher = if (keepEdited) old!!.publisher else r.publisher,
                    detailsEdited = keepEdited,
                    language = r.language,
                    issued = r.issued,
                    format = r.format.name,
                    purchased = r.purchased,
                    isUpload = r.isUpload,
                    coverUrl = r.coverUrl,
                    inCloud = true,
                    localPath = old?.localPath,
                    drm = old?.drm ?: DrmStatus.UNKNOWN,
                    lastOpened = old?.lastOpened,
                    lastReadAt = old?.lastReadAt,
                    // The upsert rebuilds every row, so carry this over or a refresh clears all dismissals.
                    dismissedAt = old?.dismissedAt,
                    pinnedAt = old?.pinnedAt,
                    hidden = old?.hidden ?: false,
                    localCover = old?.localCover,
                    sortIndex = i,
                )
            },
        )
        val remoteIds = remote.map { it.publicationId }
        db.books().markMissingFromCloud(remoteIds)
        removeGoneFromCloud(remoteIds.toHashSet())
        // Uploads already on this device that haven't had their own cover taken yet (e.g. from before it existed).
        db.books().all()
            .filter { it.localCover == null && it.localPath != null && usesOwnCover(it) }
            .forEach { takeOwnCover(it.publicationId) }
    }

    suspend fun download(publicationId: String): File = withContext(Dispatchers.IO) {
        val book = db.books().get(publicationId) ?: error("Unknown book")
        _downloads.update { it + (publicationId to 0f) }
        try {
            val info = api.downloadInfo(RemoteBookRef(book.publicationId, book.deliverableId, book.identifier))
            val ext = when {
                book.format == "PDF" || info.format?.contains("pdf", true) == true -> "pdf"
                else -> "epub"
            }
            val dest = File(booksDir, safeName(publicationId) + "." + ext)
            api.download(info.contentUrl, dest) { p -> _downloads.update { it + (publicationId to p) } }
            db.books().setLocal(publicationId, dest.absolutePath, DrmInspector.inspect(dest))
            if (book.localCover == null) takeOwnCover(publicationId)
            ActivityLog.log(EventType.DOWNLOADED, publicationId, "title" to book.title)
            dest
        } finally {
            _downloads.update { it - publicationId }
        }
    }

    suspend fun removeDownload(publicationId: String) {
        deleteDownload(publicationId)
        ActivityLog.log(EventType.DOWNLOAD_REMOVED, publicationId)
    }

    private suspend fun deleteDownload(publicationId: String) = withContext(Dispatchers.IO) {
        db.books().get(publicationId)?.localPath?.let { File(it).delete() }
        db.books().setLocal(publicationId, null, DrmStatus.UNKNOWN)
    }

    /**
     * Copies a picked EPUB/PDF into the cache so its metadata can be edited before the upload.
     * Always follow with [uploadStaged] or [discardStaged].
     */
    suspend fun stageUpload(uri: Uri): UploadDraft = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: "book.epub"
        val isPdf = name.endsWith(".pdf", true) || resolver.getType(uri)?.contains("pdf") == true
        val tmp = File(stagedDir, "upload-" + UUID.randomUUID() + if (isPdf) ".pdf" else ".epub")
        resolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            ?: error("Cannot read file")
        val meta = if (isPdf) EpubMeta(titleFromFileName(name), "", "") else editableMeta(tmp)
        UploadDraft(tmp, name, isPdf, meta)
    }

    /**
     * Uploads a staged file (deleted afterwards) to the tolino cloud and keeps it so it needn't be
     * downloaded again. [edits] are the details the user confirmed: an EPUB gets them written into the
     * file, a PDF gets them set in the cloud. [cover] (a JPEG, deleted afterwards) replaces the book's
     * own cover; without one a PDF's first page becomes its cover. [onProgress] follows the file transfer.
     */
    suspend fun uploadFile(
        file: File,
        name: String,
        isPdf: Boolean,
        edits: EpubMeta?,
        cover: File?,
        onProgress: (Float) -> Unit,
    ): UploadResult = withContext(Dispatchers.IO) {
        try {
            var upload = file
            var uploadName = name
            if (!isPdf && edits != null) {
                val original = editableMeta(file)
                if (original != null && edits != original) {
                    val edited = File(context.cacheDir, "upload-" + UUID.randomUUID() + ".epub")
                    try {
                        EpubMetadata.write(file, edited, original, edits)
                    } catch (e: Exception) {
                        edited.delete()
                        throw e
                    }
                    file.delete()
                    upload = edited
                    uploadName = fileNameFor(edits.title)
                }
            } else if (isPdf && edits != null) {
                uploadName = fileNameFor(edits.title, ".pdf")
            }
            val book = uploadTemp(upload, uploadName, isPdf, onProgress)
            // The book is in the cloud now; a failure to set its details is reported but doesn't undo that.
            val warning = if (isPdf && edits != null) {
                runCatching { setCloudDetails(book, edits) }.exceptionOrNull()
                    ?.let { "Uploaded, but the title and author couldn't be set: ${it.message}. Try “Edit details”." }
            } else null
            finishCover(book, cover, isPdf)
            ActivityLog.log(EventType.UPLOADED, book.publicationId, "title" to (edits?.title ?: book.title))
            UploadResult(db.books().get(book.publicationId) ?: book, warning)
        } finally {
            file.delete()
            cover?.delete()
        }
    }

    fun discardStaged(draft: UploadDraft) {
        draft.file.delete()
    }

    /**
     * Copies a picked image into the cache as a JPEG scaled for uploading as a cover. The caller owns
     * the file and deletes it (the upload functions do that for the covers they're given).
     */
    suspend fun stageCover(uri: Uri): File = withContext(Dispatchers.IO) {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("Cannot read the image")
        val dest = File(stagedDir, "cover-" + UUID.randomUUID() + ".jpg")
        if (!saveScaled(bytes, dest, CLOUD_COVER_WIDTH)) error("That file isn't an image Toleo can read")
        dest
    }

    /** Title, author and publisher of [publicationId] as the library knows them, for the "Edit details" form. */
    suspend fun details(publicationId: String): EpubMeta? =
        db.books().get(publicationId)?.let { EpubMeta(it.title, it.authors, it.publisher.orEmpty()) }

    /**
     * Changes the details of an uploaded book in the cloud (and here), and replaces its cover with
     * [cover] (a JPEG from [stageCover], deleted afterwards) if given.
     */
    suspend fun editDetails(publicationId: String, edits: EpubMeta, cover: File?) = withContext(Dispatchers.IO) {
        try {
            val book = db.books().get(publicationId) ?: error("Unknown book")
            require(book.isUpload && book.deliverableId != null) { "Only your own uploads can be edited" }
            if (edits != EpubMeta(book.title, book.authors, book.publisher.orEmpty())) setCloudDetails(book, edits)
            if (cover != null) applyCover(book, cover, toCloud = true)
            ActivityLog.log(EventType.DETAILS_EDITED, publicationId, "title" to edits.title, "cover" to (cover != null))
        } finally {
            cover?.delete()
        }
    }

    /** Sets [edits] on the cloud copy of [book] and on its row here, so the library shows them before the next refresh. */
    private suspend fun setCloudDetails(book: BookEntity, edits: EpubMeta) {
        val deliverableId = book.deliverableId ?: error("The book has no cloud id")
        api.updateMeta(deliverableId, edits.title, edits.authors, edits.publisher)
        db.books().setDetails(book.publicationId, edits.title, edits.authors, edits.publisher.ifBlank { null })
    }

    /**
     * Gives a fresh upload its cover: [custom] if the user picked one, else the cover taken from the
     * file. A PDF's cover (its first page) is also sent to the cloud, which has none for PDFs.
     * A failing cover upload doesn't fail the book upload.
     */
    private suspend fun finishCover(book: BookEntity, custom: File?, isPdf: Boolean) {
        if (custom != null) {
            runCatching { applyCover(book, custom, toCloud = true) }
            return
        }
        takeOwnCover(book.publicationId)
        if (isPdf && book.deliverableId != null) {
            val file = book.localPath?.let(::File) ?: db.books().get(book.publicationId)?.localPath?.let(::File) ?: return
            val page = PdfPages.renderFirstPage(file, CLOUD_COVER_WIDTH) ?: return
            val jpeg = File(context.cacheDir, "cover-" + UUID.randomUUID() + ".jpg")
            try {
                if (writeJpeg(page, jpeg)) runCatching { api.uploadCover(book.deliverableId, jpeg) }
            } finally {
                page.recycle()
                jpeg.delete()
            }
        }
    }

    /** Makes [jpeg] the cover shown here and, with [toCloud], the cover in the tolino cloud. */
    private suspend fun applyCover(book: BookEntity, jpeg: File, toCloud: Boolean) {
        val dest = newCoverFile(book.publicationId)
        if (!saveScaled(jpeg.readBytes(), dest, COVER_WIDTH)) error("Could not save the cover")
        replaceOwnCover(book.publicationId, dest)
        if (toCloud) api.uploadCover(book.deliverableId ?: error("The book has no cloud id"), jpeg)
    }

    /** A cover name not used before, so image caches don't keep showing the old cover. */
    private fun newCoverFile(publicationId: String) =
        File(coversDir, safeName(publicationId) + ".c" + System.currentTimeMillis() + ".jpg")

    /** Records [dest] as the book's cover and deletes its earlier cover files. */
    private suspend fun replaceOwnCover(publicationId: String, dest: File) {
        coverFiles(publicationId).filter { it != dest }.forEach { it.delete() }
        db.books().setLocalCover(publicationId, Uri.fromFile(dest).toString())
    }

    /** "Moebius - The Incal (2019).pdf" → "Moebius - The Incal (2019)", with underscores read as spaces. */
    private fun titleFromFileName(name: String): String =
        name.substringBeforeLast('.').replace('_', ' ').replace(Regex("\\s+"), " ").trim()

    /**
     * The metadata that can be edited for [file], or null when it can't be: PDFs, copy-protected books
     * (rewriting one could invalidate its license) and files that aren't readable EPUBs.
     */
    private fun editableMeta(file: File): EpubMeta? =
        if (DrmInspector.inspect(file) == DrmStatus.NONE) EpubMetadata.read(file) else null

    /** The editable metadata of a local book, or null if it has none to edit. */
    suspend fun localMeta(publicationId: String): EpubMeta? = withContext(Dispatchers.IO) {
        db.books().get(publicationId)?.localPath?.let(::File)?.takeIf { it.exists() }?.let(::editableMeta)
    }

    private fun fileNameFor(title: String, extension: String = ".epub"): String =
        title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().take(120).ifBlank { "book" } + extension

    /**
     * Uploads [tmp] (deleted afterwards), keeps it as the new cloud book's file and returns that book.
     * The cloud can take a moment to list a new upload, so the inventory is asked a few times.
     */
    private suspend fun uploadTemp(tmp: File, name: String, isPdf: Boolean, onProgress: (Float) -> Unit): BookEntity {
        try {
            val deliverableId = api.upload(tmp, name, if (isPdf) "application/pdf" else "application/epub+zip", onProgress)
                ?: error("The cloud didn't confirm the upload")
            var book: BookEntity? = null
            for (attempt in 0 until INVENTORY_ATTEMPTS) {
                if (attempt > 0) kotlinx.coroutines.delay(INVENTORY_RETRY_MS)
                refreshInventory()
                book = db.books().all().firstOrNull { it.deliverableId == deliverableId }
                if (book != null) break
            }
            book ?: error("Uploaded, but the book isn't in your cloud library yet. Pull to refresh in a minute.")
            val dest = File(booksDir, safeName(book.publicationId) + if (isPdf) ".pdf" else ".epub")
            tmp.copyTo(dest, overwrite = true)
            db.books().setLocal(book.publicationId, dest.absolutePath, DrmInspector.inspect(dest))
            return book.copy(localPath = dest.absolutePath)
        } finally {
            tmp.delete()
        }
    }

    /**
     * Uploads a local-only book (see [importLocal]) to the tolino cloud. The cloud copy is a different
     * book, so the position, highlights, bookmarks, finished flag and shelf state move over to it and the
     * local copy is removed. [edits] rewrites the metadata of the uploaded copy (null: unchanged). The
     * caller must stop saving reading state under [publicationId] afterwards. Returns the new cloud book's id.
     */
    suspend fun uploadLocal(
        publicationId: String,
        edits: EpubMeta? = null,
        cover: File? = null,
        onProgress: (Float) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        try {
            uploadLocalNow(publicationId, edits, cover, onProgress)
        } finally {
            cover?.delete()
        }
    }

    private suspend fun uploadLocalNow(publicationId: String, edits: EpubMeta?, cover: File?, onProgress: (Float) -> Unit): String {
        require(publicationId.startsWith(LOCAL_PREFIX)) { "Not a local book" }
        val local = db.books().get(publicationId) ?: error("Unknown book")
        val file = local.localPath?.let(::File)?.takeIf { it.exists() } ?: error("The book's file is missing")
        val tmp = File(context.cacheDir, "upload-" + UUID.randomUUID() + ".epub")
        val original = edits?.let { editableMeta(file) }
        val name = if (edits != null && original != null && edits != original) {
            EpubMetadata.write(file, tmp, original, edits)
            fileNameFor(edits.title)
        } else {
            file.copyTo(tmp, overwrite = true)
            local.title + ".epub"
        }
        val uploaded = uploadTemp(tmp, name, isPdf = false, onProgress)
        finishCover(uploaded, cover, isPdf = false)
        val newId = uploaded.publicationId
        db.withTransaction {
            db.positions().move(publicationId, newId)
            db.annotations().move(publicationId, newId)
            db.tags().move(publicationId, newId)
            local.lastOpened?.let { db.books().setLastOpened(newId, it) }
            local.lastReadAt?.let { db.books().setLastReadAt(newId, it) }
            db.books().setShelfState(newId, local.dismissedAt, local.pinnedAt)
            db.books().setHidden(newId, local.hidden)
            db.books().delete(publicationId)
        }
        file.delete()
        deleteOwnCover(publicationId)
        ActivityLog.move(publicationId, newId)
        ActivityLog.log(EventType.UPLOADED, newId, "title" to uploaded.title)
        return newId
    }

    /**
     * Drops cloud books that are no longer in the cloud (deleted here or elsewhere, a returned loan) and
     * aren't on this device either, so they can't be opened any more. Downloaded ones stay readable,
     * marked not in the cloud. An empty inventory removes nothing, in case the cloud answered oddly.
     */
    private suspend fun removeGoneFromCloud(remoteIds: Set<String>) {
        if (remoteIds.isEmpty()) return
        val gone = db.books().all().filter {
            it.publicationId !in remoteIds && it.localPath == null && !it.publicationId.startsWith(LOCAL_PREFIX)
        }
        if (gone.isEmpty()) return
        db.withTransaction { gone.forEach { db.books().delete(it.publicationId) } }
        gone.forEach { deleteOwnCover(it.publicationId) }
    }

    suspend fun deleteFromCloud(publicationId: String) {
        val book = db.books().get(publicationId) ?: return
        try {
            api.deleteContent(book.deliverableId ?: book.publicationId)
        } catch (e: TolinoException) {
            // Already gone from the cloud (an earlier delete went through, or it was deleted elsewhere):
            // nothing left to do there, so finish removing it here.
            if (e.status != STATUS_NOT_IN_BOOKSHELF) throw e
        }
        recentlyDeleted[publicationId] = System.currentTimeMillis()
        deleteDownload(publicationId)
        deleteOwnCover(publicationId)
        db.books().delete(publicationId)
        ActivityLog.log(EventType.DELETED, publicationId, "title" to book.title)
    }

    /**
     * Imports an EPUB opened from another app ("Open with Toleo"). It is read locally only: its
     * publicationId carries the [LOCAL_PREFIX], which the sync engine never sends to the cloud.
     */
    suspend fun importLocal(uri: Uri): BookEntity = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: "book.epub"
        val tmp = File(context.cacheDir, "import-" + UUID.randomUUID())
        resolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it) } } ?: error("Cannot read file")
        val digest = java.security.MessageDigest.getInstance("SHA-1").digest(tmp.readBytes())
        val id = LOCAL_PREFIX + digest.take(10).joinToString("") { "%02x".format(it) }
        val dest = File(booksDir, safeName(id) + ".epub")
        tmp.copyTo(dest, overwrite = true)
        tmp.delete()
        val book = db.books().get(id) ?: BookEntity(
            publicationId = id, deliverableId = null, identifier = null, resellerId = null,
            title = name.substringBeforeLast('.'), subtitle = null, authors = "", publisher = null,
            language = null, issued = null, format = "EPUB", purchased = false, isUpload = false,
            coverUrl = null, inCloud = false, sortIndex = Int.MAX_VALUE,
        )
        val updated = book.copy(localPath = dest.absolutePath, drm = DrmInspector.inspect(dest))
        db.books().upsert(listOf(updated))
        if (updated.localCover == null) takeOwnCover(id)
        ActivityLog.log(EventType.IMPORTED, id, "title" to updated.title)
        updated
    }

    /** The files of local-only books, which exist nowhere but on this phone and so belong in a backup. */
    suspend fun localBooks(): List<Pair<BookEntity, File>> = db.books().all()
        .filter { it.publicationId.startsWith(LOCAL_PREFIX) }
        .mapNotNull { book -> book.localPath?.let(::File)?.takeIf { it.exists() }?.let { book to it } }

    /** Puts a local-only book from a backup back, with its [file] contents. A copy that is still here is kept. */
    suspend fun restoreLocal(book: BookEntity, file: InputStream): Boolean = withContext(Dispatchers.IO) {
        require(book.publicationId.startsWith(LOCAL_PREFIX)) { "Not a local book" }
        if (db.books().get(book.publicationId)?.localPath?.let { File(it).exists() } == true) return@withContext false
        val dest = File(booksDir, safeName(book.publicationId) + ".epub")
        dest.outputStream().use { file.copyTo(it) }
        db.books().upsert(listOf(book.copy(localPath = dest.absolutePath, drm = DrmInspector.inspect(dest), localCover = null)))
        takeOwnCover(book.publicationId)
        true
    }

    /** Drops a local-only book again, e.g. a DRM-protected file that [importLocal] took in but Toleo can't read. */
    suspend fun forgetLocal(publicationId: String) = withContext(Dispatchers.IO) {
        require(publicationId.startsWith(LOCAL_PREFIX)) { "Not a local book" }
        db.books().get(publicationId)?.localPath?.let { File(it).delete() }
        deleteOwnCover(publicationId)
        db.books().delete(publicationId)
    }

    /** Uploads and local books show the cover from their own file: the cloud generates covers for uploads (and sometimes misses), local books have none. */
    private fun usesOwnCover(book: BookEntity) = book.isUpload || book.publicationId.startsWith(LOCAL_PREFIX)

    /**
     * Takes the cover out of the book's downloaded file (an EPUB's cover image, a PDF's first page),
     * scales it down and records it, so the library shows it instead of the cloud's. Records "" when the
     * file has no usable cover, so it isn't checked again. Never throws: a book without its own cover
     * simply keeps the cloud's.
     */
    private suspend fun takeOwnCover(publicationId: String) = withContext(Dispatchers.IO) {
        runCatching {
            val book = db.books().get(publicationId) ?: return@runCatching
            if (!usesOwnCover(book) || book.drm == DrmStatus.ADOBE || book.drm == DrmStatus.LCP) return@runCatching
            val file = book.localPath?.let(::File)?.takeIf { it.exists() } ?: return@runCatching
            val dest = newCoverFile(publicationId)
            val saved = if (book.format == "PDF" || file.extension.equals("pdf", true)) {
                PdfPages.renderFirstPage(file, COVER_WIDTH)?.let { page -> writeJpeg(page, dest).also { page.recycle() } } == true
            } else {
                EpubCover.extract(file)?.let { saveScaled(it, dest, COVER_WIDTH) } == true
            }
            if (saved) replaceOwnCover(publicationId, dest) else db.books().setLocalCover(publicationId, "")
        }
    }

    /** Cover files of a book: `<id>.jpg` from before covers could change, `<id>.c<time>.jpg` since. */
    private fun coverFiles(publicationId: String): List<File> {
        val base = safeName(publicationId)
        return coversDir.listFiles { f -> f.name == "$base.jpg" || (f.name.startsWith("$base.c") && f.name.endsWith(".jpg")) }
            ?.toList().orEmpty()
    }

    private fun deleteOwnCover(publicationId: String) {
        coverFiles(publicationId).forEach { it.delete() }
    }

    /** Decodes [bytes] at about [width] wide and writes them to [dest] as JPEG. False if they aren't a decodable image. */
    private fun saveScaled(bytes: ByteArray, dest: File, width: Int): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= width) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return false
        return try { writeJpeg(decoded, dest) } finally { decoded.recycle() }
    }

    /** Writes [bitmap] to [dest] as JPEG, on white where it is transparent (JPEG has no transparency). */
    private fun writeJpeg(bitmap: Bitmap, dest: File): Boolean {
        val opaque = if (!bitmap.hasAlpha()) bitmap else {
            Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also {
                Canvas(it).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(bitmap, 0f, 0f, null) }
            }
        }
        val tmp = File(dest.path + ".tmp")
        val written = tmp.outputStream().use { opaque.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        if (opaque !== bitmap) opaque.recycle()
        return written && tmp.renameTo(dest)
    }

    suspend fun setFinished(publicationId: String, finished: Boolean) {
        val tags = db.tags()
        val existing = tags.byName(publicationId, TagEntity.FINISHED_NAME)
        when {
            finished && existing == null -> tags.upsert(
                TagEntity(
                    publicationId = publicationId,
                    transientId = UUID.randomUUID().toString(),
                    name = TagEntity.FINISHED_NAME,
                    category = TagEntity.CATEGORY_SYSTEM,
                    dirty = true,
                ),
            )
            finished && existing != null && existing.deleted -> tags.upsert(existing.copy(deleted = false, dirty = existing.serverId == null))
            !finished && existing != null -> tags.upsert(existing.copy(deleted = true, dirty = true))
        }
        if (finished != (existing != null && !existing.deleted)) {
            ActivityLog.log(
                if (finished) EventType.FINISHED else EventType.UNFINISHED, publicationId,
                "title" to db.books().get(publicationId)?.title,
            )
        }
        SyncWorker.syncSoon(context)
    }

    /**
     * Puts every book in [publicationIds] into the collections in [add] and takes them out of those in
     * [remove]. A collection exists as long as a book carries its tag, so adding to a new name creates it
     * and removing the last book deletes it. Books that are already in (or out of) a collection are left alone.
     */
    suspend fun updateCollections(publicationIds: Collection<String>, add: Set<String>, remove: Set<String>) {
        db.withTransaction {
            val tags = db.tags()
            for (id in publicationIds) {
                for (name in add) {
                    val existing = tags.byName(id, name)
                    when {
                        existing == null -> tags.upsert(
                            TagEntity(
                                publicationId = id,
                                transientId = UUID.randomUUID().toString(),
                                name = name,
                                category = TagEntity.CATEGORY_COLLECTION,
                                dirty = true,
                            ),
                        )
                        // Restoring a tag whose removal wasn't pushed yet needs no push; one never pushed does.
                        existing.deleted -> tags.upsert(existing.copy(deleted = false, dirty = existing.serverId == null))
                    }
                }
                for (name in remove) {
                    val existing = tags.byName(id, name)
                    if (existing != null && !existing.deleted) tags.upsert(existing.copy(deleted = true, dirty = true))
                }
            }
        }
        ActivityLog.log(
            EventType.COLLECTIONS_CHANGED, null,
            "books" to publicationIds.size, "added" to add.joinToString(), "removed" to remove.joinToString(),
        )
        SyncWorker.syncSoon(context)
    }

    suspend fun markOpened(publicationId: String) = db.books().setLastOpened(publicationId, System.currentTimeMillis())

    /** A sitting in the book reached five minutes, so it may join "Also reading". */
    suspend fun markRead(publicationId: String) = db.books().setLastReadAt(publicationId, System.currentTimeMillis())

    /** Hides the book from "Also reading" until it is read again for a sitting, and unpins it if it was added by hand. */
    suspend fun dismissFromRecent(publicationId: String) {
        db.books().setShelfState(publicationId, System.currentTimeMillis(), null)
        ActivityLog.log(EventType.SHELF_DISMISSED, publicationId)
    }

    /** Undo for [dismissFromRecent]: puts back the values the book had before. */
    suspend fun restoreShelfState(publicationId: String, dismissedAt: Long?, pinnedAt: Long?) =
        db.books().setShelfState(publicationId, dismissedAt, pinnedAt)

    /** Moves the book out of the Library into the collapsed "Hidden" list, or back. Local only. */
    suspend fun setHidden(publicationId: String, hidden: Boolean) {
        db.books().setHidden(publicationId, hidden)
        ActivityLog.log(if (hidden) EventType.HIDDEN else EventType.UNHIDDEN, publicationId)
    }

    /** Adds the book to "Also reading" by hand. */
    suspend fun pinToRecent(publicationId: String) {
        db.books().setPinnedAt(publicationId, System.currentTimeMillis())
        ActivityLog.log(EventType.SHELF_ADDED, publicationId)
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        db.clearAllTables()
        booksDir.listFiles()?.forEach { it.delete() }
        coversDir.listFiles()?.forEach { it.delete() }
    }

    private fun safeName(id: String) = id.replace(Regex("[^A-Za-z0-9._-]"), "_")

    companion object {
        const val LOCAL_PREFIX = "local-"

        /** Width covers taken from book files are scaled to; enough for the hero cover on a dense screen. */
        private const val COVER_WIDTH = 600

        /** Width of covers sent to the tolino cloud, which shows them on e-readers too. */
        private const val CLOUD_COVER_WIDTH = 1200

        /** How often, and how far apart, the inventory is asked for a book just uploaded. */
        private const val INVENTORY_ATTEMPTS = 4
        private const val INVENTORY_RETRY_MS = 2500L

        /** `deletecontent` answer for a book that isn't (any longer) in the user's cloud. */
        private const val STATUS_NOT_IN_BOOKSHELF = -72

        /** How long a refresh ignores a book after deleting it, while the cloud inventory catches up. */
        private const val DELETE_GRACE_MS = 10 * 60 * 1000L
    }
}
