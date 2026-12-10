package app.adwen.ui

import android.Manifest
import android.content.pm.PackageManager
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.adwen.AppViewModel
import app.adwen.engine.Engine

private val SUGGESTIONS = listOf(
    "Explain photosynthesis step by step",
    "Solve 2x + 5 = 17 and show the working",
    "What is the difference between a noun and a pronoun?",
    "Give three causes of the Yaa Asantewaa war",
)

@Composable
fun ChatScreen(vm: AppViewModel, modifier: Modifier, goModels: () -> Unit) {
    val loaded by Engine.loaded.collectAsState()
    val busy by Engine.busy.collectAsState()
    val msgs by vm.messages.collectAsState()
    val generating by vm.generating.collectAsState()
    val tune by vm.tune.collectAsState()
    var input by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    val speakOn by vm.speakOn.collectAsState()
    val speaking by vm.speaker.speaking.collectAsState()
    val listening by vm.listener.listening.collectAsState()
    val micLevel by vm.listener.level.collectAsState()
    val ctx = LocalContext.current
    fun startVoice() {
        vm.speaker.stop()
        val before = input.trim().let { if (it.isEmpty()) "" else "$it " }
        vm.listener.start(onPartial = { input = before + it }, onFinal = { text, err ->
            if (text != null) input = before + text
            if (err != null) vm.message.value = err
        })
    }
    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startVoice() else vm.message.value = "Allow microphone access to speak your question."
    }
    fun mic() {
        if (listening) { vm.listener.stop(); return }
        if (!vm.listener.available()) { vm.message.value = "This phone has no speech recogniser. Install Google or Speech Services by Google."; return }
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startVoice()
        else micPerm.launch(Manifest.permission.RECORD_AUDIO)
    }
    val list = rememberLazyListState()
    LaunchedEffect(msgs.size, msgs.lastOrNull()?.text?.length) {
        if (msgs.isNotEmpty()) list.scrollToItem(msgs.size - 1, Int.MAX_VALUE / 2)
    }
    val ready = loaded != null && busy == null && !tune.running

    Column(modifier.fillMaxSize().imePadding()) {
        // Header
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (loaded != null) ModelAvatar(loaded!!.name, 38) else
                Box(Modifier.size(38.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.AutoAwesome, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(loaded?.name ?: "Chat", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(when {
                        tune.running || busy != null -> WarnAmber
                        loaded != null -> OkGreen
                        else -> MaterialTheme.colorScheme.outline
                    }))
                    Text(when {
                        tune.running -> tune.label
                        busy != null -> busy!!
                        loaded != null -> "Offline · ${loaded!!.config.describe()}"
                        else -> "No model loaded"
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, modifier = Modifier.padding(start = 6.dp))
                }
            }
            IconButton(modifier = Modifier.size(40.dp), onClick = { vm.setSpeak(!speakOn) }) {
                Icon(if (speakOn) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                    if (speakOn) "Stop reading answers aloud" else "Read answers aloud",
                    tint = if (speakOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(modifier = Modifier.size(40.dp), onClick = { showHistory = true }) { Icon(Icons.Filled.History, "Past conversations") }
            if (msgs.isNotEmpty() && !generating) {
                IconButton(modifier = Modifier.size(40.dp), onClick = { vm.newChat() }) { Icon(Icons.Filled.EditNote, "New chat") }
            }
            IconButton(modifier = Modifier.size(40.dp), onClick = { showSettings = true }) { Icon(Icons.Filled.Tune, "Chat settings") }
        }
        if (tune.running) LinearProgressIndicator(Modifier.fillMaxWidth())
        else HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                loaded == null && !tune.running -> EmptyState(
                    Icons.Filled.Inventory2, "No model loaded",
                    "Download a model that fits your phone, then tap Load. Everything runs offline.",
                    Modifier.align(Alignment.Center),
                ) { Button(onClick = goModels) { Text("Go to Models") } }

                msgs.isEmpty() -> Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text("What would you like to learn?", style = MaterialTheme.typography.headlineSmall)
                    Text("Try one of these, or type your own question.", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 16.dp))
                    SUGGESTIONS.forEach { s ->
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surface,
                            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                                .clip(MaterialTheme.shapes.medium)
                                .clickable(enabled = ready) { vm.send(s) },
                        ) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                Text(s, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 10.dp))
                            }
                        }
                    }
                }

                else -> LazyColumn(state = list, modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(msgs) { i, m ->
                        val mine = m.role == "user"
                        Row(Modifier.fillMaxWidth().padding(top = if (i == 0) 12.dp else 0.dp,
                            bottom = if (i == msgs.lastIndex) 12.dp else 0.dp),
                            horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
                            if (mine) {
                                Box(Modifier.widthIn(max = 300.dp)
                                    .clip(RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp))
                                    .background(MaterialTheme.colorScheme.primary)
                                    .padding(horizontal = 14.dp, vertical = 10.dp)) {
                                    SelectionContainer { Text(m.text, color = MaterialTheme.colorScheme.onPrimary,
                                        style = MaterialTheme.typography.bodyLarge) }
                                }
                            } else {
                                Column(Modifier.widthIn(max = 340.dp)
                                    .clip(RoundedCornerShape(20.dp, 20.dp, 20.dp, 6.dp))
                                    .background(MaterialTheme.colorScheme.surface)
                                    .padding(horizontal = 14.dp, vertical = 10.dp)) {
                                    val waiting = m.text.isEmpty() && generating && i == msgs.lastIndex
                                    SelectionContainer {
                                        Text(if (waiting) AnnotatedString("Thinking…") else markdown(m.text),
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = if (waiting) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                                    }
                                    m.stats?.let { s ->
                                        Spacer(Modifier.height(6.dp))
                                        FactRow {
                                            Chip("${"%.1f".format(s.decodeTps)} tok/s")
                                            Chip("${s.genTokens} tokens")
                                            Chip("first word ${"%.1f".format(s.ttftMs / 1000)} s")
                                        }
                                        if (s.droppedMessages > 0) Text("Older messages were dropped to fit memory.",
                                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(top = 4.dp))
                                    }
                                    m.note?.let { Text(it, style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp)) }
                                    if (!waiting && !(generating && i == msgs.lastIndex)) {
                                        TextButton(onClick = { if (speaking) vm.speaker.stop() else vm.speaker.speakAll(m.text) },
                                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)) {
                                            Icon(if (speaking) Icons.Filled.Stop else Icons.AutoMirrored.Filled.VolumeUp, null, modifier = Modifier.size(16.dp))
                                            Text(if (speaking) "  Stop reading" else "  Read aloud", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Input
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.Bottom) {
            TextField(
                input, { input = it }, Modifier.weight(1f),
                placeholder = { Text(when { loaded == null -> "Load a model first"; listening -> "Listening…"; else -> "Ask anything…" }) },
                enabled = loaded != null,
                maxLines = 5,
                shape = RoundedCornerShape(26.dp),
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                    disabledIndicatorColor = Color.Transparent,
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
            )
            Spacer(Modifier.size(6.dp))
            Box(Modifier.size(52.dp).clip(CircleShape)
                .background(if (listening) BadRed.copy(alpha = 0.15f + 0.5f * micLevel) else MaterialTheme.colorScheme.surface)
                .clickable(enabled = loaded != null && !generating) { mic() }, contentAlignment = Alignment.Center) {
                Icon(if (listening) Icons.Filled.MicOff else Icons.Filled.Mic, if (listening) "Stop listening" else "Speak your question",
                    tint = if (listening) BadRed else MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.size(6.dp))
            val canSend = ready && input.isNotBlank()
            val bg = when {
                generating -> BadRed
                canSend -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.surfaceVariant
            }
            Box(Modifier.size(52.dp).clip(CircleShape).background(bg)
                .clickable(enabled = generating || canSend) {
                    if (generating) vm.stopGenerating() else { vm.send(input); input = "" }
                }, contentAlignment = Alignment.Center) {
                Icon(if (generating) Icons.Filled.Stop else Icons.AutoMirrored.Filled.Send,
                    if (generating) "Stop" else "Send",
                    tint = if (generating || canSend) Color.White else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    if (showHistory) HistorySheet(vm, onClose = { showHistory = false })

    if (showSettings) {
        var prompt by remember { mutableStateOf(vm.systemPrompt) }
        var thinking by remember { mutableStateOf(vm.thinking) }
        var maxTok by remember { mutableFloatStateOf(vm.maxTokens.toFloat()) }
        var memory by remember { mutableStateOf(vm.memoryOn) }
        AlertDialog(onDismissRequest = { showSettings = false },
            title = { Text("Chat settings") },
            text = {
                Column {
                    OutlinedTextField(prompt, { prompt = it }, label = { Text("Instructions for the model") }, minLines = 3, maxLines = 6)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Thinking mode", style = MaterialTheme.typography.titleSmall)
                            Text("Slower; only some models (Qwen) support it", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(thinking, { thinking = it })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Remember past chats", style = MaterialTheme.typography.titleSmall)
                            Text("Gives the model a short summary of your earlier questions", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(memory, { memory = it })
                    }
                    Text("Longest answer: ${maxTok.toInt()} tokens", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                    Slider(maxTok, { maxTok = it }, valueRange = 64f..2048f)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.systemPrompt = prompt; vm.thinking = thinking; vm.memoryOn = memory; vm.maxTokens = maxTok.toInt(); showSettings = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSettings = false }) { Text("Cancel") } })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistorySheet(vm: AppViewModel, onClose: () -> Unit) {
    val convs by vm.conversations.collectAsState()
    val current by vm.currentChat.collectAsState()
    var confirmAll by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onClose) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Conversations", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.newChat(); onClose() }) { Text("New chat") }
            }
            Text("Saved only on this phone. With \"Remember past chats\" on, the model sees a short summary of them.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            if (convs.isEmpty()) Text("No saved conversations yet.", style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = 16.dp))
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(convs, key = { it.id }) { c ->
                    Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium)
                        .background(if (c.id == current) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                        .clickable { vm.openChat(c.id); onClose() }
                        .padding(start = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(c.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                            Text(DateUtils.getRelativeTimeSpanString(c.updated).toString() + " · ${c.messages.size / 2} questions" +
                                (if (c.model.isNotBlank()) " · ${c.model}" else ""),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                        IconButton(onClick = { vm.deleteChat(c.id) }) { Icon(Icons.Filled.DeleteOutline, "Delete conversation") }
                    }
                }
            }
            if (convs.isNotEmpty()) OutlinedButton(onClick = { confirmAll = true }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Icon(Icons.Filled.DeleteSweep, null, tint = BadRed, modifier = Modifier.size(18.dp))
                Text("  Delete all conversations and chat cache", color = BadRed)
            }
        }
    }
    if (confirmAll) AlertDialog(onDismissRequest = { confirmAll = false },
        title = { Text("Delete everything?") },
        text = { Text("All saved conversations, the remembered summary and the model's chat cache will be erased. This can't be undone.") },
        confirmButton = { TextButton(onClick = { vm.deleteAllChats(); confirmAll = false; onClose() }) { Text("Delete all", color = BadRed) } },
        dismissButton = { TextButton(onClick = { confirmAll = false }) { Text("Cancel") } })
}

/** Very small markdown: **bold**, `code`, "# heading", and "- " / "* " bullets. */
fun markdown(src: String): AnnotatedString = buildAnnotatedString {
    val lines = src.split('\n')
    lines.forEachIndexed { li, raw ->
        var line = raw
        var heading = false
        val trimmed = line.trimStart()
        if (trimmed.startsWith("#")) { heading = true; line = trimmed.trimStart('#').trimStart() }
        else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) line = "•  " + trimmed.substring(2)
        if (heading) pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
        var i = 0
        while (i < line.length) {
            when {
                line.startsWith("**", i) -> {
                    val end = line.indexOf("**", i + 2)
                    if (end > 0) { withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(line.substring(i + 2, end)) }; i = end + 2 }
                    else { append(line.substring(i)); i = line.length }
                }
                line[i] == '`' -> {
                    val end = line.indexOf('`', i + 1)
                    if (end > 0) { withStyle(SpanStyle(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        background = Color(0x1A808080))) { append(line.substring(i + 1, end)) }; i = end + 1 }
                    else { append(line[i]); i++ }
                }
                else -> { append(line[i]); i++ }
            }
        }
        if (heading) pop()
        if (li < lines.lastIndex) append('\n')
    }
}
