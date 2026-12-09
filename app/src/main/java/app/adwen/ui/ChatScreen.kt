package app.adwen.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.adwen.AppViewModel
import app.adwen.engine.Engine

@Composable
fun ChatScreen(vm: AppViewModel, modifier: Modifier, goModels: () -> Unit) {
    val loaded by Engine.loaded.collectAsState()
    val busy by Engine.busy.collectAsState()
    val msgs by vm.messages.collectAsState()
    val generating by vm.generating.collectAsState()
    val tune by vm.tune.collectAsState()
    var input by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    LaunchedEffect(msgs.size, msgs.lastOrNull()?.text?.length) {
        if (msgs.isNotEmpty()) list.scrollToItem(msgs.size - 1, Int.MAX_VALUE / 2)
    }

    Column(modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(loaded?.name ?: "No model loaded", fontWeight = FontWeight.SemiBold)
                Text(when {
                    tune.running -> tune.label
                    loaded != null -> "Offline · ${loaded!!.config.describe()}"
                    else -> "Load a model from the Models tab"
                }, style = MaterialTheme.typography.bodySmall, maxLines = 1)
            }
            IconButton(onClick = { vm.newChat() }) { Icon(Icons.Filled.Add, "New chat") }
            IconButton(onClick = { showSettings = true }) { Icon(Icons.Filled.Settings, "Settings") }
        }
        HorizontalDivider()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (loaded == null && !tune.running) {
                Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Pick a model to start chatting.")
                    Button(onClick = goModels, modifier = Modifier.padding(top = 12.dp)) { Text("Go to Models") }
                }
            } else if (msgs.isEmpty()) {
                Text("Ask a question, e.g. \"Explain photosynthesis step by step\".",
                    Modifier.align(Alignment.Center).padding(24.dp), style = MaterialTheme.typography.bodyMedium)
            }
            LazyColumn(state = list, modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(msgs) { i, m ->
                    val mine = m.role == "user"
                    Row(Modifier.fillMaxWidth().padding(top = if (i == 0) 8.dp else 0.dp),
                        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
                        Column(Modifier.widthIn(max = 320.dp)
                            .background(if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                                RoundedCornerShape(14.dp))
                            .padding(10.dp)) {
                            SelectionContainer {
                                Text(m.text.ifEmpty { if (generating && i == msgs.lastIndex) "…" else "" })
                            }
                            m.stats?.let { s ->
                                Text("${"%.1f".format(s.decodeTps)} tokens/s · ${s.genTokens} tokens · first word ${"%.1f".format(s.ttftMs / 1000)} s" +
                                    (if (s.droppedMessages > 0) " · older messages dropped" else ""),
                                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp))
                            }
                            m.note?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(input, { input = it }, Modifier.weight(1f), placeholder = { Text("Ask anything…") }, maxLines = 5)
            if (generating) {
                IconButton(onClick = { vm.stopGenerating() }) { Icon(Icons.Filled.Stop, "Stop") }
            } else {
                IconButton(enabled = loaded != null && input.isNotBlank() && busy == null,
                    onClick = { vm.send(input); input = "" }) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
            }
        }
    }

    if (showSettings) {
        var prompt by remember { mutableStateOf(vm.systemPrompt) }
        var thinking by remember { mutableStateOf(vm.thinking) }
        var maxTok by remember { mutableFloatStateOf(vm.maxTokens.toFloat()) }
        AlertDialog(onDismissRequest = { showSettings = false },
            title = { Text("Chat settings") },
            text = {
                Column {
                    OutlinedTextField(prompt, { prompt = it }, label = { Text("Instructions for the model") }, minLines = 3, maxLines = 6)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Thinking mode")
                            Text("Slower; only some models (Qwen) support it", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(thinking, { thinking = it })
                    }
                    Text("Longest answer: ${maxTok.toInt()} tokens", Modifier.padding(top = 8.dp))
                    Slider(maxTok, { maxTok = it }, valueRange = 64f..2048f, steps = 0)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.systemPrompt = prompt; vm.thinking = thinking; vm.maxTokens = maxTok.toInt(); showSettings = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSettings = false }) { Text("Cancel") } })
    }
}
