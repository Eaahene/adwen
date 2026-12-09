package app.adwen

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.adwen.ui.AdwenTheme
import app.adwen.ui.ChatScreen
import app.adwen.ui.ModelsScreen
import app.adwen.ui.ServerScreen
import app.adwen.ui.TuneScreen

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { AdwenTheme { App(vm) } }
    }

    override fun onResume() {
        super.onResume()
        vm.refreshLocal()
    }
}

@Composable
fun App(vm: AppViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(if (vm.local.value.isEmpty()) 0 else 1) }
    val snack = remember { SnackbarHostState() }
    val msg by vm.message.collectAsState()
    LaunchedEffect(msg) {
        msg?.let { snack.showSnackbar(it); vm.message.value = null }
    }
    val tabs = listOf(
        Triple("Models", Icons.Filled.Storage, 0),
        Triple("Chat", Icons.AutoMirrored.Filled.Chat, 1),
        Triple("Tune & test", Icons.Filled.Speed, 2),
        Triple("Server", Icons.Filled.Dns, 3),
    )
    Scaffold(
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                tabs.forEach { (label, icon, i) ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i },
                        icon = { Icon(icon, label) }, label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                            indicatorColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary))
                }
            }
        },
    ) { pad ->
        val m = Modifier.padding(pad)
        when (tab) {
            0 -> ModelsScreen(vm, m) { tab = 1 }
            1 -> ChatScreen(vm, m) { tab = 0 }
            2 -> TuneScreen(vm, m)
            else -> ServerScreen(vm, m)
        }
    }
}
