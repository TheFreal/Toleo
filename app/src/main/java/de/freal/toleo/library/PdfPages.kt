package de.freal.toleo.library

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File

/** Page images from PDF files, using the platform's [PdfRenderer]. */
object PdfPages {
    /** The first page of [file], [width] pixels wide on white, or null if the file can't be rendered. */
    fun renderFirstPage(file: File, width: Int): Bitmap? = runCatching {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { renderer ->
                if (renderer.pageCount == 0) return@use null
                renderer.openPage(0).use { page -> render(page, width) }
            }
        }
    }.getOrNull()

    /** Renders [page] [width] pixels wide, keeping its aspect ratio. Pages are transparent, so they go on white. */
    fun render(page: PdfRenderer.Page, width: Int): Bitmap {
        val height = (width.toLong() * page.height / page.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return bitmap
    }
}
