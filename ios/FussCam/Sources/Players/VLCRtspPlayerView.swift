import MobileVLCKit
import SwiftUI

/// Isolated per-tile MobileVLCKit RTSP player for direct LAN viewing (TCP/UDP, hardware VideoToolbox).
/// Implements bounded backoff reconnect, independent per-tile error handling, muted-by-default audio,
/// non-blocking background stop, strict rtsp(s):// validation, and Fit vs Fill aspect control.
final class VLCRtspTileController: NSObject, ObservableObject, VLCMediaPlayerDelegate {
    @Published var status: String = "Connecting…"
    @Published var playing: Bool = false
    @Published var resolution: String = ""
    @Published var errorMessage: String?

    private let profile: LanRtspProfile
    private let player = VLCMediaPlayer()
    private let vlcQueue = DispatchQueue(label: "us.fusscam.vlc.control")
    private var retryAttempt = 0
    private var retryWork: DispatchWorkItem?
    private var currentHd: Bool
    private var muted: Bool
    private var stopped = false
    private var lastAspectMode: AspectMode = .fit
    private var lastContainerSize: CGSize = .zero

    init(profile: LanRtspProfile, preferHd: Bool, initialMuted: Bool) {
        self.profile = profile
        self.currentHd = preferHd
        self.muted = initialMuted
        super.init()
        player.delegate = self
    }

    deinit {
        retryWork?.cancel()
        retryWork = nil
        let p = player
        let q = vlcQueue
        p.delegate = nil
        q.async {
            p.stop()
        }
    }

    func attachDrawable(_ view: UIView) {
        if player.drawable as AnyObject !== view {
            player.drawable = view
        }
    }

    func setMuted(_ isMuted: Bool) {
        muted = isMuted
        player.audio?.isMuted = isMuted
    }

    func updateAspect(_ mode: AspectMode, containerSize: CGSize) {
        lastAspectMode = mode
        if containerSize.width > 0 && containerSize.height > 0 {
            lastContainerSize = containerSize
        }
        if mode == .fit {
            player.scaleFactor = 0
            return
        }
        let vSize = player.videoSize
        let size = lastContainerSize
        if vSize.width > 0 && vSize.height > 0 && size.width > 0 && size.height > 0 {
            let scaleX = size.width / vSize.width
            let scaleY = size.height / vSize.height
            let fillScale = max(scaleX, scaleY)
            player.scaleFactor = Float(fillScale * UIScreen.main.scale)
        } else {
            player.scaleFactor = 0
        }
    }

    func start(preferHd: Bool? = nil) {
        stopped = false
        if let hd = preferHd { currentHd = hd }
        retryWork?.cancel()
        retryWork = nil
        player.delegate = self

        let urlStr = profile.url(preferHd: currentHd)
        guard WallStateLogic.isValidRtspUrl(urlStr), let url = URL(string: urlStr) else {
            DispatchQueue.main.async {
                self.status = "Invalid RTSP URL"
                self.playing = false
                self.errorMessage = "URL must start with rtsp:// or rtsps://"
            }
            return
        }
        DispatchQueue.main.async {
            self.status = "Connecting…"
            self.playing = false
            self.errorMessage = nil
        }
        let transport = profile.transport
        let isMuted = muted
        let p = player
        vlcQueue.async { [weak self] in
            guard let self = self, !self.stopped else { return }
            let media = VLCMedia(url: url)
            media.addOption(transport == .tcp ? "--rtsp-tcp" : "--no-rtsp-tcp")
            media.addOption("--network-caching=300")
            media.addOption("--clock-jitter=0")
            p.media = media
            p.audio?.isMuted = isMuted
            p.play()
        }
    }

    func pause() {
        stopped = true
        retryWork?.cancel()
        retryWork = nil
        let p = player
        vlcQueue.async {
            p.stop()
        }
        DispatchQueue.main.async {
            self.status = "Paused"
            self.playing = false
        }
    }

    func stop() {
        stopped = true
        retryWork?.cancel()
        retryWork = nil
        let p = player
        p.delegate = nil
        vlcQueue.async { [weak self] in
            p.stop()
            DispatchQueue.main.async {
                if self == nil || self?.stopped == true {
                    p.drawable = nil
                }
            }
        }
    }

    func mediaPlayerStateChanged(_ aNotification: Notification) {
        DispatchQueue.main.async { [weak self] in
            guard let self = self, !self.stopped else { return }
            switch self.player.state {
            case .playing:
                self.retryAttempt = 0
                self.status = "Live"
                self.playing = true
                self.errorMessage = nil
                self.player.audio?.isMuted = self.muted
                let sz = self.player.videoSize
                if sz.width > 0 && sz.height > 0 {
                    self.resolution = "\(Int(sz.width))×\(Int(sz.height))"
                    if self.lastAspectMode == .fill {
                        self.updateAspect(.fill, containerSize: self.lastContainerSize)
                    }
                }
            case .buffering, .opening:
                self.status = "Buffering…"
                self.playing = false
            case .error, .ended:
                self.scheduleReconnect()
            default:
                break
            }
        }
    }

    private func scheduleReconnect() {
        guard !stopped else { return }
        let wait = WallStateLogic.boundedBackoffSeconds(attempt: retryAttempt)
        retryAttempt += 1
        status = "Retrying (\(Int(wait))s)…"
        playing = false
        errorMessage = "Stream disconnected — retrying…"
        retryWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, !self.stopped else { return }
            self.start()
        }
        retryWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + wait, execute: work)
    }
}

struct VLCRtspVideoView: UIViewRepresentable {
    let controller: VLCRtspTileController
    let aspectMode: AspectMode

    func makeUIView(context: Context) -> UIView {
        let v = UIView(frame: .zero)
        v.backgroundColor = .black
        v.clipsToBounds = true
        controller.attachDrawable(v)
        return v
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        controller.attachDrawable(uiView)
        controller.updateAspect(aspectMode, containerSize: uiView.bounds.size)
    }
}
