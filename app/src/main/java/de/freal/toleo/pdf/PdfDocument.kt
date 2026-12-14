package de.freal.toleo.pdf

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import de.freal.toleo.library.PdfPages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/**
 * An open PDF. [PdfRenderer] allows one open page at a time and isn't thread-safe, so every access
 * goes through one lock.
 */
class PdfDocument private constructor(private val fd: ParcelFileDescriptor, private val renderer: PdfRenderer) : Closeable {
    private val lock = Mutex()
    private val sizes = HashMap<Int, PageSize>()
    private var closed = false

    val pageCount: Int = renderer.pageCount

    /** Page size in PDF points; only the aspect ratio matters for layout. */
    suspend fun pageSize(index: Int): PageSize = lock.withLock {
        sizes[index] ?: withContext(Dispatchers.IO) {
            check(!closed) { "Document closed" }
            renderer.openPage(index).use { PageSize(it.width, it.height) }
        }.also { sizes[index] = it }
    }

    /** Renders page [index] [width] pixels wide. The caller owns (and may recycle) the bitmap. */
    suspend fun render(index: Int, width: Int): Bitmap = lock.withLock {
        withContext(Dispatchers.IO) {
            check(!closed) { "Document closed" }
            renderer.openPage(index).use { page ->
                sizes[index] = PageSize(page.width, page.height)
                PdfPages.render(page, width)
            }
        }
    }

    override fun close() {
        // Wait for a render in progress; closing under it would crash the renderer.
        kotlinx.coroutines.runBlocking {
            lock.withLock {
                if (!closed) {
                    closed = true
                    renderer.close()
                    fd.close()
                }
            }
        }
    }

    companion object {
        fun open(file: File): PdfDocument {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            return try {
                PdfDocument(fd, PdfRenderer(fd))
            } catch (e: Exception) {
                fd.close()
                throw e
            }
        }
    }
}

data class PageSize(val width: Int, val height: Int) {
    val aspect: Float get() = width.toFloat() / height.coerceAtLeast(1)
}

/**
 * Which pages are shown together. In [twoPages] mode the first page (the cover) stands alone and
 * the rest pair up, the way printed comics open: 1 | 2-3 | 4-5 …
 */
fun spreads(pageCount: Int, twoPages: Boolean): List<List<Int>> {
    if (pageCount <= 0) return emptyList()
    if (!twoPages) return (0 until pageCount).map { listOf(it) }
    return listOf(listOf(0)) + (1 until pageCount step 2).map { first -> listOfNotNull(first, (first + 1).takeIf { it < pageCount }) }
}

/** Index of the spread in [spreads] that shows [page]. */
fun spreadOf(spreads: List<List<Int>>, page: Int): Int =
    spreads.indexOfFirst { page in it }.coerceAtLeast(0)
