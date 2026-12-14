package app.adwen

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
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
import app.adwen.ui.LabScreen
import app.adwen.ui.LibraryScreen
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Science
import app.adwen.ui.ModelsScreen

class MainActivity : ComponentActivity() {
    // Lives with the process (not this screen), so switching apps doesn't reset anything.
    private val vm: AppViewModel by lazy {
        androidx.lifecycle.ViewModelProvider(application as AdwenApp,
            androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.getInstance(application))[AppViewModel::class.java]
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        setContent { AdwenTheme { App(vm) } }
    }

    override fun onResume() {
        super.onResume()
        vm.refreshLocal()
    }
}

@Composable
fun App(vm: AppViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(if (vm.local.value.isEmpty()) 2 else 0) }
    val snack = remember { SnackbarHostState() }
    val msg by vm.message.collectAsState()
    LaunchedEffect(msg) {
        msg?.let { snack.showSnackbar(it); vm.message.value = null }
    }
    val tabs = listOf(
        Triple("Learn", Icons.Filled.School, 0),
        Triple("Library", Icons.AutoMirrored.Filled.MenuBook, 1),
        Triple("Models", Icons.Filled.Memory, 2),
        Triple("Lab", Icons.Filled.Science, 3),
    )
    Scaffold(
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = { androidx.compose.foundation.layout.Column {
            androidx.compose.material3.HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                tabs.forEach { (label, icon, i) ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i },
                        icon = { Icon(icon, label) }, label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.secondary,
                            selectedTextColor = MaterialTheme.colorScheme.onSurface,
                            indicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant))
                }
            }
        } },
    ) { pad ->
        val m = Modifier.padding(pad)
        when (tab) {
            0 -> ChatScreen(vm, m, goModels = { tab = 2 }, goLibrary = { tab = 1 })
            1 -> LibraryScreen(vm, m) { tab = 0 }
            2 -> ModelsScreen(vm, m) { tab = 0 }
            else -> LabScreen(vm, m)
        }
    }
}
