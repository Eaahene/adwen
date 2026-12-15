package app.adwen.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Speed
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.adwen.AppViewModel
import app.adwen.bench.ResultsDir
import app.adwen.engine.Engine
import app.adwen.models.LocalModel
import java.io.File

@Composable
fun TuneScreen(vm: AppViewModel, modifier: Modifier, header: Boolean = true) {
    val local by vm.local.collectAsState()
    val loaded by Engine.loaded.collectAsState()
    val tune by vm.tune.collectAsState()
    val bench by vm.bench.collectAsState()
    val last by vm.lastBench.collectAsState()
    val results by vm.results.collectAsState()
    val crash by vm.lastCrash.collectAsState()
    val ctx = LocalContext.current
    var picked by remember { mutableStateOf<LocalModel?>(null) }
    var menu by remember { mutableStateOf(false) }
    val model = picked ?: local.firstOrNull { it.path == loaded?.path } ?: local.firstOrNull()
    val running = tune.running || bench.running

    fun share(f: File, type: String) {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(type)
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share results"))
    }
    fun open(f: File) {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "text/html").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) { share(f, "text/html") }
    }

    LazyColumn(modifier.padding(horizontal = 16.dp)) {
        item {
            if (header) ScreenHeader("Tune & test", "Find the fastest settings and measure this phone")
            crash?.let { c ->
                InfoCard {
                    Badge("LocAi closed unexpectedly", BadRed)
                    val what = when (c.step) {
                        "threads" -> "while testing ${c.threads} threads on ${c.model}. Tuning will now skip ${c.threads} or more threads for this model. Tap Tune & load again."
                        "batch" -> "while testing batch size ${c.batch} on ${c.model}. That size will be skipped. Tap Tune & load again."
                        "load" -> "while loading ${c.model}. The phone may not have enough free memory: close other apps and try again."
                        null, "" -> "while the engine was running."
                        else -> "while tuning ${c.model}."
                    }
                    Text("It happened $what", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
                    c.details?.let { d ->
                        Text("Please share the details below with the developer so the cause can be fixed.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp))
                        Text(d.lines().take(14).joinToString("\n"), fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                        c.details?.let { d ->
                            Button(onClick = {
                                val text = "LocAi crash report\nDevice: ${app.adwen.device.Device.socName()} · Android ${android.os.Build.VERSION.RELEASE} · ${android.os.Build.MODEL}\n" +
                                    "Model: ${c.model} · step: ${c.step} · threads: ${c.threads}\n\n$d"
                                ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, text), "Share crash details"))
                            }) { Text("Share details") }
                        }
                        TextButton(onClick = { vm.lastCrash.value = null }) { Text("Dismiss") }
                    }
                }
            }
            if (model == null) {
                EmptyState(Icons.Filled.Speed, "No models yet", "Download a model in the Models tab, then come back to tune and benchmark it.")
                return@item
            }
            InfoCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ModelAvatar(model.name)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text("Testing", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(model.name, style = MaterialTheme.typography.titleMedium)
                    }
                    if (local.size > 1) TextButton(onClick = { menu = true }, enabled = !running) { Text("Change") }
                }
                DropdownMenu(menu, { menu = false }) {
                    local.forEach { m -> DropdownMenuItem(text = { Text(m.name) }, onClick = { picked = m; menu = false }) }
                }
            }
            val t = vm.tuned(model)
            InfoCard {
                Text("Auto-tune", style = MaterialTheme.typography.titleMedium)
                Text("Tries different thread counts (all cores vs. fast cores), batch sizes and a battery-saving mode, " +
                    "then keeps the fastest setup that fits in free RAM. Done automatically the first time you load a model.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (t != null) {
                    Row(Modifier.padding(top = 12.dp)) {
                        StatTile("writing (tokens/s)", "%.1f".format(t.tgTps), Modifier.weight(1f))
                        StatTile("reading (tokens/s)", "%.0f".format(t.ppTps), Modifier.weight(1f))
                    }
                    Text(t.config.describe(), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                    Button(enabled = !running, onClick = { vm.startTune(model, quick = true) }) { Text("Quick tune (~1 min)") }
                    OutlinedButton(enabled = !running, onClick = { vm.startTune(model, quick = false) }) { Text("Full tune") }
                }
            }
            if (tune.label.isNotEmpty()) InfoCard {
                Text(tune.label, fontWeight = FontWeight.Medium)
                if (tune.running) LinearProgressIndicator(progress = { tune.progress }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                tune.lines.takeLast(8).forEach { Text("· $it", style = MaterialTheme.typography.bodySmall) }
                if (tune.running) TextButton(onClick = { vm.stopTask() }) { Text("Stop") }
            }
            InfoCard {
                Text("NaCCA benchmark", style = MaterialTheme.typography.titleMedium)
                Text("Asks 16 Senior High School questions (Integrated Science, Core Maths, English, Social Studies) and " +
                    "records reading/writing speed, wait for the first word, RAM, battery and heat. Plug in the charger " +
                    "for a fair battery reading, or leave it unplugged to measure drain.",
                    style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                    Button(enabled = !running, onClick = { vm.runBenchmark(model, null) }) { Text("Run all 16") }
                    OutlinedButton(enabled = !running, onClick = { vm.runBenchmark(model, 4) }) { Text("Quick (4)") }
                }
            }
            if (model.isMoe) InfoCard {
                Text("Expert streaming test", style = MaterialTheme.typography.titleMedium)
                Text("This is a mixture-of-experts model: only some experts are used per word, and the ones not in RAM " +
                    "are read from storage. LocAi predicts which experts come next and reads them early. This test " +
                    "answers 4 questions with prediction on and then off, and shows what it gains on this phone.",
                    style = MaterialTheme.typography.bodySmall)
                Button(enabled = !running, onClick = { vm.runStreamingTest(model) }, modifier = Modifier.padding(top = 8.dp)) {
                    Text("Run streaming test")
                }
            }
            if (bench.label.isNotEmpty()) InfoCard {
                Text(bench.label, fontWeight = FontWeight.Medium)
                if (bench.running) LinearProgressIndicator(progress = { bench.progress }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                bench.lines.takeLast(6).forEach { Text("· $it", style = MaterialTheme.typography.bodySmall) }
                if (bench.running) TextButton(onClick = { vm.stopTask() }) { Text("Stop") }
                last?.takeIf { !bench.running }?.let { s ->
                    Text("Writing speed (median): ${s.decodeMedian?.let { "%.1f t/s".format(it) } ?: "-"}\n" +
                        "Reading speed: ${s.prefillShort?.let { "%.0f t/s".format(it) } ?: "-"}\n" +
                        "First word after: ${s.ttftShort?.let { "%.1f s".format(it) } ?: "-"}\n" +
                        "Peak RAM: ${s.peakRssMb?.let { mb(it) } ?: "-"} · Battery used: ${s.batteryUsedPct ?: "-"}% · " +
                        "Hottest: ${s.tempMaxC?.let { "%.0f °C".format(it) } ?: "-"} · ${s.minutes} min",
                        modifier = Modifier.padding(top = 6.dp))
                }
            }
            SectionTitle("Saved results")
            if (results.isEmpty()) Text("Nothing yet.", style = MaterialTheme.typography.bodySmall)
        }
        items(results.take(20), key = { it.dir.name }) { r: ResultsDir ->
            InfoCard {
                Text(r.dir.name, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (r.file("report.html").exists()) TextButton(onClick = { open(r.file("report.html")) }) { Text("Open report") }
                    TextButton(onClick = { share(r.zip(), "application/zip") }) { Text("Share .zip") }
                }
            }
        }
        item {
            Text("Results use the same files as bench.py, so you can compare them with Termux runs and add them to community-results.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 16.dp))
        }
    }
}
