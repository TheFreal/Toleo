package de.freal.toleo.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import de.freal.toleo.library.EpubMeta

/**
 * Title, author, publisher and cover of a book, for an upload or for "Edit details" on one.
 * With [meta] null (a copy-protected book) the details can't be changed and the dialog only confirms.
 * [cover] is the current cover (a URL or file URI), shown next to the button that picks a new one;
 * [allowCover] false leaves the cover out. [onConfirm] gets the details and the picked image, if any.
 */
@Composable
fun BookDetailsDialog(
    heading: String,
    meta: EpubMeta?,
    note: String?,
    confirmLabel: String,
    onConfirm: (EpubMeta?, Uri?) -> Unit,
    onDismiss: () -> Unit,
    cover: String? = null,
    allowCover: Boolean = true,
) {
    var title by remember(meta) { mutableStateOf(meta?.title.orEmpty()) }
    var authors by remember(meta) { mutableStateOf(meta?.authors.orEmpty()) }
    var publisher by remember(meta) { mutableStateOf(meta?.publisher.orEmpty()) }
    var pickedCover by remember { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) pickedCover = uri }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(heading) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (meta != null) {
                    Text(
                        "They are shown in your tolino library on all your devices.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(12.dp))
                    Field("Title", title, { title = it }, KeyboardCapitalization.Sentences)
                    Spacer(Modifier.height(8.dp))
                    Field("Author", authors, { authors = it }, KeyboardCapitalization.Words)
                    Spacer(Modifier.height(8.dp))
                    Field("Publisher", publisher, { publisher = it }, KeyboardCapitalization.Words, last = true)
                }
                if (allowCover) {
                    Spacer(Modifier.height(16.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        CoverPreview(pickedCover?.toString() ?: cover)
                        Column {
                            OutlinedButton(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                                Text(if (pickedCover == null) "Choose cover" else "Choose another")
                            }
                            if (pickedCover != null) {
                                TextButton(onClick = { pickedCover = null }) { Text("Keep the current cover") }
                            } else {
                                Text(
                                    if (cover == null) "Without one, the book's own cover is used." else "Optional",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (note != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(note, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(meta?.let { EpubMeta(title.trim(), authors.trim(), publisher.trim()) }, pickedCover) },
                // An untitled book would be impossible to find in the library.
                enabled = meta == null || title.isNotBlank(),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun CoverPreview(model: String?) {
    Box(
        Modifier
            .width(64.dp)
            .aspectRatio(2f / 3f)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Filled.Image, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (model != null) {
            AsyncImage(model = model, contentDescription = "Cover", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun Field(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    capitalization: KeyboardCapitalization,
    last: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = capitalization, imeAction = if (last) ImeAction.Done else ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
}
