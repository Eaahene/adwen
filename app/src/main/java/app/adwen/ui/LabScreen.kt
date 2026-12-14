package app.adwen.ui

import android.content.Intent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.adwen.AppViewModel
import app.adwen.bench.ResultsDir
import app.adwen.engine.Engine
import app.adwen.rag.EmbedderSpec
import app.adwen.rag.RagSummary
import java.io.File

/** Tools for testing: speed tuning and benchmark, the teacher (RAG) test, and the local server. */
@Composable
fun LabScreen(vm: AppViewModel, modifier: Modifier) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column(modifier.fillMaxSize()) {
        ScreenHeader("Lab", "Measure, compare and share")
        TextTabs(listOf("Speed", "Teacher test", "Server"), tab, { tab = it })
        when (tab) {
            0 -> TuneScreen(vm, Modifier.weight(1f), header = false)
            1 -> RagTestScreen(vm, Modifier.weight(1f))
            else -> ServerScreen(vm, Modifier.weight(1f), header = false)
        }
    }
}

private fun pct(v: Double?) = v?.let { "${(it * 100).toInt()}%" } ?: "–"

@Composable
fun RagTestScreen(vm: AppViewModel, modifier: Modifier) {
    val loaded by Engine.loaded.collectAsState()
    val st by vm.ragTest.collectAsState()
    val rows by vm.ragRows.collectAsState()
    val runs by vm.ragRuns.collectAsState()
    val tune by vm.tune.collectAsState()
    val bench by vm.bench.collectAsState()
    val ctx = LocalContext.current
    var embedder by remember { mutableStateOf(EmbedderSpec.byId(vm.embedderId)) }
    var menu by remember { mutableStateOf(false) }
    val busy = st.running || tune.running || bench.running
    val specReady = embedder.keywordsOnly || embedder.usesChatModel || vm.rag.isDownloaded(embedder)

    LazyColumn(modifier.padding(horizontal = 16.dp)) {
        item {
            Spacer(Modifier.height(8.dp))
            InfoCard {
                Text("Teacher test", style = MaterialTheme.typography.titleLarge)
                Text("Uses a built-in 8-page Integrated Science text. The loaded model answers 12 questions the text covers and " +
                    "3 it does not. Run it once per model (and per search method) to compare them on this phone.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp))
                Spacer(Modifier.height(10.dp))
                KeyValue("Chat model", loaded?.name ?: "none loaded")
                KeyValue("Context used", loaded?.config?.nCtx?.let { "$it tokens" } ?: "–")
                Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    Text("Search", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f).padding(top = 12.dp))
                    Column {
                        TextButton(onClick = { menu = true }, enabled = !busy) { Text(embedder.name) }
                        DropdownMenu(menu, { menu = false }) {
                            EmbedderSpec.ALL.forEach { s -> DropdownMenuItem(text = { Text(s.name) }, onClick = { embedder = s; menu = false }) }
                        }
                    }
                }
                if (!specReady) Text("Download ${embedder.name} in the Library tab first.", color = WarnAmber,
                    style = MaterialTheme.typography.bodySmall)
                if (st.running) {
                    Text(st.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
                    LinearProgressIndicator(progress = { st.progress }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        color = MaterialTheme.colorScheme.secondary)
                    TextButton(onClick = { vm.stopTask() }) { Text("Stop") }
                } else {
                    Button(enabled = loaded != null && specReady && !busy, onClick = { vm.runRagTest(embedder) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("Run teacher test (15 questions)") }
                    if (st.label.isNotEmpty()) Text(st.label, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                }
            }
            if (rows.isNotEmpty()) SectionTitle("This run")
        }
        items(rows, key = { it.q.id }) { r ->
            InfoCard {
                Text(r.q.q, style = MaterialTheme.typography.titleSmall)
                FactRow(Modifier.padding(top = 6.dp)) {
                    if (r.q.outOfBook) Badge(if (r.refused) "Said the book doesn't cover it" else "Answered anyway", if (r.refused) OkGreen else BadRed)
                    else {
                        Badge(if (r.hit == true) "Found p. ${r.q.page}" else "Missed p. ${r.q.page}", if (r.hit == true) OkGreen else BadRed)
                        Chip("sticks to book ${pct(r.grounded)}")
                    }
                }
                FactRow(Modifier.padding(top = 6.dp)) {
                    Chip("search ${r.retrievalMs} ms"); Chip("first word ${"%.1f".format(r.ttftS)} s"); Chip("${"%.1f".format(r.decodeTps)} tok/s")
                }
                MarginNote(Modifier.padding(top = 8.dp)) {
                    Text(r.answer.take(500) + if (r.answer.length > 500) "…" else "", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            SectionTitle("Compare runs")
            if (runs.isEmpty()) Text("No runs yet.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else CompareTable(runs)
            Text("Found page: the right page was among the passages given to the model. Key points: expected words that appear " +
                "in the answer. Sticks to book: share of answer sentences supported by the passages. Says \"not in book\": " +
                "correctly refuses the 3 questions the text doesn't cover.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp))
            runs.firstOrNull()?.let { latest ->
                OutlinedButton(onClick = {
                    val r = ResultsDir(File(latest.dir))
                    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", r.zip())
                    ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip")
                        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share results"))
                }, modifier = Modifier.padding(bottom = 24.dp)) { Text("Share latest run (.zip with answers)") }
            }
        }
    }
}

@Composable
private fun CompareTable(runs: List<RagSummary>) {
    val cols: List<Pair<String, (RagSummary) -> String>> = listOf(
        Pair("Model") { r: RagSummary -> r.model },
        Pair("Search") { r: RagSummary -> r.embedder.substringBefore(" (") },
        Pair("Found page") { r: RagSummary -> pct(r.hitRate) },
        Pair("Key points") { r: RagSummary -> pct(r.keywordRecall) },
        Pair("Sticks to book") { r: RagSummary -> pct(r.grounded) },
        Pair("Cites page") { r: RagSummary -> pct(r.citeRate) },
        Pair("Says \"not in book\"") { r: RagSummary -> pct(r.refusalOk) },
        Pair("First word") { r: RagSummary -> "%.1f s".format(r.ttftS) },
        Pair("Speed") { r: RagSummary -> "%.1f t/s".format(r.decodeTps) },
        Pair("Search time") { r: RagSummary -> "%.0f ms".format(r.retrievalMs) },
    )
    InfoCard {
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            cols.forEachIndexed { ci, (name, f) ->
                Column(Modifier.width(if (ci == 0) 150.dp else 96.dp)) {
                    Text(name, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.padding(bottom = 6.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    runs.take(12).forEach { r ->
                        Text(f(r), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                            modifier = Modifier.padding(vertical = 8.dp, horizontal = 2.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
}
