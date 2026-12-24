package de.freal.toleo.pdf

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import de.freal.toleo.ToleoApp
import de.freal.toleo.ui.theme.ToleoTheme
import de.freal.toleo.reader.trackSitting
import de.freal.toleo.stats.trackReading
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File

class PdfReaderActivity : ComponentActivity() {
    private val container by lazy { (application as ToleoApp).container }

    private val viewModel: PdfReaderViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                PdfReaderViewModel(container, intent.getStringExtra(EXTRA_BOOK).orEmpty()) as T
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        trackSitting(viewModel.sitting) { viewModel.markRead() }
        lifecycleScope.launch { trackReading(viewModel.recorder.filterNotNull().first()) }
        setContent {
            // Comics read best on black, whatever the system theme.
            ToleoTheme(darkTheme = true) {
                PdfReaderScreen(vm = viewModel, onClose = ::finish, onOpenElsewhere = ::openElsewhere)
            }
        }
        lifecycleScope.launch {
            viewModel.chromeVisible.collect { visible ->
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (visible) controller.show(WindowInsetsCompat.Type.systemBars())
                else controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private fun openElsewhere() {
        lifecycleScope.launch {
            val path = container.db.books().get(intent.getStringExtra(EXTRA_BOOK).orEmpty())?.localPath ?: return@launch
            val uri = FileProvider.getUriForFile(this@PdfReaderActivity, "$packageName.files", File(path))
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(Intent.createChooser(view, "Open PDF with"))
            } catch (_: ActivityNotFoundException) {
            }
        }
    }

    companion object {
        private const val EXTRA_BOOK = "book"

        fun intent(context: Context, publicationId: String): Intent =
            Intent(context, PdfReaderActivity::class.java).putExtra(EXTRA_BOOK, publicationId)
    }
}
