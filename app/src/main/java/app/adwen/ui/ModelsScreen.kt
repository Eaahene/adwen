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
            Row(Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Adwen", style = MaterialTheme.typography.headlineMedium)
                    Text("Private AI that runs on your phone, offline.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            HeroCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.PhoneAndroid, null, tint = Color.White, modifier = Modifier.size(20.dp))
                    Text(Device.socName(), color = Color.White, style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(start = 8.dp).weight(1f), maxLines = 1)
                }
                Text(Device.clusterSummary(), color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(14.dp))
                Row {
                    StatTile("free RAM of ${mb(vm.totalRam)}", mb(free), Modifier.weight(1f), onHero = true)
                    StatTile("memory speed", profile?.let { "%.1f GB/s".format(it.ramBwGbs) } ?: "–", Modifier.weight(1f), onHero = true)
                    StatTile("storage read", profile?.let { "%.0f MB/s".format(it.seqReadMbs) } ?: "–", Modifier.weight(1f), onHero = true)
                }
                profile?.decodeBwMbs?.let {
                    Text("Calibrated on a real model: ${"%.0f".format(it)} MB/s of weights",
                        color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(top = 10.dp))
                }
                if (profiling != null) {
                    Text(profiling!!, color = Color.White, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp), color = Brand.Gold, trackColor = Color.White.copy(alpha = 0.25f))
                } else TextButton(onClick = { vm.runProfile() }, modifier = Modifier.padding(top = 4.dp)) {
                    Text(if (profile == null) "Measure this device" else "Measure again", color = Brand.GoldLight)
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
                if (c.id == best) Badge("★  Best for this device", OkGreen)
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
