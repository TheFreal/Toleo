package de.freal.toleo.ui.account

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import de.freal.toleo.AppContainer
import de.freal.toleo.backup.Backup
import de.freal.toleo.backup.BackupManifest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.time.LocalDate
import java.util.Date

/** A backup picked for restoring, waiting for the user's go-ahead. */
data class PickedBackup(val file: Uri, val manifest: BackupManifest)

class BackupViewModel(private val container: AppContainer) : ViewModel() {
    private val backup = Backup(container)
    val running = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)
    val picked = MutableStateFlow<PickedBackup?>(null)

    fun save(target: Uri) = run("Backup failed") {
        backup.save(target)
        message.value = "Backup saved"
    }

    fun pick(file: Uri) = run("Can't restore") { picked.value = PickedBackup(file, backup.inspect(file)) }

    fun restore(file: Uri) {
        picked.value = null
        run("Restore failed") {
            val r = backup.restore(file)
            message.value = buildString {
                append("Restored ${r.sessions} reading sessions, ${r.highlights} highlights and bookmarks, ${r.localBooks} books.")
                if (r.sessions + r.highlights + r.localBooks == 0) append(" Everything else was already here.")
                if (!r.synced) append(" The cloud couldn't be reached: restore once more when it can, to fill in books that aren't in your library yet.")
            }
        }
    }

    /** In the app's scope, so leaving the screen doesn't stop a backup or restore half way. */
    private fun run(problem: String, block: suspend () -> Unit) {
        if (running.value) return
        running.value = true
        message.value = null
        container.appScope.launch {
            try {
                block()
            } catch (e: Exception) {
                message.value = "$problem: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                running.value = false
            }
        }
    }
}

/** Saves Toleo's data to a file the user picks, and brings it back. */
@Composable
fun BackupSection(container: AppContainer, modifier: Modifier = Modifier) {
    val vm = viewModel { BackupViewModel(container) }
    val running by vm.running.collectAsState()
    val message by vm.message.collectAsState()
    val picked by vm.picked.collectAsState()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { it?.let(vm::save) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::pick) }

    Column(modifier.widthIn(max = 640.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Backup", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (running) CircularProgressIndicator(Modifier.padding(4.dp))
        }
        Text(
            "Saves your reading statistics and activity log, positions, highlights, shelves, settings and books opened " +
                "from files. Your sign-in and downloads of cloud books aren't included.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { save.launch("toleo-backup-${LocalDate.now()}.zip") }, enabled = !running) { Text("Save backup") }
            // Some file providers don't report ZIP files as such, so everything can be picked; [Backup.inspect] checks it.
            OutlinedButton(onClick = { open.launch(arrayOf("*/*")) }, enabled = !running) { Text("Restore") }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }

    picked?.let { p ->
        val m = p.manifest
        AlertDialog(
            onDismissRequest = { vm.picked.value = null },
            title = { Text("Restore this backup?") },
            text = {
                Text(
                    "From ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(m.created))}, with " +
                        "${m.sessions} reading sessions, ${m.highlights} highlights and bookmarks, and ${m.localBooks} books from files.\n\n" +
                        "It is added to what is on this phone, and anything newer here is kept. Reader settings are replaced.",
                )
            },
            confirmButton = { TextButton(onClick = { vm.restore(p.file) }) { Text("Restore") } },
            dismissButton = { TextButton(onClick = { vm.picked.value = null }) { Text("Cancel") } },
        )
    }
}
