package be.oo2.kvmdroid

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicInteger

sealed interface ConnState {
    data object Idle : ConnState
    data class Connecting(val message: String) : ConnState
    data class NeedsCredentials(val error: String?, val twoFactor: Boolean = false) : ConnState
    data class Failed(val message: String) : ConnState
    data object Connected : ConnState
}

enum class AudioState { Off, Starting, On }

/** The one live session; lives outside the Activity so a call survives backgrounding. */
object Sessions {
    var current: KvmSession? = null
}

/**
 * Routing, auth, HID, video and audio for one NanoKVM Go (design §2–§4, §8).
 * All state is mutated on the main thread; socket callbacks hop over and check identity.
 */
class KvmSession(private val ctx: Context, initial: Device, private val store: DeviceStore) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val state = MutableStateFlow<ConnState>(ConnState.Idle)
    val device = MutableStateFlow(initial)
    val route = MutableStateFlow<Route?>(null)
    val https = MutableStateFlow(initial.useHttps)
    val videoMode = MutableStateFlow<String?>(null)
    val videoReady = MutableStateFlow(false)
    val hdmi = MutableStateFlow(HdmiStatus.Unknown)
    val videoSize = MutableStateFlow(0 to 0) // kept across reconnects so the view keeps its zoom
    /** A frame has been drawn since the stream (re)started; until then the view shows its last snapshot. */
    val live = MutableStateFlow(false)
    val fps = MutableStateFlow(0)
    val inputRouter = MutableStateFlow(true)
    val audio = MutableStateFlow(AudioState.Off)
    val micMuted = MutableStateFlow(false)
    val micMountPrompt = MutableStateFlow(false)
    val rtcTrack = MutableStateFlow<VideoTrack?>(null)
    val hungUp = MutableStateFlow(false)
    val notices = MutableSharedFlow<String>(extraBufferCapacity = 8)

    private var gen = 0
    private var http: KvmHttp? = null
    private var connectJob: Job? = null
    private var hid: WebSocket? = null
    private var heartbeat: Job? = null
    private var videoWs: WebSocket? = null
    private var videoJob: Job? = null
    private var decoder: DirectDecoder? = null
    private var rtc: RtcSession? = null
    private var rtcAudioRecovery: Job? = null
    private var typing = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private var typingJob: Job? = null
    private var challenge: String? = null
    private var retries = 0
    private var audioWanted = false
    private val frames = AtomicInteger()

    @Volatile private var surface: Surface? = null
    @Volatile private var videoAlive = false
    @Volatile private var gotFrame = false

    // HID state
    val keys = KeyState()
    private var seq = 0
    private var buttons = 0
    var pointerX = Hid.MAX / 2; private set
    var pointerY = Hid.MAX / 2; private set
    private var movePending = false

    init {
        scope.launch {
            while (isActive) { delay(1000); fps.value = frames.getAndSet(0) }
        }
    }

    // ---- connection -------------------------------------------------------------------------

    fun connect(password: String? = null, code: String? = null) {
        teardown()
        hungUp.value = false
        val g = ++gen
        connectJob = scope.launch {
            try {
                establish(g, password, code)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (g == gen) lost(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun establish(g: Int, passwordOverride: String?, code: String?) {
        state.value = ConnState.Connecting("Looking for the KVM…")
        var d = device.value
        val routes = d.routes()
        val none = "No address answers: " + routes.joinToString { "${it.kind.label} (${it.host})" } + "." +
            if (routes.any { it.kind != RouteKind.Local }) " Check that Tailscale or ZeroTier is running on this device." else ""
        var (h, endedHttps) = KvmHttp.select(routes, d.useHttps) ?: return lost(none)
        if (!d.useHttps && endedHttps) {
            // WebSockets don't follow the http→https redirect: switch for good and select again.
            h.close()
            d = d.copy(useHttps = true).also { save(it) }
            h = (KvmHttp.select(routes, true) ?: return lost(none)).first
        }
        if (g != gen) return h.close()
        http = h
        route.value = h.route
        https.value = d.useHttps
        state.value = ConnState.Connecting("Connecting to NanoKVM via ${h.route.kind.label}…")

        val user = d.username.ifBlank { "admin" }
        if (h.get("/api/vm/info", 3_000).code == 401) {
            val pw = passwordOverride ?: store.password(d.id) ?: ""
            val ch = challenge
            if (code == null && pw.isEmpty()) return run { state.value = ConnState.NeedsCredentials(null) }
            state.value = ConnState.Connecting("Signing in…")
            val body = if (code != null && ch != null) JSONObject().put("challenge", ch).put("code", code)
            else JSONObject().put("username", user).put("password", pw)
            val r = h.post("/api/auth/login", body)
            val j = r.json
            if (g != gen) return
            if (!r.ok || j?.optInt("code", -1) != 0) {
                challenge = null
                val msg = j?.optString("msg")?.takeIf { it.isNotBlank() }
                return run { state.value = ConnState.NeedsCredentials(msg?.let { "Connection refused: $it" } ?: "Invalid credentials.") }
            }
            val data = j.optJSONObject("data")
            if (data?.optBoolean("requires2FA") == true) {
                challenge = data.optString("challenge")
                return run { state.value = ConnState.NeedsCredentials(null, twoFactor = true) }
            }
            challenge = null
            data?.optString("token")?.takeIf { it.isNotEmpty() }?.let(h::setToken)
        }
        if (d.username != user) d = d.copy(username = user).also { save(it) }

        state.value = ConnState.Connecting("Connecting keyboard and mouse…")
        openHid(g, h)
        inputRouter.value = runCatching { h.get("/api/hid/pointer-mode").ok }.getOrDefault(false)
        if (g != gen) return
        startTyping()
        startVideo(g)
    }

    fun submitCredentials(username: String, password: String, remember: Boolean) {
        if (username.isNotBlank() && username != device.value.username) save(device.value.copy(username = username))
        if (remember) store.setPassword(device.value.id, password)
        connect(password = password)
    }

    fun submitCode(code: String) = connect(code = code)

    fun disconnect() {
        audioWanted = false
        retries = 0
        teardown()
        state.value = ConnState.Idle
    }

    /** Ends the session from the call notification. */
    fun hangUp() {
        audioWanted = false
        disconnect()
        hungUp.value = true
    }

    fun close() {
        disconnect()
        scope.cancel()
        if (Sessions.current === this) Sessions.current = null
    }

    private fun teardown() {
        gen++
        connectJob?.cancel()
        heartbeat?.cancel()
        typingJob?.cancel()
        typing.close()
        hid?.cancel(); hid = null
        closeVideo()
        http?.close(); http = null
        route.value = null
        videoMode.value = null
        hdmi.value = HdmiStatus.Unknown
        movePending = false
        keys.clear()
        buttons = 0
        if (!audioWanted) stopCall() else CallService.refresh(ctx)
    }

    private fun fail(message: String) {
        state.value = ConnState.Failed(message)
        audio.value = AudioState.Off
        stopCall()
    }

    /** A live session dropped: retry a few times (Wi-Fi ↔ VPN handovers), then give up. */
    private fun lost(message: String, retry: Boolean = true) {
        android.util.Log.w("KvmSession", "lost: $message")
        val wasConnected = state.value == ConnState.Connected
        teardown()
        if (retry && wasConnected || retry && retries > 0) {
            if (retries < 3) {
                retries++
                state.value = ConnState.Connecting("Connection lost — reconnecting (${retries}/3)…")
                scope.launch {
                    delay(1000L shl retries)
                    if (state.value is ConnState.Connecting) connect()
                }
                return
            }
        }
        retries = 0
        audioWanted = false
        fail(message)
    }

    private fun markConnected(g: Int) {
        if (g != gen) return
        videoReady.value = true
        if (state.value != ConnState.Connected) {
            state.value = ConnState.Connected
            retries = 0
        }
    }

    private fun save(d: Device) {
        device.value = d
        store.upsert(d)
    }

    fun updateDevice(transform: (Device) -> Device) = save(transform(device.value))

    // ---- HID ---------------------------------------------------------------------------------

    private fun openHid(g: Int, h: KvmHttp) {
        hid = h.webSocket("/api/ws", object : WebSocketListener() {
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = closed(webSocket, code, "closed ($code)")
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                closed(webSocket, response?.code ?: 0, t.message ?: "failed")

            fun closed(ws: WebSocket, code: Int, why: String) {
                scope.launch {
                    if (ws !== hid || g != gen) return@launch
                    hid = null
                    if (code == 4001 || code == 401) { teardown(); state.value = ConnState.NeedsCredentials("Session expired. Sign in again.") }
                    else lost("NanoKVM session closed: $why")
                }
            }
        })
        heartbeat = scope.launch {
            while (isActive) {
                delay(10_000)
                hid?.send(Hid.HEARTBEAT.toByteString())
                rtc?.heartbeat()
            }
        }
    }

    private fun sendHid(bytes: ByteArray) { hid?.send(bytes.toByteString()) }

    private fun sendPointer(wheel: Int = 0) = sendHid(
        if (inputRouter.value) Hid.routerPointer(++seq, SystemClock.uptimeMillis(), buttons, pointerX, pointerY, wheel)
        else Hid.legacyPointer(buttons, pointerX, pointerY, wheel)
    )

    /** Coalesced to ~120 Hz. */
    fun move(x: Int, y: Int) {
        pointerX = x; pointerY = y
        if (movePending) return
        movePending = true
        scope.launch { delay(8); flushMove() }
    }

    private fun flushMove() {
        if (!movePending) return
        movePending = false
        sendPointer()
    }

    /** Button changes flush immediately. */
    fun buttons(mask: Int, x: Int = pointerX, y: Int = pointerY) {
        pointerX = x; pointerY = y
        buttons = mask
        movePending = false
        sendPointer()
    }

    fun wheel(notches: Int) {
        if (notches == 0) return
        flushMove() // otherwise the first notch goes out at the stale position
        sendPointer((if (device.value.reverseWheel) -notches else notches).coerceIn(-127, 127))
    }

    fun keyDown(usage: Int) { if (keys.press(usage)) sendKeys() }
    fun keyUp(usage: Int) { if (keys.release(usage)) sendKeys() }
    private fun sendKeys() = sendHid(Hid.keyboard(keys.keys, keys.mods))

    fun releaseAll() {
        if (keys.clear()) sendKeys()
        if (buttons != 0) buttons(0)
    }

    private fun startTyping() {
        typing = Channel(Channel.UNLIMITED)
        val ch = typing
        typingJob = scope.launch { for (job in ch) job() }
    }

    fun typeStrokes(strokes: List<Stroke>) {
        if (strokes.isEmpty()) return
        typing.trySend {
            for (s in strokes) {
                sendHid(Hid.keyboard(listOf(s.key), s.mods)); delay(12)
                sendHid(Hid.keyboard(emptyList(), 0)); delay(12)
            }
        }
    }

    fun type(text: String, extraMods: Int = 0) =
        typeStrokes(KeyboardLayouts.get(ctx).strokes(text, device.value.keyboardLayout, extraMods))

    /** Tap of one key with modifiers, through the typing queue. */
    fun tap(usage: Int, mods: Int = 0) = typeStrokes(listOf(Stroke(usage, mods)))

    /** All keys down in one report, then all up (Ctrl+Alt+Del…). */
    fun combo(usages: List<Int>) {
        val mods = usages.filter { it in 0xE0..0xE7 }.fold(0) { m, u -> m or (1 shl (u - 0xE0)) }
        val ks = usages.filter { it !in 0xE0..0xE7 }
        typing.trySend {
            sendHid(Hid.keyboard(ks, mods))
            sendHid(Hid.keyboard(emptyList(), 0))
            delay(12)
        }
    }

    // ---- video -------------------------------------------------------------------------------

    fun setSurface(s: Surface?) {
        surface = s
        decoder?.setSurface(s)
        // A new surface needs a keyframe; the device sends one to every newly connected viewer.
        if (s != null && videoWs != null) restartVideo()
    }

    fun restartVideo() { if (http != null) startVideo(gen) }

    fun setCodec(codec: String) {
        updateDevice { it.copy(videoCodec = codec) }
        if (!audioWanted) restartVideo()
    }

    private fun closeVideo() {
        videoJob?.cancel(); videoJob = null
        videoWs?.cancel(); videoWs = null
        decoder?.close(); decoder = null
        rtcTrack.value = null
        rtcAudioRecovery?.cancel(); rtcAudioRecovery = null
        val oldRtc = rtc
        rtc = null
        oldRtc?.close()
        videoReady.value = false
        gotFrame = false
        live.value = false
        audio.value = if (audioWanted) AudioState.Starting else AudioState.Off
        setCommunicationAudio(false)
    }

    private fun startVideo(g: Int) {
        closeVideo()
        if (audioWanted) startRtc(g) else startDirect(g, device.value.videoCodec == "h265" && hasHardwareHevc())
    }

    private fun startDirect(g: Int, hevc: Boolean) {
        val h = http ?: return
        val codec = if (hevc) "h265" else "h264"
        videoMode.value = if (hevc) "H.265" else "H.264"
        videoAlive = false
        val dec = DirectDecoder(hevc, { w, ht -> scope.launch { if (g == gen) videoSize.value = w to ht } }, { frame(g) })
        dec.setSurface(surface)
        decoder = dec
        videoJob = scope.launch {
            runCatching { h.post("/api/stream/mode", JSONObject().put("mode", "$codec-direct")) } // best effort
            if (g != gen) return@launch
            val ws = h.webSocket("/api/stream/$codec/direct", object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (bytes.size <= 9 || webSocket !== videoWs) return
                    dec.feed(bytes.toByteArray())
                    alive(g)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val st = HdmiStatus.parse(text) ?: return
                    scope.launch { if (webSocket === videoWs) { hdmi.value = st; alive(g) } }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = ended(webSocket, code, "closed ($code)")
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                    ended(webSocket, response?.code ?: 0, t.message ?: "failed")

                fun ended(ws: WebSocket, code: Int, why: String) {
                    scope.launch {
                        if (ws !== videoWs || g != gen) return@launch
                        videoWs = null
                        when {
                            code == 4001 || code == 401 -> { teardown(); state.value = ConnState.NeedsCredentials("Session expired. Sign in again.") }
                            // only a stream that never worked says "no H.265"; a working one dropping is a lost connection
                            hevc && !videoAlive -> { notices.tryEmit("H.265 stream unavailable, using H.264"); startDirect(g, false) }
                            else -> lost("Video stream $why")
                        }
                    }
                }
            })
            videoWs = ws
            delay(6_000)
            if (ws === videoWs && !videoAlive) {
                videoWs = null
                ws.cancel()
                if (hevc) { notices.tryEmit("H.265 stream silent, using H.264"); startDirect(g, false) }
                else lost("The KVM sent no video.", retry = false)
            }
        }
    }

    /** Called on a decoder/renderer thread for every frame. */
    private fun frame(g: Int) {
        frames.incrementAndGet()
        if (!gotFrame) { gotFrame = true; scope.launch { if (g == gen) live.value = true } }
    }

    /** Any binary frame or video-status text proves the socket is alive (No signal sends only status). */
    private fun alive(g: Int) {
        if (videoAlive) return
        videoAlive = true
        scope.launch { markConnected(g) }
    }

    // ---- audio (WebRTC mode) -----------------------------------------------------------------

    /** Caller has RECORD_AUDIO. Checks the virtual microphone before switching transports. */
    fun enableAudio() {
        val h = http ?: return
        audioWanted = true
        audio.value = AudioState.Starting
        scope.launch {
            val dev = runCatching { h.get("/api/vm/device/virtual").json?.optJSONObject("data") }.getOrNull()
            if (dev?.optString("audioMode") == "off") micMountPrompt.value = true else restartVideo()
        }
    }

    /** Answer to the mount prompt; mounting restarts the device's USB gadget briefly. */
    fun mountMic(mount: Boolean) {
        micMountPrompt.value = false
        val h = http ?: return
        scope.launch {
            if (mount) {
                val r = runCatching { h.post("/api/vm/device/virtual", JSONObject().put("device", "audio").put("mode", "mic")) }.getOrNull()
                if (r?.json?.optInt("code", -1) != 0) notices.tryEmit("Couldn't mount the virtual microphone: ${r?.json?.optString("msg") ?: "no answer"}")
            }
            restartVideo()
        }
    }

    fun disableAudio() {
        audioWanted = false
        micMountPrompt.value = false
        stopCall()
        restartVideo()
    }

    fun setMicMuted(muted: Boolean) {
        micMuted.value = muted
        rtc?.setMicMuted(muted)
        CallService.refresh(ctx)
    }

    private fun startRtc(g: Int) {
        val h = http ?: return
        RtcSession.init(ctx)
        // ponytail: H.264 only. stream-webrtc-android 1.3.10 offers H.265 but SIGSEGVs on its worker thread
        // seconds into an H.265 call (Pixel 10, Android 17); revisit with a newer libwebrtc.
        videoMode.value = "H.264 · WebRTC"
        videoAlive = false
        val audioLink = RtcAudioLink()
        lateinit var session: RtcSession
        fun isCurrent() = g == gen && rtc === session

        fun applyAudio(action: RtcAudioLink.Action?, reason: String) {
            when (action) {
                RtcAudioLink.Action.ACTIVATE -> {
                    rtcAudioRecovery?.cancel(); rtcAudioRecovery = null
                    audio.value = AudioState.On
                    setCommunicationAudio(true)
                    startCall()
                }
                RtcAudioLink.Action.WAIT_FOR_RECOVERY -> {
                    audio.value = AudioState.Starting
                    CallService.refresh(ctx)
                    rtcAudioRecovery = scope.launch {
                        delay(5_000)
                        if (isCurrent()) applyAudio(audioLink.onTimeout(), "Audio connection did not recover")
                    }
                }
                RtcAudioLink.Action.RECONNECT -> lost("Audio session ended: $reason")
                RtcAudioLink.Action.FALL_BACK -> rtcUnavailable(g, reason)
                null -> Unit
            }
        }

        session = RtcSession(ctx, h, hevc = false, object : RtcSession.Events {
            override fun onVideoTrack(track: VideoTrack) {
                track.addSink { frame(g) }
                scope.launch { if (isCurrent()) rtcTrack.value = track }
            }

            override fun onStatus(status: HdmiStatus) { scope.launch { if (isCurrent()) hdmi.value = status } }

            override fun onVideoConnected() {
                scope.launch {
                    if (!isCurrent()) return@launch
                    videoAlive = true
                    markConnected(g)
                }
            }

            override fun onAudioState(state: RtcAudioLink.PeerState) {
                scope.launch {
                    if (isCurrent()) applyAudio(audioLink.onState(state), "WebRTC audio connection failed")
                }
            }

            override fun onClosed(reason: String, code: Int) {
                scope.launch {
                    if (!isCurrent()) return@launch
                    when {
                        code == 4001 || code == 401 -> {
                            audioWanted = false
                            teardown()
                            state.value = ConnState.NeedsCredentials("Session expired. Sign in again.")
                        }
                        videoAlive || audioLink.hasConnected -> lost("WebRTC session ended: $reason")
                        else -> rtcUnavailable(g, reason)
                    }
                }
            }
        })
        rtc = session
        session.setMicMuted(micMuted.value)
        videoJob = scope.launch {
            runCatching { h.post("/api/stream/mode", JSONObject().put("mode", "h264-webrtc")) }
            if (!isCurrent()) return@launch
            session.start()
            delay(10_000)
            if (!isCurrent()) return@launch
            when {
                !audioLink.hasConnected -> applyAudio(audioLink.onTimeout(), "WebRTC audio did not connect")
                !videoAlive -> rtcUnavailable(g, "WebRTC video did not connect")
                else -> Unit
            }
        }
    }

    private fun rtcUnavailable(g: Int, reason: String) {
        if (g != gen) return
        notices.tryEmit("Two-way audio unavailable ($reason). Back to video only.")
        audioWanted = false
        stopCall()
        startVideo(g)
    }

    private var routeWatch: AudioDeviceCallback? = null

    /** Call audio: headset (Bluetooth first, then wired) when present, else the loudspeaker; re-picked on (dis)connect. */
    @Suppress("DEPRECATION") // API 29–30 routing
    private fun setCommunicationAudio(on: Boolean) {
        val am = ctx.getSystemService(AudioManager::class.java)
        if (!on) {
            // our own flag, not am.mode: Android 17 reports MODE_NORMAL to the app even mid-call
            val watch = routeWatch ?: return
            am.unregisterAudioDeviceCallback(watch); routeWatch = null
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else { am.stopBluetoothSco(); am.isSpeakerphoneOn = false }
            am.mode = AudioManager.MODE_NORMAL
            return
        }
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        pickRoute(am)
        if (routeWatch == null) routeWatch = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = pickRoute(am)
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = pickRoute(am)
        }.also { am.registerAudioDeviceCallback(it, Handler(Looper.getMainLooper())) }
    }

    @Suppress("DEPRECATION")
    private fun pickRoute(am: AudioManager) {
        if (Build.VERSION.SDK_INT >= 31) {
            val best = am.availableCommunicationDevices.minByOrNull { ROUTES.indexOf(it.type).let { i -> if (i < 0) 99 else i } } ?: return
            if (am.communicationDevice?.id != best.id) am.setCommunicationDevice(best)
        } else {
            val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
            val bt = AudioDeviceInfo.TYPE_BLUETOOTH_SCO in outs
            am.isSpeakerphoneOn = !bt && outs.none { it == AudioDeviceInfo.TYPE_WIRED_HEADSET || it == AudioDeviceInfo.TYPE_USB_HEADSET }
            if (bt) am.startBluetoothSco() else am.stopBluetoothSco()
            am.isBluetoothScoOn = bt
        }
    }

    private companion object {
        val ROUTES = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        )
    }

    private fun startCall() = CallService.start(ctx)
    private fun stopCall() = CallService.stop(ctx)

    // ---- device controls ---------------------------------------------------------------------

    fun enableCapture() {
        val h = http ?: return
        scope.launch {
            runCatching { h.post("/api/vm/hdmi/capture", JSONObject().put("enabled", true)) }
            restartVideo()
        }
    }
}
