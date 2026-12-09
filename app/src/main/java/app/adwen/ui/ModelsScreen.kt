package app.adwen.ui

import android.app.DownloadManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.adwen.AppViewModel
import app.adwen.device.Device
import app.adwen.device.Profiler
import app.adwen.device.RunMode
import app.adwen.engine.Engine
import app.adwen.models.CatalogModel
import app.adwen.models.LocalModel
import app.adwen.models.ramNeededMb

@Composable
fun ModelsScreen(vm: AppViewModel, modifier: Modifier, goChat: () -> Unit) {
    val catalog by vm.catalog.collectAsState()
    val local by vm.local.collectAsState()
    val downloads by vm.downloads.collectAsState()
    val free by vm.freeRam.collectAsState()
    val loaded by Engine.loaded.collectAsState()
    val busy by Engine.busy.collectAsState()
    val tune by vm.tune.collectAsState()
    val importing by vm.importing.collectAsState()
    val profile by vm.profile.collectAsState()
    val profiling by vm.profiling.collectAsState()
    var confirmDelete by remember { mutableStateOf<LocalModel?>(null) }
    var confirmBig by remember { mutableStateOf<CatalogModel?>(null) }
    var url by remember { mutableStateOf("") }
    var wifiOnly by remember { mutableStateOf(vm.wifiOnly) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importFile(it) } }

    LazyColumn(modifier.padding(horizontal = 16.dp)) {
        item {
            Text("Adwen", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 16.dp))
            Text("Run AI models on this device. No internet needed after download.",
                style = MaterialTheme.typography.bodyMedium)
            InfoCard {
                Text("This device", fontWeight = FontWeight.SemiBold)
                Text("RAM: ${mb(free)} free of ${mb(vm.totalRam)}")
                Text("CPU: ${Device.clusterSummary()}")
                Text("Chip: ${Device.socName()}")
                profile?.let { p ->
                    Text("Memory speed: ${"%.1f".format(p.ramBwGbs)} GB/s · Storage: ${"%.0f".format(p.seqReadMbs)} MB/s " +
                        "(random ${"%.0f".format(p.randReadMbs)} MB/s)")
                    p.decodeBwMbs?.let { Text("Calibrated from a real model: ${"%.0f".format(it)} MB/s of weights", style = MaterialTheme.typography.bodySmall) }
                }
                if (profiling != null) {
                    Text(profiling!!, style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                } else TextButton(onClick = { vm.runProfile() }) { Text(if (profile == null) "Measure this device" else "Measure again") }
                if (free < 900) Text("Tip: close other apps or restart the phone to free RAM for bigger models.",
                    color = WarnAmber, style = MaterialTheme.typography.bodySmall)
            }
            if (tune.running) InfoCard {
                Text(tune.label, fontWeight = FontWeight.Medium)
                LinearProgressIndicator(progress = { tune.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                TextButton(onClick = { vm.stopTask() }) { Text("Stop") }
            }
            SectionTitle("On this device")
            if (local.isEmpty()) Text("No models yet. Download one below (Qwen3 0.6B is a good start).")
        }
        items(local, key = { it.path }) { m ->
            val isLoaded = loaded?.path == m.path
            val t = vm.tuned(m)
            InfoCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.name, fontWeight = FontWeight.SemiBold)
                        Text("${mb(m.sizeMb)} · ${m.file.name}", style = MaterialTheme.typography.bodySmall)
                        if (t != null) Text("Tuned: ${"%.1f".format(t.tgTps)} tokens/s · ${t.config.describe()}",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (isLoaded) Badge("Loaded", OkGreen)
                }
                val need = ramNeededMb(m.catalog, m.sizeMb, 512)
                if (!isLoaded && need > free) Text("Needs ~${mb(need)} free RAM, you have ${mb(free)}. It may be very slow.",
                    color = WarnAmber, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                    if (isLoaded) {
                        Button(onClick = goChat) { Text("Chat") }
                        OutlinedButton(onClick = { vm.unload() }) { Text("Unload") }
                    } else {
                        Button(enabled = busy == null && !tune.running, onClick = { vm.load(m) }) {
                            Text(if (t == null) "Tune & load" else "Load")
                        }
                    }
                    TextButton(onClick = { confirmDelete = m }) { Text("Delete") }
                }
            }
        }
        if (downloads.isNotEmpty()) item { SectionTitle("Downloading") }
        items(downloads, key = { it.id }) { d ->
            InfoCard {
                Text(d.modelFile, fontWeight = FontWeight.Medium)
                val p = if (d.totalBytes > 0) d.doneBytes.toFloat() / d.totalBytes else 0f
                LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                val state = when (d.status) {
                    DownloadManager.STATUS_PAUSED -> "Paused: ${app.adwen.models.ModelStore.reasonText(d.reason)}"
                    DownloadManager.STATUS_PENDING -> "Waiting…"
                    else -> "${d.doneBytes / 1_000_000} of ${if (d.totalBytes > 0) d.totalBytes / 1_000_000 else "?"} MB"
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(state, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = { vm.cancelDownload(d.id) }) { Text("Cancel") }
                }
            }
        }
        item {
            SectionTitle("Download models")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Wi-Fi only", Modifier.weight(1f))
                Switch(checked = wifiOnly, onCheckedChange = { wifiOnly = it; vm.wifiOnly = it })
            }
        }
        val preds = catalog.associate { it.id to Profiler.predict(it, profile, free) }
        val best = catalog.filter { (preds[it.id]?.tokS ?: 0.0) >= 4 }.maxByOrNull { it.sizeMb }?.id
        items(catalog, key = { it.id }) { c ->
            val pred = preds.getValue(c.id)
            val have = local.any { it.file.name == c.fileName } || downloads.any { it.modelFile == c.fileName }
            val need = ramNeededMb(c, c.sizeMb, 1024)
            val fit = when {
                pred.mode == RunMode.STREAMING -> "Streams experts from storage" to WarnAmber
                pred.mode == RunMode.TIGHT -> "Tight: close other apps" to WarnAmber
                need <= free -> "Fits in RAM" to OkGreen
                need <= vm.totalRam * 0.6 -> "Close apps first" to WarnAmber
                else -> "Too big for this device" to BadRed
            }
            InfoCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(c.name, fontWeight = FontWeight.SemiBold)
                            if (c.id == best) { Spacer(Modifier.width(6.dp)); Badge("Best for this device", OkGreen) }
                            else if (c.recommended) { Spacer(Modifier.width(6.dp)); Badge("Recommended", MaterialTheme.colorScheme.primary) }
                        }
                        Text("${c.params} · ${c.quant} · ${mb(c.sizeMb)} download · needs ~${mb(need)} free RAM",
                            style = MaterialTheme.typography.bodySmall)
                        if (pred.mode != RunMode.TOO_BIG) Text("Predicted on this device: ${pred.label()}" +
                            (pred.hitRate?.takeIf { pred.mode == RunMode.STREAMING }?.let { " (≈${(it * 100).toInt()}% of experts from RAM)" } ?: ""),
                            style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                    }
                }
                Text(c.notes, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Badge(fit.first, fit.second)
                    Spacer(Modifier.weight(1f))
                    Text("License: ${c.license}", style = MaterialTheme.typography.labelSmall)
                }
                if (!have) Button(onClick = { if (fit.second == BadRed) confirmBig = c else vm.download(c) },
                    modifier = Modifier.padding(top = 6.dp)) { Text("Download") }
            }
        }
        item {
            SectionTitle("Add your own model")
            Text("Any GGUF chat model works. Copy one from a laptop or SD card, or paste a Hugging Face link.",
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                OutlinedButton(enabled = importing == null, onClick = { picker.launch(arrayOf("*/*")) }) {
                    Text(importing ?: "Import .gguf file")
                }
            }
            OutlinedTextField(url, { url = it }, label = { Text("https://huggingface.co/…/model.gguf") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = { vm.downloadUrl(url); url = "" }, enabled = url.isNotBlank(),
                modifier = Modifier.padding(top = 6.dp, bottom = 24.dp)) { Text("Download link") }
        }
    }

    confirmDelete?.let { m ->
        AlertDialog(onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${m.name}?") },
            text = { Text("This frees ${mb(m.sizeMb)}. You can download it again later.") },
            confirmButton = { TextButton(onClick = { vm.delete(m); confirmDelete = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } })
    }
    confirmBig?.let { c ->
        AlertDialog(onDismissRequest = { confirmBig = null },
            title = { Text("${c.name} is probably too big") },
            text = { Text("This device has ${mb(vm.totalRam)} RAM. The model will likely be very slow or crash. Download anyway?") },
            confirmButton = { TextButton(onClick = { vm.download(c); confirmBig = null }) { Text("Download") } },
            dismissButton = { TextButton(onClick = { confirmBig = null }) { Text("Cancel") } })
    }
}
