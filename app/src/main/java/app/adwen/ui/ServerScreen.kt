package app.adwen.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.adwen.AppViewModel
import app.adwen.engine.Engine
import app.adwen.server.ServerService

@Composable
fun ServerScreen(vm: AppViewModel, modifier: Modifier, header: Boolean = true) {
    val ctx = LocalContext.current
    val st by ServerService.state.collectAsState()
    val loaded by Engine.loaded.collectAsState()
    var port by remember { mutableStateOf(vm.settings.getInt("port", 8080).toString()) }
    var lan by remember { mutableStateOf(vm.settings.getBoolean("lan", false)) }
    var key by remember { mutableStateOf(vm.settings.getString("api_key", "") ?: "") }
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun copy(text: String) {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("url", text))
        vm.message.value = "Copied"
    }

    Column(modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
        if (header) ScreenHeader("Server", "Share the loaded model with other apps")
        Text("Lets other apps use the loaded model through an OpenAI-compatible API (the same one llama-server and " +
            "Magnitude offer). Works with any OpenAI client: set the base URL below and any API key.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
        InfoCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Badge(if (st.running) "●  Running" else "Stopped", if (st.running) OkGreen else MaterialTheme.colorScheme.outline)
                    Spacer(Modifier.height(6.dp))
                    Text("Model: ${loaded?.name ?: "none loaded"}", style = MaterialTheme.typography.bodySmall)
                }
                if (st.running) OutlinedButton(onClick = { ServerService.stop(ctx) }) { Text("Stop") }
                else Button(onClick = {
                    if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                    val p = port.toIntOrNull()?.coerceIn(1024, 65535) ?: 8080
                    vm.settings.edit().putInt("port", p).putBoolean("lan", lan).putString("api_key", key).apply()
                    ServerService.start(ctx, p, lan, key.ifBlank { null })
                }) { Text("Start") }
            }
            st.error?.let { Text(it, color = BadRed) }
            st.urls.forEach { u ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(u, Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                    TextButton(onClick = { copy(u) }) { Text("Copy") }
                }
            }
        }
        InfoCard {
            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, enabled = !st.running,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Share on Wi-Fi")
                    Text("Other phones and laptops on the same Wi-Fi or hotspot can use this model, e.g. one tablet serving a class.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(lan, { lan = it }, enabled = !st.running)
            }
            OutlinedTextField(key, { key = it }, label = { Text("API key (optional, recommended on Wi-Fi)") },
                enabled = !st.running, singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        }
        SectionTitle("Try it")
        val base = st.urls.firstOrNull() ?: "http://127.0.0.1:${port}/v1"
        val curl = "curl $base/chat/completions \\\n  -H 'Content-Type: application/json' \\\n" +
            (if (key.isNotBlank()) "  -H 'Authorization: Bearer $key' \\\n" else "") +
            "  -d '{\"messages\":[{\"role\":\"user\",\"content\":\"What is osmosis?\"}]}'"
        Surface(color = Brand.Night, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
            Text(curl, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                color = Brand.GreenLight, modifier = Modifier.padding(14.dp))
        }
        TextButton(onClick = { copy(curl) }) { Text("Copy command") }
        if (st.log.isNotEmpty()) {
            SectionTitle("Log")
            st.log.takeLast(15).forEach { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
        Text("", Modifier.padding(bottom = 24.dp))
    }
}
