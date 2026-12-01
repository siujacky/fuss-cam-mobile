package us.fusscam.app.player

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.AudioTrack
import us.fusscam.app.data.CameraItem
import us.fusscam.app.data.FussCamApi
import us.fusscam.app.data.NvrChannel
import us.fusscam.app.data.WallStateLogic
import java.net.URLEncoder

data class WebRtcTileState(
    val status: String = "Connecting…",
    val connected: Boolean = false,
    val transportBadge: String = "P2P",
    val statsBadge: String = "",
    val channels: List<NvrChannel> = emptyList(),
    val activeChannel: String = "",
    val error: String? = null,
)

object WebRtcRuntime {
    @Volatile
    private var initialized = false
    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null

    @Synchronized
    fun ensure(context: Context): Pair<EglBase, PeerConnectionFactory> {
        if (!initialized) {
            val appCtx = context.applicationContext
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appCtx)
                    .createInitializationOptions()
            )
            val egl = EglBase.create()
            val dec = DefaultVideoDecoderFactory(egl.eglBaseContext)
            val enc = DefaultVideoEncoderFactory(egl.eglBaseContext, true, false)
            factory = PeerConnectionFactory.builder()
                .setVideoDecoderFactory(dec)
                .setVideoEncoderFactory(enc)
                .createPeerConnectionFactory()
            eglBase = egl
            initialized = true
        }
        return eglBase!! to factory!!
    }

    fun eglContext(context: Context): EglBase.Context = ensure(context).first.eglBaseContext
}

class WebRtcCameraClient(
    private val context: Context,
    private val api: FussCamApi,
    private val camera: CameraItem,
    private val preferHd: Boolean,
    initialChannel: String = "",
    initialMuted: Boolean = true,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(WebRtcTileState(activeChannel = initialChannel))
    val state: StateFlow<WebRtcTileState> = _state.asStateFlow()

    @Volatile
    private var sink: VideoSink? = null
    @Volatile
    private var videoTrack: VideoTrack? = null
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var muted: Boolean = initialMuted

    private var ws: WebSocket? = null
    private var pc: PeerConnection? = null
    private var remoteSet = false
    private var offerSent = false
    private val pendingIce = mutableListOf<IceCandidate>()
    private var requestedChannel: String = initialChannel
    private var statsJob: Job? = null
    private var closed = false

    fun attachSink(newSink: VideoSink?) {
        val prev = sink
        if (prev != null && prev !== newSink) {
            videoTrack?.removeSink(prev)
        }
        sink = newSink
        if (newSink != null) {
            videoTrack?.addSink(newSink)
        }
    }

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
        audioTrack?.setEnabled(!isMuted)
    }

    fun start(channelOverride: String? = null) {
        if (closed) return
        if (channelOverride != null) requestedChannel = channelOverride
        scope.launch {
            connectInternal()
        }
    }

    fun switchChannel(channelName: String) {
        if (closed) return
        requestedChannel = channelName
        _state.value = _state.value.copy(
            activeChannel = channelName,
            status = "Switching to $channelName…",
            error = null,
        )
        scope.launch {
            teardownPeerOnly()
            connectInternal()
        }
    }

    private suspend fun connectInternal() {
        teardownPeerOnly()
        _state.value = _state.value.copy(status = "Negotiating P2P…", connected = false, error = null)
        try {
            val ice = api.fetchIceServers(camera.camId)
            val ticket = api.mintSignalTicket(camera.camId)
            val (_, factory) = WebRtcRuntime.ensure(context)

            val rtcServers = ice.iceServers.map { e ->
                val b = PeerConnection.IceServer.builder(e.urls)
                if (!e.username.isNullOrBlank()) b.setUsername(e.username)
                if (!e.credential.isNullOrBlank()) b.setPassword(e.credential)
                b.createIceServer()
            }
            val cfg = PeerConnection.RTCConfiguration(rtcServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

            _state.value = _state.value.copy(
                transportBadge = if (ice.vipTurn) "P2P + VIP TURN" else "Direct P2P (STUN)",
            )

            val peer = factory.createPeerConnection(cfg, object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    when (s) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            _state.value = _state.value.copy(status = "Live", connected = true, error = null)
                        }
                        PeerConnection.IceConnectionState.FAILED -> {
                            _state.value = _state.value.copy(
                                status = "Connection failed",
                                connected = false,
                                error = if (ice.vipTurn) "Stream interrupted — tap Reconnect" else "Blocked by strict NAT (try Wi-Fi or VIP TURN)",
                            )
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> {
                            _state.value = _state.value.copy(status = "Reconnecting…", connected = false)
                        }
                        else -> {}
                    }
                }

                override fun onIceConnectionReceivingChange(p0: Boolean) {}
                override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidate(c: IceCandidate?) {
                    if (c == null) return
                    val candObj = JSONObject()
                        .put("candidate", c.sdp)
                        .put("sdpMid", c.sdpMid)
                        .put("sdpMLineIndex", c.sdpMLineIndex)
                    ws?.send(JSONObject().put("type", "ice").put("candidate", candObj).toString())
                }

                override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
                override fun onAddStream(p0: MediaStream?) {}
                override fun onRemoveStream(p0: MediaStream?) {}
                override fun onDataChannel(p0: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                    val track = receiver?.track() ?: return
                    when (track) {
                        is VideoTrack -> {
                            track.setEnabled(true)
                            videoTrack = track
                            sink?.let { track.addSink(it) }
                        }
                        is AudioTrack -> {
                            track.setEnabled(!muted)
                            audioTrack = track
                        }
                    }
                }
            }) ?: error("Failed to create PeerConnection")

            peer.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
            )
            peer.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
            )
            pc = peer
            remoteSet = false
            offerSent = false
            synchronized(pendingIce) { pendingIce.clear() }

            val encTicket = URLEncoder.encode(ticket, "UTF-8")
            val req = Request.Builder()
                .url(api.wsUrl("/v1/signal/${camera.camId}?ticket=$encTicket"))
                .header("User-Agent", "FussCamApp/1.0 (Android; Mobile)")
                .build()

            ws = api.http.newWebSocket(req, object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                    when (msg.optString("type")) {
                        "nvr_channels" -> {
                            val arr = msg.optJSONArray("channels")
                            val parsed = mutableListOf<NvrChannel>()
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    val c = arr.optJSONObject(i) ?: continue
                                    parsed.add(
                                        NvrChannel(
                                            name = c.optString("name"),
                                            res = c.optString("res"),
                                            online = c.optBoolean("online", true),
                                            audio = c.optBoolean("audio", false),
                                        )
                                    )
                                }
                            }
                            val chosen = WallStateLogic.preferredChannel(parsed, preferHd, requestedChannel)
                            requestedChannel = chosen
                            _state.value = _state.value.copy(channels = parsed, activeChannel = chosen)
                            if (!offerSent && chosen.isNotBlank()) sendOfferNow(peer, webSocket, chosen)
                        }
                        "welcome", "presence" -> {
                            if (msg.optBoolean("publisher_online", false)) {
                                if (camera.isNvr && requestedChannel.isBlank()) {
                                    webSocket.send(JSONObject().put("type", "list_channels").toString())
                                } else if (!offerSent) {
                                    sendOfferNow(peer, webSocket, requestedChannel)
                                }
                            } else if (msg.optString("type") == "presence") {
                                _state.value = _state.value.copy(status = "Camera Standby", connected = false)
                            }
                        }
                        "answer" -> {
                            val sdp = msg.optString("sdp")
                            if (sdp.isNotBlank()) {
                                peer.setRemoteDescription(
                                    SimpleSdpObserver(onSetOk = {
                                        val queued = synchronized(pendingIce) {
                                            remoteSet = true
                                            val copy = pendingIce.toList()
                                            pendingIce.clear()
                                            copy
                                        }
                                        queued.forEach { peer.addIceCandidate(it) }
                                    }),
                                    SessionDescription(SessionDescription.Type.ANSWER, sdp),
                                )
                            }
                        }
                        "ice" -> {
                            val co = msg.optJSONObject("candidate") ?: return
                            val cand = IceCandidate(
                                co.optString("sdpMid", "0"),
                                co.optInt("sdpMLineIndex", 0),
                                co.optString("candidate", ""),
                            )
                            val addNow = synchronized(pendingIce) {
                                if (!remoteSet) {
                                    pendingIce.add(cand)
                                    false
                                } else {
                                    true
                                }
                            }
                            if (addNow) peer.addIceCandidate(cand)
                        }
                        "error" -> {
                            _state.value = _state.value.copy(
                                error = msg.optString("error", "Signaling error"),
                                connected = false,
                            )
                        }
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (code == 4003) {
                        _state.value = _state.value.copy(
                            status = "Disconnected",
                            connected = false,
                            error = reason.ifBlank { "Access revoked" },
                        )
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!closed) {
                        _state.value = _state.value.copy(
                            status = "Signal offline",
                            connected = false,
                            error = t.message ?: "WebSocket failed",
                        )
                    }
                }
            })

            startStatsLoop(peer)
        } catch (t: Throwable) {
            _state.value = _state.value.copy(
                status = "Error",
                connected = false,
                error = t.message ?: "Failed to start stream",
            )
        }
    }

    private fun sendOfferNow(peer: PeerConnection, webSocket: WebSocket, channel: String) {
        if (offerSent) return
        offerSent = true
        peer.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                peer.setLocalDescription(SimpleSdpObserver(), desc)
                val obj = JSONObject()
                    .put("type", "offer")
                    .put("sdp", desc.description)
                if (channel.isNotBlank()) obj.put("channel", channel)
                webSocket.send(obj.toString())
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(err: String?) {
                _state.value = _state.value.copy(error = err ?: "Offer failed")
            }
            override fun onSetFailure(err: String?) {}
        }, MediaConstraints())
    }

    private fun startStatsLoop(peer: PeerConnection) {
        statsJob?.cancel()
        statsJob = scope.launch {
            var prevBytes = 0L
            var prevTs = 0L
            while (isActive && !closed) {
                delay(2000)
                peer.getStats { report ->
                    var width = 0
                    var height = 0
                    var fps = 0.0
                    var bytes = 0L
                    var isRelay = false
                    var hasPair = false
                    val cands = mutableMapOf<String, String>()
                    for (st in report.statsMap.values) {
                        if (st.type == "local-candidate" || st.type == "remote-candidate") {
                            cands[st.id] = st.members["candidateType"]?.toString() ?: ""
                        }
                    }
                    for (st in report.statsMap.values) {
                        if (st.type == "candidate-pair" && (st.members["nominated"] == true || st.members["state"] == "succeeded")) {
                            hasPair = true
                            val lt = cands[st.members["localCandidateId"]?.toString()] ?: ""
                            val rt = cands[st.members["remoteCandidateId"]?.toString()] ?: ""
                            if (lt == "relay" || rt == "relay") isRelay = true
                        } else if (st.type == "inbound-rtp" && st.members["kind"] == "video") {
                            width = (st.members["frameWidth"] as? Number)?.toInt() ?: 0
                            height = (st.members["frameHeight"] as? Number)?.toInt() ?: 0
                            fps = (st.members["framesPerSecond"] as? Number)?.toDouble() ?: 0.0
                            bytes = (st.members["bytesReceived"] as? Number)?.toLong() ?: 0L
                        }
                    }
                    val now = System.currentTimeMillis()
                    val kbpsText = if (prevTs > 0 && now > prevTs && bytes > prevBytes) {
                        val kbps = (((bytes - prevBytes) * 8) / (now - prevTs)).toInt()
                        if (kbps >= 1000) String.format("%.1f Mbps", kbps / 1000.0) else "$kbps kbps"
                    } else ""
                    if (bytes > 0) {
                        prevBytes = bytes
                        prevTs = now
                    }
                    val parts = buildList {
                        if (width > 0 && height > 0) add("${width}×${height}")
                        if (fps > 0.5) add("${fps.toInt()} fps")
                        if (kbpsText.isNotBlank()) add(kbpsText)
                    }
                    _state.value = _state.value.copy(
                        transportBadge = if (hasPair) (if (isRelay) "VIP TURN Relay" else "Direct P2P (STUN)") else _state.value.transportBadge,
                        statsBadge = parts.joinToString(" · "),
                    )
                }
            }
        }
    }

    private fun teardownPeerOnly() {
        statsJob?.cancel()
        statsJob = null
        sink?.let { s -> videoTrack?.removeSink(s) }
        videoTrack = null
        audioTrack = null
        runCatching { ws?.close(1000, "closed") }
        ws = null
        runCatching { pc?.close() }
        pc = null
    }

    fun close() {
        closed = true
        teardownPeerOnly()
        scope.cancel()
    }
}

private class SimpleSdpObserver(
    private val onSetOk: () -> Unit = {},
) : SdpObserver {
    override fun onCreateSuccess(p0: SessionDescription?) {}
    override fun onSetSuccess() { onSetOk() }
    override fun onCreateFailure(p0: String?) {}
    override fun onSetFailure(p0: String?) {}
}
