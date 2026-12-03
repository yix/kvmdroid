package be.oo2.kvmdroid

import android.content.Context
import android.util.Log
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * The firmware's WebRTC mode (/api/stream/{h264,h265}/webrtc): one signaling socket, a recv-only
 * video peer and a send/recv audio peer (remote speaker + our microphone). Two-way audio only
 * exists here; opening it switches the device's active video mode away from the direct streams.
 */
class RtcSession(
    ctx: Context,
    private val http: KvmHttp,
    val hevc: Boolean,
    private val events: Events,
) {
    interface Events {
        fun onVideoTrack(track: VideoTrack)
        fun onStatus(status: HdmiStatus)
        fun onVideoConnected()
        fun onAudioState(state: RtcAudioLink.PeerState)
        fun onClosed(reason: String, code: Int)
    }

    private val adm = JavaAudioDeviceModule.builder(ctx)
        .setUseHardwareAcousticEchoCanceler(true)
        .setUseHardwareNoiseSuppressor(true)
        .createAudioDeviceModule()
    private val factory = PeerConnectionFactory.builder()
        .setAudioDeviceModule(adm)
        .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
        .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, false, false))
        .createPeerConnectionFactory()
    private val mic: AudioTrack = factory.createAudioTrack("mic", factory.createAudioSource(MediaConstraints()))
    private var speaker: AudioTrack? = null
    private var video: PeerConnection? = null
    private var audio: PeerConnection? = null
    private val pendingVideo = ArrayList<IceCandidate>()
    private val pendingAudio = ArrayList<IceCandidate>()
    @Volatile private var closed = false
    private var ws: WebSocket? = null

    // ponytail: no STUN/TURN; LAN, Tailscale and ZeroTier routes reach the device's host candidates directly
    private val config = PeerConnection.RTCConfiguration(emptyList()).apply {
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
    }

    fun start() {
        ws = http.webSocket(if (hevc) "/api/stream/h265/webrtc" else "/api/stream/h264/webrtc", object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = negotiate(webSocket)
            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = closedBy("Signaling closed ($code)", code)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                closedBy(t.message ?: "Signaling failed", response?.code ?: 0)
        })
    }

    fun setMicMuted(muted: Boolean) { mic.setEnabled(!muted) }
    fun setSpeakerMuted(muted: Boolean) { speaker?.setEnabled(!muted) }
    fun heartbeat() { send("heartbeat", "") }

    fun close() {
        if (closed) return
        closed = true
        ws?.close(1000, null)
        video?.dispose(); audio?.dispose()
        mic.dispose()
        factory.dispose()
        adm.release()
    }

    private fun closedBy(reason: String, code: Int) {
        if (!closed) events.onClosed(reason, code)
    }

    private fun send(event: String, data: String) {
        ws?.send(JSONObject().put("event", event).put("data", data).toString())
    }

    private fun negotiate(socket: WebSocket) {
        if (closed) return
        val v = factory.createPeerConnection(config, observer("video", pendingVideo))!!
        val a = factory.createPeerConnection(config, observer("audio", pendingAudio))!!
        video = v; audio = a
        v.addTransceiver(org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
        a.addTransceiver(mic, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf("mic")))
        offer(v, "video-offer")
        offer(a, "audio-offer")
    }

    private fun offer(pc: PeerConnection, event: String) {
        pc.createOffer(object : SdpAdapter() {
            override fun onCreateSuccess(sd: SessionDescription) {
                pc.setLocalDescription(object : SdpAdapter() {
                    override fun onSetSuccess() = send(event, sdpJson(sd))
                }, sd)
            }
        }, MediaConstraints())
    }

    private fun handle(text: String) {
        if (closed) return
        HdmiStatus.parse(text)?.let { events.onStatus(it); return }
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        val data = msg.optString("data").takeIf { it.isNotEmpty() }?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        when (msg.optString("event")) {
            "video-answer" -> answer(video, data, pendingVideo)
            "audio-answer" -> answer(audio, data, pendingAudio)
            "video-candidate" -> candidate(video, data, pendingVideo)
            "audio-candidate" -> candidate(audio, data, pendingAudio)
        }
    }

    private fun answer(pc: PeerConnection?, data: JSONObject, pending: MutableList<IceCandidate>) {
        pc ?: return
        val sd = SessionDescription(SessionDescription.Type.ANSWER, data.getString("sdp"))
        pc.setRemoteDescription(object : SdpAdapter() {
            override fun onSetSuccess() = synchronized(pending) { pending.forEach { pc.addIceCandidate(it) }; pending.clear() }
        }, sd)
    }

    private fun candidate(pc: PeerConnection?, data: JSONObject, pending: MutableList<IceCandidate>) {
        pc ?: return
        val c = data.optString("candidate").takeIf { it.isNotEmpty() } ?: return
        val ice = IceCandidate(data.optString("sdpMid"), data.optInt("sdpMLineIndex"), c)
        synchronized(pending) { if (pc.remoteDescription == null) pending += ice else pc.addIceCandidate(ice) }
    }

    private fun observer(kind: String, pending: MutableList<IceCandidate>) = object : PeerObserver() {
        override fun onIceCandidate(c: IceCandidate) = send(
            "$kind-candidate",
            JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex).toString()
        )

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            Log.d("RtcSession", "$kind: $state")
            if (closed) return
            when (kind) {
                "video" -> when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> events.onVideoConnected()
                    PeerConnection.PeerConnectionState.FAILED,
                    PeerConnection.PeerConnectionState.CLOSED -> events.onClosed("WebRTC video connection ended ($state)", 0)
                    else -> Unit
                }
                "audio" -> when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> events.onAudioState(RtcAudioLink.PeerState.CONNECTED)
                    PeerConnection.PeerConnectionState.DISCONNECTED -> events.onAudioState(RtcAudioLink.PeerState.DISCONNECTED)
                    PeerConnection.PeerConnectionState.FAILED,
                    PeerConnection.PeerConnectionState.CLOSED -> events.onAudioState(RtcAudioLink.PeerState.ENDED)
                    else -> Unit
                }
            }
        }

        override fun onTrack(transceiver: RtpTransceiver) {
            when (val t = transceiver.receiver.track()) {
                is VideoTrack -> events.onVideoTrack(t)
                is AudioTrack -> speaker = t
            }
        }
    }

    companion object {
        @Volatile private var initialized = false
        val egl: EglBase by lazy { EglBase.create() }

        fun init(ctx: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions())
            initialized = true
        }

        private fun sdpJson(sd: SessionDescription) =
            JSONObject().put("type", sd.type.canonicalForm()).put("sdp", sd.description).toString()
    }
}

private open class SdpAdapter : SdpObserver {
    override fun onCreateSuccess(sd: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error: String?) { Log.w("RtcSession", "sdp create: $error") }
    override fun onSetFailure(error: String?) { Log.w("RtcSession", "sdp set: $error") }
}

private open class PeerObserver : PeerConnection.Observer {
    override fun onSignalingChange(s: PeerConnection.SignalingState) {}
    override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
    override fun onIceConnectionReceivingChange(b: Boolean) {}
    override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
    override fun onIceCandidate(c: IceCandidate) {}
    override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
    override fun onAddStream(s: MediaStream) {}
    override fun onRemoveStream(s: MediaStream) {}
    override fun onDataChannel(d: DataChannel) {}
    override fun onRenegotiationNeeded() {}
    override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
}
