package be.oo2.kvmdroid

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** Set by the session screen: hardware keys go to the remote computer. */
    var keySink: ((KeyEvent) -> Boolean)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { AppTheme { App(DeviceStore(this)) } }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        keySink?.invoke(event) == true || super.dispatchKeyEvent(event)
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

private sealed interface Screen {
    data object List : Screen
    data class Edit(val device: Device, val isNew: Boolean) : Screen
    data object Scan : Screen
    data class Session(val id: String) : Screen
}

@Composable
private fun App(store: DeviceStore) {
    val ctx = LocalContext.current
    val devices = remember { mutableStateListOf<Device>().apply { addAll(store.load()) } }
    fun reload() { devices.clear(); devices.addAll(store.load()) }
    var screen by remember { mutableStateOf<Screen>(Sessions.current?.let { Screen.Session(it.device.value.id) } ?: Screen.List) }

    // Android 17+: talking to LAN devices needs the local network permission.
    var afterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val localNet = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { afterPermission?.invoke(); afterPermission = null }
    fun withLocalNetwork(action: () -> Unit) {
        if (Build.VERSION.SDK_INT < 37 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
        ) return action()
        afterPermission = action
        localNet.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    when (val s = screen) {
        Screen.List -> DeviceListScreen(
            devices = devices,
            onOpen = { d -> withLocalNetwork { screen = Screen.Session(d.id) } },
            onEdit = { screen = Screen.Edit(it, false) },
            onDelete = { store.delete(it.id); reload() },
            onAdd = { screen = Screen.Edit(Device(username = "admin"), true) },
            onScan = { withLocalNetwork { screen = Screen.Scan } },
        )

        is Screen.Edit -> {
            BackHandler { screen = Screen.List }
            EditorScreen(s.device, s.isNew, store, onDone = { reload(); screen = Screen.List })
        }

        Screen.Scan -> {
            BackHandler { screen = Screen.List }
            ScanScreen(
                devices = devices,
                onBack = { screen = Screen.List },
                onAdd = { f -> screen = Screen.Edit(Device(name = f.suggestedName, host = f.ip, useHttps = f.https, username = "admin"), true) },
            )
        }

        is Screen.Session -> {
            val device = remember(s.id) { store.get(s.id) }
            if (device == null) screen = Screen.List
            else SessionScreen(device, store, onExit = { reload(); screen = Screen.List })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceListScreen(
    devices: List<Device>,
    onOpen: (Device) -> Unit,
    onEdit: (Device) -> Unit,
    onDelete: (Device) -> Unit,
    onAdd: () -> Unit,
    onScan: () -> Unit,
) {
    var confirmDelete by remember { mutableStateOf<Device?>(null) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = { IconButton(onClick = onScan) { Icon(Icons.Default.Search, "Find KVMs on this network") } },
            )
        },
        floatingActionButton = {
            if (devices.isNotEmpty()) ExtendedFloatingActionButton(onClick = onAdd, icon = { Icon(Icons.Default.Add, null) }, text = { Text("Add KVM") })
        },
    ) { pad ->
        if (devices.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(pad).padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Default.Computer, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(16.dp))
                Text("Add your NanoKVM Go", style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Search this Wi-Fi network, or enter the address shown on the KVM's screen.",
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(24.dp))
                Button(onClick = onScan) { Icon(Icons.Default.Search, null); Spacer(Modifier.width(8.dp)); Text("Find on network") }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onAdd) { Text("Add manually") }
            }
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 96.dp)) {
            items(devices, key = { it.id }) { d ->
                var menu by remember { mutableStateOf(false) }
                ElevatedCard(Modifier.fillMaxWidth().padding(vertical = 6.dp).clickable { onOpen(d) }) {
                    Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Computer, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                            Text(d.displayName, style = MaterialTheme.typography.titleMedium)
                            Text(d.host, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (d.useHttps) SmallChip(Icons.Default.Lock, "HTTPS")
                                if (d.tailscaleHost.isNotBlank()) SmallChip(Icons.Default.VpnLock, "Tailscale")
                                if (d.zeroTierHost.isNotBlank()) SmallChip(Icons.Default.VpnLock, "ZeroTier")
                            }
                        }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More for ${d.displayName}") }
                            DropdownMenu(menu, { menu = false }) {
                                DropdownMenuItem(text = { Text("Edit") }, onClick = { menu = false; onEdit(d) })
                                DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; confirmDelete = d })
                            }
                        }
                    }
                }
            }
        }
    }
    confirmDelete?.let { d ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${d.displayName}?") },
            text = { Text("Its saved password is removed too.") },
            confirmButton = { TextButton(onClick = { onDelete(d); confirmDelete = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SmallChip(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String) {
    AssistChip(onClick = {}, label = { Text(label, style = MaterialTheme.typography.labelSmall) },
        leadingIcon = { Icon(icon, null, Modifier.size(14.dp)) }, modifier = Modifier.heightIn(max = 28.dp))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorScreen(initial: Device, isNew: Boolean, store: DeviceStore, onDone: () -> Unit) {
    var d by remember { mutableStateOf(initial) }
    var password by remember { mutableStateOf(store.password(initial.id).orEmpty()) }
    var showPassword by remember { mutableStateOf(false) }
    var pickLayout by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val layouts = remember { KeyboardLayouts.get(ctx) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.Default.Close, "Cancel") } },
                title = { Text(if (isNew) "Add KVM" else "Edit KVM") },
                actions = {
                    TextButton(enabled = d.host.isNotBlank(), onClick = {
                        val saved = d.copy(name = d.name.trim().ifBlank { "NanoKVM" }, host = d.host.trim(),
                            tailscaleHost = d.tailscaleHost.trim(), zeroTierHost = d.zeroTierHost.trim())
                        store.upsert(saved)
                        store.setPassword(saved.id, password) // empty forgets it: you'll be asked when connecting
                        onDone()
                    }) { Text("Save") }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(d.name, { d = d.copy(name = it) }, Modifier.fillMaxWidth(), label = { Text("Name") }, singleLine = true, placeholder = { Text("NanoKVM") })
            OutlinedTextField(
                d.host, { d = d.copy(host = it) }, Modifier.fillMaxWidth(), label = { Text("Address") }, singleLine = true,
                supportingText = { Text("IP or name, optionally with :port — e.g. 192.168.1.50") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            SwitchRow("Use HTTPS", "Turned on automatically when the KVM redirects to HTTPS", d.useHttps) { d = d.copy(useHttps = it) }
            OutlinedTextField(d.username, { d = d.copy(username = it) }, Modifier.fillMaxWidth(), label = { Text("Username") }, singleLine = true, placeholder = { Text("admin") })
            OutlinedTextField(
                password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Password") }, singleLine = true,
                supportingText = { Text("Saved encrypted on this phone. Leave empty to be asked each time.") },
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = { showPassword = !showPassword }) {
                        Icon(if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility, if (showPassword) "Hide password" else "Show password")
                    }
                },
            )
            Text("Remote access", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            OutlinedTextField(d.tailscaleHost, { d = d.copy(tailscaleHost = it) }, Modifier.fillMaxWidth(), label = { Text("Tailscale address") }, singleLine = true,
                supportingText = { Text("Tried when the local address doesn't answer") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(d.zeroTierHost, { d = d.copy(zeroTierHost = it) }, Modifier.fillMaxWidth(), label = { Text("ZeroTier address") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            Text("Remote computer", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            Text("Operating system", style = MaterialTheme.typography.labelLarge)
            val oses = listOf(false to "Windows / Linux", true to "macOS")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                oses.forEachIndexed { i, (mac, label) ->
                    SegmentedButton(selected = d.mac == mac, onClick = { d = d.copy(mac = mac) },
                        shape = SegmentedButtonDefaults.itemShape(i, oses.size)) { Text(label) }
                }
            }
            if (d.mac) Text("Ctrl on this phone's keyboard acts as ⌘ Command; shortcuts and modifier keys use Mac names.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ListItem(
                headlineContent = { Text("Keyboard layout") },
                supportingContent = { Text(layouts.name(d.keyboardLayout) + " — must match the remote OS for typed text") },
                modifier = Modifier.clickable { pickLayout = true },
            )
            SwitchRow("Reverse scroll direction", null, d.reverseWheel) { d = d.copy(reverseWheel = it) }
            Text("Video", style = MaterialTheme.typography.labelLarge)
            CodecSelector(d.videoCodec) { d = d.copy(videoCodec = it) }
        }
    }
    if (pickLayout) LayoutPicker(layouts, d.keyboardLayout, onPick = { d = d.copy(keyboardLayout = it); pickLayout = false }, onDismiss = { pickLayout = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CodecSelector(value: String, onChange: (String) -> Unit) {
    val options = listOf("h265" to "H.265 (default)", "h264" to "H.264")
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, (code, label) ->
            SegmentedButton(selected = value == code, onClick = { onChange(code) }, shape = SegmentedButtonDefaults.itemShape(i, options.size)) { Text(label) }
        }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = subtitle?.let { { Text(it) } },
        trailingContent = { Switch(checked, onChange) },
        modifier = Modifier.clickable { onChange(!checked) },
    )
}

@Composable
fun LayoutPicker(layouts: KeyboardLayouts, current: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val selected = current?.replace('_', '-') ?: "en-US"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remote keyboard layout") },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(layouts.choices) { (code, name) ->
                    Row(Modifier.fillMaxWidth().clickable { onPick(code) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = code == selected, onClick = { onPick(code) })
                        Text("$name  ·  $code")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScanScreen(devices: List<Device>, onBack: () -> Unit, onAdd: (Found) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var subnets by remember { mutableStateOf<List<Subnet>>(emptyList()) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var results by remember { mutableStateOf<List<Found>>(emptyList()) }
    var round by remember { mutableStateOf(0) }

    LaunchedEffect(round) {
        subnets = Scanner.subnets(ctx)
        if (subnets.isEmpty()) return@LaunchedEffect
        results = emptyList()
        progress = 0f
        results = Scanner.scan(subnets) { progress = it }
        progress = null
    }

    val known = devices.flatMap { listOf(it.host, it.tailscaleHost, it.zeroTierHost) }.toSet()
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                title = { Text("Find KVMs") },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(16.dp)) {
            val p = progress
            when {
                subnets.isEmpty() -> Text("No Wi-Fi or Ethernet network is active. Connect to the network the KVM is on.")
                p != null -> {
                    Text("Searching ${subnets.joinToString { it.label }}…")
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                }
                results.isEmpty() -> Text("No NanoKVM found on ${subnets.joinToString { it.label }}.")
            }
            Spacer(Modifier.height(8.dp))
            LazyColumn(Modifier.weight(1f)) {
                items(results, key = { it.ip }) { f ->
                    ListItem(
                        leadingContent = { Icon(Icons.Default.Computer, null) },
                        headlineContent = { Text(f.hostname ?: f.suggestedName) },
                        supportingContent = { Text(f.ip + if (f.https) " · HTTPS" else "") },
                        trailingContent = {
                            if (f.ip in known) Text("Already added", style = MaterialTheme.typography.labelMedium)
                            else Button(onClick = { onAdd(f) }) { Text("Add") }
                        },
                    )
                }
            }
            if (progress == null && subnets.isNotEmpty()) {
                OutlinedButton(onClick = { scope.launch { round++ } }, modifier = Modifier.fillMaxWidth()) { Text("Search again") }
            }
            Text(
                "KVMs reachable only over Tailscale or ZeroTier must be added by hand.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
