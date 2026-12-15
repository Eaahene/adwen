package app.adwen.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.adwen.AppViewModel
import app.adwen.engine.Engine
import app.adwen.rag.BookInfo
import app.adwen.rag.EmbedderSpec
import app.adwen.rag.SearchKind
import java.text.DateFormat
import java.util.Date

@Composable
fun LibraryScreen(vm: AppViewModel, modifier: Modifier, goLearn: () -> Unit) {
    val books by vm.books.collectAsState()
    val active by vm.activeBook.collectAsState()
    val task by vm.bookTask.collectAsState()
    val dl by vm.embedderDownload.collectAsState()
    val loaded by Engine.loaded.collectAsState()
    val embedding by vm.embedding.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var embedder by remember { mutableStateOf(vm.embedderId) }
    var confirmDelete by remember { mutableStateOf<BookInfo?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importBook(it) } }
    val spec = EmbedderSpec.byId(embedder)
    val specReady = when {
        spec.keywordsOnly -> true
        spec.usesChatModel -> loaded != null
        else -> vm.rag.isDownloaded(spec)
    }

    LazyColumn(modifier.padding(horizontal = 16.dp)) {
        item {
            ScreenHeader("Library", "Your textbooks. The teacher answers only from them.")
            Spacer(Modifier.height(4.dp))
            InfoCard {
                Text("Add a book", style = MaterialTheme.typography.titleLarge)
                Text("A PDF with real text (not scanned photos), a .txt file, or a ready-made .locai book pack shared from another " +
                    "phone. You can ask questions as soon as it is added; AI search is prepared in the background.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp, bottom = 8.dp))
                Text("How to search the book", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
                EmbedderSpec.ALL.forEach { s ->
                    Row(Modifier.fillMaxWidth().clickable { embedder = s.id; vm.embedderId = s.id }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.Top) {
                        RadioButton(selected = embedder == s.id, onClick = { embedder = s.id; vm.embedderId = s.id })
                        Column(Modifier.padding(top = 10.dp)) {
                            Text(s.name + (if (s.sizeMb > 0) " · ${s.sizeMb} MB" else ""), style = MaterialTheme.typography.bodyMedium)
                            Text(s.notes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                when {
                    !specReady && spec.url != null -> {
                        if (dl != null) {
                            Text("Downloading ${spec.name}… ${(dl!! * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                            LinearProgressIndicator(progress = { dl!! }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                        } else Button(onClick = { vm.downloadEmbedder(spec) }, modifier = Modifier.fillMaxWidth()) {
                            Text("Download ${spec.name} (${spec.sizeMb} MB)")
                        }
                    }
                    !specReady -> Text("Load a chat model first (Models tab) to use it for search.",
                        style = MaterialTheme.typography.bodySmall, color = WarnAmber)
                    task.running -> {
                        Text(task.label, style = MaterialTheme.typography.bodyMedium)
                        LinearProgressIndicator(progress = { task.progress }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            color = MaterialTheme.colorScheme.secondary)
                        TextButton(onClick = { vm.stopBookTask() }) { Text("Stop") }
                    }
                    else -> Button(onClick = { picker.launch(arrayOf("application/pdf", "text/plain", "text/markdown", "application/zip", "application/octet-stream")) },
                        modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Filled.Add, null, modifier = Modifier.size(18.dp)); Text("  Choose a PDF, text file or book pack")
                    }
                }
                if (!task.running && task.label.isNotEmpty()) Text(task.label, style = MaterialTheme.typography.bodySmall,
                    color = if (task.label.startsWith("Could not")) BadRed else OkGreen, modifier = Modifier.padding(top = 8.dp))
            }
            SectionTitle("Books on this phone")
            if (books.isEmpty()) Text("No books yet. Add your Integrated Science, Maths, English or Social Studies textbook above.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp))
        }
        items(books, key = { it.id }) { b ->
            val isActive = active?.id == b.id
            InfoCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Filled.MenuBook, null, tint = MaterialTheme.colorScheme.secondary)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(b.title, style = MaterialTheme.typography.titleLarge, maxLines = 2)
                        Text("${b.pages} pages · ${b.passages} passages · added ${DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(b.created))}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                val eid = b.embedderId ?: ""
                val searchName = when {
                    b.kind == SearchKind.KEYWORDS -> "Keywords"
                    eid.startsWith("self:") -> "Chat model (${eid.removePrefix("self:").substringBefore(".gguf")})"
                    else -> EmbedderSpec.ALL.firstOrNull { it.id == eid }?.name ?: eid
                }
                KeyValue("Search", if (b.kind == SearchKind.EMBEDDING) "$searchName + keywords" else searchName)
                if (b.indexMs > 0 && b.kind == SearchKind.EMBEDDING) KeyValue("Time to prepare AI search", "%.0f s".format(b.indexMs / 1000.0))
                val prog = embedding[b.id]
                if (prog != null) {
                    Text("Preparing AI search: ${prog.first} of ${prog.second} passages. Keyword search works meanwhile; " +
                        "you can use other apps.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                    LinearProgressIndicator(progress = { prog.first.toFloat() / prog.second.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp), color = MaterialTheme.colorScheme.secondary)
                    TextButton(onClick = { vm.stopEmbedding() }) { Text("Pause (continues next time you open LocAi)") }
                } else if (b.pending != null) {
                    Text("AI search was paused at ${b.embedded} of ${b.passages} passages.", style = MaterialTheme.typography.bodySmall,
                        color = WarnAmber, modifier = Modifier.padding(top = 8.dp))
                    TextButton(onClick = { vm.embedBook(b.id, if (b.pending.startsWith("self:")) EmbedderSpec.CHAT_MODEL else EmbedderSpec.byId(b.pending)) }) {
                        Text("Continue")
                    }
                } else if (b.kind == SearchKind.KEYWORDS && !spec.keywordsOnly && specReady) {
                    TextButton(onClick = { vm.embedBook(b.id, spec) }) { Text("Add AI search with ${spec.name}") }
                }
                if (b.kind == SearchKind.EMBEDDING && vm.rag.specFor(b) == null) Text(
                    "The search model used for this book is not available now, so keyword search will be used.",
                    style = MaterialTheme.typography.bodySmall, color = WarnAmber, modifier = Modifier.padding(top = 6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (isActive) { Badge("Studying this", OkGreen); Spacer(Modifier.weight(1f)); Button(onClick = goLearn) { Text("Ask") } }
                    else Button(onClick = { vm.selectBook(b); goLearn() }) { Text("Study this book") }
                    if (!isActive) Spacer(Modifier.weight(1f))
                    TextButton(enabled = prog == null, onClick = {
                        val f = vm.exportBook(b)
                        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
                        ctx.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND)
                            .setType("application/octet-stream").putExtra(android.content.Intent.EXTRA_STREAM, uri)
                            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share book pack"))
                    }) { Text("Share") }
                    TextButton(onClick = { confirmDelete = b }) { Text("Delete") }
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }

    confirmDelete?.let { b ->
        AlertDialog(onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${b.title}?") },
            text = { Text("The book's text and search index are removed from this phone. Your original file is not touched.") },
            confirmButton = { TextButton(onClick = { vm.deleteBook(b); confirmDelete = null }) { Text("Delete", color = BadRed) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
}
