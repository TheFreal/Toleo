package de.freal.toleo.ui.kindle

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import de.freal.toleo.AppContainer
import de.freal.toleo.db.BookEntity
import de.freal.toleo.kindle.ImportReport
import de.freal.toleo.kindle.KindleBook
import de.freal.toleo.kindle.KindleImporter
import de.freal.toleo.kindle.Bookcision
import de.freal.toleo.sync.SyncStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A Kindle book, the library book its highlights go into (null: skipped), and the highlights the user unticked. */
data class ImportRow(
    val kindle: KindleBook,
    val target: BookEntity?,
    val excluded: Set<Int> = emptySet(),
) {
    val selected: KindleBook get() = kindle.copy(highlights = kindle.highlights.filterIndexed { i, _ -> i !in excluded })
}

sealed interface ImportPhase {
    data object PickFile : ImportPhase
    data object Review : ImportPhase
    data class Running(val book: String, val done: Int, val total: Int) : ImportPhase
    data class Finished(val reports: List<ImportReport>, val sync: SyncStatus) : ImportPhase
}

private val EXPORT_EXTENSIONS = listOf(".txt", ".xml", ".json")

class KindleImportViewModel(private val container: AppContainer) : ViewModel() {
    val phase = MutableStateFlow<ImportPhase>(ImportPhase.PickFile)
    val rows = MutableStateFlow<List<ImportRow>>(emptyList())
    val candidates = MutableStateFlow<List<BookEntity>>(emptyList())
    val message = MutableStateFlow<String?>(null)

    /** Reads every picked export, merging books that appear in several files. Files that fail are listed, the rest load. */
    fun load(context: Context, uris: List<Uri>) = viewModelScope.launch {
        message.value = null
        runCatching {
            val problems = mutableListOf<String>()
            val parsed = withContext(Dispatchers.IO) {
                uris.flatMap { uri ->
                    val name = displayName(context, uri)
                    runCatching {
                        val text = context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
                            ?: error("can't read the file")
                        Bookcision.parse(name, text).also { if (it.isEmpty()) error("no highlights found") }
                    }.getOrElse {
                        problems += if (it is Bookcision.UnsupportedFormat) it.message.orEmpty() else "${name ?: uri.lastPathSegment}: ${it.message}"
                        emptyList()
                    }
                }
            }
            val books = KindleBook.merge(parsed)
            message.value = problems.takeIf { it.isNotEmpty() }?.joinToString("\n")
            if (books.isEmpty()) return@launch
            val library = container.kindle.candidates()
            candidates.value = library
            rows.value = books.map { ImportRow(it, KindleImporter.bestMatch(it, library)) }
                .sortedWith(compareBy({ it.target == null }, { it.kindle.title.lowercase() }))
            phase.value = ImportPhase.Review
        }.onFailure { message.value = it.message ?: it.javaClass.simpleName }
    }

    /**
     * Reads every export in a folder and its subfolders. The file picker's Downloads view only
     * shows files the media index knows about, and Quick Share leaves some received files out of
     * it; listing the folder through its document tree finds them all.
     */
    fun loadFolder(context: Context, tree: Uri) = viewModelScope.launch {
        val uris = runCatching { withContext(Dispatchers.IO) { exportsIn(context, tree) } }
            .getOrElse { message.value = "Can't read the folder: ${it.message}"; return@launch }
        if (uris.isEmpty()) {
            message.value = "No .txt, .xml or .json files in that folder."
            return@launch
        }
        load(context, uris).join()
    }

    private fun exportsIn(context: Context, tree: Uri): List<Uri> {
        val out = mutableListOf<Uri>()
        fun walk(docId: String, depth: Int) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
            context.contentResolver.query(children, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val name = c.getString(1).orEmpty()
                    when {
                        c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR -> if (depth < 3) walk(id, depth + 1)
                        EXPORT_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) } ->
                            out += DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    }
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), 0)
        return out
    }

    private fun displayName(context: Context, uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    fun setTarget(index: Int, target: BookEntity?) = rows.update { list ->
        list.toMutableList().also { it[index] = it[index].copy(target = target) }
    }

    fun setIncluded(row: Int, highlight: Int, included: Boolean) = rows.update { list ->
        list.toMutableList().also {
            val r = it[row]
            it[row] = r.copy(excluded = if (included) r.excluded - highlight else r.excluded + highlight)
        }
    }

    fun runImport() = viewModelScope.launch {
        val selected = rows.value.filter { it.target != null && it.selected.highlights.isNotEmpty() }
        val reports = mutableListOf<ImportReport>()
        for (row in selected) {
            val target = row.target!!
            phase.value = ImportPhase.Running(row.kindle.title, 0, row.selected.highlights.size)
            reports += runCatching {
                container.kindle.importBook(row.selected, target) { done, total ->
                    phase.value = ImportPhase.Running(row.kindle.title, done, total)
                }
            }.getOrElse {
                ImportReport(row.kindle.title, target.publicationId, 0, 0, emptyList(), row.kindle.looseNotes, it.message ?: "Failed")
            }
        }
        phase.value = ImportPhase.Running("Syncing with tolino", 0, 0)
        val sync = container.sync.sync()
        phase.value = ImportPhase.Finished(reports, sync)
    }

    fun reset() {
        rows.value = emptyList()
        phase.value = ImportPhase.PickFile
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KindleImportScreen(vm: KindleImportViewModel, onBack: () -> Unit) {
    val phase by vm.phase.collectAsState()
    val message by vm.message.collectAsState()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.load(context, uris)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        tree?.let { vm.loadFolder(context, it) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Import Kindle highlights") },
                navigationIcon = {
                    if (phase !is ImportPhase.Running) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().padding(horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (val p = phase) {
                    ImportPhase.PickFile -> {
                        Text(
                            "Pick one or more Bookcision exports of your Kindle Notebook (read.amazon.com/notebook). " +
                                "Each highlight is looked up by its text in the matching tolino book and saved as a tolino highlight, " +
                                "with its Kindle note if it has one. Books in a different edition or translation will match poorly.",
                        )
                        Button(onClick = { picker.launch(arrayOf("text/plain", "application/json", "text/xml", "application/xml", "*/*")) }) { Text("Choose files") }
                        OutlinedButton(onClick = { folderPicker.launch(null) }) { Text("Choose a folder") }
                        Text(
                            "If files you received by Quick Share or Bluetooth don't show up in the file list, choose their folder " +
                                "instead (for Quick Share: Download/Quick Share). Every .txt, .xml and .json file in it is read.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    ImportPhase.Review -> Review(vm)
                    is ImportPhase.Running -> {
                        Text(p.book, style = MaterialTheme.typography.titleMedium)
                        if (p.total > 0) {
                            Text("${p.done} of ${p.total} highlights")
                            LinearProgressIndicator(progress = { p.done.toFloat() / p.total }, modifier = Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        Text(
                            "Keep this screen open. Running the import again later is safe: highlights that are already there are skipped.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is ImportPhase.Finished -> Finished(p, onDone = onBack, onAgain = vm::reset)
                }
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@Composable
private fun Review(vm: KindleImportViewModel) {
    val rows by vm.rows.collectAsState()
    val candidates by vm.candidates.collectAsState()
    var choosing by remember { mutableStateOf<Int?>(null) }
    var reviewing by remember { mutableStateOf<Int?>(null) }
    val selected = rows.filter { it.target != null && it.selected.highlights.isNotEmpty() }
    Text(
        "${rows.size} Kindle books. Tap a book to change where its highlights go, or to skip it.",
        style = MaterialTheme.typography.bodyMedium,
    )
    Button(onClick = vm::runImport, enabled = selected.isNotEmpty()) {
        Text("Import ${selected.sumOf { it.selected.highlights.size }} highlights from ${selected.size} books")
    }
    LazyColumn(Modifier.fillMaxWidth()) {
        itemsIndexed(rows) { i, row ->
            ListItem(
                modifier = Modifier.clickable { choosing = i },
                headlineContent = { Text(row.kindle.title) },
                supportingContent = {
                    Text(
                        listOfNotNull(
                            row.kindle.author,
                            "${row.selected.highlights.size} of ${row.kindle.highlights.size} highlights",
                            row.target?.let { "→ ${it.title}" } ?: "→ not imported",
                        ).joinToString(" · "),
                        color = if (row.target == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
            HorizontalDivider()
        }
    }

    choosing?.let { i ->
        AlertDialog(
            onDismissRequest = { choosing = null },
            title = { Text(rows[i].kindle.title) },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    item {
                        ListItem(
                            modifier = Modifier.clickable { vm.setTarget(i, null); choosing = null },
                            headlineContent = { Text("Don't import this book") },
                        )
                    }
                    items(candidates, key = { it.publicationId }) { b ->
                        ListItem(
                            modifier = Modifier.clickable { vm.setTarget(i, b); choosing = null },
                            headlineContent = { Text(b.title) },
                            supportingContent = { Text(b.authors) },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = null }) { Text("Cancel") } },
            dismissButton = { TextButton(onClick = { reviewing = i; choosing = null }) { Text("Review highlights") } },
        )
    }

    reviewing?.let { i ->
        val row = rows[i]
        AlertDialog(
            onDismissRequest = { reviewing = null },
            title = { Text(row.kindle.title) },
            text = {
                LazyColumn(Modifier.heightIn(max = 480.dp)) {
                    itemsIndexed(row.kindle.highlights) { h, hl ->
                        val included = h !in row.excluded
                        ListItem(
                            modifier = Modifier.clickable { vm.setIncluded(i, h, !included) },
                            leadingContent = { Checkbox(checked = included, onCheckedChange = { vm.setIncluded(i, h, it) }) },
                            headlineContent = { Text(hl.text, maxLines = 4, overflow = TextOverflow.Ellipsis) },
                            supportingContent = {
                                Text(listOfNotNull(hl.locationStart?.let { "Location $it" }, hl.note?.let { "Note: $it" }).joinToString(" · "))
                            },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { reviewing = null }) { Text("Done") } },
        )
    }
}

@Composable
private fun Finished(p: ImportPhase.Finished, onDone: () -> Unit, onAgain: () -> Unit) {
    val imported = p.reports.sumOf { it.imported }
    val missing = p.reports.sumOf { it.notFound.size }
    Text("Imported $imported highlights. $missing couldn't be placed.", style = MaterialTheme.typography.titleMedium)
    Text(
        when (val s = p.sync) {
            is SyncStatus.Done -> "Synced with tolino."
            is SyncStatus.Failed -> "Sync failed: ${s.message}. The highlights are saved here and go out with the next sync."
            else -> "The highlights go out with the next sync."
        },
    )
    androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onDone) { Text("Done") }
        OutlinedButton(onClick = onAgain) { Text("Import more files") }
    }
    LazyColumn(Modifier.fillMaxWidth()) {
        items(p.reports) { r ->
            var open by remember { mutableStateOf(false) }
            ListItem(
                modifier = Modifier.clickable(enabled = r.notFound.isNotEmpty()) { open = !open },
                headlineContent = { Text(r.kindleTitle) },
                supportingContent = {
                    Text(
                        r.error ?: listOfNotNull(
                            "${r.imported} imported",
                            r.alreadyThere.takeIf { it > 0 }?.let { "$it already there" },
                            r.notFound.size.takeIf { it > 0 }?.let { "$it not found" + if (open) "" else " (tap to see)" },
                            r.looseNotes.takeIf { it > 0 }?.let { "$it notes without a highlight skipped" },
                        ).joinToString(" · "),
                        color = if (r.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
            if (open) {
                r.notFound.forEach {
                    Text(
                        "“$it”",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    )
                }
            }
            HorizontalDivider()
        }
    }
}
