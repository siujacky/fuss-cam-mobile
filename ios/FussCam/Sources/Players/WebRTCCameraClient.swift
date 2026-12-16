import Foundation
import SwiftUI
import WebRTC

final class WebRTCRuntime {
    static let shared = WebRTCRuntime()
    let factory: RTCPeerConnectionFactory

    private init() {
        RTCInitializeSSL()
        let enc = RTCDefaultVideoEncoderFactory()
        let dec = RTCDefaultVideoDecoderFactory()
        self.factory = RTCPeerConnectionFactory(encoderFactory: enc, decoderFactory: dec)
    }
}

final class WebRTCCameraClient: NSObject, ObservableObject {
    @Published var status: String = "Connecting…"
    @Published var connected: Bool = false
    @Published var transportBadge: String = "P2P"
    @Published var statsBadge: String = ""
    @Published var channels: [NvrChannel] = []
    @Published var activeChannel: String = ""
    @Published var errorMessage: String?
    @Published var ptzCaps: PtzCaps? = nil
    @Published var ptzState: PtzUIState = PtzUIState()
    @Published var recState: RecTimelineUIState = RecTimelineUIState()
    @Published var deviceCapsByChannel: [String: UdcpDeviceCaps] = [:]
    @Published var deviceStateByChannel: [String: UdcpDeviceState] = [:]
    @Published var liveEvents: [UdcpCamEvent] = []
    @Published var ctrlNotice: String? = nil
    @Published var ctrlNoticeIsError: Bool = false

    var effectivePtzCaps: EffectivePtzCaps {
        PtzProtocol.resolveEffectiveCaps(channels: channels, activeChannel: activeChannel, directCaps: ptzCaps)
    }

    var effectiveDeviceCaps: UdcpDeviceCaps? {
        deviceCapsByChannel[activeChannel] ?? deviceCapsByChannel[""]
    }

    var effectiveDeviceState: UdcpDeviceState? {
        deviceStateByChannel[activeChannel] ?? deviceStateByChannel[""]
    }

    private final class ActiveRecTransfer {
        let reqId: String
        let channel: String
        var startIso: String
        var startEpochMs: Int64
        var durationSec: Double
        let isDownload: Bool
        let fileURL: URL
        var fileHandle: FileHandle?
        var bytesWritten: Int64 = 0
        var lastReportedBytes: Int64 = 0
        var viaRelay: Bool = false
        // Whether the clip carries sound: what was asked for, until rec_meta says.
        var hasAudio: Bool

        init(
            reqId: String,
            channel: String,
            startIso: String,
            startEpochMs: Int64,
            durationSec: Double,
            isDownload: Bool,
            fileURL: URL,
            fileHandle: FileHandle?,
            viaRelay: Bool = false,
            hasAudio: Bool = false
        ) {
            self.reqId = reqId
            self.channel = channel
            self.startIso = startIso
            self.startEpochMs = startEpochMs
            self.durationSec = durationSec
            self.isDownload = isDownload
            self.fileURL = fileURL
            self.fileHandle = fileHandle
            self.viaRelay = viaRelay
            self.hasAudio = hasAudio
        }
    }

    private let api: FussCamAPI
    private let camera: CameraItem
    private let onUnauthorized: (() -> Void)?

    /// Serial queue protecting all mutable WebRTC / WebSocket / ICE / PTZ / Recording state.
    private let stateQueue = DispatchQueue(label: "us.fusscam.webrtc.state")

    private var preferHd: Bool
    private var requestedChannel: String
    private var cachedChannels: [NvrChannel] = []
    private var muted: Bool
    private var pc: RTCPeerConnection?
    private var wsTask: URLSessionWebSocketTask?
    private var recDataChannel: RTCDataChannel?
    private var recRelayTask: URLSessionWebSocketTask?
    private var recRelayChannel: String = ""
    private var recRelayConnectTask: Task<Void, Never>?
    private var activeRecTransfer: ActiveRecTransfer?
    private var activePlaybackFiles: [URL] = []
    private var lastExportedFile: URL?
    private var recNoticeWork: DispatchWorkItem?
    private var recReqSeq: UInt64 = 0
    private var recClipSeq: UInt64 = 0
    private var recExportSeq: UInt64 = 0
    private var recNoticeSeq: UInt64 = 0
    private var recSelectedDateCached: String?
    private var remoteSet = false
    private var offerSent = false
    private var publisherWasOffline = false
    private var needsRenegotiate = false
    private var pendingIce: [RTCIceCandidate] = []
    private weak var videoTrack: RTCVideoTrack?
    private weak var audioTrack: RTCAudioTrack?
    private weak var renderer: RTCVideoRenderer?
    private weak var attachedRenderer: RTCVideoRenderer?
    private weak var attachedTrack: RTCVideoTrack?
    private var connectTask: Task<Void, Never>?
    private var pingWork: DispatchWorkItem?
    private var ptzMoveTask: Task<Void, Never>?
    private var ptzActiveDir: PtzDirection?
    private var ptzNoticeWork: DispatchWorkItem?
    private var ptzReqSeq: UInt64 = 0
    private var ptzNoticeSeq: UInt64 = 0
    private var generation: UInt64 = 0
    private var prevBytes: Int64 = 0
    private var prevTs: TimeInterval = 0
    private var isVipTurn = false
    private var closed = false
    private var paused = false

    /// Strictly accessed on the Main thread / MainActor.
    private var statsTimer: Timer?

    init(
        api: FussCamAPI,
        camera: CameraItem,
        preferHd: Bool,
        initialChannel: String = "",
        initialMuted: Bool = true,
        onUnauthorized: (() -> Void)? = nil
    ) {
        self.api = api
        self.camera = camera
        self.preferHd = preferHd
        self.requestedChannel = initialChannel
        self.muted = initialMuted
        self.onUnauthorized = onUnauthorized
        super.init()
        self.activeChannel = initialChannel
        stateQueue.async { [weak self] in
            self?.pruneStaleClipFilesLocked()
        }
    }

    deinit {
        connectTask?.cancel()
        pingWork?.cancel()
        ptzMoveTask?.cancel()
        ptzNoticeWork?.cancel()
        recNoticeWork?.cancel()
        recRelayConnectTask?.cancel()
        if let tr = activeRecTransfer {
            try? tr.fileHandle?.close()
            try? FileManager.default.removeItem(at: tr.fileURL)
        }
        for url in activePlaybackFiles {
            try? FileManager.default.removeItem(at: url)
        }
        if let exp = lastExportedFile {
            try? FileManager.default.removeItem(at: exp)
        }
        recRelayTask?.cancel(with: .normalClosure, reason: nil)
        recDataChannel?.delegate = nil
        recDataChannel?.close()
        if let r = attachedRenderer, let vt = attachedTrack {
            vt.remove(r)
        }
        wsTask?.cancel(with: .normalClosure, reason: nil)
        pc?.close()
        let timer = statsTimer
        statsTimer = nil
        if let t = timer {
            if Thread.isMainThread {
                t.invalidate()
            } else {
                DispatchQueue.main.async { t.invalidate() }
            }
        }
    }

    func attachRenderer(_ newRenderer: RTCVideoRenderer?) {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed else { return }
            let prevR = self.attachedRenderer
            let prevT = self.attachedTrack
            let curT = self.videoTrack

            if let pr = prevR, let pt = prevT,
               (pr as AnyObject !== newRenderer as AnyObject || pt !== curT) {
                pt.remove(pr)
                self.attachedRenderer = nil
                self.attachedTrack = nil
            }
            self.renderer = newRenderer
            if let nr = newRenderer, let ct = curT,
               (self.attachedRenderer as AnyObject !== nr as AnyObject || self.attachedTrack !== ct) {
                ct.add(nr)
                self.attachedRenderer = nr
                self.attachedTrack = ct
            }
        }
    }

    func detachRenderer(_ oldRenderer: RTCVideoRenderer) {
        stateQueue.async { [weak self] in
            guard let self = self else { return }
            if let pt = self.attachedTrack, self.attachedRenderer as AnyObject === oldRenderer as AnyObject {
                pt.remove(oldRenderer)
                self.attachedRenderer = nil
                self.attachedTrack = nil
            }
            if self.renderer as AnyObject === oldRenderer as AnyObject {
                self.renderer = nil
            }
        }
    }

    func setMuted(_ isMuted: Bool) {
        stateQueue.async { [weak self] in
            guard let self = self else { return }
            self.muted = isMuted
            self.audioTrack?.isEnabled = !isMuted
        }
    }

    func updatePreferHd(_ hd: Bool) {
        var nextChannel: String?
        stateQueue.sync {
            let changed = self.preferHd != hd
            self.preferHd = hd
            guard changed, self.camera.isNvr, !self.closed, !self.paused else { return }
            let list = self.cachedChannels
            if list.count > 1 {
                let chosen = WallStateLogic.preferredChannel(channels: list, preferHd: hd, requested: "")
                if !chosen.isEmpty && chosen != self.requestedChannel {
                    nextChannel = chosen
                }
            }
        }
        if let ch = nextChannel {
            switchChannel(ch)
        }
    }

    func start(channelOverride: String? = nil) {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed else { return }
            self.paused = false
            if let ch = channelOverride { self.requestedChannel = ch }
            self.generation &+= 1
            let gen = self.generation
            self.connectTask?.cancel()
            self.connectTask = Task { [weak self] in
                await self?.connectInternal(expectedGeneration: gen)
            }
        }
    }

    func pause() {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused else { return }
            self.cancelPtzMoveAndStopIfActiveLocked()
            self.abortActiveTransferLocked(sendWireAbort: true)
            self.paused = true
            self.generation &+= 1
            self.connectTask?.cancel()
            self.connectTask = nil
            self.teardownPeerOnlyLocked()
            DispatchQueue.main.async {
                self.invalidateStatsTimerOnMain()
                if !self.closed {
                    self.status = "Paused"
                    self.connected = false
                }
            }
        }
    }

    func resume() {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed else { return }
            if !self.paused && self.pc != nil && self.wsTask != nil { return }
            self.paused = false
            self.generation &+= 1
            let gen = self.generation
            self.connectTask?.cancel()
            self.connectTask = Task { [weak self] in
                await self?.connectInternal(expectedGeneration: gen)
            }
        }
    }

    func switchChannel(_ channel: String) {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed else { return }
            self.cancelPtzMoveAndStopIfActiveLocked()
            self.abortActiveTransferLocked(sendWireAbort: true)
            self.closeRecRelayLocked()
            self.deleteAllPlaybackFilesLocked()
            self.recSelectedDateCached = nil
            self.paused = false
            self.requestedChannel = channel
            self.generation &+= 1
            let gen = self.generation
            self.connectTask?.cancel()
            DispatchQueue.main.async {
                self.activeChannel = channel
                self.status = "Switching to \(channel)…"
                self.errorMessage = nil
                self.ptzState = PtzUIState()
                self.recState = RecTimelineUIState()
            }
            self.connectTask = Task { [weak self] in
                await self?.connectInternal(expectedGeneration: gen)
            }
        }
    }

    private func nextPtzReqIdLocked() -> String {
        ptzReqSeq &+= 1
        return "m\(Int(Date().timeIntervalSince1970))_\(ptzReqSeq)"
    }

    private func activePtzChannelLocked() -> String? {
        let ch = requestedChannel.trimmingCharacters(in: .whitespacesAndNewlines)
        return ch.isEmpty ? nil : ch
    }

    func sendDeviceControl(action: String, params: [String: Any] = [:]) {
        stateQueue.async { [weak self] in
            guard let self, !self.closed, !self.paused, let task = self.wsTask else { return }
            self.ptzReqSeq &+= 1
            let reqId = "dc_\(self.ptzReqSeq)"
            let payload = UdcpProtocol.buildCtrlPayload(
                action: action,
                reqId: reqId,
                channel: self.requestedChannel,
                params: params
            )
            self.sendJSONLocked(payload, over: task)
        }
    }

    private func sendPtzCommandLocked(
        action: String,
        dir: PtzDirection? = nil,
        speed: Double? = nil,
        timeoutMs: Int? = nil,
        token: Int? = nil,
        pan: Double? = nil,
        tilt: Double? = nil,
        dx: Double? = nil,
        dy: Double? = nil,
        allowWhenStopping: Bool = false
    ) {
        if !allowWhenStopping && (closed || paused) { return }
        guard let task = wsTask else { return }
        guard let payload = PtzProtocol.buildCommandPayload(
            action: action,
            reqId: nextPtzReqIdLocked(),
            channel: activePtzChannelLocked(),
            dir: dir,
            speed: speed,
            timeoutMs: timeoutMs,
            token: token,
            pan: pan,
            tilt: tilt,
            dx: dx,
            dy: dy
        ) else { return }
        guard let data = try? JSONSerialization.data(withJSONObject: payload),
              let str = String(data: data, encoding: .utf8) else { return }
        task.send(.string(str)) { _ in }
    }

    private func cancelPtzHeartbeatOnlyLocked() {
        ptzMoveTask?.cancel()
        ptzMoveTask = nil
        ptzActiveDir = nil
        DispatchQueue.main.async {
            self.ptzState.activeDir = nil
        }
    }

    private func cancelPtzMoveAndStopIfActiveLocked() {
        ptzMoveTask?.cancel()
        ptzMoveTask = nil
        let wasMoving = ptzActiveDir != nil
        ptzActiveDir = nil
        if wasMoving {
            sendPtzCommandLocked(action: "stop", allowWhenStopping: true)
        }
        DispatchQueue.main.async {
            self.ptzState.activeDir = nil
        }
    }

    func startPtzMove(_ dir: PtzDirection, speed: Double = PtzSpeed.normal.rawValue) {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused else { return }
            self.ptzMoveTask?.cancel()
            self.ptzActiveDir = dir
            self.sendPtzCommandLocked(
                action: "move",
                dir: dir,
                speed: speed,
                timeoutMs: PtzProtocol.defaultMoveTimeoutMs
            )
            self.ptzMoveTask = Task { [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: PtzProtocol.moveHeartbeatIntervalNs)
                    if Task.isCancelled { break }
                    guard let self = self else { break }
                    let keepGoing: Bool = self.stateQueue.sync {
                        guard !self.closed, !self.paused, self.ptzActiveDir == dir else { return false }
                        self.sendPtzCommandLocked(
                            action: "move",
                            dir: dir,
                            speed: speed,
                            timeoutMs: PtzProtocol.defaultMoveTimeoutMs
                        )
                        return true
                    }
                    if !keepGoing { break }
                }
            }
            DispatchQueue.main.async {
                self.ptzState.activeDir = dir
            }
        }
    }

    func stopPtzMove(forceSendStop: Bool = true) {
        stateQueue.async { [weak self] in
            guard let self = self else { return }
            self.ptzMoveTask?.cancel()
            self.ptzMoveTask = nil
            let wasMoving = self.ptzActiveDir != nil
            self.ptzActiveDir = nil
            if forceSendStop || wasMoving {
                self.sendPtzCommandLocked(action: "stop", allowWhenStopping: true)
            }
            DispatchQueue.main.async {
                self.ptzState.activeDir = nil
            }
        }
    }

    func requestPtzStatus() {
        stateQueue.async { [weak self] in
            self?.sendPtzCommandLocked(action: "status")
        }
    }

    func ptzHome(speed: Double = 0.8) {
        stateQueue.async { [weak self] in
            guard let self = self else { return }
            self.cancelPtzHeartbeatOnlyLocked()
            self.sendPtzCommandLocked(action: "home", speed: speed)
        }
    }

    func ptzSetHome() {
        stateQueue.async { [weak self] in
            self?.sendPtzCommandLocked(action: "set_home")
        }
    }

    func ptzPresetList() {
        stateQueue.async { [weak self] in
            self?.sendPtzCommandLocked(action: "preset_list")
        }
    }

    func ptzPresetGoto(token: Int, speed: Double = 0.8) {
        stateQueue.async { [weak self] in
            guard let self = self else { return }
            self.cancelPtzHeartbeatOnlyLocked()
            self.sendPtzCommandLocked(action: "preset_goto", speed: speed, token: token)
        }
    }

    func ptzPresetSet(token: Int? = nil) {
        stateQueue.async { [weak self] in
            self?.sendPtzCommandLocked(action: "preset_set", token: token)
        }
    }

    func ptzPresetRemove(token: Int) {
        stateQueue.async { [weak self] in
            self?.sendPtzCommandLocked(action: "preset_remove", token: token)
        }
    }

    func ptzCalibrate() {
        stateQueue.async { [weak self] in
            guard let self = self else { return }
            self.cancelPtzHeartbeatOnlyLocked()
            self.sendPtzCommandLocked(action: "calibrate")
        }
    }

    func ptzCalibrateAbort() {
        stateQueue.async { [weak self] in
            self?.sendPtzCommandLocked(action: "calibrate_abort")
        }
    }

    func ptzAbs(pan: Double, tilt: Double, speed: Double = 0.8) {
        stateQueue.async { [weak self] in
            guard let self = self else { return }
            self.cancelPtzHeartbeatOnlyLocked()
            self.sendPtzCommandLocked(action: "abs", speed: speed, pan: pan, tilt: tilt)
        }
    }

    func ptzRel(dx: Double, dy: Double, speed: Double = PtzSpeed.normal.rawValue) {
        stateQueue.async { [weak self] in
            guard let self = self else { return }
            self.cancelPtzHeartbeatOnlyLocked()
            self.sendPtzCommandLocked(action: "rel", speed: speed, dx: dx, dy: dy)
        }
    }

    private func handlePtzResultLocked(_ res: PtzResult) {
        let curCh = requestedChannel.trimmingCharacters(in: .whitespacesAndNewlines)
        if !res.channel.isEmpty && !curCh.isEmpty && res.channel != curCh {
            return
        }

        let notice: String?
        let isErr: Bool
        if !res.ok {
            notice = PtzProtocol.friendlyError(res.error, fallbackMsg: res.msg)
            isErr = true
        } else {
            isErr = false
            switch res.action {
            case "set_home":
                notice = res.msg.isEmpty ? "Home position saved" : res.msg
            case "preset_set":
                if !res.msg.isEmpty {
                    notice = res.msg
                } else if let tok = res.token {
                    notice = "Saved Preset \(tok)"
                } else {
                    notice = "Preset saved"
                }
            case "preset_remove":
                if !res.msg.isEmpty {
                    notice = res.msg
                } else if let tok = res.token {
                    notice = "Deleted Preset \(tok)"
                } else {
                    notice = "Preset deleted"
                }
            case "calibrate":
                notice = res.msg.isEmpty ? "Calibration started…" : res.msg
            case "calibrate_abort":
                notice = res.msg.isEmpty ? "Calibration stopped" : res.msg
            default:
                notice = nil
            }
        }

        var noticeSeq: UInt64? = nil
        if notice != nil {
            ptzNoticeSeq &+= 1
            noticeSeq = ptzNoticeSeq
        }

        let seqCapture = noticeSeq
        DispatchQueue.main.async {
            var next = self.ptzState
            if let p = res.pan { next.pan = p }
            if let t = res.tilt { next.tilt = t }
            if let cal = res.calibrating {
                next.calibrating = cal
            } else if !res.ok && res.error == "calibrating" {
                next.calibrating = true
            } else if res.ok && res.action == "calibrate" {
                next.calibrating = true
            } else if res.ok && res.action == "calibrate_abort" {
                next.calibrating = false
            }
            if let presets = res.presets {
                next.presets = presets
            }
            if let n = notice, let seq = seqCapture {
                next.statusNotice = n
                next.noticeIsError = isErr
                next.noticeSeq = seq
            }
            self.ptzState = next
        }

        if let seq = seqCapture {
            ptzNoticeWork?.cancel()
            let work = DispatchWorkItem { [weak self] in
                DispatchQueue.main.async {
                    guard let self = self else { return }
                    if self.ptzState.noticeSeq == seq {
                        self.ptzState.statusNotice = nil
                    }
                }
            }
            ptzNoticeWork = work
            stateQueue.asyncAfter(deadline: .now() + 2.8, execute: work)
        }

        if res.ok && (res.action == "preset_set" || res.action == "preset_remove") && res.presets == nil {
            sendPtzCommandLocked(action: "status")
        }
    }

    // MARK: - Remote NVR Recording Timeline & Clip Playback ("fuss-rec" P2P DC + Relay)

    private var recClipsDir: URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("fuss_rec_clips", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    private func pruneStaleClipFilesLocked() {
        let dir = recClipsDir
        guard let entries = try? FileManager.default.contentsOfDirectory(
            at: dir,
            includingPropertiesForKeys: [.contentModificationDateKey],
            options: [.skipsHiddenFiles]
        ) else { return }
        let cutoff = Date().addingTimeInterval(-3600)
        for url in entries where url.lastPathComponent.hasPrefix("rec_") {
            if let vals = try? url.resourceValues(forKeys: [.contentModificationDateKey]),
               let mod = vals.contentModificationDate,
               mod < cutoff {
                try? FileManager.default.removeItem(at: url)
            }
        }
    }

    private func nextRecReqIdLocked(prefix: String) -> String {
        recReqSeq &+= 1
        return "\(prefix)\(recReqSeq)"
    }

    private func activeRecChannelLocked() -> String {
        requestedChannel.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private func postRecNoticeLocked(_ message: String, isError: Bool, autoClearSec: Double = 3.5) {
        recNoticeSeq &+= 1
        let seq = recNoticeSeq
        DispatchQueue.main.async {
            self.recState.statusNotice = message
            self.recState.noticeIsError = isError
            self.recState.noticeSeq = seq
        }
        recNoticeWork?.cancel()
        if autoClearSec > 0 {
            let work = DispatchWorkItem { [weak self] in
                DispatchQueue.main.async {
                    guard let self = self else { return }
                    if self.recState.noticeSeq == seq {
                        self.recState.statusNotice = nil
                    }
                }
            }
            recNoticeWork = work
            stateQueue.asyncAfter(deadline: .now() + autoClearSec, execute: work)
        }
    }

    /// Shows `message` in the recording timeline, after any reset a request just made.
    func postRecordingNotice(_ message: String, isError: Bool) {
        stateQueue.async { [weak self] in
            self?.postRecNoticeLocked(message, isError: isError)
        }
    }

    private func sendTextOverDataChannelLocked(_ dc: RTCDataChannel, text: String) -> Bool {
        guard dc.readyState == .open else { return false }
        let buf = RTCDataBuffer(data: Data(text.utf8), isBinary: false)
        return dc.sendData(buf)
    }

    private func sendRecAbortWireLocked(reqId: String, viaRelay: Bool) {
        guard !reqId.isEmpty else { return }
        let payload = RecProtocol.buildRecAbortPayload(reqId: reqId)
        guard let data = try? JSONSerialization.data(withJSONObject: payload),
              let str = String(data: data, encoding: .utf8) else { return }
        if viaRelay {
            recRelayTask?.send(.string(str)) { _ in }
        } else if let dc = recDataChannel {
            _ = sendTextOverDataChannelLocked(dc, text: str)
        }
    }

    private func abortActiveTransferLocked(sendWireAbort: Bool) {
        guard let tr = activeRecTransfer else { return }
        activeRecTransfer = nil
        try? tr.fileHandle?.close()
        tr.fileHandle = nil
        try? FileManager.default.removeItem(at: tr.fileURL)
        if sendWireAbort {
            sendRecAbortWireLocked(reqId: tr.reqId, viaRelay: tr.viaRelay)
        }
    }

    private func closeRecRelayLocked() {
        recRelayConnectTask?.cancel()
        recRelayConnectTask = nil
        recRelayChannel = ""
        let old = recRelayTask
        recRelayTask = nil
        old?.cancel(with: .normalClosure, reason: nil)
    }

    private func deleteAllPlaybackFilesLocked() {
        for url in activePlaybackFiles {
            try? FileManager.default.removeItem(at: url)
        }
        activePlaybackFiles.removeAll()
    }

    private func deleteExportedFileLocked() {
        if let url = lastExportedFile {
            try? FileManager.default.removeItem(at: url)
            lastExportedFile = nil
        }
    }

    func requestRecDays() {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused else { return }
            self.sendRecDaysLocked()
        }
    }

    private func sendRecDaysLocked() {
        let ch = activeRecChannelLocked()
        let reqId = nextRecReqIdLocked(prefix: "rd")
        let payload = RecProtocol.buildRecDaysPayload(
            reqId: reqId,
            channel: ch,
            tzOffsetMin: RecProtocol.localTzOffsetMin()
        )
        guard let data = try? JSONSerialization.data(withJSONObject: payload),
              let str = String(data: data, encoding: .utf8) else { return }

        DispatchQueue.main.async {
            self.recState.loadingDays = true
        }

        if let task = wsTask {
            task.send(.string(str)) { _ in }
        } else if let relay = recRelayTask {
            relay.send(.string(str)) { _ in }
        } else {
            DispatchQueue.main.async {
                self.recState.loadingDays = false
            }
            postRecNoticeLocked("Waiting for signaling connection…", isError: true)
        }
    }

    func requestRecTimeline(date: String) {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused else { return }
            self.sendRecTimelineLocked(date: date)
        }
    }

    private func sendRecTimelineLocked(date: String) {
        let cleanDate = date.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanDate.isEmpty else { return }
        recSelectedDateCached = cleanDate
        let ch = activeRecChannelLocked()
        let reqId = nextRecReqIdLocked(prefix: "rt")
        let payload = RecProtocol.buildRecTimelinePayload(
            reqId: reqId,
            channel: ch,
            date: cleanDate,
            tzOffsetMin: RecProtocol.localTzOffsetMin()
        )
        guard let data = try? JSONSerialization.data(withJSONObject: payload),
              let str = String(data: data, encoding: .utf8) else { return }

        DispatchQueue.main.async {
            self.recState.loadingTimeline = true
            self.recState.selectedDate = cleanDate
        }

        if let task = wsTask {
            task.send(.string(str)) { _ in }
        } else if let relay = recRelayTask {
            relay.send(.string(str)) { _ in }
        } else {
            DispatchQueue.main.async {
                self.recState.loadingTimeline = false
            }
            postRecNoticeLocked("Waiting for signaling connection…", isError: true)
        }
    }

    func playRecording(
        startIso: String,
        durationSec: Double = RecProtocol.defaultPlayDurationSec,
        withAudio: Bool = true,
        download: Bool = false
    ) {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused else { return }
            let cleanStart = startIso.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let startMs = RecProtocol.parseIso8601UtcMs(cleanStart) else { return }
            let ch = self.activeRecChannelLocked()
            let reqId = self.nextRecReqIdLocked(prefix: download ? "dx" : "p")
            let payloadObj = RecProtocol.buildRecPlayPayload(
                reqId: reqId,
                channel: ch,
                startIso: cleanStart,
                durationSec: durationSec,
                audio: withAudio,
                download: download
            )
            guard let payloadData = try? JSONSerialization.data(withJSONObject: payloadObj),
                  let payloadStr = String(data: payloadData, encoding: .utf8) else { return }

            let fileURL = self.recClipsDir.appendingPathComponent("rec_\(reqId)_\(Int64(Date().timeIntervalSince1970 * 1000)).mp4")
            FileManager.default.createFile(atPath: fileURL.path, contents: nil, attributes: nil)
            guard let handle = try? FileHandle(forWritingTo: fileURL) else {
                self.postRecNoticeLocked("Unable to create temp clip file", isError: true)
                return
            }

            let tr = ActiveRecTransfer(
                reqId: reqId,
                channel: ch,
                startIso: cleanStart,
                startEpochMs: startMs,
                durationSec: durationSec,
                isDownload: download,
                fileURL: fileURL,
                fileHandle: handle,
                viaRelay: false,
                hasAudio: withAudio
            )

            self.abortActiveTransferLocked(sendWireAbort: true)
            self.activeRecTransfer = tr

            DispatchQueue.main.async {
                if download {
                    self.recState.exportingClip = true
                } else {
                    self.recState.loadingClip = true
                    self.recState.isPlayingRecording = true
                }
                self.recState.downloadProgressBytes = 0
                self.recState.statusNotice = nil
            }

            // Primary ($0 egress): WebRTC P2P DataChannel "fuss-rec"
            if let dc = self.recDataChannel, dc.readyState == .open,
               self.sendTextOverDataChannelLocked(dc, text: payloadStr) {
                DispatchQueue.main.async {
                    self.recState.transportMode = .p2pDc
                }
                return
            }

            // Fallback: VIP WS Relay (/v1/relay/:cam_id)
            tr.viaRelay = true
            self.sendRecOverRelayFallbackLocked(channel: ch, reqId: reqId, payloadStr: payloadStr, isDownload: download)
        }
    }

    private func sendRecOverRelayFallbackLocked(channel: String, reqId: String, payloadStr: String, isDownload: Bool) {
        if let existing = recRelayTask, recRelayChannel == channel {
            DispatchQueue.main.async {
                self.recState.transportMode = .vipRelay
            }
            existing.send(.string(payloadStr)) { _ in }
            return
        }

        recRelayConnectTask?.cancel()
        let gen = generation
        recRelayConnectTask = Task { [weak self] in
            guard let self = self else { return }
            do {
                let ticket = try await self.api.mintRelayTicket(camId: self.camera.camId, channel: channel)
                guard self.isStillActive(expectedGeneration: gen) else { return }
                let relayURL = try self.api.relayWebSocketURL(camId: self.camera.camId, ticket: ticket, channel: channel)
                var req = URLRequest(url: relayURL)
                req.setValue("FussCamApp/1.1 (iOS; Mobile)", forHTTPHeaderField: "User-Agent")

                let installed: URLSessionWebSocketTask? = self.stateQueue.sync {
                    guard !self.closed, !self.paused, self.generation == gen else { return nil }
                    self.closeRecRelayLocked()
                    self.recRelayChannel = channel
                    let task = self.api.session.webSocketTask(with: req)
                    self.recRelayTask = task
                    task.resume()
                    return task
                }
                guard let task = installed else { return }

                await MainActor.run {
                    self.recState.transportMode = .vipRelay
                }

                let stillPending: Bool = self.stateQueue.sync {
                    self.activeRecTransfer?.reqId == reqId && self.recRelayTask === task
                }
                if stillPending {
                    task.send(.string(payloadStr)) { _ in }
                }
                self.listenRecRelayLoop(task: task)
            } catch is CancellationError {
                return
            } catch FussCamAPIError.httpError(let statusCode, let msg) {
                if statusCode == 401 {
                    await MainActor.run { self.onUnauthorized?() }
                    return
                }
                self.stateQueue.async {
                    if self.activeRecTransfer?.reqId == reqId {
                        self.abortActiveTransferLocked(sendWireAbort: false)
                    }
                    let friendly = (statusCode == 403 || statusCode == 429)
                        ? "P2P data channel not ready yet — wait for Live connection (or enable VIP Relay)"
                        : RecProtocol.friendlyError(msg, fallbackMsg: msg)
                    DispatchQueue.main.async {
                        if isDownload {
                            self.recState.exportingClip = false
                        } else {
                            self.recState.loadingClip = false
                            if self.recState.activeClipURL == nil {
                                self.recState.isPlayingRecording = false
                            }
                        }
                    }
                    self.postRecNoticeLocked(friendly, isError: true)
                }
            } catch {
                self.stateQueue.async {
                    if self.activeRecTransfer?.reqId == reqId {
                        self.abortActiveTransferLocked(sendWireAbort: false)
                    }
                    DispatchQueue.main.async {
                        if isDownload {
                            self.recState.exportingClip = false
                        } else {
                            self.recState.loadingClip = false
                            if self.recState.activeClipURL == nil {
                                self.recState.isPlayingRecording = false
                            }
                        }
                    }
                    self.postRecNoticeLocked(error.localizedDescription, isError: true)
                }
            }
        }
    }

    private func listenRecRelayLoop(task: URLSessionWebSocketTask) {
        task.receive { [weak self] result in
            guard let self = self else { return }
            self.stateQueue.async {
                guard !self.closed, !self.paused, self.recRelayTask === task else { return }
                switch result {
                case .success(let message):
                    switch message {
                    case .string(let text):
                        self.handleRecTextMessageLocked(text)
                    case .data(let bin):
                        self.handleRecBinaryFrameLocked(bin)
                    @unknown default:
                        break
                    }
                    self.listenRecRelayLoop(task: task)
                case .failure(let err):
                    self.recRelayTask = nil
                    self.recRelayChannel = ""
                    if let active = self.activeRecTransfer, active.viaRelay {
                        let wasDownload = active.isDownload
                        self.abortActiveTransferLocked(sendWireAbort: false)
                        DispatchQueue.main.async {
                            if wasDownload {
                                self.recState.exportingClip = false
                            } else {
                                self.recState.loadingClip = false
                            }
                        }
                        self.postRecNoticeLocked(err.localizedDescription, isError: true)
                    }
                }
            }
        }
    }

    func abortRecording() {
        stateQueue.async { [weak self] in
            guard let self = self else { return }
            self.abortActiveTransferLocked(sendWireAbort: true)
            DispatchQueue.main.async {
                self.recState.loadingClip = false
                self.recState.exportingClip = false
                self.recState.downloadProgressBytes = 0
            }
        }
    }

    func stopRecordingPlayback() {
        stateQueue.async { [weak self] in
            guard let self = self else { return }
            self.abortActiveTransferLocked(sendWireAbort: true)
            self.closeRecRelayLocked()
            self.deleteAllPlaybackFilesLocked()
            let dcOpen = self.recDataChannel?.readyState == .open
            DispatchQueue.main.async {
                self.recState.loadingClip = false
                self.recState.isPlayingRecording = false
                self.recState.activeClipURL = nil
                self.recState.activeClipStartIso = nil
                self.recState.activeClipStartEpochMs = nil
                self.recState.activeClipDurationSec = 0.0
                self.recState.activeClipHasAudio = false
                self.recState.downloadProgressBytes = 0
                self.recState.transportMode = dcOpen ? .p2pDc : .connecting
            }
        }
    }

    private func handleRecDaysResultLocked(_ res: RecDaysResult) {
        let curCh = activeRecChannelLocked()
        if !res.channel.isEmpty && !curCh.isEmpty && res.channel != curCh { return }

        if !res.ok {
            DispatchQueue.main.async {
                self.recState.loadingDays = false
            }
            postRecNoticeLocked(RecProtocol.friendlyError(res.error), isError: true)
            return
        }

        let allowedDates = RecProtocol.filterDates(res.dates, window: camera.recWindow)
        let prevSel = recSelectedDateCached
        let nextDate: String?
        if let p = prevSel, allowedDates.contains(p) {
            nextDate = p
        } else {
            nextDate = allowedDates.first
        }
        recSelectedDateCached = nextDate

        DispatchQueue.main.async {
            self.recState.loadingDays = false
            self.recState.availableDates = res.dates
            self.recState.selectedDate = nextDate
            self.recState.totalSpans = res.totalSpans
            if nextDate == nil {
                self.recState.spans = []
            }
        }

        if let dateToLoad = nextDate {
            sendRecTimelineLocked(date: dateToLoad)
        }
    }

    private func handleRecTimelineResultLocked(_ res: RecTimelineResult) {
        let curCh = activeRecChannelLocked()
        if !res.channel.isEmpty && !curCh.isEmpty && res.channel != curCh { return }

        if !res.ok {
            DispatchQueue.main.async {
                self.recState.loadingTimeline = false
            }
            postRecNoticeLocked(RecProtocol.friendlyError(res.error), isError: true)
            return
        }

        if let sel = recSelectedDateCached, !res.date.isEmpty, sel != res.date {
            return
        }
        if !res.date.isEmpty {
            recSelectedDateCached = res.date
        }

        DispatchQueue.main.async {
            self.recState.loadingTimeline = false
            if !res.date.isEmpty {
                self.recState.selectedDate = res.date
            }
            self.recState.spans = res.spans
        }
    }

    private func handleRecTextMessageLocked(_ text: String) {
        guard let data = text.data(using: .utf8),
              let msg = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        let type = (msg["type"] as? String) ?? ""
        switch type {
        case "rec_days_result":
            handleRecDaysResultLocked(RecProtocol.parseRecDaysResult(msg))
        case "rec_timeline_result":
            handleRecTimelineResultLocked(RecProtocol.parseRecTimelineResult(msg))
        case "rec_meta":
            let meta = RecProtocol.parseRecMeta(msg)
            guard let active = activeRecTransfer else { return }
            if !meta.reqId.isEmpty && meta.reqId != active.reqId { return }
            if !meta.startIso.isEmpty {
                active.startIso = meta.startIso
                if let ms = RecProtocol.parseIso8601UtcMs(meta.startIso) {
                    active.startEpochMs = ms
                }
            }
            if meta.durationSec > 0.0 {
                active.durationSec = meta.durationSec
            }
            active.hasAudio = meta.hasAudio
        case "rec_end":
            let reqId = ((msg["req_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let aborted = (msg["aborted"] as? Bool) ?? false
            guard let active = activeRecTransfer else { return }
            if !reqId.isEmpty && reqId != active.reqId { return }
            activeRecTransfer = nil
            try? active.fileHandle?.close()
            active.fileHandle = nil

            if aborted || active.bytesWritten <= 0 {
                try? FileManager.default.removeItem(at: active.fileURL)
                DispatchQueue.main.async {
                    if active.isDownload {
                        self.recState.exportingClip = false
                    } else {
                        self.recState.loadingClip = false
                        if !aborted && self.recState.activeClipURL == nil {
                            self.recState.isPlayingRecording = false
                        }
                    }
                }
                if !aborted && active.bytesWritten <= 0 {
                    postRecNoticeLocked("No recorded clip available at that time", isError: true)
                }
            } else if active.isDownload {
                if let prev = lastExportedFile, prev != active.fileURL {
                    try? FileManager.default.removeItem(at: prev)
                }
                lastExportedFile = active.fileURL
                recExportSeq &+= 1
                let seq = recExportSeq
                let url = active.fileURL
                let totalBytes = active.bytesWritten
                DispatchQueue.main.async {
                    self.recState.exportingClip = false
                    self.recState.exportedClipURL = url
                    self.recState.exportSeq = seq
                    self.recState.downloadProgressBytes = totalBytes
                }
                postRecNoticeLocked("Clip ready (\(RecProtocol.formatBytes(totalBytes)))", isError: false)
            } else {
                activePlaybackFiles.append(active.fileURL)
                while activePlaybackFiles.count > 2 {
                    let old = activePlaybackFiles.removeFirst()
                    try? FileManager.default.removeItem(at: old)
                }
                recClipSeq &+= 1
                let seq = recClipSeq
                let url = active.fileURL
                let startIso = active.startIso
                let startMs = active.startEpochMs
                let dur = active.durationSec
                let hasAudio = active.hasAudio
                let totalBytes = active.bytesWritten
                DispatchQueue.main.async {
                    self.recState.loadingClip = false
                    self.recState.isPlayingRecording = true
                    self.recState.activeClipURL = url
                    self.recState.activeClipStartIso = startIso
                    self.recState.activeClipStartEpochMs = startMs
                    self.recState.activeClipDurationSec = dur
                    self.recState.activeClipHasAudio = hasAudio
                    self.recState.activeClipSeq = seq
                    self.recState.downloadProgressBytes = totalBytes
                }
            }
        case "rec_error":
            let reqId = ((msg["req_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let errCode = ((msg["error"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            var matchedDownload = false
            if let active = activeRecTransfer, (reqId.isEmpty || reqId == active.reqId) {
                matchedDownload = active.isDownload
                abortActiveTransferLocked(sendWireAbort: false)
            }
            DispatchQueue.main.async {
                if matchedDownload {
                    self.recState.exportingClip = false
                } else {
                    self.recState.loadingClip = false
                    if self.recState.activeClipURL == nil {
                        self.recState.isPlayingRecording = false
                    }
                }
            }
            postRecNoticeLocked(RecProtocol.friendlyError(errCode), isError: true)
        default:
            break
        }
    }

    private func handleRecBinaryFrameLocked(_ data: Data) {
        guard let frame = RecProtocol.parseFrpbFrame(data),
              let active = activeRecTransfer,
              frame.reqId == active.reqId else { return }

        let nextTotal = active.bytesWritten + Int64(frame.payload.count)
        if nextTotal > RecProtocol.maxClipBytes {
            let isDownload = active.isDownload
            abortActiveTransferLocked(sendWireAbort: true)
            DispatchQueue.main.async {
                if isDownload {
                    self.recState.exportingClip = false
                } else {
                    self.recState.loadingClip = false
                }
            }
            postRecNoticeLocked("Clip exceeded 32 MB limit", isError: true)
            return
        }

        do {
            try active.fileHandle?.write(contentsOf: frame.payload)
            active.bytesWritten = nextTotal
            if nextTotal - active.lastReportedBytes >= 65_536 {
                active.lastReportedBytes = nextTotal
                DispatchQueue.main.async {
                    self.recState.downloadProgressBytes = nextTotal
                }
            }
        } catch {
            let isDownload = active.isDownload
            abortActiveTransferLocked(sendWireAbort: true)
            DispatchQueue.main.async {
                if isDownload {
                    self.recState.exportingClip = false
                } else {
                    self.recState.loadingClip = false
                }
            }
            postRecNoticeLocked("Failed writing clip cache", isError: true)
        }
    }

    private func isStillActive(expectedGeneration: UInt64) -> Bool {
        if Task.isCancelled { return false }
        return stateQueue.sync {
            !self.closed && !self.paused && self.generation == expectedGeneration
        }
    }

    private func connectInternal(expectedGeneration: UInt64) async {
        guard isStillActive(expectedGeneration: expectedGeneration) else { return }

        await MainActor.run {
            self.invalidateStatsTimerOnMain()
            self.status = "Negotiating P2P…"
            self.connected = false
            self.errorMessage = nil
        }

        stateQueue.sync {
            guard !self.closed && !self.paused && self.generation == expectedGeneration else { return }
            self.teardownPeerOnlyLocked()
        }

        guard isStillActive(expectedGeneration: expectedGeneration) else { return }

        do {
            let ice = try await api.fetchIceServers(camId: camera.camId)
            guard isStillActive(expectedGeneration: expectedGeneration) else { return }

            let ticket = try await api.mintSignalTicket(camId: camera.camId)
            guard isStillActive(expectedGeneration: expectedGeneration) else { return }

            let wsUrl = try api.signalWebSocketURL(camId: camera.camId, ticket: ticket)
            guard isStillActive(expectedGeneration: expectedGeneration) else { return }

            let rtcServers = ice.iceServers.map { entry -> RTCIceServer in
                if let u = entry.username, let c = entry.credential {
                    return RTCIceServer(urlStrings: entry.urls, username: u, credential: c)
                }
                return RTCIceServer(urlStrings: entry.urls)
            }
            let cfg = RTCConfiguration()
            cfg.iceServers = rtcServers
            cfg.sdpSemantics = .unifiedPlan
            cfg.continualGatheringPolicy = .gatherContinually

            await MainActor.run {
                self.transportBadge = ice.vipTurn ? "P2P + VIP TURN" : "Direct P2P (STUN)"
            }

            let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
            guard let peer = WebRTCRuntime.shared.factory.peerConnection(with: cfg, constraints: constraints, delegate: self) else {
                throw FussCamAPIError.httpError(statusCode: 0, message: "Failed to create PeerConnection")
            }

            var req = URLRequest(url: wsUrl)
            req.setValue("FussCamApp/1.1 (iOS; Mobile)", forHTTPHeaderField: "User-Agent")

            let installedTask: URLSessionWebSocketTask? = stateQueue.sync {
                guard !self.closed && !self.paused && self.generation == expectedGeneration && !Task.isCancelled else {
                    peer.close()
                    return nil
                }
                let vInit = RTCRtpTransceiverInit()
                vInit.direction = .recvOnly
                peer.addTransceiver(of: .video, init: vInit)

                let aInit = RTCRtpTransceiverInit()
                aInit.direction = .recvOnly
                peer.addTransceiver(of: .audio, init: aInit)

                // Create ordered "fuss-rec" DataChannel BEFORE offer so SDP includes SCTP m=application
                let dcCfg = RTCDataChannelConfiguration()
                dcCfg.isOrdered = true
                if let dc = peer.dataChannel(forLabel: RecProtocol.dataChannelLabel, configuration: dcCfg) {
                    dc.delegate = self
                    self.recDataChannel = dc
                }

                self.isVipTurn = ice.vipTurn
                self.pc = peer
                self.remoteSet = false
                self.offerSent = false
                self.publisherWasOffline = false
                self.needsRenegotiate = false
                self.pendingIce = []
                self.prevBytes = 0
                self.prevTs = 0

                let task = self.api.session.webSocketTask(with: req)
                self.wsTask = task
                task.resume()
                self.schedulePingLocked(task: task)
                return task
            }

            guard let task = installedTask else { return }
            listenLoop(task: task, peer: peer)

            await MainActor.run {
                self.invalidateStatsTimerOnMain()
                self.startStatsTimerOnMain(for: peer)
            }
        } catch is CancellationError {
            return
        } catch FussCamAPIError.httpError(let statusCode, _) where statusCode == 401 {
            stateQueue.async { [weak self] in self?.teardownPeerOnlyLocked() }
            await MainActor.run {
                self.invalidateStatsTimerOnMain()
                self.onUnauthorized?()
            }
        } catch {
            guard isStillActive(expectedGeneration: expectedGeneration) else { return }
            await MainActor.run {
                self.status = "Error"
                self.connected = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func schedulePingLocked(task: URLSessionWebSocketTask) {
        pingWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, !self.closed, !self.paused, self.wsTask === task else { return }
            task.sendPing { [weak self] err in
                guard let self = self else { return }
                self.stateQueue.async {
                    guard !self.closed, !self.paused, self.wsTask === task else { return }
                    if err == nil {
                        self.schedulePingLocked(task: task)
                    }
                }
            }
        }
        pingWork = work
        stateQueue.asyncAfter(deadline: .now() + 25.0, execute: work)
    }

    private func sendJSONLocked(_ obj: [String: Any], over task: URLSessionWebSocketTask) {
        guard !closed, !paused, wsTask === task,
              let data = try? JSONSerialization.data(withJSONObject: obj),
              let str = String(data: data, encoding: .utf8) else { return }
        task.send(.string(str)) { _ in }
    }

    private func sendOfferNowLocked(peer: RTCPeerConnection, task: URLSessionWebSocketTask, channel: String) {
        guard !offerSent, !closed, !paused, pc === peer, wsTask === task else { return }
        offerSent = true
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        peer.offer(for: constraints) { [weak self] sdp, err in
            guard let self = self else { return }
            self.stateQueue.async {
                guard !self.closed, !self.paused, self.pc === peer, self.wsTask === task else { return }
                guard let sdp = sdp, err == nil else {
                    self.offerSent = false
                    DispatchQueue.main.async {
                        self.errorMessage = err?.localizedDescription ?? "Offer failed"
                    }
                    return
                }
                peer.setLocalDescription(sdp) { [weak self] setErr in
                    guard let self = self else { return }
                    self.stateQueue.async {
                        guard !self.closed, !self.paused, self.pc === peer, self.wsTask === task else { return }
                        if let setErr = setErr {
                            self.offerSent = false
                            DispatchQueue.main.async {
                                self.errorMessage = setErr.localizedDescription
                            }
                            return
                        }
                        var payload: [String: Any] = ["type": "offer", "sdp": sdp.sdp]
                        if !channel.isEmpty { payload["channel"] = channel }
                        self.sendJSONLocked(payload, over: task)
                    }
                }
            }
        }
    }

    private func listenLoop(task: URLSessionWebSocketTask, peer: RTCPeerConnection) {
        task.receive { [weak self] result in
            guard let self = self else { return }
            self.stateQueue.async {
                guard !self.closed, !self.paused, self.wsTask === task, self.pc === peer else { return }
                switch result {
                case .success(let message):
                    if case .string(let text) = message,
                       let data = text.data(using: .utf8),
                       let msg = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                        self.handleSignalLocked(msg, peer: peer, task: task)
                    }
                    self.listenLoop(task: task, peer: peer)
                case .failure(let err):
                    self.cancelPtzHeartbeatOnlyLocked()
                    let closeCode = task.closeCode.rawValue
                    if closeCode == 4003 || closeCode == 4029 {
                        let reasonStr = task.closeReason.flatMap { String(data: $0, encoding: .utf8) }
                        self.teardownPeerOnlyLocked()
                        DispatchQueue.main.async {
                            self.invalidateStatsTimerOnMain()
                            if !self.closed {
                                self.status = "Disconnected"
                                self.connected = false
                                self.errorMessage = (reasonStr?.isEmpty == false ? reasonStr : nil)
                                    ?? (closeCode == 4029 ? "Monthly relay cap reached" : "Access revoked")
                            }
                        }
                    } else {
                        DispatchQueue.main.async {
                            if !self.closed && !self.paused {
                                self.status = "Signal offline"
                                self.connected = false
                                self.errorMessage = err.localizedDescription
                            }
                        }
                    }
                }
            }
        }
    }

    private func handleSignalLocked(_ msg: [String: Any], peer: RTCPeerConnection, task: URLSessionWebSocketTask) {
        guard !closed, !paused, pc === peer, wsTask === task else { return }
        let type = (msg["type"] as? String) ?? ""
        switch type {
        case "nvr_channels":
            let raw = (msg["channels"] as? [[String: Any]]) ?? []
            let parsed = PtzProtocol.parseNvrChannels(raw)
            let chosen = WallStateLogic.preferredChannel(channels: parsed, preferHd: preferHd, requested: requestedChannel)
            cachedChannels = parsed
            requestedChannel = chosen
            DispatchQueue.main.async {
                self.channels = parsed
                self.activeChannel = chosen
            }
            if !offerSent && !chosen.isEmpty {
                sendOfferNowLocked(peer: peer, task: task, channel: chosen)
            }
        case "ptz_caps":
            let caps = PtzProtocol.parsePtzCaps(msg)
            DispatchQueue.main.async {
                self.ptzCaps = caps
            }
        case "ptz_result":
            let res = PtzProtocol.parsePtzResult(msg)
            handlePtzResultLocked(res)
        case "device_caps":
            let caps = UdcpProtocol.parseDeviceCaps(msg)
            DispatchQueue.main.async {
                self.deviceCapsByChannel[caps.channel] = caps
            }
        case "device_state":
            let st = UdcpProtocol.parseDeviceState(msg)
            DispatchQueue.main.async {
                self.deviceStateByChannel[st.channel] = st
            }
        case "device_ctrl_result":
            let res = UdcpProtocol.parseCtrlResult(msg)
            DispatchQueue.main.async {
                if let st = res.state {
                    let key = st.channel.isEmpty ? res.channel : st.channel
                    self.deviceStateByChannel[key] = st
                }
                if res.ok {
                    if res.action != "get_state" {
                        self.ctrlNotice = res.msg.isEmpty ? "Control applied" : res.msg
                        self.ctrlNoticeIsError = false
                    }
                } else {
                    self.ctrlNotice = UdcpProtocol.friendlyError(res.error, fallback: res.msg)
                    self.ctrlNoticeIsError = true
                }
            }
        case "cam_event":
            let ev = UdcpProtocol.parseCamEvent(msg)
            DispatchQueue.main.async {
                self.liveEvents.insert(ev, at: 0)
                if self.liveEvents.count > 20 {
                    self.liveEvents = Array(self.liveEvents.prefix(20))
                }
            }
        case "rec_days_result":
            handleRecDaysResultLocked(RecProtocol.parseRecDaysResult(msg))
        case "rec_timeline_result":
            handleRecTimelineResultLocked(RecProtocol.parseRecTimelineResult(msg))
        case "welcome", "presence":
            let pubOnline = (msg["publisher_online"] as? Bool) ?? false
            if pubOnline {
                if needsRenegotiate || (publisherWasOffline && offerSent) {
                    needsRenegotiate = false
                    publisherWasOffline = false
                    generation &+= 1
                    let gen = generation
                    connectTask?.cancel()
                    connectTask = Task { [weak self] in
                        await self?.connectInternal(expectedGeneration: gen)
                    }
                } else {
                    publisherWasOffline = false
                    if camera.isNvr && requestedChannel.isEmpty {
                        sendJSONLocked(["type": "list_channels"], over: task)
                    } else if !offerSent {
                        sendOfferNowLocked(peer: peer, task: task, channel: requestedChannel)
                    }
                }
            } else {
                cancelPtzHeartbeatOnlyLocked()
                publisherWasOffline = true
                if offerSent { needsRenegotiate = true }
                DispatchQueue.main.async {
                    self.status = "Camera Standby"
                    self.connected = false
                }
            }
        case "answer":
            if let sdpStr = msg["sdp"] as? String, !sdpStr.isEmpty {
                let sdp = RTCSessionDescription(type: .answer, sdp: sdpStr)
                peer.setRemoteDescription(sdp) { [weak self] setErr in
                    guard let self = self, setErr == nil else { return }
                    self.stateQueue.async {
                        guard !self.closed, !self.paused, self.pc === peer else { return }
                        self.remoteSet = true
                        let queued = self.pendingIce
                        self.pendingIce = []
                        for c in queued {
                            peer.add(c) { _ in }
                        }
                    }
                }
            }
        case "ice":
            if let co = msg["candidate"] as? [String: Any],
               let candStr = co["candidate"] as? String, !candStr.isEmpty {
                let mid = (co["sdpMid"] as? String) ?? "0"
                let idx = Int32((co["sdpMLineIndex"] as? Int) ?? 0)
                let cand = RTCIceCandidate(sdp: candStr, sdpMLineIndex: idx, sdpMid: mid)
                if !remoteSet {
                    if pendingIce.count < 128 {
                        pendingIce.append(cand)
                    }
                } else {
                    peer.add(cand) { _ in }
                }
            }
        case "error":
            let err = (msg["error"] as? String) ?? "Stream notice"
            DispatchQueue.main.async {
                self.errorMessage = err
                self.connected = false
            }
        default:
            break
        }
    }

    private func invalidateStatsTimerOnMain() {
        statsTimer?.invalidate()
        statsTimer = nil
    }

    private func startStatsTimerOnMain(for targetPeer: RTCPeerConnection) {
        invalidateStatsTimerOnMain()
        statsTimer = Timer.scheduledTimer(withTimeInterval: 2.0, repeats: true) { [weak self] _ in
            guard let self = self else { return }
            let isCurrent: Bool = self.stateQueue.sync {
                !self.closed && !self.paused && self.pc === targetPeer
            }
            guard isCurrent else {
                self.invalidateStatsTimerOnMain()
                return
            }
            targetPeer.statistics { [weak self] report in
                guard let self = self else { return }
                var cands: [String: String] = [:]
                var isRelay = false
                var hasPair = false
                var width = 0
                var height = 0
                var fps = 0.0
                var bytes: Int64 = 0

                for stat in report.statistics.values {
                    if stat.type == "local-candidate" || stat.type == "remote-candidate" {
                        cands[stat.id] = (stat.values["candidateType"] as? String) ?? ""
                    }
                }
                for stat in report.statistics.values {
                    if stat.type == "candidate-pair" {
                        let nom = (stat.values["nominated"] as? Bool) ?? false
                        let st = (stat.values["state"] as? String) ?? ""
                        if nom || st == "succeeded" {
                            hasPair = true
                            let lt = cands[(stat.values["localCandidateId"] as? String) ?? ""] ?? ""
                            let rt = cands[(stat.values["remoteCandidateId"] as? String) ?? ""] ?? ""
                            if lt == "relay" || rt == "relay" { isRelay = true }
                        }
                    } else if stat.type == "inbound-rtp" && (stat.values["kind"] as? String) == "video" {
                        width = (stat.values["frameWidth"] as? NSNumber)?.intValue ?? 0
                        height = (stat.values["frameHeight"] as? NSNumber)?.intValue ?? 0
                        fps = (stat.values["framesPerSecond"] as? NSNumber)?.doubleValue ?? 0
                        bytes = (stat.values["bytesReceived"] as? NSNumber)?.int64Value ?? 0
                    }
                }

                self.stateQueue.async {
                    guard !self.closed, !self.paused, self.pc === targetPeer else { return }
                    let now = Date().timeIntervalSince1970
                    var kbpsText = ""
                    if self.prevTs > 0 && now > self.prevTs && bytes > self.prevBytes {
                        let kbps = Int(Double((bytes - self.prevBytes) * 8) / ((now - self.prevTs) * 1000.0))
                        kbpsText = kbps >= 1000 ? String(format: "%.1f Mbps", Double(kbps) / 1000.0) : "\(kbps) kbps"
                    }
                    if bytes > 0 {
                        self.prevBytes = bytes
                        self.prevTs = now
                    }
                    var parts: [String] = []
                    if width > 0 && height > 0 { parts.append("\(width)×\(height)") }
                    if fps > 0.5 { parts.append("\(Int(fps.rounded())) fps") }
                    if !kbpsText.isEmpty { parts.append(kbpsText) }

                    DispatchQueue.main.async {
                        if hasPair {
                            self.transportBadge = isRelay ? "VIP TURN Relay" : "Direct P2P (STUN)"
                        }
                        self.statsBadge = parts.joined(separator: " · ")
                    }
                }
            }
        }
    }

    private func teardownPeerOnlyLocked() {
        pingWork?.cancel()
        pingWork = nil
        ptzNoticeWork?.cancel()
        ptzNoticeWork = nil
        recNoticeWork?.cancel()
        recNoticeWork = nil
        cancelPtzMoveAndStopIfActiveLocked()
        abortActiveTransferLocked(sendWireAbort: false)
        closeRecRelayLocked()

        let oldDc = recDataChannel
        recDataChannel = nil
        oldDc?.delegate = nil
        oldDc?.close()

        DispatchQueue.main.async {
            self.recState.dataChannelOpen = false
            self.recState.loadingClip = false
            self.recState.exportingClip = false
            self.recState.transportMode = .connecting
        }

        if let r = attachedRenderer, let vt = attachedTrack {
            vt.remove(r)
        }
        attachedRenderer = nil
        attachedTrack = nil
        videoTrack = nil
        audioTrack = nil

        let oldWs = wsTask
        wsTask = nil
        oldWs?.cancel(with: .normalClosure, reason: nil)

        let oldPc = pc
        pc = nil
        oldPc?.close()

        remoteSet = false
        offerSent = false
        publisherWasOffline = false
        needsRenegotiate = false
        pendingIce = []
    }

    func close() {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed else { return }
            self.cancelPtzMoveAndStopIfActiveLocked()
            self.closed = true
            self.generation &+= 1
            self.connectTask?.cancel()
            self.connectTask = nil
            self.teardownPeerOnlyLocked()
            self.deleteAllPlaybackFilesLocked()
            self.deleteExportedFileLocked()
            DispatchQueue.main.async {
                self.invalidateStatsTimerOnMain()
            }
        }
    }
}

extension WebRTCCameraClient: RTCDataChannelDelegate {
    func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused, self.recDataChannel === dataChannel else { return }
            let open = dataChannel.readyState == .open
            let hasRelay = self.recRelayTask != nil
            DispatchQueue.main.async {
                self.recState.dataChannelOpen = open
                self.recState.transportMode = open ? .p2pDc : (hasRelay ? .vipRelay : .connecting)
            }
        }
    }

    func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        let isBin = buffer.isBinary
        let payload = buffer.data
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused, self.recDataChannel === dataChannel else { return }
            if isBin {
                self.handleRecBinaryFrameLocked(payload)
            } else if let text = String(data: payload, encoding: .utf8) {
                self.handleRecTextMessageLocked(text)
            }
        }
    }
}

extension WebRTCCameraClient: RTCPeerConnectionDelegate {
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused, self.pc === peerConnection else { return }
            if dataChannel.label == RecProtocol.dataChannelLabel && self.recDataChannel == nil {
                dataChannel.delegate = self
                self.recDataChannel = dataChannel
                let open = dataChannel.readyState == .open
                DispatchQueue.main.async {
                    self.recState.dataChannelOpen = open
                    if open { self.recState.transportMode = .p2pDc }
                }
            }
        }
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused, self.pc === peerConnection else { return }
            let vipTurn = self.isVipTurn
            DispatchQueue.main.async {
                switch newState {
                case .connected, .completed:
                    self.status = "Live"
                    self.connected = true
                    self.errorMessage = nil
                case .failed:
                    self.status = "Connection failed"
                    self.connected = false
                    self.errorMessage = vipTurn ? "Stream interrupted — tap Reconnect" : "Blocked by strict NAT (try Wi-Fi or VIP TURN)"
                case .disconnected:
                    self.status = "Reconnecting…"
                    self.connected = false
                default:
                    break
                }
            }
        }
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused,
                  self.pc === peerConnection, let task = self.wsTask else { return }
            let obj: [String: Any] = [
                "type": "ice",
                "candidate": [
                    "candidate": candidate.sdp,
                    "sdpMid": candidate.sdpMid ?? "0",
                    "sdpMLineIndex": Int(candidate.sdpMLineIndex),
                ],
            ]
            self.sendJSONLocked(obj, over: task)
        }
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd rtpReceiver: RTCRtpReceiver, streams mediaStreams: [RTCMediaStream]) {
        guard let track = rtpReceiver.track else { return }
        stateQueue.async { [weak self] in
            guard let self = self, !self.closed, !self.paused, self.pc === peerConnection else { return }
            if let vt = track as? RTCVideoTrack {
                vt.isEnabled = true
                if let pr = self.attachedRenderer, let pt = self.attachedTrack, pt !== vt {
                    pt.remove(pr)
                    self.attachedRenderer = nil
                    self.attachedTrack = nil
                }
                self.videoTrack = vt
                if let r = self.renderer {
                    vt.add(r)
                    self.attachedRenderer = r
                    self.attachedTrack = vt
                }
            } else if let at = track as? RTCAudioTrack {
                at.isEnabled = !self.muted
                self.audioTrack = at
            }
        }
    }
}

struct WebRTCVideoRepresentable: UIViewRepresentable {
    let client: WebRTCCameraClient
    let aspectMode: AspectMode

    final class Coordinator {
        weak var client: WebRTCCameraClient?
        init(client: WebRTCCameraClient) {
            self.client = client
        }
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(client: client)
    }

    func makeUIView(context: Context) -> RTCMTLVideoView {
        let view = RTCMTLVideoView(frame: .zero)
        view.videoContentMode = aspectMode == .fill ? .scaleAspectFill : .scaleAspectFit
        view.clipsToBounds = true
        context.coordinator.client = client
        client.attachRenderer(view)
        return view
    }

    func updateUIView(_ uiView: RTCMTLVideoView, context: Context) {
        context.coordinator.client = client
        uiView.videoContentMode = aspectMode == .fill ? .scaleAspectFill : .scaleAspectFit
        client.attachRenderer(uiView)
    }

    static func dismantleUIView(_ uiView: RTCMTLVideoView, coordinator: Coordinator) {
        coordinator.client?.detachRenderer(uiView)
    }
}
