package de.freal.toleo.pdf

import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import de.freal.toleo.AppContainer
import de.freal.toleo.db.PositionEntity
import de.freal.toleo.stats.Place
import de.freal.toleo.stats.ReadingRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** How pages are laid out: by screen shape, always one, or always two side by side. */
enum class PdfLayout(val label: String) { AUTO("Automatic"), SINGLE("One page"), SPREAD("Two pages"), SCROLL("Continuous scroll") }

data class PdfReaderState(
    val title: String = "",
    val document: PdfDocument? = null,
    /** First page shown when the document opened. */
    val initialPage: Int = 0,
    val error: String? = null,
)

/**
 * Reader for PDFs, mainly comics and graphic novels. The page is kept in the book's position row
 * (progress for the library, the page number in its locator JSON). It isn't sent to the cloud,
 * whose position format for PDFs Toleo doesn't know.
 */
class PdfReaderViewModel(private val container: AppContainer, private val publicationId: String) : ViewModel() {
    private val prefs = container.appContext.getSharedPreferences("pdf_reader", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(PdfReaderState())
    val state: StateFlow<PdfReaderState> = _state

    val layout = MutableStateFlow(runCatching { PdfLayout.valueOf(prefs.getString(PREF_LAYOUT, null) ?: "") }.getOrDefault(PdfLayout.AUTO))
    val rightToLeft = MutableStateFlow(prefs.getBoolean(PREF_RTL, false))
    val chromeVisible = MutableStateFlow(true)

    /** Times the current sitting; five minutes of it put the book on "Also reading". */
    val sitting = de.freal.toleo.reader.ReadingSitting()

    suspend fun markRead() = container.library.markRead(publicationId)

    /** Measures this reading for the activity log and the statistics; set once the book is loaded. */
    val recorder = MutableStateFlow<ReadingRecorder?>(null)

    init {
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val book = container.db.books().get(publicationId) ?: error("This book is no longer in your library")
                    val file = book.localPath?.let(::File)?.takeIf { it.exists() } ?: error("The PDF isn't on this device")
                    val doc = PdfDocument.open(file)
                    recorder.value = ReadingRecorder(publicationId, book.title, book.authors, book.format)
                    val position = container.db.positions().get(publicationId)
                    val saved = position?.locatorJson?.let { runCatching { JSONObject(it).optInt(KEY_PAGE, -1) }.getOrNull() }
                        ?.takeIf { it >= 0 }
                    // A position from another device has only the progress; place it on the matching page.
                    val page = saved ?: position?.progress?.let { (it * (doc.pageCount - 1)).toInt() } ?: 0
                    PdfReaderState(book.title, doc, page.coerceIn(0, (doc.pageCount - 1).coerceAtLeast(0)))
                }
            }
            _state.value = result.getOrElse { PdfReaderState(error = it.message ?: "Could not open the PDF") }
        }
    }

    fun setLayout(value: PdfLayout) {
        layout.value = value
        prefs.edit { putString(PREF_LAYOUT, value.name) }
    }

    /** Zoom of the continuous-scroll view (1 = screen width), kept for all PDFs. */
    val scrollZoom: Float get() = prefs.getFloat(PREF_SCROLL_ZOOM, 1f)

    fun setScrollZoom(value: Float) {
        prefs.edit { putFloat(PREF_SCROLL_ZOOM, value) }
    }

    fun setRightToLeft(value: Boolean) {
        rightToLeft.value = value
        prefs.edit { putBoolean(PREF_RTL, value) }
    }

    /** Saves [page] as the reading position. The app scope, so leaving the reader doesn't drop the last save. */
    fun savePage(page: Int) {
        val count = _state.value.document?.pageCount ?: return
        val progress = if (count <= 1) 1.0 else page.toDouble() / (count - 1)
        recorder.value?.show(Place(resource = 0, progression = progress, chars = 0, total = progress))
        container.appScope.launch {
            val old = container.db.positions().get(publicationId)
            container.db.positions().upsert(
                (old ?: PositionEntity(publicationId)).copy(
                    progress = progress,
                    locatorJson = JSONObject().put(KEY_PAGE, page).toString(),
                    modified = System.currentTimeMillis(),
                    // Nothing to send: the cloud's PDF positions aren't known (see the class comment).
                    dirty = false,
                ),
            )
        }
    }

    override fun onCleared() {
        _state.value.document?.close()
    }

    private companion object {
        const val PREF_LAYOUT = "layout"
        const val PREF_RTL = "rtl"
        const val PREF_SCROLL_ZOOM = "scroll_zoom"
        const val KEY_PAGE = "pdfPage"
    }
}
