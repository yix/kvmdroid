package be.oo2.kvmdroid

import android.Manifest
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DesktopAccessDisabled
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardHide
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Green = Color(0xFF22C55E)
private val Amber = Color(0xFFF59E0B)
private val Red = Color(0xFFEF4444)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SessionScreen(initial: Device, store: DeviceStore, onExit: () -> Unit) {
    val ctx = LocalContext.current
    val activity = ctx as MainActivity
    val session = remember {
        Sessions.current?.takeIf { it.device.value.id == initial.id }
            ?: KvmSession(ctx.applicationContext, initial, store).also { Sessions.current?.close(); Sessions.current = it }
    }
    val state by session.state.collectAsState()
    val device by session.device.collectAsState()
    val hdmi by session.hdmi.collectAsState()
    val audio by session.audio.collectAsState()
    val micMuted by session.micMuted.collectAsState()
    val videoMode by session.videoMode.collectAsState()
    val videoReady by session.videoReady.collectAsState()
    val videoSize by session.videoSize.collectAsState()
    val live by session.live.collectAsState()
    val rtcTrack by session.rtcTrack.collectAsState()
    val hungUp by session.hungUp.collectAsState()
    val mountPrompt by session.micMountPrompt.collectAsState()

    var view by remember { mutableStateOf<RemoteScreenView?>(null) }
    var resolution by remember { mutableStateOf(0 to 0) }
    var trackpad by remember { mutableStateOf(false) }
    var keyboard by remember { mutableStateOf(false) }
    var toolbar by remember { mutableStateOf(true) }
    var pinned by remember { mutableStateOf(false) } // long-press on the chevron; portrait only
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val haptic = LocalHapticFeedback.current
    var touchTick by remember { mutableIntStateOf(0) }
    var sticky by remember { mutableIntStateOf(0) }
    var zoomed by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    var pickLayout by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val connected = state == ConnState.Connected
    // Had a picture before: reconnect quietly over the frozen frame instead of a blocking card.
    val resuming = resolution.first > 0 && (state is ConnState.Connecting || (connected && !videoReady))
    val active = connected || resuming

    // Without audio the session lives only while visible; with audio it continues as a "call".
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> if (session.state.value == ConnState.Idle && !session.hungUp.value) session.connect()
                Lifecycle.Event.ON_STOP -> if (session.audio.value == AudioState.Off) session.disconnect()
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    DisposableEffect(Unit) {
        val win = activity.window
        val bars = WindowCompat.getInsetsController(win, win.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            bars.show(WindowInsetsCompat.Type.systemBars())
            activity.keySink = null
            session.close()
        }
    }
    LaunchedEffect(hungUp) { if (hungUp) onExit() }
    LaunchedEffect(Unit) { session.notices.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(view, videoSize) { view?.setVideoSize(videoSize.first, videoSize.second) }
    LaunchedEffect(view, rtcTrack) { view?.setRtcTrack(rtcTrack) }
    LaunchedEffect(view, live) { view?.live = live }
    LaunchedEffect(landscape) { if (landscape && pinned) { pinned = false; toolbar = false } } // landscape needs the room
    LaunchedEffect(toolbar, touchTick, active, pinned) {
        if (toolbar && active && !pinned) { delay(4000); toolbar = false }
    }

    val imeVisible = WindowInsets.isImeVisible
    var imeSeen by remember { mutableStateOf(false) }
    LaunchedEffect(imeVisible) {
        if (imeVisible) imeSeen = true else if (imeSeen) { imeSeen = false; keyboard = false }
    }

    val audioPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r[Manifest.permission.RECORD_AUDIO] == true) session.enableAudio()
        else scope.launch { snackbar.showSnackbar("Two-way audio needs microphone permission.") }
    }
    fun startAudio() {
        val need = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) session.enableAudio() else audioPermission.launch(need.toTypedArray())
    }

    BackHandler {
        when {
            zoomed -> view?.resetZoom()
            !toolbar -> toolbar = true
            else -> onExit()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.fillMaxSize().imePadding()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(
                    factory = { c ->
                        RemoteScreenView(c, session).also { v ->
                            view = v
                            activity.keySink = { e -> v.handleKey(e) }
                        }
                    },
                    update = { v ->
                        v.trackpad = trackpad
                        v.onZoomChanged = { zoomed = it }
                        v.stickyMods = { sticky }
                        v.consumeSticky = { sticky = 0 }
                        v.onVideoSize = { w, h -> resolution = w to h }
                    },
                    modifier = Modifier.fillMaxSize(),
                )

                // Center: connection / HDMI state.
                Box(Modifier.align(Alignment.Center).padding(24.dp)) {
                    when (val s = state) {
                        is ConnState.Connecting -> if (!resuming) StateCard {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(16.dp))
                            Text(s.message, textAlign = TextAlign.Center)
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = onExit) { Text("Cancel") }
                        }
                        is ConnState.Failed -> StateCard {
                            Icon(Icons.Default.ErrorOutline, null, Modifier.size(40.dp), tint = Red)
                            Spacer(Modifier.height(12.dp))
                            Text("Couldn't connect to ${device.displayName}", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                            Spacer(Modifier.height(4.dp))
                            Text(s.message, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.height(16.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = onExit) { Text("Back") }
                                Button(onClick = { session.connect() }) { Text("Try again") }
                            }
                        }
                        ConnState.Connected -> when {
                            !videoReady -> if (!resuming) StateCard { CircularProgressIndicator(); Spacer(Modifier.height(12.dp)); Text("Starting video…") }
                            hdmi == HdmiStatus.NoSignal -> StateCard {
                                Icon(Icons.Default.DesktopAccessDisabled, null, Modifier.size(40.dp), tint = Amber)
                                Spacer(Modifier.height(12.dp))
                                Text("No HDMI signal", style = MaterialTheme.typography.titleMedium)
                                Text("The KVM is online, but the computer sends no picture. Check that it's on and the HDMI cable is connected.",
                                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                            }
                            hdmi == HdmiStatus.CaptureDisabled -> StateCard {
                                Icon(Icons.Default.VideocamOff, null, Modifier.size(40.dp), tint = Amber)
                                Spacer(Modifier.height(12.dp))
                                Text("HDMI capture is off", style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(12.dp))
                                Button(onClick = { session.enableCapture() }) { Text("Turn on capture") }
                            }
                            hdmi == HdmiStatus.ModeTaken -> StateCard {
                                Icon(Icons.Default.SwapHoriz, null, Modifier.size(40.dp), tint = Amber)
                                Spacer(Modifier.height(12.dp))
                                Text("Another viewer switched the video mode", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                                Spacer(Modifier.height(12.dp))
                                Button(onClick = { session.restartVideo() }) { Text("Take over video") }
                            }
                            else -> {}
                        }
                        else -> {}
                    }
                }

                // Top toolbar (auto-hides while connected) and its reveal handle.
                androidx.compose.animation.AnimatedVisibility(toolbar || pinned || !active, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.TopCenter)) {
                    Toolbar(
                        session = session, device = device, state = state, hdmi = hdmi, videoMode = videoMode,
                        resolution = resolution, audio = audio, micMuted = micMuted, trackpad = trackpad, keyboard = keyboard,
                        pinned = pinned, onPin = { pinned = !pinned; toolbar = true },
                        onTouch = { touchTick++ },
                        onBack = onExit,
                        onDetails = { details = true },
                        onKeyboard = { keyboard = !keyboard; view?.showIme(keyboard) },
                        onTrackpad = { trackpad = !trackpad },
                        onAudio = { if (audio == AudioState.Off) startAudio() else session.disableAudio() },
                        onPickLayout = { pickLayout = true },
                        onTypeClipboard = {
                            val clip = ctx.getSystemService(ClipboardManager::class.java).primaryClip
                            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
                            if (text.isNullOrEmpty()) scope.launch { snackbar.showSnackbar("The clipboard is empty.") } else session.type(text)
                        },
                    )
                }
                if (!toolbar && !pinned && active) {
                    Box(
                        Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.displayCutout)
                            .size(64.dp, 28.dp).combinedClickable(
                                onClickLabel = "Show toolbar", onLongClickLabel = "Keep toolbar visible",
                                onLongClick = { if (!landscape) { pinned = true; haptic.performHapticFeedback(HapticFeedbackType.LongPress) }; toolbar = true },
                                onClick = { toolbar = true },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.45f)) {
                            Icon(Icons.Default.ExpandMore, "Show toolbar", Modifier.padding(horizontal = 12.dp).size(20.dp), tint = Color.White)
                        }
                    }
                }
                if (zoomed) {
                    SmallFloatingActionButton(
                        onClick = { view?.resetZoom() },
                        modifier = Modifier.align(Alignment.TopEnd).windowInsetsPadding(WindowInsets.displayCutout).padding(top = 64.dp, end = 12.dp),
                    ) { Icon(Icons.Default.ZoomOutMap, "Reset zoom") }
                }
                if (resuming) ReconnectBanner(
                    (state as? ConnState.Connecting)?.message ?: "Starting video…", onCancel = onExit,
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp),
                )
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
            }
            if (keyboard) ExtraKeys(device.mac, sticky, onSticky = { sticky = sticky xor it }, onKey = { session.tap(it, sticky); sticky = 0 },
                onHide = { keyboard = false; view?.showIme(false) })
        }
    }

    (state as? ConnState.NeedsCredentials)?.let { s ->
        CredentialsDialog(s, device, onSubmit = session::submitCredentials, onCode = session::submitCode, onCancel = onExit)
    }
    if (mountPrompt) {
        AlertDialog(
            onDismissRequest = { session.mountMic(false) },
            icon = { Icon(Icons.Default.Mic, null) },
            title = { Text("Enable the virtual microphone?") },
            text = { Text("The remote computer will see a USB microphone so it can hear you. Its keyboard and mouse may reconnect for a moment.") },
            confirmButton = { TextButton(onClick = { session.mountMic(true) }) { Text("Enable") } },
            dismissButton = { TextButton(onClick = { session.mountMic(false) }) { Text("Listen only") } },
        )
    }
    if (pickLayout) {
        val layouts = remember { KeyboardLayouts.get(ctx) }
        LayoutPicker(layouts, device.keyboardLayout, onPick = { code -> session.updateDevice { it.copy(keyboardLayout = code) }; pickLayout = false },
            onDismiss = { pickLayout = false })
    }
    if (details) DetailsSheet(session, resolution, onDismiss = { details = false })
}

@Composable
private fun ReconnectBanner(message: String, onCancel: () -> Unit, modifier: Modifier) =
    Surface(shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.75f), contentColor = Color.White, modifier = modifier) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), color = Amber, strokeWidth = 2.dp)
            Spacer(Modifier.width(12.dp))
            Text(message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.widthIn(max = 260.dp))
            TextButton(onClick = onCancel) { Text("Cancel", color = Amber) }
        }
    }

@Composable
private fun StateCard(content: @Composable () -> Unit) = Box(
    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)), // the frame behind is stale: don't let it pass for live
    contentAlignment = Alignment.Center,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)),
        modifier = Modifier.widthIn(max = 420.dp),
    ) {
        Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) { content() }
    }
}

private fun statusColor(state: ConnState, hdmi: HdmiStatus) = when (state) {
    ConnState.Connected -> if (hdmi == HdmiStatus.Normal || hdmi == HdmiStatus.Unknown) Green else Amber
    is ConnState.Failed -> Red
    else -> Amber
}

private fun hdmiText(h: HdmiStatus) = when (h) {
    HdmiStatus.Normal -> "Signal OK"
    HdmiStatus.NoSignal -> "No signal"
    HdmiStatus.CaptureDisabled -> "Capture off"
    HdmiStatus.ModeTaken -> "Used by another viewer"
    HdmiStatus.EncoderError, HdmiStatus.BufferFull -> "Recovering"
    HdmiStatus.Unknown -> "—"
}

private fun routeShort(r: Route?) = when (r?.kind) {
    RouteKind.Local -> "LAN"
    RouteKind.Tailscale -> "Tailscale"
    RouteKind.ZeroTier -> "ZeroTier"
    null -> null
}

@Composable
private fun Toolbar(
    session: KvmSession, device: Device, state: ConnState, hdmi: HdmiStatus, videoMode: String?, resolution: Pair<Int, Int>,
    audio: AudioState, micMuted: Boolean, trackpad: Boolean, keyboard: Boolean,
    pinned: Boolean, onPin: () -> Unit,
    onTouch: () -> Unit, onBack: () -> Unit, onDetails: () -> Unit, onKeyboard: () -> Unit, onTrackpad: () -> Unit,
    onAudio: () -> Unit, onPickLayout: () -> Unit, onTypeClipboard: () -> Unit,
) {
    val route by session.route.collectAsState()
    val fps by session.fps.collectAsState()
    var menu by remember { mutableStateOf(false) }
    val connected = state == ConnState.Connected
    val tint = Color.White
    Row(
        Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.75f), Color.Transparent)))
            .windowInsetsPadding(WindowInsets.displayCutout)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Disconnect", tint = tint) }
        // Status pill: tap for connection details.
        Surface(
            shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.5f),
            modifier = Modifier.weight(1f).clickable { onTouch(); onDetails() },
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(statusColor(state, hdmi), CircleShape))
                Spacer(Modifier.width(8.dp))
                val text = when (state) {
                    ConnState.Connected -> listOfNotNull(
                        device.displayName, routeShort(route), videoMode,
                        if (hdmi != HdmiStatus.Normal && hdmi != HdmiStatus.Unknown) hdmiText(hdmi)
                        else resolution.takeIf { it.first > 0 }?.let { "${it.first}×${it.second}" },
                        "$fps fps",
                    ).joinToString(" · ")
                    is ConnState.Connecting -> state.message
                    is ConnState.Failed -> "Disconnected"
                    is ConnState.NeedsCredentials -> "Sign-in required"
                    ConnState.Idle -> device.displayName
                }
                Text(text, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
            }
        }
        if (connected) {
            IconButton(onClick = { onTouch(); onKeyboard() }) {
                Icon(if (keyboard) Icons.Default.KeyboardHide else Icons.Default.Keyboard, if (keyboard) "Hide keyboard" else "Show keyboard", tint = tint)
            }
            IconButton(onClick = { onTouch(); onTrackpad() }) {
                Icon(if (trackpad) Icons.Default.Mouse else Icons.Default.TouchApp,
                    if (trackpad) "Trackpad mode (tap for touch mode)" else "Touch mode (tap for trackpad mode)", tint = tint)
            }
            when (audio) {
                AudioState.Off -> IconButton(onClick = { onTouch(); onAudio() }) { Icon(Icons.Default.Call, "Start two-way audio", tint = tint) }
                AudioState.Starting -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(22.dp), color = tint, strokeWidth = 2.dp)
                }
                AudioState.On -> {
                    IconButton(onClick = { onTouch(); session.setMicMuted(!micMuted) }) {
                        Icon(if (micMuted) Icons.Default.MicOff else Icons.Default.Mic, if (micMuted) "Unmute microphone" else "Mute microphone",
                            tint = if (micMuted) Red else tint)
                    }
                    IconButton(onClick = { onTouch(); onAudio() }) { Icon(Icons.Default.CallEnd, "End two-way audio", tint = Red) }
                }
            }
        }
        Box {
            IconButton(onClick = { onTouch(); menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = tint) }
            DropdownMenu(menu, { menu = false }) {
                @Composable
                fun item(label: String, action: () -> Unit) = DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; action() })
                if (connected) {
                    if (device.mac) {
                        item("⌘ Tab — switch apps") { session.combo(listOf(0xE3, 0x2B)) }
                        item("⌘ Space — Spotlight") { session.combo(listOf(0xE3, 0x2C)) }
                        item("⌥ ⌘ Esc — Force Quit") { session.combo(listOf(0xE3, 0xE2, 0x29)) }
                        item("⌃ ⌘ Q — Lock screen") { session.combo(listOf(0xE0, 0xE3, 0x14)) }
                    } else {
                        item("Ctrl + Alt + Delete") { session.combo(listOf(0xE0, 0xE2, 0x4C)) }
                        item("Ctrl + Alt + Backspace") { session.combo(listOf(0xE0, 0xE2, 0x2A)) }
                        item("Alt + Tab") { session.combo(listOf(0xE2, 0x2B)) }
                        item("Windows / Super") { session.combo(listOf(0xE3)) }
                    }
                    item("Escape") { session.combo(listOf(0x29)) }
                    HorizontalDivider()
                    item("Type clipboard contents", onTypeClipboard)
                }
                item("Keyboard layout…", onPickLayout)
                for ((code, label) in listOf("h265" to "H.265 video", "h264" to "H.264 video")) {
                    DropdownMenuItem(
                        text = { Text(label) },
                        leadingIcon = { if (device.videoCodec == code) Icon(Icons.Default.Check, null) },
                        onClick = { menu = false; session.setCodec(code) },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Reverse scroll") },
                    leadingIcon = { Checkbox(device.reverseWheel, null) },
                    onClick = { session.updateDevice { it.copy(reverseWheel = !it.reverseWheel) } },
                )
                DropdownMenuItem(
                    text = { Text("Keep toolbar visible") },
                    leadingIcon = { Checkbox(pinned, null) },
                    onClick = { menu = false; onPin() },
                )
                item("Connection info", onDetails)
                item("Disconnect", onBack)
            }
        }
    }
}

@Composable
private fun ExtraKeys(mac: Boolean, sticky: Int, onSticky: (Int) -> Unit, onKey: (Int) -> Unit, onHide: () -> Unit) {
    val keys = listOf("Esc" to 0x29, "Tab" to 0x2B, "←" to 0x50, "↑" to 0x52, "↓" to 0x51, "→" to 0x4F, "Del" to 0x4C,
        "Home" to 0x4A, "End" to 0x4D, "PgUp" to 0x4B, "PgDn" to 0x4E) + (1..12).map { "F$it" to 0x39 + it }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                val mods = if (mac) listOf("⌘ Cmd" to 0x08, "⌥ Opt" to 0x04, "⌃ Ctrl" to 0x01) else listOf("Ctrl" to 0x01, "Alt" to 0x04, "Win" to 0x08)
                for ((label, bit) in mods) {
                    FilterChip(selected = sticky and bit != 0, onClick = { onSticky(bit) }, label = { Text(label) })
                }
                for ((label, usage) in keys) TextButton(onClick = { onKey(usage) }) { Text(label) }
            }
            IconButton(onClick = onHide) { Icon(Icons.Default.KeyboardHide, "Hide keyboard") }
        }
    }
}

@Composable
private fun CredentialsDialog(
    s: ConnState.NeedsCredentials, device: Device,
    onSubmit: (String, String, Boolean) -> Unit, onCode: (String) -> Unit, onCancel: () -> Unit,
) {
    var user by remember { mutableStateOf(device.username.ifBlank { "admin" }) }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var rememberIt by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(if (s.twoFactor) "Two-factor authentication" else "Sign in to ${device.displayName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (s.twoFactor) {
                    Text("Enter the code from your authenticator app or a recovery code.")
                    OutlinedTextField(code, { code = it }, label = { Text("Code") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                } else {
                    OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true)
                    OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    Row(Modifier.clickable { rememberIt = !rememberIt }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(rememberIt, { rememberIt = it })
                        Text("Remember password")
                    }
                }
                s.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (s.twoFactor) TextButton(enabled = code.isNotBlank(), onClick = { onCode(code.trim()) }) { Text("Verify") }
            else TextButton(enabled = password.isNotEmpty(), onClick = { onSubmit(user.trim(), password, rememberIt) }) { Text("Sign in") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailsSheet(session: KvmSession, resolution: Pair<Int, Int>, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val device by session.device.collectAsState()
    val route by session.route.collectAsState()
    val https by session.https.collectAsState()
    val mode by session.videoMode.collectAsState()
    val fps by session.fps.collectAsState()
    val hdmi by session.hdmi.collectAsState()
    val audio by session.audio.collectAsState()
    val router by session.inputRouter.collectAsState()
    val state by session.state.collectAsState()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Text("Connection", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
            val rows = listOf(
                "Status" to when (val s = state) {
                    ConnState.Connected -> "Connected"
                    is ConnState.Connecting -> s.message
                    is ConnState.Failed -> s.message
                    is ConnState.NeedsCredentials -> "Sign-in required"
                    ConnState.Idle -> "Not connected"
                },
                "Device" to device.displayName,
                "Route" to (route?.let { "${it.kind.label} · ${it.host}" } ?: "—"),
                "Protocol" to if (https) "HTTPS (self-signed certificate accepted for this host)" else "HTTP",
                "HDMI" to hdmiText(hdmi),
                "Video" to (mode ?: "—"),
                "Resolution" to resolution.takeIf { it.first > 0 }?.let { "${it.first} × ${it.second}" }.orEmpty().ifEmpty { "—" },
                "Frame rate" to "$fps fps",
                "Audio" to when (audio) { AudioState.Off -> "Off"; AudioState.Starting -> "Starting…"; AudioState.On -> "Two-way" },
                "Mouse" to if (router) "Input router (absolute)" else "Legacy absolute",
                "Keyboard layout" to KeyboardLayouts.get(ctx).name(device.keyboardLayout),
            )
            for ((k, v) in rows) ListItem(headlineContent = { Text(v) }, overlineContent = { Text(k) })
        }
    }
}
