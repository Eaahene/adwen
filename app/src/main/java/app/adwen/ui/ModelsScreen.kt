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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.Color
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
import app.adwen.models.ctxLabel
import app.adwen.models.maxCtxOnDevice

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
    var keepModel by remember { mutableStateOf(vm.keepModel) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.importFile(it) } }

    LazyColumn(modifier.padding(horizontal = 16.dp)) {
        item {
            ScreenHeader("Models", "AI models that run on this phone, offline")
            InfoCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.PhoneAndroid, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    Text("This phone", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 6.dp))
                }
                Text(Device.socName(), style = MaterialTheme.typography.titleLarge, maxLines = 1, modifier = Modifier.padding(top = 2.dp))
                Text(Device.clusterSummary(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                KeyValue("Free memory (RAM)", "${mb(free)} of ${mb(vm.totalRam)}")
                KeyValue("Memory speed", profile?.let { "%.1f GB/s".format(it.ramBwGbs) } ?: "not measured")
                KeyValue("Storage read speed", profile?.let { "%.0f MB/s".format(it.seqReadMbs) } ?: "not measured")
                profile?.decodeBwMbs?.let { KeyValue("Measured on a real model", "%.0f MB/s".format(it)) }
                if (profiling != null) {
                    Text(profiling!!, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp), color = MaterialTheme.colorScheme.secondary)
                } else TextButton(onClick = { vm.runProfile() }, modifier = Modifier.padding(top = 4.dp)) {
                    Text(if (profile == null) "Measure this phone" else "Measure again")
                }
            }
            if (free < 900) Text("Tip: close other apps or restart the phone to free RAM for bigger models.",
                color = WarnAmber, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
            if (tune.running) InfoCard {
                Text(tune.label, style = MaterialTheme.typography.titleSmall)
                LinearProgressIndicator(progress = { tune.progress }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                TextButton(onClick = { vm.stopTask() }) { Text("Stop") }
            }
            SectionTitle("On this device")
            if (local.isEmpty()) InfoCard {
                Text("No models yet", style = MaterialTheme.typography.titleSmall)
                Text("Download one below. The one marked \"Best for this device\" is a good start.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(local, key = { it.path }) { m ->
            val isLoaded = loaded?.path == m.path
            val t = vm.tuned(m)
            InfoCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ModelAvatar(m.name)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(m.name, style = MaterialTheme.typography.titleMedium)
                        Text(m.file.name, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    if (isLoaded) Badge("Loaded", OkGreen)
                }
                FactRow(Modifier.padding(top = 10.dp)) {
                    Chip(mb(m.sizeMb))
                    if (m.isMoe) Chip("MoE")
                    if (t != null) Chip("${"%.1f".format(t.tgTps)} tok/s tuned")
                }
                val trained = (if (isLoaded) loaded?.info?.optInt("n_ctx_train") else null)?.takeIf { it > 0 } ?: m.catalog?.ctxTrain ?: 0
                val using = if (isLoaded) loaded?.config?.nCtx else t?.config?.nCtx
                val fits = maxCtxOnDevice(m.catalog, m.sizeMb, free + (if (isLoaded) m.sizeMb else 0), m.catalog?.kvKbPerToken ?: 64)
                Text("Context window: trained for ${ctxLabel(trained)} tokens" +
                    (using?.let { " · using ${ctxLabel(it)} on this phone" } ?: "") +
                    (if (fits > 0) " · up to ${ctxLabel(fits)} fits in free RAM" else ""),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 6.dp))
                val need = ramNeededMb(m.catalog, m.sizeMb, 512)
                if (!isLoaded && need > free) Text("Needs ~${mb(need)} free RAM, you have ${mb(free)}. It may be very slow.",
                    color = WarnAmber, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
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
                Text(d.modelFile, style = MaterialTheme.typography.titleSmall)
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
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Keep the model ready when I switch apps", style = MaterialTheme.typography.bodyMedium)
                    Text("Shows a notification while a model is loaded. Turn off to free memory for other apps.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = keepModel, onCheckedChange = { keepModel = it; vm.keepModel = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp)) {
                Text("Download on Wi-Fi only", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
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
                if (c.id == best) Badge("Best for this phone", OkGreen)
                else if (c.recommended) Badge("Recommended", MaterialTheme.colorScheme.primary)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = if (c.id == best || c.recommended) 8.dp else 0.dp)) {
                    ModelAvatar(c.name)
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(c.name, style = MaterialTheme.typography.titleMedium)
                        Text(c.notes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                FactRow(Modifier.padding(top = 10.dp)) {
                    Chip(c.params); Chip(c.quant); Chip(mb(c.sizeMb))
                    if (c.ctxTrain > 0) Chip("context ${ctxLabel(c.ctxTrain)}")
                    if (c.moe != null) Chip("MoE")
                }
                if (pred.mode != RunMode.TOO_BIG) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp)) {
                    Icon(Icons.Filled.Speed, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                    Text("On this phone: ${pred.label()}" +
                        (pred.hitRate?.takeIf { pred.mode == RunMode.STREAMING }?.let { " (≈${(it * 100).toInt()}% of experts from RAM)" } ?: ""),
                        style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 6.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Badge(fit.first, fit.second)
                    Spacer(Modifier.weight(1f))
                    Text("Needs ~${mb(need)} · ${c.license}", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!have) Button(onClick = { if (fit.second == BadRed) confirmBig = c else vm.download(c) },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    Icon(Icons.Filled.Download, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Download")
                }
            }
        }
        item {
            SectionTitle("Add your own model")
            InfoCard {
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
                modifier = Modifier.padding(top = 8.dp)) { Text("Download link") }
            }
            Spacer(Modifier.height(24.dp))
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
