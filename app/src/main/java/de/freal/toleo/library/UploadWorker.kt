package de.freal.toleo.library

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import de.freal.toleo.MainActivity
import de.freal.toleo.ToleoApp
import de.freal.toleo.tolino.NeedsLoginException
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.UUID

/**
 * Uploads a book to the tolino cloud in the background, as a foreground service with a progress
 * notification, so it carries on when the app is left or closed. The library and the reader follow
 * it through WorkManager ([UploadWorker.TAG] and the progress keys below).
 */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val notificationId = id.hashCode()
    private val title = inputData.getString(KEY_DISPLAY) ?: "Book"

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(progressNotification(null))

    override suspend fun doWork(): Result {
        val container = (applicationContext as ToleoApp).container
        ensureChannel(applicationContext)
        // Can be refused (e.g. a background start on Android 12+); the upload still runs, just without the notification.
        runCatching { setForeground(getForegroundInfo()) }
        val edits = inputData.getString(KEY_TITLE)?.let {
            EpubMeta(it, inputData.getString(KEY_AUTHORS).orEmpty(), inputData.getString(KEY_PUBLISHER).orEmpty())
        }
        val cover = inputData.getString(KEY_COVER)?.let(::File)?.takeIf { it.exists() }
        var lastPercent = -1
        val onProgress: (Float) -> Unit = { p ->
            val percent = (p * 100).toInt()
            if (percent != lastPercent) {
                lastPercent = percent
                // Once the file is sent, the cloud still has to take it in before it shows in the library.
                val shown = if (percent >= 100) PROCESSING else p
                setProgressAsync(progressData(shown))
                runCatching { setForegroundAsync(foregroundInfo(progressNotification(shown))) }
            }
        }
        setProgress(progressData(0f))
        return try {
            var warning: String? = null
            val newId = when (val localId = inputData.getString(KEY_LOCAL_ID)) {
                null -> container.library.uploadFile(
                    file = File(inputData.getString(KEY_FILE) ?: error("No file")),
                    name = inputData.getString(KEY_NAME) ?: "book",
                    isPdf = inputData.getBoolean(KEY_PDF, false),
                    edits = edits,
                    cover = cover,
                    onProgress = onProgress,
                ).also { warning = it.warning }.book.publicationId
                else -> container.library.uploadLocal(localId, edits, cover, onProgress)
            }
            notifyDone(edits?.title ?: title, null, warning)
            Result.success(workDataOf(KEY_NEW_ID to newId, KEY_DISPLAY to (edits?.title ?: title), KEY_WARNING to warning))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = if (e is NeedsLoginException) "Not connected to the cloud" else e.message ?: e.javaClass.simpleName
            inputData.getString(KEY_FILE)?.let { File(it).delete() }
            cover?.delete()
            notifyDone(title, message)
            Result.failure(workDataOf(KEY_ERROR to message, KEY_DISPLAY to title))
        }
    }

    private fun progressData(progress: Float) = workDataOf(KEY_PROGRESS to progress, KEY_DISPLAY to title)

    private fun foregroundInfo(notification: android.app.Notification) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }

    /** [progress] null: about to start; [PROCESSING]: sent, the cloud is taking it in; else the share sent. */
    private fun progressNotification(progress: Float?) =
        NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Uploading “$title”")
            .setContentText(
                when {
                    progress == null -> "Starting…"
                    progress == PROCESSING -> "Adding to your tolino library…"
                    else -> "${(progress * 100).toInt()} %"
                },
            )
            .setProgress(100, ((progress ?: 0f).coerceAtLeast(0f) * 100).toInt(), progress == null || progress == PROCESSING)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openApp(applicationContext))
            .build()

    /** Posts the outcome as its own notification; the progress one goes away with the foreground service. */
    private fun notifyDone(name: String, error: String?, warning: String? = null) {
        val detail = error ?: warning
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(if (error == null) android.R.drawable.stat_sys_upload_done else android.R.drawable.stat_notify_error)
            .setContentTitle(if (error == null) "Uploaded “$name”" else "Upload of “$name” failed")
            .setContentText(detail ?: "It's in your tolino library now.")
            .setStyle(detail?.let { NotificationCompat.BigTextStyle().bigText(it) })
            .setAutoCancel(true)
            .setContentIntent(openApp(applicationContext))
            .build()
        runCatching { NotificationManagerCompat.from(applicationContext).notify(notificationId + 1, notification) }
    }

    companion object {
        const val TAG = "toleo-upload"
        private const val CHANNEL = "uploads"

        /** Progress value while the cloud processes a file that has been sent. */
        const val PROCESSING = -1f

        const val KEY_PROGRESS = "progress"
        const val KEY_DISPLAY = "display"
        const val KEY_NEW_ID = "newId"
        const val KEY_ERROR = "error"
        const val KEY_WARNING = "warning"
        private const val KEY_FILE = "file"
        private const val KEY_NAME = "name"
        private const val KEY_PDF = "pdf"
        private const val KEY_LOCAL_ID = "localId"
        private const val KEY_TITLE = "title"
        private const val KEY_AUTHORS = "authors"
        private const val KEY_PUBLISHER = "publisher"
        private const val KEY_COVER = "cover"

        /** Uploads a file staged with [LibraryRepository.stageUpload]; the worker deletes it and [cover] when done. */
        fun enqueueFile(context: Context, draft: UploadDraft, edits: EpubMeta?, cover: File?): UUID =
            enqueue(
                context,
                workDataOf(
                    KEY_FILE to draft.file.absolutePath,
                    KEY_NAME to draft.name,
                    KEY_PDF to draft.isPdf,
                    KEY_DISPLAY to (edits?.title ?: draft.meta?.title ?: draft.name),
                ),
                edits,
                cover,
            )

        /** Uploads a local-only book (see [LibraryRepository.uploadLocal]) and moves its reading state to the cloud copy. */
        fun enqueueLocal(context: Context, publicationId: String, displayTitle: String, edits: EpubMeta?, cover: File?): UUID =
            enqueue(context, workDataOf(KEY_LOCAL_ID to publicationId, KEY_DISPLAY to (edits?.title ?: displayTitle)), edits, cover)

        private fun enqueue(context: Context, base: Data, edits: EpubMeta?, cover: File?): UUID {
            val data = Data.Builder().putAll(base).apply {
                if (edits != null) {
                    putString(KEY_TITLE, edits.title)
                    putString(KEY_AUTHORS, edits.authors)
                    putString(KEY_PUBLISHER, edits.publisher)
                }
                cover?.let { putString(KEY_COVER, it.absolutePath) }
            }.build()
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(data)
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueue(request)
            return request.id
        }

        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Uploads", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Progress of books being uploaded to your tolino cloud"
                    },
                )
            }
        }

        private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
