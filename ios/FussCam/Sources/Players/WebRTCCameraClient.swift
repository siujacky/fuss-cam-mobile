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

    private let api: FussCamAPI
    private let camera: CameraItem
    private let preferHd: Bool

    private var requestedChannel: String
    private var muted: Bool
    private var pc: RTCPeerConnection?
    private var wsTask: URLSessionWebSocketTask?
    private var remoteSet = false
    private var offerSent = false
    private var pendingIce: [RTCIceCandidate] = []
    private weak var videoTrack: RTCVideoTrack?
    private weak var audioTrack: RTCAudioTrack?
    private weak var renderer: RTCVideoRenderer?
    private var statsTimer: Timer?
    private var prevBytes: Int64 = 0
    private var prevTs: TimeInterval = 0
    private var isVipTurn = false
    private var closed = false

    init(api: FussCamAPI, camera: CameraItem, preferHd: Bool, initialChannel: String = "", initialMuted: Bool = true) {
        self.api = api
        self.camera = camera
        self.preferHd = preferHd
        self.requestedChannel = initialChannel
        self.muted = initialMuted
        super.init()
        self.activeChannel = initialChannel
    }

    func attachRenderer(_ newRenderer: RTCVideoRenderer?) {
        if let prev = renderer, let vt = videoTrack {
            vt.remove(prev)
        }
        renderer = newRenderer
        if let r = newRenderer, let vt = videoTrack {
            vt.add(r)
        }
    }

    func setMuted(_ isMuted: Bool) {
        muted = isMuted
        audioTrack?.isEnabled = !isMuted
    }

    func start(channelOverride: String? = nil) {
        guard !closed else { return }
        if let ch = channelOverride { requestedChannel = ch }
        Task { [weak self] in
            await self?.connectInternal()
        }
    }

    func switchChannel(_ channel: String) {
        guard !closed else { return }
        requestedChannel = channel
        DispatchQueue.main.async {
            self.activeChannel = channel
            self.status = "Switching to \(channel)…"
            self.errorMessage = nil
        }
        Task { [weak self] in
            await self?.connectInternal()
        }
    }

    private func connectInternal() async {
        teardownPeerOnly()
        await MainActor.run {
            self.status = "Negotiating P2P…"
            self.connected = false
            self.errorMessage = nil
        }
        do {
            let ice = try await api.fetchIceServers(camId: camera.camId)
            let ticket = try await api.mintSignalTicket(camId: camera.camId)
            isVipTurn = ice.vipTurn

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
                throw FussCamAPIError.httpError("Failed to create PeerConnection")
            }
            let vInit = RTCRtpTransceiverInit()
            vInit.direction = .recvOnly
            peer.addTransceiver(of: .video, init: vInit)

            let aInit = RTCRtpTransceiverInit()
            aInit.direction = .recvOnly
            peer.addTransceiver(of: .audio, init: aInit)

            self.pc = peer
            self.remoteSet = false
            self.offerSent = false
            self.pendingIce = []

            let encTkt = ticket.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? ticket
            guard let wsUrl = api.wsUrl(path: "/v1/signal/\(camera.camId)?ticket=\(encTkt)") else {
                throw FussCamAPIError.invalidResponse
            }
            var req = URLRequest(url: wsUrl)
            req.setValue("FussCamApp/1.0 (iOS; Mobile)", forHTTPHeaderField: "User-Agent")
            let task = api.session.webSocketTask(with: req)
            self.wsTask = task
            task.resume()
            listenLoop(task: task, peer: peer)

            await MainActor.run {
                self.startStatsTimer()
            }
        } catch {
            await MainActor.run {
                self.status = "Error"
                self.connected = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func sendJSON(_ obj: [String: Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: obj),
              let str = String(data: data, encoding: .utf8) else { return }
        wsTask?.send(.string(str)) { _ in }
    }

    private func sendOfferNow(peer: RTCPeerConnection, channel: String) {
        guard !offerSent else { return }
        offerSent = true
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        peer.offer(for: constraints) { [weak self] sdp, err in
            guard let self = self, let sdp = sdp, err == nil else { return }
            peer.setLocalDescription(sdp) { _ in }
            var payload: [String: Any] = ["type": "offer", "sdp": sdp.sdp]
            if !channel.isEmpty { payload["channel"] = channel }
            self.sendJSON(payload)
        }
    }

    private func listenLoop(task: URLSessionWebSocketTask, peer: RTCPeerConnection) {
        task.receive { [weak self] result in
            guard let self = self, !self.closed else { return }
            switch result {
            case .success(let message):
                if case .string(let text) = message,
                   let data = text.data(using: .utf8),
                   let msg = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                    self.handleSignal(msg, peer: peer)
                }
                self.listenLoop(task: task, peer: peer)
            case .failure(let err):
                DispatchQueue.main.async {
                    if !self.closed {
                        self.status = "Signal offline"
                        self.connected = false
                        self.errorMessage = err.localizedDescription
                    }
                }
            }
        }
    }

    private func handleSignal(_ msg: [String: Any], peer: RTCPeerConnection) {
        let type = (msg["type"] as? String) ?? ""
        switch type {
        case "nvr_channels":
            let raw = (msg["channels"] as? [[String: Any]]) ?? []
            let parsed = raw.compactMap { c -> NvrChannel? in
                guard let name = c["name"] as? String else { return nil }
                return NvrChannel(
                    name: name,
                    res: (c["res"] as? String) ?? "",
                    online: (c["online"] as? Bool) ?? true,
                    audio: (c["audio"] as? Bool) ?? false
                )
            }
            let chosen = WallStateLogic.preferredChannel(channels: parsed, preferHd: preferHd, requested: requestedChannel)
            requestedChannel = chosen
            DispatchQueue.main.async {
                self.channels = parsed
                self.activeChannel = chosen
            }
            if !offerSent && !chosen.isEmpty {
                sendOfferNow(peer: peer, channel: chosen)
            }
        case "welcome", "presence":
            let pubOnline = (msg["publisher_online"] as? Bool) ?? false
            if pubOnline {
                if camera.isNvr && requestedChannel.isEmpty {
                    sendJSON(["type": "list_channels"])
                } else if !offerSent {
                    sendOfferNow(peer: peer, channel: requestedChannel)
                }
            } else if type == "presence" {
                DispatchQueue.main.async {
                    self.status = "Camera Standby"
                    self.connected = false
                }
            }
        case "answer":
            if let sdpStr = msg["sdp"] as? String, !sdpStr.isEmpty {
                let sdp = RTCSessionDescription(type: .answer, sdp: sdpStr)
                peer.setRemoteDescription(sdp) { [weak self] _ in
                    guard let self = self else { return }
                    self.remoteSet = true
                    let queued = self.pendingIce
                    self.pendingIce = []
                    for c in queued {
                        peer.add(c) { _ in }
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
                    pendingIce.append(cand)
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

    private func startStatsTimer() {
        statsTimer?.invalidate()
        prevBytes = 0
        prevTs = 0
        statsTimer = Timer.scheduledTimer(withTimeInterval: 2.0, repeats: true) { [weak self] _ in
            guard let self = self, let peer = self.pc else { return }
            peer.statistics { report in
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

    private func teardownPeerOnly() {
        DispatchQueue.main.async {
            self.statsTimer?.invalidate()
            self.statsTimer = nil
        }
        if let r = renderer, let vt = videoTrack {
            vt.remove(r)
        }
        videoTrack = nil
        audioTrack = nil
        wsTask?.cancel(with: .normalClosure, reason: nil)
        wsTask = nil
        pc?.close()
        pc = nil
    }

    func close() {
        closed = true
        teardownPeerOnly()
    }
}

extension WebRTCCameraClient: RTCPeerConnectionDelegate {
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
        DispatchQueue.main.async {
            switch newState {
            case .connected, .completed:
                self.status = "Live"
                self.connected = true
                self.errorMessage = nil
            case .failed:
                self.status = "Connection failed"
                self.connected = false
                self.errorMessage = self.isVipTurn ? "Stream interrupted — tap Reconnect" : "Blocked by strict NAT (try Wi-Fi or VIP TURN)"
            case .disconnected:
                self.status = "Reconnecting…"
                self.connected = false
            default:
                break
            }
        }
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        let obj: [String: Any] = [
            "type": "ice",
            "candidate": [
                "candidate": candidate.sdp,
                "sdpMid": candidate.sdpMid ?? "0",
                "sdpMLineIndex": Int(candidate.sdpMLineIndex),
            ],
        ]
        sendJSON(obj)
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd rtpReceiver: RTCRtpReceiver, streams mediaStreams: [RTCMediaStream]) {
        guard let track = rtpReceiver.track else { return }
        DispatchQueue.main.async {
            if let vt = track as? RTCVideoTrack {
                vt.isEnabled = true
                self.videoTrack = vt
                if let r = self.renderer { vt.add(r) }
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

    func makeUIView(context: Context) -> RTCMTLVideoView {
        let view = RTCMTLVideoView(frame: .zero)
        view.videoContentMode = aspectMode == .fill ? .scaleAspectFill : .scaleAspectFit
        view.clipsToBounds = true
        client.attachRenderer(view)
        return view
    }

    func updateUIView(_ uiView: RTCMTLVideoView, context: Context) {
        uiView.videoContentMode = aspectMode == .fill ? .scaleAspectFill : .scaleAspectFit
    }

    static func dismantleUIView(_ uiView: RTCMTLVideoView, coordinator: ()) {
        // Renderer detached when client closes
    }
}
