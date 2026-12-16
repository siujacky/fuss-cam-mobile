package us.fusscam.app.player

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.webrtc.AudioTrack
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
import us.fusscam.app.data.ApiErrors
import us.fusscam.app.data.ApiException
import us.fusscam.app.data.CameraItem
import us.fusscam.app.data.EffectivePtzCaps
import us.fusscam.app.data.FussCamApi
import us.fusscam.app.data.NvrChannel
import us.fusscam.app.data.PtzCaps
import us.fusscam.app.data.PtzDirection
import us.fusscam.app.data.PtzProtocol
import us.fusscam.app.data.PtzResult
import us.fusscam.app.data.PtzSpeed
import us.fusscam.app.data.PtzUiState
import us.fusscam.app.data.RecDaysResult
import us.fusscam.app.data.RecProtocol
import us.fusscam.app.data.RecTimelineResult
import us.fusscam.app.data.RecTimelineUiState
import us.fusscam.app.data.RecTransportMode
import us.fusscam.app.data.UdcpCamEvent
import us.fusscam.app.data.UdcpCtrlResult
import us.fusscam.app.data.UdcpDeviceCaps
import us.fusscam.app.data.UdcpDeviceState
import us.fusscam.app.data.UdcpProtocol
import us.fusscam.app.data.WallStateLogic
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class WebRtcTileState(
    val status: String = "Connecting…",
    val connected: Boolean = false,
    val transportBadge: String = "P2P",
    val statsBadge: String = "",
    val channels: List<NvrChannel> = emptyList(),
    val activeChannel: String = "",
    val error: String? = null,
    val ptzCaps: PtzCaps? = null,
    val ptzState: PtzUiState = PtzUiState(),
    val recState: RecTimelineUiState = RecTimelineUiState(),
    val deviceCapsByChannel: Map<String, UdcpDeviceCaps> = emptyMap(),
    val deviceStateByChannel: Map<String, UdcpDeviceState> = emptyMap(),
    val liveEvents: List<UdcpCamEvent> = emptyList(),
    val ctrlNotice: String? = null,
    val ctrlNoticeIsError: Boolean = false,
) {
    val effectivePtzCaps: EffectivePtzCaps
        get() = PtzProtocol.resolveEffectiveCaps(channels, activeChannel, ptzCaps)

    val effectiveDeviceCaps: UdcpDeviceCaps?
        get() = deviceCapsByChannel[activeChannel] ?: deviceCapsByChannel[""]

    val effectiveDeviceState: UdcpDeviceState?
        get() = deviceStateByChannel[activeChannel] ?: deviceStateByChannel[""]
}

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
    initialPreferHd: Boolean,
    initialChannel: String = "",
    initialMuted: Boolean = true,
    private val onUnauthorized: () -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private val sinkLock = Any()
    private val signalLock = Any()
    private val ptzLock = Any()
    private val recLock = Any()

    private val _state = MutableStateFlow(WebRtcTileState(activeChannel = initialChannel))
    val state: StateFlow<WebRtcTileState> = _state.asStateFlow()

    private val ptzReqCounter = AtomicLong(0L)
    private val ptzNoticeCounter = AtomicLong(0L)
    private var ptzMoveJob: Job? = null
    private var ptzActiveDir: PtzDirection? = null
    private var ptzNoticeJob: Job? = null

    private class ActiveRecTransfer(
        val reqId: String,
        val channel: String,
        var startIso: String,
        var startEpochMs: Long,
        var durationSec: Double,
        val isDownload: Boolean,
        val file: File,
        var stream: BufferedOutputStream?,
        var bytesWritten: Long = 0L,
        var lastReportedBytes: Long = 0L,
        var viaRelay: Boolean = false,
        // Whether the clip carries sound: what was asked for, until rec_meta says.
        var hasAudio: Boolean = false,
    )

    private val recReqCounter = AtomicLong(0L)
    private val recClipSeqCounter = AtomicLong(0L)
    private val recExportSeqCounter = AtomicLong(0L)
    private val recNoticeCounter = AtomicLong(0L)
    private val recClipsDir: File by lazy {
        File(context.applicationContext.cacheDir, "rec_clips").apply { mkdirs() }
    }
    private val activePlaybackFiles = ArrayDeque<File>()
    private var lastExportedFile: File? = null
    private var activeRecTransfer: ActiveRecTransfer? = null
    private var recNoticeJob: Job? = null
    private var recRelayConnectJob: Job? = null
    private var recRelayChannel: String = ""

    @Volatile
    private var recDataChannel: DataChannel? = null
    @Volatile
    private var recRelayWs: WebSocket? = null
    @Volatile
    private var recRelayOpen: Boolean = false

    init {
        scope.launch {
            pruneStaleClipFiles()
        }
    }

    private var sink: VideoSink? = null
    private var attachedSink: VideoSink? = null
    private var attachedTrack: VideoTrack? = null
    private var videoTrack: VideoTrack? = null
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var muted: Boolean = initialMuted
    @Volatile
    private var preferHd: Boolean = initialPreferHd
    @Volatile
    private var ws: WebSocket? = null
    @Volatile
    private var pc: PeerConnection? = null
    @Volatile
    private var requestedChannel: String = initialChannel
    @Volatile
    private var closed = false
    @Volatile
    private var paused = false

    private var remoteSet = false
    private var offerSent = false
    private var publisherWasOffline = false
    private var needsRenegotiate = false
    private val pendingIce = mutableListOf<IceCandidate>()
    private var connectJob: Job? = null
    private var statsJob: Job? = null

    fun attachSink(newSink: VideoSink?) {
        synchronized(sinkLock) {
            if (closed) return
            val prevAttachedSink = attachedSink
            val prevAttachedTrack = attachedTrack
            val currentTrack = videoTrack

            if (prevAttachedSink != null && prevAttachedTrack != null &&
                (prevAttachedSink !== newSink || prevAttachedTrack !== currentTrack)
            ) {
                runCatching { prevAttachedTrack.removeSink(prevAttachedSink) }
                attachedSink = null
                attachedTrack = null
            }

            sink = newSink
            if (newSink != null && currentTrack != null &&
                (attachedSink !== newSink || attachedTrack !== currentTrack)
            ) {
                runCatching {
                    currentTrack.addSink(newSink)
                    attachedSink = newSink
                    attachedTrack = currentTrack
                }
            }
        }
    }

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
        synchronized(sinkLock) {
            runCatching { audioTrack?.setEnabled(!isMuted) }
        }
    }

    fun updatePreferHd(hd: Boolean) {
        val changed = preferHd != hd
        preferHd = hd
        if (!changed || !camera.isNvr || closed || paused) return
        val channels = _state.value.channels
        if (channels.size > 1) {
            val target = WallStateLogic.preferredChannel(channels, preferHd = hd, requested = "")
            if (target.isNotBlank() && target != requestedChannel) {
                switchChannel(target)
            }
        }
    }

    fun start(channelOverride: String? = null) {
        if (closed) return
        paused = false
        if (channelOverride != null) requestedChannel = channelOverride
        connectJob?.cancel()
        connectJob = scope.launch {
            connectInternal()
        }
    }

    fun pause() {
        if (closed || paused) return
        stopPtzMove(forceSendStop = false)
        abortRecording()
        paused = true
        connectJob?.cancel()
        connectJob = null
        scope.launch {
            opMutex.withLock {
                teardownPeerOnlyLocked()
            }
            if (!closed && paused) {
                _state.update { it.copy(status = "Paused", connected = false) }
            }
        }
    }

    fun resume() {
        if (closed) return
        if (!paused && pc != null && ws != null) return
        paused = false
        start()
    }

    fun switchChannel(channelName: String) {
        if (closed) return
        stopPtzMove(forceSendStop = false)
        stopRecordingPlayback()
        paused = false
        requestedChannel = channelName
        _state.update {
            it.copy(
                activeChannel = channelName,
                status = "Switching to $channelName…",
                error = null,
                ptzState = PtzUiState(),
                recState = RecTimelineUiState(),
                // A control result belongs to the channel it was sent on.
                ctrlNotice = null,
                ctrlNoticeIsError = false,
            )
        }
        connectJob?.cancel()
        connectJob = scope.launch {
            connectInternal()
        }
    }

    private fun nextPtzReqId(): String {
        val seq = ptzReqCounter.incrementAndGet()
        return "m${System.currentTimeMillis() / 1000L}_$seq"
    }

    private fun activePtzChannel(): String? {
        val ch = _state.value.activeChannel.trim().ifBlank { requestedChannel.trim() }
        return ch.takeIf { it.isNotEmpty() }
    }

    fun sendDeviceControl(
        action: String,
        params: Map<String, Any> = emptyMap(),
    ): Boolean {
        if (closed || paused) return false
        val socket = ws
        val ch = activePtzChannel()
        val payload = runCatching {
            UdcpProtocol.buildCtrlCommandJson(
                action = action,
                reqId = nextPtzReqId(),
                channel = ch.orEmpty(),
                params = params,
            )
        }.getOrNull()
        val sent = socket != null && payload != null &&
            runCatching { socket.send(payload.toString()) }.getOrDefault(false)
        if (!sent) {
            // The chips stay on screen while the connection is down, so a tap that reached nobody has to say so.
            _state.update {
                it.copy(
                    ctrlNotice = "The control was not sent because the connection was down. Please try again.",
                    ctrlNoticeIsError = true,
                )
            }
        }
        return sent
    }

    fun clearLiveEvents() {
        _state.update { it.copy(liveEvents = emptyList()) }
    }

    private fun handleUdcpCtrlResult(res: UdcpCtrlResult) {
        _state.update { cur ->
            val nextStates = if (res.state != null) {
                val key = res.state.channel.ifBlank { res.channel }
                cur.deviceStateByChannel + (key to res.state)
            } else {
                cur.deviceStateByChannel
            }
            val notice = if (res.ok) {
                if (res.action == "get_state") cur.ctrlNotice else res.msg.ifBlank { "Control applied" }
            } else {
                UdcpProtocol.friendlyError(res.error, res.msg)
            }
            cur.copy(
                deviceStateByChannel = nextStates,
                ctrlNotice = notice,
                ctrlNoticeIsError = !res.ok,
            )
        }
    }

    private fun sendPtzCommand(
        action: String,
        dir: PtzDirection? = null,
        speed: Double? = null,
        timeoutMs: Int? = null,
        token: Int? = null,
        pan: Double? = null,
        tilt: Double? = null,
        dx: Double? = null,
        dy: Double? = null,
        allowWhenStopping: Boolean = false,
    ): Boolean {
        if (!allowWhenStopping && (closed || paused)) return false
        val socket = ws ?: return false
        val payload = runCatching {
            PtzProtocol.buildCommandJson(
                action = action,
                reqId = nextPtzReqId(),
                channel = activePtzChannel(),
                dir = dir,
                speed = speed,
                timeoutMs = timeoutMs,
                token = token,
                pan = pan,
                tilt = tilt,
                dx = dx,
                dy = dy,
            )
        }.getOrNull() ?: return false
        return runCatching { socket.send(payload.toString()) }.getOrDefault(false)
    }

    private fun cancelPtzHeartbeatOnly() {
        synchronized(ptzLock) {
            ptzMoveJob?.cancel()
            ptzMoveJob = null
            ptzActiveDir = null
        }
        _state.update { it.copy(ptzState = it.ptzState.copy(activeDir = null)) }
    }

    fun startPtzMove(dir: PtzDirection, speed: Double = PtzSpeed.NORMAL.value) {
        if (closed || paused) return
        synchronized(ptzLock) {
            ptzMoveJob?.cancel()
            ptzActiveDir = dir
            sendPtzCommand(
                action = "move",
                dir = dir,
                speed = speed,
                timeoutMs = PtzProtocol.DEFAULT_MOVE_TIMEOUT_MS,
            )
            ptzMoveJob = scope.launch {
                while (isActive && !closed && !paused) {
                    delay(PtzProtocol.MOVE_HEARTBEAT_INTERVAL_MS)
                    if (!isActive || closed || paused) break
                    val stillHolding = synchronized(ptzLock) { ptzActiveDir == dir }
                    if (!stillHolding) break
                    sendPtzCommand(
                        action = "move",
                        dir = dir,
                        speed = speed,
                        timeoutMs = PtzProtocol.DEFAULT_MOVE_TIMEOUT_MS,
                    )
                }
            }
        }
        _state.update { it.copy(ptzState = it.ptzState.copy(activeDir = dir)) }
    }

    fun stopPtzMove(forceSendStop: Boolean = true) {
        val shouldSend = synchronized(ptzLock) {
            ptzMoveJob?.cancel()
            ptzMoveJob = null
            val wasMoving = ptzActiveDir != null
            ptzActiveDir = null
            forceSendStop || wasMoving
        }
        _state.update { it.copy(ptzState = it.ptzState.copy(activeDir = null)) }
        if (shouldSend) {
            sendPtzCommand(action = "stop", allowWhenStopping = true)
        }
    }

    fun requestPtzStatus() {
        sendPtzCommand(action = "status")
    }

    fun ptzHome(speed: Double = 0.8) {
        cancelPtzHeartbeatOnly()
        sendPtzCommand(action = "home", speed = speed)
    }

    fun ptzSetHome() {
        sendPtzCommand(action = "set_home")
    }

    fun ptzPresetList() {
        sendPtzCommand(action = "preset_list")
    }

    fun ptzPresetGoto(token: Int, speed: Double = 0.8) {
        cancelPtzHeartbeatOnly()
        sendPtzCommand(action = "preset_goto", token = token, speed = speed)
    }

    fun ptzPresetSet(token: Int? = null) {
        sendPtzCommand(action = "preset_set", token = token)
    }

    fun ptzPresetRemove(token: Int) {
        sendPtzCommand(action = "preset_remove", token = token)
    }

    fun ptzCalibrate() {
        cancelPtzHeartbeatOnly()
        sendPtzCommand(action = "calibrate")
    }

    fun ptzCalibrateAbort() {
        sendPtzCommand(action = "calibrate_abort")
    }

    fun ptzAbs(pan: Double, tilt: Double, speed: Double = 0.8) {
        cancelPtzHeartbeatOnly()
        sendPtzCommand(action = "abs", pan = pan, tilt = tilt, speed = speed)
    }

    fun ptzRel(dx: Double, dy: Double, speed: Double = PtzSpeed.NORMAL.value) {
        cancelPtzHeartbeatOnly()
        sendPtzCommand(action = "rel", dx = dx, dy = dy, speed = speed)
    }

    private fun handlePtzResult(res: PtzResult) {
        val curChannel = _state.value.activeChannel
        if (res.channel.isNotBlank() && curChannel.isNotBlank() && res.channel != curChannel) return

        val notice: String?
        val isErr: Boolean
        if (!res.ok) {
            notice = PtzProtocol.friendlyError(res.error, res.msg)
            isErr = true
        } else {
            isErr = false
            notice = when (res.action) {
                "set_home" -> res.msg.ifBlank { "Home position saved" }
                "preset_set" -> res.msg.ifBlank {
                    if (res.token != null) "Saved Preset ${res.token}" else "Preset saved"
                }
                "preset_remove" -> res.msg.ifBlank {
                    if (res.token != null) "Deleted Preset ${res.token}" else "Preset deleted"
                }
                "calibrate" -> res.msg.ifBlank { "Calibration started…" }
                "calibrate_abort" -> res.msg.ifBlank { "Calibration stopped" }
                else -> null
            }
        }

        val seq = if (notice != null) ptzNoticeCounter.incrementAndGet() else null
        _state.update { st ->
            val prev = st.ptzState
            val nextCal = when {
                res.calibrating != null -> res.calibrating
                !res.ok && res.error == "calibrating" -> true
                res.ok && res.action == "calibrate" -> true
                res.ok && res.action == "calibrate_abort" -> false
                else -> prev.calibrating
            }
            st.copy(
                ptzState = prev.copy(
                    pan = res.pan ?: prev.pan,
                    tilt = res.tilt ?: prev.tilt,
                    calibrating = nextCal,
                    presets = res.presets ?: prev.presets,
                    statusNotice = notice ?: prev.statusNotice,
                    noticeIsError = if (notice != null) isErr else prev.noticeIsError,
                    noticeSeq = seq ?: prev.noticeSeq,
                )
            )
        }

        if (seq != null) {
            ptzNoticeJob?.cancel()
            ptzNoticeJob = scope.launch {
                delay(2800L)
                _state.update { st ->
                    if (st.ptzState.noticeSeq == seq) {
                        st.copy(ptzState = st.ptzState.copy(statusNotice = null))
                    } else {
                        st
                    }
                }
            }
        }

        if (res.ok && (res.action == "preset_set" || res.action == "preset_remove") && res.presets == null) {
            requestPtzStatus()
        }
    }

    // -------------------------------------------------------------------------
    // Remote NVR Recording Timeline & Clip Playback ("fuss-rec" P2P DC + Relay)
    // -------------------------------------------------------------------------

    private fun nextRecReqId(prefix: String): String {
        val seq = recReqCounter.incrementAndGet()
        return "$prefix$seq"
    }

    private fun activeRecChannel(): String {
        return _state.value.activeChannel.trim().ifBlank { requestedChannel.trim() }
    }

    private fun postRecNotice(message: String, isError: Boolean, autoClearMs: Long = 3500L) {
        val seq = recNoticeCounter.incrementAndGet()
        _state.update { st ->
            st.copy(
                recState = st.recState.copy(
                    statusNotice = message,
                    noticeIsError = isError,
                    noticeSeq = seq,
                )
            )
        }
        recNoticeJob?.cancel()
        if (autoClearMs > 0L) {
            recNoticeJob = scope.launch {
                delay(autoClearMs)
                _state.update { st ->
                    if (st.recState.noticeSeq == seq) {
                        st.copy(recState = st.recState.copy(statusNotice = null))
                    } else st
                }
            }
        }
    }

    /** Shows [message] in the recording timeline, as the client's own notices are. */
    fun postRecordingNotice(message: String, isError: Boolean) {
        postRecNotice(message, isError)
    }

    private fun pruneStaleClipFiles() {
        runCatching {
            val cutoff = System.currentTimeMillis() - 3_600_000L
            recClipsDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("rec_") && f.lastModified() < cutoff) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    private fun sendTextOverDataChannel(dc: DataChannel, text: String): Boolean {
        if (dc.state() != DataChannel.State.OPEN) return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        return runCatching {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        }.getOrDefault(false)
    }

    private fun sendRecAbortWire(reqId: String, viaRelay: Boolean) {
        if (reqId.isBlank()) return
        val payload = RecProtocol.buildRecAbortJson(reqId).toString()
        if (viaRelay) {
            runCatching { recRelayWs?.send(payload) }
        } else {
            val dc = recDataChannel
            if (dc != null) {
                sendTextOverDataChannel(dc, payload)
            }
        }
    }

    private fun abortActiveTransferLocked(sendWireAbort: Boolean) {
        val transfer = activeRecTransfer ?: return
        activeRecTransfer = null
        runCatching { transfer.stream?.close() }
        transfer.stream = null
        runCatching { transfer.file.delete() }
        if (sendWireAbort) {
            sendRecAbortWire(transfer.reqId, transfer.viaRelay)
        }
    }

    private fun closeRecRelayLocked() {
        recRelayConnectJob?.cancel()
        recRelayConnectJob = null
        recRelayOpen = false
        recRelayChannel = ""
        val oldRelay = recRelayWs
        recRelayWs = null
        runCatching { oldRelay?.close(1000, "closed") }
    }

    private fun deleteAllPlaybackFilesLocked() {
        while (activePlaybackFiles.isNotEmpty()) {
            runCatching { activePlaybackFiles.removeFirst().delete() }
        }
    }

    private fun deleteExportedFileLocked() {
        runCatching { lastExportedFile?.delete() }
        lastExportedFile = null
    }

    private fun attachRecDataChannel(dc: DataChannel, ownerPeer: PeerConnection) {
        recDataChannel = dc
        val initialOpen = dc.state() == DataChannel.State.OPEN
        _state.update { st ->
            st.copy(
                recState = st.recState.copy(
                    dataChannelOpen = initialOpen,
                    transportMode = when {
                        initialOpen -> RecTransportMode.P2P_DC
                        recRelayOpen -> RecTransportMode.VIP_RELAY
                        else -> RecTransportMode.CONNECTING
                    },
                )
            )
        }
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}

            override fun onStateChange() {
                if (closed || ownerPeer !== pc || dc !== recDataChannel) return
                val open = dc.state() == DataChannel.State.OPEN
                _state.update { st ->
                    st.copy(
                        recState = st.recState.copy(
                            dataChannelOpen = open,
                            transportMode = when {
                                open -> RecTransportMode.P2P_DC
                                recRelayOpen -> RecTransportMode.VIP_RELAY
                                else -> RecTransportMode.CONNECTING
                            },
                        )
                    )
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (closed || ownerPeer !== pc || dc !== recDataChannel) return
                val bb = buffer.data
                val bytes = ByteArray(bb.remaining())
                bb.get(bytes)
                if (buffer.binary) {
                    handleRecBinaryFrame(bytes)
                } else {
                    handleRecTextMessage(String(bytes, Charsets.UTF_8))
                }
            }
        })
    }

    fun requestRecDays() {
        if (closed || paused) return
        val channel = activeRecChannel()
        val reqId = nextRecReqId("rd")
        val payload = RecProtocol.buildRecDaysJson(
            reqId = reqId,
            channel = channel,
            tzOffsetMin = RecProtocol.localTzOffsetMin(),
        ).toString()

        _state.update { st ->
            st.copy(recState = st.recState.copy(loadingDays = true))
        }

        val socket = ws
        val sent = if (socket != null) {
            runCatching { socket.send(payload) }.getOrDefault(false)
        } else false

        if (!sent) {
            val relay = recRelayWs
            val sentRelay = if (relay != null && recRelayOpen) {
                runCatching { relay.send(payload) }.getOrDefault(false)
            } else false
            if (!sentRelay) {
                _state.update { st -> st.copy(recState = st.recState.copy(loadingDays = false)) }
                postRecNotice("Waiting for signaling connection…", isError = true)
            }
        }
    }

    fun requestRecTimeline(date: String) {
        if (closed || paused) return
        val cleanDate = date.trim()
        if (cleanDate.isEmpty()) return
        val channel = activeRecChannel()
        val reqId = nextRecReqId("rt")
        val payload = RecProtocol.buildRecTimelineJson(
            reqId = reqId,
            channel = channel,
            date = cleanDate,
            tzOffsetMin = RecProtocol.localTzOffsetMin(),
        ).toString()

        _state.update { st ->
            st.copy(
                recState = st.recState.copy(
                    loadingTimeline = true,
                    selectedDate = cleanDate,
                )
            )
        }

        val socket = ws
        val sent = if (socket != null) {
            runCatching { socket.send(payload) }.getOrDefault(false)
        } else false

        if (!sent) {
            val relay = recRelayWs
            val sentRelay = if (relay != null && recRelayOpen) {
                runCatching { relay.send(payload) }.getOrDefault(false)
            } else false
            if (!sentRelay) {
                _state.update { st -> st.copy(recState = st.recState.copy(loadingTimeline = false)) }
                postRecNotice("Waiting for signaling connection…", isError = true)
            }
        }
    }

    fun playRecording(
        startIso: String,
        durationSec: Double = RecProtocol.DEFAULT_PLAY_DURATION_SEC,
        withAudio: Boolean = true,
        download: Boolean = false,
    ) {
        if (closed || paused) return
        val cleanStart = startIso.trim()
        val startMs = RecProtocol.parseIso8601UtcMs(cleanStart) ?: return
        val channel = activeRecChannel()
        val reqId = nextRecReqId(if (download) "dx" else "p")
        val payload = RecProtocol.buildRecPlayJson(
            reqId = reqId,
            channel = channel,
            startIso = cleanStart,
            durationSec = durationSec,
            audio = withAudio,
            download = download,
        ).toString()

        val clipFile = File(recClipsDir, "rec_${reqId}_${System.currentTimeMillis()}.mp4")
        val outStream = runCatching { BufferedOutputStream(FileOutputStream(clipFile), 32 * 1024) }.getOrNull()
        if (outStream == null) {
            postRecNotice("Unable to create local cache file for clip", isError = true)
            return
        }

        val transfer = ActiveRecTransfer(
            reqId = reqId,
            channel = channel,
            startIso = cleanStart,
            startEpochMs = startMs,
            durationSec = durationSec,
            isDownload = download,
            file = clipFile,
            stream = outStream,
            viaRelay = false,
            hasAudio = withAudio,
        )

        synchronized(recLock) {
            abortActiveTransferLocked(sendWireAbort = true)
            activeRecTransfer = transfer
        }

        _state.update { st ->
            st.copy(
                recState = st.recState.copy(
                    loadingClip = if (!download) true else st.recState.loadingClip,
                    exportingClip = if (download) true else st.recState.exportingClip,
                    isPlayingRecording = if (!download) true else st.recState.isPlayingRecording,
                    downloadProgressBytes = 0L,
                    statusNotice = null,
                )
            )
        }

        // Primary ($0 egress): WebRTC P2P DataChannel "fuss-rec"
        val dc = recDataChannel
        if (dc != null && dc.state() == DataChannel.State.OPEN && sendTextOverDataChannel(dc, payload)) {
            _state.update { st ->
                st.copy(recState = st.recState.copy(transportMode = RecTransportMode.P2P_DC))
            }
            return
        }

        // Fallback: VIP WS Relay (/v1/relay/:cam_id)
        synchronized(recLock) {
            if (activeRecTransfer?.reqId == reqId) {
                transfer.viaRelay = true
            }
        }
        sendRecOverRelayFallback(channel = channel, reqId = reqId, payload = payload, isDownload = download)
    }

    private fun sendRecOverRelayFallback(
        channel: String,
        reqId: String,
        payload: String,
        isDownload: Boolean,
    ) {
        val existingRelay = synchronized(recLock) {
            if (recRelayOpen && recRelayWs != null && recRelayChannel == channel) recRelayWs else null
        }
        if (existingRelay != null && runCatching { existingRelay.send(payload) }.getOrDefault(false)) {
            _state.update { st ->
                st.copy(recState = st.recState.copy(transportMode = RecTransportMode.VIP_RELAY))
            }
            return
        }

        recRelayConnectJob?.cancel()
        recRelayConnectJob = scope.launch {
            try {
                val ticket = api.mintRelayTicket(camera.camId, channel)
                if (closed || paused) return@launch
                val url = api.buildRelayWsUrl(camera.camId, ticket, channel)
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "FussCamApp/1.1 (Android; Mobile)")
                    .build()

                synchronized(recLock) {
                    closeRecRelayLocked()
                    recRelayChannel = channel
                }

                val newRelay = api.http.newWebSocket(req, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (closed || paused || webSocket !== recRelayWs) {
                            runCatching { webSocket.close(1000, "stale") }
                            return
                        }
                        recRelayOpen = true
                        _state.update { st ->
                            st.copy(recState = st.recState.copy(transportMode = RecTransportMode.VIP_RELAY))
                        }
                        val stillPending = synchronized(recLock) { activeRecTransfer?.reqId == reqId }
                        if (stillPending) {
                            runCatching { webSocket.send(payload) }
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (closed || paused || webSocket !== recRelayWs) return
                        handleRecTextMessage(text)
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (closed || paused || webSocket !== recRelayWs) return
                        handleRecBinaryFrame(bytes.toByteArray())
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        val failedRelayTransfer = synchronized(recLock) {
                            if (webSocket !== recRelayWs) return@synchronized false
                            recRelayWs = null
                            recRelayOpen = false
                            recRelayChannel = ""
                            val active = activeRecTransfer
                            if (active != null && active.viaRelay) {
                                abortActiveTransferLocked(sendWireAbort = false)
                                true
                            } else false
                        }
                        if (failedRelayTransfer) {
                            _state.update { st ->
                                st.copy(
                                    recState = st.recState.copy(
                                        loadingClip = false,
                                        exportingClip = false,
                                    )
                                )
                            }
                            postRecNotice(
                                reason.ifBlank { "Recording relay closed" },
                                isError = true,
                            )
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val failedRelayTransfer = synchronized(recLock) {
                            if (webSocket !== recRelayWs) return@synchronized false
                            recRelayWs = null
                            recRelayOpen = false
                            recRelayChannel = ""
                            val active = activeRecTransfer
                            if (active != null && active.viaRelay) {
                                abortActiveTransferLocked(sendWireAbort = false)
                                true
                            } else false
                        }
                        if (failedRelayTransfer && !closed) {
                            _state.update { st ->
                                st.copy(
                                    recState = st.recState.copy(
                                        loadingClip = false,
                                        exportingClip = false,
                                    )
                                )
                            }
                            postRecNotice(t.message ?: "Recording relay failed", isError = true)
                        }
                    }
                })
                synchronized(recLock) {
                    if (closed || paused) {
                        runCatching { newRelay.close(1000, "closed") }
                    } else {
                        recRelayWs = newRelay
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (apiErr: ApiException) {
                synchronized(recLock) {
                    if (activeRecTransfer?.reqId == reqId) {
                        abortActiveTransferLocked(sendWireAbort = false)
                    }
                }
                if (apiErr.statusCode == 401) {
                    onUnauthorized()
                    return@launch
                }
                _state.update { st ->
                    st.copy(
                        recState = st.recState.copy(
                            loadingClip = if (!isDownload) false else st.recState.loadingClip,
                            exportingClip = if (isDownload) false else st.recState.exportingClip,
                            isPlayingRecording = if (!isDownload && st.recState.activeClipPath == null) false else st.recState.isPlayingRecording,
                        )
                    )
                }
                val friendly = if (apiErr.statusCode == 403 || apiErr.statusCode == 429) {
                    // Relay was only the stand-in here: the recording normally travels over the live connection.
                    // Say what to do, and keep the server's reason for refusing relay visible.
                    "The live connection is not ready yet, and relay could not be used instead. " +
                        "Wait for Live, then try again. (${apiErr.errorCode.trim().take(48)})"
                } else {
                    RecProtocol.friendlyError(apiErr.errorCode, apiErr.message.orEmpty())
                }
                postRecNotice(friendly, isError = true)
            } catch (t: Throwable) {
                synchronized(recLock) {
                    if (activeRecTransfer?.reqId == reqId) {
                        abortActiveTransferLocked(sendWireAbort = false)
                    }
                }
                _state.update { st ->
                    st.copy(
                        recState = st.recState.copy(
                            loadingClip = if (!isDownload) false else st.recState.loadingClip,
                            exportingClip = if (isDownload) false else st.recState.exportingClip,
                            isPlayingRecording = if (!isDownload && st.recState.activeClipPath == null) false else st.recState.isPlayingRecording,
                        )
                    )
                }
                postRecNotice(t.message ?: "Unable to fetch recording", isError = true)
            }
        }
    }

    fun abortRecording() {
        synchronized(recLock) {
            abortActiveTransferLocked(sendWireAbort = true)
        }
        _state.update { st ->
            st.copy(
                recState = st.recState.copy(
                    loadingClip = false,
                    exportingClip = false,
                    downloadProgressBytes = 0L,
                )
            )
        }
    }

    fun stopRecordingPlayback() {
        synchronized(recLock) {
            abortActiveTransferLocked(sendWireAbort = true)
            closeRecRelayLocked()
            deleteAllPlaybackFilesLocked()
        }
        _state.update { st ->
            st.copy(
                recState = st.recState.copy(
                    loadingClip = false,
                    isPlayingRecording = false,
                    activeClipPath = null,
                    activeClipStartIso = null,
                    activeClipStartEpochMs = null,
                    activeClipDurationSec = 0.0,
                    activeClipHasAudio = false,
                    downloadProgressBytes = 0L,
                    transportMode = if (st.recState.dataChannelOpen) RecTransportMode.P2P_DC else RecTransportMode.CONNECTING,
                )
            )
        }
    }

    private fun handleRecDaysResult(res: RecDaysResult) {
        val curCh = activeRecChannel()
        if (res.channel.isNotBlank() && curCh.isNotBlank() && res.channel != curCh) return

        if (!res.ok) {
            _state.update { st -> st.copy(recState = st.recState.copy(loadingDays = false)) }
            postRecNotice(RecProtocol.friendlyError(res.error), isError = true)
            return
        }

        val allowedDates = RecProtocol.filterDatesForWindow(res.dates, camera.recWindow)
        val prevSelected = _state.value.recState.selectedDate
        val nextDate = when {
            prevSelected != null && prevSelected in allowedDates -> prevSelected
            else -> allowedDates.firstOrNull()
        }

        _state.update { st ->
            st.copy(
                recState = st.recState.copy(
                    loadingDays = false,
                    availableDates = res.dates,
                    selectedDate = nextDate,
                    totalSpans = res.totalSpans,
                    spans = if (nextDate == null) emptyList() else st.recState.spans,
                )
            )
        }

        if (nextDate != null) {
            requestRecTimeline(nextDate)
        }
    }

    private fun handleRecTimelineResult(res: RecTimelineResult) {
        val curCh = activeRecChannel()
        if (res.channel.isNotBlank() && curCh.isNotBlank() && res.channel != curCh) return

        if (!res.ok) {
            _state.update { st -> st.copy(recState = st.recState.copy(loadingTimeline = false)) }
            postRecNotice(RecProtocol.friendlyError(res.error), isError = true)
            return
        }

        _state.update { st ->
            val currentSel = st.recState.selectedDate
            if (currentSel != null && res.date.isNotBlank() && currentSel != res.date) {
                return@update st
            }
            st.copy(
                recState = st.recState.copy(
                    loadingTimeline = false,
                    selectedDate = res.date.ifBlank { currentSel },
                    spans = res.spans,
                )
            )
        }
    }

    private fun handleRecTextMessage(text: String) {
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (msg.optString("type")) {
            "rec_days_result" -> handleRecDaysResult(RecProtocol.parseRecDaysResult(msg))
            "rec_timeline_result" -> handleRecTimelineResult(RecProtocol.parseRecTimelineResult(msg))
            "rec_meta" -> {
                val meta = RecProtocol.parseRecMeta(msg)
                synchronized(recLock) {
                    val active = activeRecTransfer ?: return
                    if (meta.reqId.isNotBlank() && meta.reqId != active.reqId) return
                    if (meta.startIso.isNotBlank()) {
                        active.startIso = meta.startIso
                        RecProtocol.parseIso8601UtcMs(meta.startIso)?.let { active.startEpochMs = it }
                    }
                    if (meta.durationSec > 0.0) {
                        active.durationSec = meta.durationSec
                    }
                    active.hasAudio = meta.hasAudio
                }
            }
            "rec_end" -> {
                val reqId = if (msg.isNull("req_id")) "" else msg.optString("req_id", "").trim()
                val aborted = msg.optBoolean("aborted", false)
                var finished: ActiveRecTransfer? = null
                synchronized(recLock) {
                    val active = activeRecTransfer ?: return
                    if (reqId.isNotBlank() && reqId != active.reqId) return
                    activeRecTransfer = null
                    runCatching { active.stream?.flush() }
                    runCatching { active.stream?.close() }
                    active.stream = null
                    if (aborted || active.bytesWritten <= 0L) {
                        runCatching { active.file.delete() }
                    } else if (active.isDownload) {
                        val prev = lastExportedFile
                        lastExportedFile = active.file
                        if (prev != null && prev != active.file) {
                            runCatching { prev.delete() }
                        }
                    } else {
                        activePlaybackFiles.addLast(active.file)
                        while (activePlaybackFiles.size > 2) {
                            runCatching { activePlaybackFiles.removeFirst().delete() }
                        }
                    }
                    finished = active
                }
                val done = finished ?: return
                if (aborted) {
                    _state.update { st ->
                        st.copy(
                            recState = st.recState.copy(
                                loadingClip = if (!done.isDownload) false else st.recState.loadingClip,
                                exportingClip = if (done.isDownload) false else st.recState.exportingClip,
                            )
                        )
                    }
                } else if (done.bytesWritten <= 0L) {
                    _state.update { st ->
                        st.copy(
                            recState = st.recState.copy(
                                loadingClip = if (!done.isDownload) false else st.recState.loadingClip,
                                exportingClip = if (done.isDownload) false else st.recState.exportingClip,
                                isPlayingRecording = if (!done.isDownload && st.recState.activeClipPath == null) false else st.recState.isPlayingRecording,
                            )
                        )
                    }
                    postRecNotice("No recorded clip available at that time", isError = true)
                } else if (done.isDownload) {
                    val seq = recExportSeqCounter.incrementAndGet()
                    _state.update { st ->
                        st.copy(
                            recState = st.recState.copy(
                                exportingClip = false,
                                exportedClipPath = done.file.absolutePath,
                                exportSeq = seq,
                                downloadProgressBytes = done.bytesWritten,
                            )
                        )
                    }
                    postRecNotice("Clip ready (${RecProtocol.formatBytes(done.bytesWritten)})", isError = false)
                } else {
                    val seq = recClipSeqCounter.incrementAndGet()
                    _state.update { st ->
                        st.copy(
                            recState = st.recState.copy(
                                loadingClip = false,
                                isPlayingRecording = true,
                                activeClipPath = done.file.absolutePath,
                                activeClipStartIso = done.startIso,
                                activeClipStartEpochMs = done.startEpochMs,
                                activeClipDurationSec = done.durationSec,
                                activeClipHasAudio = done.hasAudio,
                                activeClipSeq = seq,
                                downloadProgressBytes = done.bytesWritten,
                            )
                        )
                    }
                }
            }
            "rec_error" -> {
                val reqId = if (msg.isNull("req_id")) "" else msg.optString("req_id", "").trim()
                val errCode = if (msg.isNull("error")) "" else msg.optString("error", "").trim()
                var matchedDownload = false
                synchronized(recLock) {
                    val active = activeRecTransfer
                    if (active != null && (reqId.isBlank() || reqId == active.reqId)) {
                        matchedDownload = active.isDownload
                        abortActiveTransferLocked(sendWireAbort = false)
                    }
                }
                _state.update { st ->
                    st.copy(
                        recState = st.recState.copy(
                            loadingClip = if (!matchedDownload) false else st.recState.loadingClip,
                            exportingClip = if (matchedDownload) false else st.recState.exportingClip,
                            isPlayingRecording = if (!matchedDownload && st.recState.activeClipPath == null) false else st.recState.isPlayingRecording,
                        )
                    )
                }
                postRecNotice(RecProtocol.friendlyError(errCode), isError = true)
            }
        }
    }

    private fun handleRecBinaryFrame(data: ByteArray) {
        val frame = RecProtocol.parseFrpbFrame(data) ?: return
        var exceededLimit = false
        var reportBytes: Long? = null
        var isDownload = false
        synchronized(recLock) {
            val active = activeRecTransfer ?: return
            if (frame.reqId != active.reqId) return
            isDownload = active.isDownload
            val nextTotal = active.bytesWritten + frame.payload.size.toLong()
            if (nextTotal > RecProtocol.MAX_CLIP_BYTES) {
                exceededLimit = true
                abortActiveTransferLocked(sendWireAbort = true)
            } else {
                val ok = runCatching {
                    active.stream?.write(frame.payload)
                    true
                }.getOrDefault(false)
                if (!ok) {
                    abortActiveTransferLocked(sendWireAbort = true)
                    exceededLimit = true
                } else {
                    active.bytesWritten = nextTotal
                    if (nextTotal - active.lastReportedBytes >= 65_536L) {
                        active.lastReportedBytes = nextTotal
                        reportBytes = nextTotal
                    }
                }
            }
        }
        if (exceededLimit) {
            _state.update { st ->
                st.copy(
                    recState = st.recState.copy(
                        loadingClip = if (!isDownload) false else st.recState.loadingClip,
                        exportingClip = if (isDownload) false else st.recState.exportingClip,
                    )
                )
            }
            postRecNotice("Clip exceeded 32 MB limit", isError = true)
        } else if (reportBytes != null) {
            val bytes = reportBytes!!
            _state.update { st ->
                st.copy(recState = st.recState.copy(downloadProgressBytes = bytes))
            }
        }
    }

    private suspend fun connectInternal() {
        opMutex.withLock {
            if (closed || paused || !currentCoroutineContext().isActive) return
            teardownPeerOnlyLocked()
            _state.value = _state.value.copy(status = "Negotiating P2P…", connected = false, error = null)
            try {
                val ice = api.fetchIceServers(camera.camId)
                if (closed || paused || !currentCoroutineContext().isActive) return

                val ticket = api.mintSignalTicket(camera.camId)
                if (closed || paused || !currentCoroutineContext().isActive) return

                val signalUrl = api.buildSignalWsUrl(camera.camId, ticket)
                val (_, factory) = WebRtcRuntime.ensure(context)
                if (closed || paused || !currentCoroutineContext().isActive) return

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

                val peerRef = AtomicReference<PeerConnection?>(null)
                val peer = factory.createPeerConnection(cfg, object : PeerConnection.Observer {
                    override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                    override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                        val selfPeer = peerRef.get()
                        if (closed || paused || selfPeer == null || selfPeer !== pc) return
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
                        val selfPeer = peerRef.get()
                        if (c == null || closed || paused || selfPeer == null || selfPeer !== pc) return
                        val candObj = JSONObject()
                            .put("candidate", c.sdp)
                            .put("sdpMid", c.sdpMid)
                            .put("sdpMLineIndex", c.sdpMLineIndex)
                        ws?.send(JSONObject().put("type", "ice").put("candidate", candObj).toString())
                    }

                    override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
                    override fun onAddStream(p0: MediaStream?) {}
                    override fun onRemoveStream(p0: MediaStream?) {}
                    override fun onDataChannel(dc: DataChannel?) {
                        val selfPeer = peerRef.get()
                        if (dc == null || closed || paused || selfPeer == null || selfPeer !== pc) return
                        if (dc.label() == RecProtocol.DATA_CHANNEL_LABEL && recDataChannel == null) {
                            attachRecDataChannel(dc, selfPeer)
                        }
                    }
                    override fun onRenegotiationNeeded() {}
                    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                        val selfPeer = peerRef.get()
                        if (closed || paused || selfPeer == null || selfPeer !== pc) return
                        val track = receiver?.track() ?: return
                        synchronized(sinkLock) {
                            if (closed || selfPeer !== pc) return
                            when (track) {
                                is VideoTrack -> {
                                    track.setEnabled(true)
                                    val oldTrack = attachedTrack
                                    val oldSink = attachedSink
                                    if (oldTrack != null && oldSink != null && oldTrack !== track) {
                                        runCatching { oldTrack.removeSink(oldSink) }
                                        attachedTrack = null
                                        attachedSink = null
                                    }
                                    videoTrack = track
                                    val currentSink = sink
                                    if (currentSink != null) {
                                        runCatching {
                                            track.addSink(currentSink)
                                            attachedTrack = track
                                            attachedSink = currentSink
                                        }
                                    }
                                }
                                is AudioTrack -> {
                                    track.setEnabled(!muted)
                                    audioTrack = track
                                }
                            }
                        }
                    }
                }) ?: error("Failed to create PeerConnection")

                peerRef.set(peer)
                if (closed || paused || !currentCoroutineContext().isActive) {
                    runCatching { peer.close() }
                    runCatching { peer.dispose() }
                    return
                }

                peer.addTransceiver(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
                )
                peer.addTransceiver(
                    MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
                )

                pc = peer

                // Create ordered "fuss-rec" DataChannel BEFORE createOffer() so SDP includes SCTP m=application
                val recDcInit = DataChannel.Init().apply {
                    ordered = true
                }
                val createdRecDc = runCatching {
                    peer.createDataChannel(RecProtocol.DATA_CHANNEL_LABEL, recDcInit)
                }.getOrNull()
                if (createdRecDc != null) {
                    attachRecDataChannel(createdRecDc, peer)
                }

                synchronized(signalLock) {
                    remoteSet = false
                    offerSent = false
                    publisherWasOffline = false
                    needsRenegotiate = false
                    pendingIce.clear()
                }

                val req = Request.Builder()
                    .url(signalUrl)
                    .header("User-Agent", "FussCamApp/1.1 (Android; Mobile)")
                    .build()

                val socket = api.http.newWebSocket(req, object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (closed || paused || webSocket !== ws || peer !== pc) return
                        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
                        when (msg.optString("type")) {
                            "nvr_channels" -> {
                                val parsed = PtzProtocol.parseNvrChannels(msg.optJSONArray("channels"))
                                val chosen = WallStateLogic.preferredChannel(parsed, preferHd, requestedChannel)
                                requestedChannel = chosen
                                _state.update { it.copy(channels = parsed, activeChannel = chosen) }
                                val shouldOffer = synchronized(signalLock) { !offerSent }
                                if (shouldOffer && chosen.isNotBlank()) {
                                    sendOfferNow(peer, webSocket, chosen)
                                }
                            }
                            "ptz_caps" -> {
                                val caps = PtzProtocol.parsePtzCaps(msg)
                                _state.update { it.copy(ptzCaps = caps) }
                            }
                            "ptz_result" -> {
                                val res = PtzProtocol.parsePtzResult(msg)
                                handlePtzResult(res)
                            }
                            "device_caps" -> {
                                val caps = UdcpProtocol.parseDeviceCaps(msg)
                                _state.update { it.copy(deviceCapsByChannel = it.deviceCapsByChannel + (caps.channel to caps)) }
                            }
                            "device_state" -> {
                                val st = UdcpProtocol.parseDeviceState(msg)
                                _state.update { it.copy(deviceStateByChannel = it.deviceStateByChannel + (st.channel to st)) }
                            }
                            "device_ctrl_result" -> {
                                handleUdcpCtrlResult(UdcpProtocol.parseCtrlResult(msg))
                            }
                            "cam_event" -> {
                                val ev = UdcpProtocol.parseCamEvent(msg)
                                _state.update { it.copy(liveEvents = (listOf(ev) + it.liveEvents).take(20)) }
                            }
                            "rec_days_result" -> {
                                handleRecDaysResult(RecProtocol.parseRecDaysResult(msg))
                            }
                            "rec_timeline_result" -> {
                                handleRecTimelineResult(RecProtocol.parseRecTimelineResult(msg))
                            }
                            "welcome", "presence" -> {
                                val pubOnline = msg.optBoolean("publisher_online", false)
                                if (pubOnline) {
                                    var shouldRenegotiate = false
                                    var shouldOffer = false
                                    synchronized(signalLock) {
                                        if (needsRenegotiate || (publisherWasOffline && offerSent)) {
                                            shouldRenegotiate = true
                                            needsRenegotiate = false
                                            publisherWasOffline = false
                                        } else {
                                            publisherWasOffline = false
                                            shouldOffer = !offerSent
                                        }
                                    }
                                    if (shouldRenegotiate) {
                                        start()
                                    } else if (camera.isNvr && requestedChannel.isBlank()) {
                                        webSocket.send(JSONObject().put("type", "list_channels").toString())
                                    } else if (shouldOffer) {
                                        sendOfferNow(peer, webSocket, requestedChannel)
                                    }
                                } else {
                                    cancelPtzHeartbeatOnly()
                                    synchronized(signalLock) {
                                        publisherWasOffline = true
                                        if (offerSent) needsRenegotiate = true
                                    }
                                    _state.update { it.copy(status = "Camera Standby", connected = false) }
                                }
                            }
                            "answer" -> {
                                val sdp = if (msg.isNull("sdp")) "" else msg.optString("sdp", "")
                                if (sdp.isNotBlank()) {
                                    peer.setRemoteDescription(
                                        SimpleSdpObserver(onSetOk = {
                                            if (closed || peer !== pc) return@SimpleSdpObserver
                                            val queued = synchronized(signalLock) {
                                                remoteSet = true
                                                val copy = pendingIce.toList()
                                                pendingIce.clear()
                                                copy
                                            }
                                            queued.forEach { cand ->
                                                if (!closed && peer === pc) {
                                                    runCatching { peer.addIceCandidate(cand) }
                                                }
                                            }
                                        }),
                                        SessionDescription(SessionDescription.Type.ANSWER, sdp),
                                    )
                                }
                            }
                            "ice" -> {
                                val co = msg.optJSONObject("candidate") ?: return
                                val candStr = if (co.isNull("candidate")) "" else co.optString("candidate", "")
                                if (candStr.isBlank()) return
                                val cand = IceCandidate(
                                    if (co.isNull("sdpMid")) "0" else co.optString("sdpMid", "0"),
                                    co.optInt("sdpMLineIndex", 0),
                                    candStr,
                                )
                                val addNow = synchronized(signalLock) {
                                    if (!remoteSet) {
                                        if (pendingIce.size < 128) pendingIce.add(cand)
                                        false
                                    } else {
                                        true
                                    }
                                }
                                if (addNow && !closed && peer === pc) {
                                    runCatching { peer.addIceCandidate(cand) }
                                }
                            }
                            "error" -> {
                                val errCode = if (msg.isNull("error")) "" else msg.optString("error", "")
                                val errMsg = if (errCode.isBlank()) "Signaling error" else ApiErrors.friendly(errCode)
                                _state.value = _state.value.copy(
                                    error = errMsg,
                                    connected = false,
                                )
                            }
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (closed || webSocket !== ws) return
                        cancelPtzHeartbeatOnly()
                        if (code == 4003 || code == 4029) {
                            _state.update {
                                it.copy(
                                    status = "Disconnected",
                                    connected = false,
                                    error = reason.ifBlank {
                                        if (code == 4029) "Monthly relay cap reached" else "Access revoked"
                                    },
                                )
                            }
                            scope.launch {
                                opMutex.withLock {
                                    if (ws === webSocket) teardownPeerOnlyLocked()
                                }
                            }
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (closed || paused || webSocket !== ws) return
                        cancelPtzHeartbeatOnly()
                        // When the server refuses the connection it says why in the reply; a dropped network says nothing.
                        val refusal = response?.let { r ->
                            runCatching { JSONObject(r.peekBody(4096).string()).optString("error", "") }.getOrDefault("")
                        }.orEmpty()
                        val reason = if (refusal.isNotBlank()) {
                            ApiErrors.friendly(refusal, statusCode = response?.code ?: 0)
                        } else {
                            ApiErrors.describe(t, "The connection to the camera failed")
                        }
                        _state.update {
                            it.copy(
                                status = "Signal offline",
                                connected = false,
                                error = reason,
                            )
                        }
                    }
                })
                ws = socket

                startStatsLoop(peer)
            } catch (ce: CancellationException) {
                throw ce
            } catch (apiErr: ApiException) {
                if (apiErr.statusCode == 401) {
                    teardownPeerOnlyLocked()
                    onUnauthorized()
                    return
                }
                if (!closed && !paused) {
                    _state.value = _state.value.copy(
                        status = "Error",
                        connected = false,
                        error = ApiErrors.describe(apiErr, "Failed to start stream"),
                    )
                }
            } catch (t: Throwable) {
                if (!closed && !paused) {
                    _state.value = _state.value.copy(
                        status = "Error",
                        connected = false,
                        error = ApiErrors.describe(t, "Failed to start stream"),
                    )
                }
            }
        }
    }

    private fun sendOfferNow(peer: PeerConnection, webSocket: WebSocket, channel: String) {
        synchronized(signalLock) {
            if (offerSent || closed || paused || peer !== pc || webSocket !== ws) return
            offerSent = true
        }
        peer.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null || closed || paused || peer !== pc || webSocket !== ws) return
                peer.setLocalDescription(
                    SimpleSdpObserver(
                        onSetOk = {
                            if (closed || paused || peer !== pc || webSocket !== ws) return@SimpleSdpObserver
                            val obj = JSONObject()
                                .put("type", "offer")
                                .put("sdp", desc.description)
                            if (channel.isNotBlank()) obj.put("channel", channel)
                            webSocket.send(obj.toString())
                        },
                        onSetErr = { err ->
                            if (!closed && peer === pc) {
                                synchronized(signalLock) { offerSent = false }
                                _state.value = _state.value.copy(error = err ?: "Failed to set local SDP")
                            }
                        },
                    ),
                    desc,
                )
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(err: String?) {
                if (!closed && peer === pc) {
                    synchronized(signalLock) { offerSent = false }
                    _state.value = _state.value.copy(error = err ?: "Offer failed")
                }
            }
            override fun onSetFailure(err: String?) {}
        }, MediaConstraints())
    }

    private fun startStatsLoop(peer: PeerConnection) {
        statsJob?.cancel()
        statsJob = scope.launch {
            var prevBytes = 0L
            var prevTs = 0L
            while (isActive && !closed && !paused && peer === pc) {
                delay(2000)
                if (closed || paused || peer !== pc) break
                runCatching {
                    peer.getStats { report ->
                        if (closed || paused || peer !== pc) return@getStats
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
                            if (kbps >= 1000) String.format(Locale.US, "%.1f Mbps", kbps / 1000.0) else "$kbps kbps"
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
                        _state.update {
                            it.copy(
                                transportBadge = if (hasPair) (if (isRelay) "VIP TURN Relay" else "Direct P2P (STUN)") else it.transportBadge,
                                statsBadge = parts.joinToString(" · "),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun teardownPeerOnlyLocked() {
        statsJob?.cancel()
        statsJob = null

        val wasMoving = synchronized(ptzLock) {
            ptzMoveJob?.cancel()
            ptzMoveJob = null
            val moving = ptzActiveDir != null
            ptzActiveDir = null
            moving
        }
        ptzNoticeJob?.cancel()
        ptzNoticeJob = null
        if (wasMoving) {
            sendPtzCommand(action = "stop", allowWhenStopping = true)
        }
        _state.update { it.copy(ptzState = it.ptzState.copy(activeDir = null)) }

        synchronized(sinkLock) {
            val oldTrack = attachedTrack
            val oldSink = attachedSink
            if (oldTrack != null && oldSink != null) {
                runCatching { oldTrack.removeSink(oldSink) }
            }
            attachedTrack = null
            attachedSink = null
            videoTrack = null
            audioTrack = null
        }

        synchronized(recLock) {
            abortActiveTransferLocked(sendWireAbort = false)
            closeRecRelayLocked()
        }
        recNoticeJob?.cancel()
        recNoticeJob = null
        val oldDc = recDataChannel
        recDataChannel = null
        runCatching { oldDc?.unregisterObserver() }
        runCatching { oldDc?.close() }
        runCatching { oldDc?.dispose() }
        _state.update {
            it.copy(
                recState = it.recState.copy(
                    dataChannelOpen = false,
                    loadingClip = false,
                    exportingClip = false,
                    transportMode = RecTransportMode.CONNECTING,
                )
            )
        }

        val oldWs = ws
        ws = null
        runCatching { oldWs?.close(1000, "closed") }

        val oldPc = pc
        pc = null
        runCatching { oldPc?.close() }
        runCatching { oldPc?.dispose() }

        synchronized(signalLock) {
            remoteSet = false
            offerSent = false
            publisherWasOffline = false
            needsRenegotiate = false
            pendingIce.clear()
        }
    }

    fun close() {
        if (closed) return
        stopPtzMove(forceSendStop = false)
        closed = true
        connectJob?.cancel()
        connectJob = null
        statsJob?.cancel()
        statsJob = null
        ptzNoticeJob?.cancel()
        ptzNoticeJob = null
        recNoticeJob?.cancel()
        recNoticeJob = null
        // Serialize final native PeerConnection disposal with any in-flight connectInternal without blocking Main.
        CoroutineScope(Dispatchers.IO).launch {
            opMutex.withLock {
                teardownPeerOnlyLocked()
                synchronized(recLock) {
                    deleteAllPlaybackFilesLocked()
                    deleteExportedFileLocked()
                }
            }
            scope.cancel()
        }
    }
}

private class SimpleSdpObserver(
    private val onSetOk: () -> Unit = {},
    private val onSetErr: (String?) -> Unit = {},
) : SdpObserver {
    override fun onCreateSuccess(p0: SessionDescription?) {}
    override fun onSetSuccess() { onSetOk() }
    override fun onCreateFailure(p0: String?) {}
    override fun onSetFailure(err: String?) { onSetErr(err) }
}
