import MobileVLCKit
import SwiftUI

/// Isolated per-tile MobileVLCKit RTSP player for direct LAN viewing (TCP/UDP, hardware VideoToolbox).
/// Implements bounded backoff reconnect, independent per-tile error handling, muted-by-default audio,
/// and Fit vs Fill aspect control without stretching video.
final class VLCRtspTileController: NSObject, ObservableObject, VLCMediaPlayerDelegate {
    @Published var status: String = "Connecting…"
    @Published var playing: Bool = false
    @Published var resolution: String = ""
    @Published var errorMessage: String?

    private let profile: LanRtspProfile
    private let player = VLCMediaPlayer()
    private var retryAttempt = 0
    private var retryWork: DispatchWorkItem?
    private var currentHd: Bool
    private var muted: Bool
    private var stopped = false

    init(profile: LanRtspProfile, preferHd: Bool, initialMuted: Bool) {
        self.profile = profile
        self.currentHd = preferHd
        self.muted = initialMuted
        super.init()
        player.delegate = self
    }

    func attachDrawable(_ view: UIView) {
        player.drawable = view
    }

    func setMuted(_ isMuted: Bool) {
        muted = isMuted
        player.audio?.isMuted = isMuted
    }

    func updateAspect(_ mode: AspectMode, containerSize: CGSize) {
        if mode == .fit {
            player.scaleFactor = 0
            return
        }
        let vSize = player.videoSize
        if vSize.width > 0 && vSize.height > 0 && containerSize.width > 0 && containerSize.height > 0 {
            let scaleX = containerSize.width / vSize.width
            let scaleY = containerSize.height / vSize.height
            let fillScale = max(scaleX, scaleY)
            player.scaleFactor = Float(fillScale * UIScreen.main.scale)
        } else {
            player.scaleFactor = 0
        }
    }

    func start(preferHd: Bool? = nil) {
        guard !stopped else { return }
        if let hd = preferHd { currentHd = hd }
        retryWork?.cancel()
        let urlStr = profile.url(preferHd: currentHd)
        guard let url = URL(string: urlStr) else {
            DispatchQueue.main.async {
                self.status = "Invalid RTSP URL"
                self.playing = false
            }
            return
        }
        DispatchQueue.main.async {
            self.status = "Connecting…"
            self.playing = false
            self.errorMessage = nil
        }
        let media = VLCMedia(url: url)
        media.addOption(profile.transport == .tcp ? "--rtsp-tcp" : "--no-rtsp-tcp")
        media.addOption("--network-caching=300")
        media.addOption("--clock-jitter=0")
        player.media = media
        player.audio?.isMuted = muted
        player.play()
    }

    func stop() {
        stopped = true
        retryWork?.cancel()
        retryWork = nil
        player.delegate = nil
        player.stop()
        player.drawable = nil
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
        retryWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            self?.start()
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
        controller.updateAspect(aspectMode, containerSize: uiView.bounds.size)
    }
}
