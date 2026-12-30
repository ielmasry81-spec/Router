package home.router

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val store by lazy { Store(this) }
    private var router by mutableStateOf<Router?>(null)
    private var devices by mutableStateOf(listOf<Device>())
    private var status by mutableStateOf("")

    private fun gateway(): String? {
        val cm = getSystemService(ConnectivityManager::class.java)
        val wifi = cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: return null
        return cm.getLinkProperties(wifi)?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway?.address?.size == 4 }?.gateway?.hostAddress
    }

    private fun connect() {
        val host = store.prefs.getString("host", "")!!.ifBlank { gateway() ?: "" }
        val u = store.load("user") ?: return
        val p = store.load("pass") ?: return
        runCatching { Router(host, u, p) }
            .onSuccess { router = it; status = "Connecting to $host" }
            .onFailure { status = "No router address. Join home Wi-Fi or enter it below." }
    }

    private suspend fun refresh(r: Router) {
        try {
            val list = withContext(Dispatchers.IO) { r.devices() }
            val now = System.currentTimeMillis()
            store.prefs.edit().apply {
                list.forEach {
                    if (!store.prefs.contains("first_${it.mac}")) putLong("first_${it.mac}", now)
                    if (it.online) putLong("last_${it.mac}", now)
                }
            }.apply()
            devices = list.sortedByDescending { it.online }
            status = r.info
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { status = "${e.message}. Any list shown is old." }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        connect()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) { router?.let { refresh(it) }; delay(15_000) }
            }
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                        Text(status)
                        if (router == null) Setup() else Devices()
                    }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Free the router's session for the web page.
        router?.let { CoroutineScope(Dispatchers.IO).launch { it.logout() } }
    }

    @Composable private fun Setup() {
        var u by remember { mutableStateOf("") }
        var p by remember { mutableStateOf("") }
        var h by remember { mutableStateOf("") }
        OutlinedTextField(u, { u = it }, label = { Text("Router username") })
        OutlinedTextField(p, { p = it }, label = { Text("Router password") },
            visualTransformation = PasswordVisualTransformation())
        OutlinedTextField(h, { h = it }, label = { Text("Router IP (blank = auto)") })
        Button({
            store.save("user", u); store.save("pass", p)
            store.prefs.edit().putString("host", h.trim()).apply()
            connect()
            router?.let { lifecycleScope.launch { refresh(it) } }
        }) { Text("Connect") }
    }

    @Composable private fun ColumnScope.Devices() {
        var editing by remember { mutableStateOf<Device?>(null) }
        var name by remember { mutableStateOf("") }
        var version by remember { mutableIntStateOf(0) }
        Row {
            TextButton({ router?.let { lifecycleScope.launch { refresh(it) } } }) { Text("Refresh") }
            TextButton({
                val old = router
                lifecycleScope.launch(Dispatchers.IO) { old?.logout() }
                router = null; devices = emptyList()
            }) { Text("Change login") }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(devices, key = { it.mac }) { d ->
                val custom = version.let { store.prefs.getString("name_${d.mac}", null) }
                val private = d.mac.substring(0, 2).toInt(16) and 2 != 0
                Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { editing = d; name = custom ?: "" }) {
                    Column(Modifier.padding(12.dp)) {
                        Text(custom ?: d.host.ifBlank { "Unknown device" }, style = MaterialTheme.typography.titleMedium)
                        Text("${if (d.online) "Online" else "Offline"} · ${d.link} ${d.port}")
                        Text("${d.ip}\n${d.mac}${if (private) " (private MAC)" else ""}")
                        Text("Connected: ${d.time}\nFirst seen by app: ${date("first_${d.mac}")}\nLast online: ${date("last_${d.mac}")}")
                    }
                }
            }
        }
        editing?.let { d ->
            AlertDialog(onDismissRequest = { editing = null },
                title = { Text("Device name") },
                text = { OutlinedTextField(name, { name = it }) },
                confirmButton = { TextButton({
                    store.prefs.edit().putString("name_${d.mac}", name.trim().ifBlank { null }).apply()
                    version++; editing = null
                }) { Text("Save") } })
        }
    }

    private fun date(k: String) = store.prefs.getLong(k, 0).let {
        if (it == 0L) "never" else DateFormat.getDateTimeInstance().format(Date(it))
    }
}
