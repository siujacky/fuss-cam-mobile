import AVFoundation
import AVKit
import SwiftUI
import UIKit

/// iOS 15+ compatible share sheet for exporting downloaded MP4 recording clips.
struct ActivityShareSheet: UIViewControllerRepresentable {
    let activityItems: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: activityItems, applicationActivities: nil)
    }

    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}

/// Manages an AVPlayer instance for seamless NVR MP4 clip playback, speed control,
/// real-time playhead progress, and automatic segment advance on completion.
final class RecordedClipPlayerController: ObservableObject {
    let player = AVPlayer()

    private var timeObserverToken: Any?
    private var endObserver: NSObjectProtocol?
    private var failObserver: NSObjectProtocol?
    private var statusObservation: NSKeyValueObservation?
    private var failureReported = false
    private var currentLoadedSeq: UInt64 = 0
    private var currentSpeed: Float = 1.0
    private var currentPaused: Bool = false

    var onPositionChangedMs: ((Int64) -> Void)?
    var onClipEnded: (() -> Void)?
    var onClipPlaying: (() -> Void)?
    var onClipFailed: ((String) -> Void)?

    init() {
        player.actionAtItemEnd = .pause
        let interval = CMTime(seconds: 0.25, preferredTimescale: 600)
        timeObserverToken = player.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] time in
            guard let self = self, !self.currentPaused else { return }
            let sec = CMTimeGetSeconds(time)
            if sec.isFinite && sec >= 0 {
                self.onPositionChangedMs?(Int64((sec * 1000.0).rounded()))
            }
        }
    }

    deinit {
        cleanup()
    }

    func load(url: URL, seq: UInt64, muted: Bool, speed: Float, isPaused: Bool) {
        currentSpeed = speed
        currentPaused = isPaused
        player.isMuted = muted

        if currentLoadedSeq != seq {
            currentLoadedSeq = seq
            removeItemObservers()
            failureReported = false

            let item = AVPlayerItem(url: url)
            endObserver = NotificationCenter.default.addObserver(
                forName: .AVPlayerItemDidPlayToEndTime,
                object: item,
                queue: .main
            ) { [weak self] _ in
                self?.onClipEnded?()
            }
            // Without these two a clip the phone cannot play just stays black.
            failObserver = NotificationCenter.default.addObserver(
                forName: .AVPlayerItemFailedToPlayToEndTime,
                object: item,
                queue: .main
            ) { [weak self] note in
                let error = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
                self?.reportFailure(error)
            }
            statusObservation = item.observe(\.status, options: [.new]) { [weak self] observed, _ in
                let status = observed.status
                let error = observed.error
                DispatchQueue.main.async {
                    guard let self = self, self.player.currentItem === observed else { return }
                    switch status {
                    case .readyToPlay:
                        self.onClipPlaying?()
                    case .failed:
                        self.reportFailure(error)
                    default:
                        break
                    }
                }
            }

            player.replaceCurrentItem(with: item)
            if isPaused {
                player.pause()
            } else {
                player.play()
                player.rate = speed
            }
        }
    }

    func update(muted: Bool, speed: Float, isPaused: Bool) {
        currentSpeed = speed
        currentPaused = isPaused
        player.isMuted = muted
        if isPaused {
            player.pause()
        } else if player.currentItem != nil {
            if player.timeControlStatus != .playing {
                player.play()
            }
            player.rate = speed
        }
    }

    func cleanup() {
        removeItemObservers()
        if let token = timeObserverToken {
            player.removeTimeObserver(token)
            timeObserverToken = nil
        }
        player.pause()
        player.replaceCurrentItem(with: nil)
    }

    /// Reports a clip that cannot be played, once per clip.
    private func reportFailure(_ error: Error?) {
        guard !failureReported else { return }
        failureReported = true
        let reason = (error as NSError?).map { "\($0.localizedDescription), error \($0.code)" } ?? ""
        onClipFailed?(reason)
    }

    private func removeItemObservers() {
        if let obs = endObserver {
            NotificationCenter.default.removeObserver(obs)
            endObserver = nil
        }
        if let obs = failObserver {
            NotificationCenter.default.removeObserver(obs)
            failObserver = nil
        }
        statusObservation?.invalidate()
        statusObservation = nil
    }
}

private struct AVPlayerContainerRepresentable: UIViewControllerRepresentable {
    let player: AVPlayer
    let aspectMode: AspectMode

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let vc = AVPlayerViewController()
        vc.player = player
        vc.showsPlaybackControls = false
        vc.allowsPictureInPicturePlayback = false
        vc.view.backgroundColor = .black
        vc.videoGravity = aspectMode == .fill ? .resizeAspectFill : .resizeAspect
        return vc
    }

    func updateUIViewController(_ uiViewController: AVPlayerViewController, context: Context) {
        if uiViewController.player !== player {
            uiViewController.player = player
        }
        uiViewController.videoGravity = aspectMode == .fill ? .resizeAspectFill : .resizeAspect
    }
}

/// Native AVKit recorded MP4 clip player overlay.
struct RecordedClipPlayerView: View {
    let clipURL: URL
    let clipSeq: UInt64
    let aspectMode: AspectMode
    let muted: Bool
    let playbackSpeed: Float
    let isPaused: Bool
    let onPositionChangedMs: (Int64) -> Void
    let onClipEnded: () -> Void
    let onClipPlaying: () -> Void
    let onClipFailed: (String) -> Void

    @StateObject private var controller = RecordedClipPlayerController()

    private func passCallbacks() {
        controller.onPositionChangedMs = onPositionChangedMs
        controller.onClipEnded = onClipEnded
        controller.onClipPlaying = onClipPlaying
        controller.onClipFailed = onClipFailed
    }

    var body: some View {
        AVPlayerContainerRepresentable(player: controller.player, aspectMode: aspectMode)
            .onAppear {
                passCallbacks()
                controller.load(url: clipURL, seq: clipSeq, muted: muted, speed: playbackSpeed, isPaused: isPaused)
            }
            .onDisappear {
                controller.cleanup()
            }
            .onChange(of: clipSeq) { newSeq in
                passCallbacks()
                controller.load(url: clipURL, seq: newSeq, muted: muted, speed: playbackSpeed, isPaused: isPaused)
            }
            .onChange(of: muted) { newMuted in
                controller.update(muted: newMuted, speed: playbackSpeed, isPaused: isPaused)
            }
            .onChange(of: playbackSpeed) { newSpeed in
                controller.update(muted: muted, speed: newSpeed, isPaused: isPaused)
            }
            .onChange(of: isPaused) { newPaused in
                controller.update(muted: muted, speed: playbackSpeed, isPaused: newPaused)
            }
    }
}

/// Apple HIG frosted dark-glass Recording Timeline Studio dock matching PtzControlDockView.
struct TimelineControlDockView: View {
    let allowedWindow: RecWindow
    let recState: RecTimelineUIState
    let playheadEpochMs: Int64?
    let playbackSpeed: Float
    let isPaused: Bool
    let isCompactLandscape: Bool
    let onSelectDate: (String) -> Void
    let onRefreshDays: () -> Void
    let onSeekAndPlay: (Int64) -> Void
    let onGoLive: () -> Void
    let onTogglePause: () -> Void
    let onSpeedChange: (Float) -> Void
    let onExportClip: (Int64) -> Void
    let onClose: () -> Void

    @State private var selectedRange: RecWindow
    @State private var zoomLevel: RecZoomLevel = .hours24
    @State private var scrubEpochMs: Int64? = nil
    @State private var dragLockedBounds: (startMs: Int64, endMs: Int64)? = nil

    private let ssdBlue = Color(red: 0.04, green: 0.518, blue: 1.0)
    private let hddPurple = Color(red: 0.749, green: 0.353, blue: 0.949)
    private let playheadRed = Color(red: 1.0, green: 0.271, blue: 0.227)
    private let cardSurface = Color(red: 0.12, green: 0.13, blue: 0.17)
    private let trackBg = Color(red: 0.10, green: 0.11, blue: 0.15)
    private let hairline = Color.white.opacity(0.16)
    private let speeds: [Float] = [0.5, 1.0, 2.0, 4.0]

    init(
        allowedWindow: RecWindow,
        recState: RecTimelineUIState,
        playheadEpochMs: Int64?,
        playbackSpeed: Float,
        isPaused: Bool,
        isCompactLandscape: Bool,
        onSelectDate: @escaping (String) -> Void,
        onRefreshDays: @escaping () -> Void,
        onSeekAndPlay: @escaping (Int64) -> Void,
        onGoLive: @escaping () -> Void,
        onTogglePause: @escaping () -> Void,
        onSpeedChange: @escaping (Float) -> Void,
        onExportClip: @escaping (Int64) -> Void,
        onClose: @escaping () -> Void
    ) {
        self.allowedWindow = allowedWindow
        self.recState = recState
        self.playheadEpochMs = playheadEpochMs
        self.playbackSpeed = playbackSpeed
        self.isPaused = isPaused
        self.isCompactLandscape = isCompactLandscape
        self.onSelectDate = onSelectDate
        self.onRefreshDays = onRefreshDays
        self.onSeekAndPlay = onSeekAndPlay
        self.onGoLive = onGoLive
        self.onTogglePause = onTogglePause
        self.onSpeedChange = onSpeedChange
        self.onExportClip = onExportClip
        self.onClose = onClose
        self._selectedRange = State(initialValue: allowedWindow)
    }

    private var rangeOptions: [RecWindow] {
        RecWindow.filterOptions(for: allowedWindow)
    }

    private var effectiveFilter: RecWindow {
        RecProtocol.effectiveWindow(allowed: allowedWindow, selectedFilter: selectedRange)
    }

    private var nowMs: Int64 {
        Int64(Date().timeIntervalSince1970 * 1000.0)
    }

    private var tzOffsetMin: Int {
        RecProtocol.localTzOffsetMin()
    }

    private var filteredDates: [String] {
        RecProtocol.filterDates(recState.availableDates, window: effectiveFilter, nowMs: nowMs, tzOffsetMin: tzOffsetMin)
    }

    private var filteredSpans: [RecordingSpan] {
        RecProtocol.filterSpans(recState.spans, window: effectiveFilter, nowMs: nowMs)
    }

    private var dayBounds: (startMs: Int64, endMs: Int64)? {
        guard let sel = recState.selectedDate else { return nil }
        return RecProtocol.localDayBoundsEpochMs(dateStr: sel, tzOffsetMin: tzOffsetMin)
    }

    private var defaultCursorMs: Int64 {
        if let last = filteredSpans.last {
            return max(last.startEpochMs, last.endEpochMs - 30_000)
        }
        if let bounds = dayBounds {
            return bounds.startMs + 43_200_000
        }
        return nowMs
    }

    private var displayCursorMs: Int64 {
        scrubEpochMs ?? playheadEpochMs ?? defaultCursorMs
    }

    private var viewBounds: (startMs: Int64, endMs: Int64) {
        if let locked = dragLockedBounds {
            return locked
        }
        guard let bounds = dayBounds else {
            let winMs = Int64(zoomLevel.windowSec * 1000.0)
            return (nowMs - winMs, nowMs)
        }
        if zoomLevel == .hours24 {
            return bounds
        }
        let anchor = playheadEpochMs ?? defaultCursorMs
        let winMs = Int64(zoomLevel.windowSec * 1000.0)
        let maxStart = max(bounds.startMs, bounds.endMs - winMs)
        let start = min(maxStart, max(bounds.startMs, anchor - winMs / 2))
        return (start, min(bounds.endMs, start + winMs))
    }

    private var earliestAllowedMs: Int64? {
        RecProtocol.earliestAllowedEpochMs(window: effectiveFilter, nowMs: nowMs)
    }

    private func resolveSeekTarget(_ rawMs: Int64) -> Int64 {
        let clamped = RecProtocol.clampEpochMs(rawMs, window: effectiveFilter, nowMs: nowMs) ?? rawMs
        let spans = filteredSpans
        guard !spans.isEmpty else { return clamped }
        if spans.contains(where: { clamped >= $0.startEpochMs && clamped < $0.endEpochMs }) {
            return clamped
        }
        var bestSpan = spans[0]
        var bestDist = Int64.max
        for span in spans {
            let d: Int64
            if clamped < span.startEpochMs {
                d = span.startEpochMs - clamped
            } else {
                d = clamped - span.endEpochMs
            }
            if d < bestDist {
                bestDist = d
                bestSpan = span
            }
        }
        if clamped < bestSpan.startEpochMs {
            return bestSpan.startEpochMs
        }
        return max(bestSpan.startEpochMs, bestSpan.endEpochMs - 15_000)
    }

    private func speedText(_ spd: Float) -> String {
        switch spd {
        case 0.5: return "0.5×"
        case 1.0: return "1×"
        case 2.0: return "2×"
        case 4.0: return "4×"
        default: return "\(spd)×"
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: isCompactLandscape ? 6 : 9) {
            headerRow

            if let notice = recState.statusNotice, !notice.isEmpty {
                Text(notice)
                    .font(.caption2.weight(.medium))
                    .foregroundColor(recState.noticeIsError ? Color(red: 1.0, green: 0.41, blue: 0.38) : .green)
                    .lineLimit(2)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .fill(recState.noticeIsError ? Color.red.opacity(0.22) : Color.green.opacity(0.18))
                    )
            }

            rangeAndDatesRow
            readoutAndZoomRow
            scrubberCanvas
            transportControlsRow
        }
        .padding(.horizontal, 14)
        .padding(.vertical, isCompactLandscape ? 8 : 11)
        .frame(maxWidth: .infinity)
        .background(
            ZStack {
                Color(red: 0.08, green: 0.09, blue: 0.12).opacity(0.94)
                Rectangle().fill(.ultraThinMaterial)
            }
        )
        .clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .stroke(hairline, lineWidth: 0.5)
        )
        .environment(\.colorScheme, .dark)
        .onChange(of: selectedRange) { _ in
            let dates = filteredDates
            if let first = dates.first {
                if let sel = recState.selectedDate, dates.contains(sel) {
                    return
                }
                onSelectDate(first)
            }
        }
    }

    private var transportColor: Color {
        switch recState.transportMode {
        case .p2pDc: return .green
        case .vipRelay: return hddPurple
        case .connecting: return .yellow
        }
    }

    private var headerRow: some View {
        HStack(spacing: 6) {
            Text("Recording Timeline")
                .font(.subheadline.bold())
                .foregroundColor(.white)
                .lineLimit(1)

            Text(allowedWindow.historyBadge)
                .font(.caption2.bold())
                .foregroundColor(ssdBlue)
                .padding(.horizontal, 7)
                .padding(.vertical, 2)
                .background(ssdBlue.opacity(0.2))
                .clipShape(Capsule())
                .lineLimit(1)

            Text(recState.transportMode.label)
                .font(.caption2.bold())
                .foregroundColor(transportColor)
                .padding(.horizontal, 7)
                .padding(.vertical, 2)
                .background(transportColor.opacity(0.18))
                .clipShape(Capsule())
                .lineLimit(1)

            Spacer()

            if recState.isPlayingRecording {
                Button(action: {
                    UIImpactFeedbackGenerator(style: .light).impactOccurred()
                    onGoLive()
                }) {
                    HStack(spacing: 4) {
                        Circle()
                            .fill(playheadRed)
                            .frame(width: 6, height: 6)
                        Text("Go Live")
                            .font(.caption2.bold())
                    }
                    .foregroundColor(Color(red: 1.0, green: 0.41, blue: 0.38))
                    .padding(.horizontal, 9)
                    .padding(.vertical, 4)
                    .background(Color.red.opacity(0.24))
                    .clipShape(Capsule())
                    .overlay(Capsule().stroke(Color.red.opacity(0.65), lineWidth: 0.75))
                }
            }

            Button(action: onRefreshDays) {
                Image(systemName: "arrow.clockwise")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundColor(.secondary)
                    .frame(width: 26, height: 26)
                    .background(Color.white.opacity(0.08))
                    .clipShape(Circle())
            }

            Button(action: onClose) {
                Image(systemName: "xmark")
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundColor(.secondary)
                    .frame(width: 26, height: 26)
                    .background(Color.white.opacity(0.08))
                    .clipShape(Circle())
            }
        }
    }

    private var rangeAndDatesRow: some View {
        HStack(spacing: 6) {
            if rangeOptions.count > 1 {
                HStack(spacing: 2) {
                    ForEach(rangeOptions) { opt in
                        let active = effectiveFilter == opt
                        Button(action: { selectedRange = opt }) {
                            Text(opt.compactLabel)
                                .font(.caption2.weight(active ? .bold : .medium))
                                .foregroundColor(active ? .white : .secondary)
                                .padding(.horizontal, 7)
                                .padding(.vertical, 4)
                                .background(
                                    RoundedRectangle(cornerRadius: 7, style: .continuous)
                                        .fill(active ? ssdBlue : Color.clear)
                                )
                        }
                    }
                }
                .padding(2)
                .background(
                    RoundedRectangle(cornerRadius: 9, style: .continuous)
                        .fill(Color(red: 0.14, green: 0.15, blue: 0.19))
                )
            }

            if recState.loadingDays {
                HStack(spacing: 6) {
                    ProgressView().scaleEffect(0.75)
                    Text("Loading dates…")
                        .font(.caption2)
                        .foregroundColor(.secondary)
                }
                Spacer()
            } else if filteredDates.isEmpty {
                Text("No recordings in selected window")
                    .font(.caption2)
                    .foregroundColor(.secondary)
                    .lineLimit(1)
                Spacer()
            } else {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 5) {
                        ForEach(filteredDates, id: \.self) { dateStr in
                            let selected = dateStr == recState.selectedDate
                            Button(action: { onSelectDate(dateStr) }) {
                                Text(RecProtocol.formatDateChipLabel(dateStr, nowMs: nowMs, tzOffsetMin: tzOffsetMin))
                                    .font(.caption2.weight(selected ? .bold : .medium))
                                    .foregroundColor(.white)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 4)
                                    .background(selected ? ssdBlue : cardSurface)
                                    .clipShape(Capsule())
                                    .overlay(Capsule().stroke(selected ? ssdBlue : hairline, lineWidth: 0.75))
                            }
                        }
                    }
                }
            }
        }
    }

    private var readoutAndZoomRow: some View {
        HStack(spacing: 8) {
            Text(RecProtocol.formatLocalTimeHms(displayCursorMs, tzOffsetMin: tzOffsetMin))
                .font(.caption.bold().monospaced())
                .foregroundColor(scrubEpochMs != nil ? playheadRed : .white)
                .padding(.horizontal, 8)
                .padding(.vertical, 3)
                .background(Color.white.opacity(0.1))
                .cornerRadius(7)

            HStack(spacing: 6) {
                HStack(spacing: 3) {
                    Circle().fill(ssdBlue).frame(width: 6, height: 6)
                    Text("SSD").font(.caption2).foregroundColor(.secondary)
                }
                HStack(spacing: 3) {
                    Circle().fill(hddPurple).frame(width: 6, height: 6)
                    Text("HDD").font(.caption2).foregroundColor(.secondary)
                }
            }

            Spacer()

            HStack(spacing: 2) {
                ForEach(RecZoomLevel.allCases) { z in
                    let active = zoomLevel == z
                    Button(action: { zoomLevel = z }) {
                        Text(z.label)
                            .font(.caption2.weight(active ? .bold : .medium))
                            .foregroundColor(active ? .white : .secondary)
                            .padding(.horizontal, 7)
                            .padding(.vertical, 3)
                            .background(
                                RoundedRectangle(cornerRadius: 6, style: .continuous)
                                    .fill(active ? Color.white.opacity(0.18) : Color.clear)
                            )
                    }
                }
            }
            .padding(2)
            .background(
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .fill(Color(red: 0.14, green: 0.15, blue: 0.19))
            )
        }
    }

    private var scrubberCanvas: some View {
        let bounds = viewBounds
        let durationMs = max(Int64(60_000), bounds.endMs - bounds.startMs)
        let spans = filteredSpans
        let cursor = displayCursorMs
        let earliest = earliestAllowedMs

        return VStack(spacing: 3) {
            GeometryReader { geo in
                let width = max(1.0, geo.size.width)
                ZStack {
                    Canvas { context, size in
                        let w = size.width
                        let h = size.height
                        let durD = Double(durationMs)

                        func msToX(_ ms: Int64) -> CGFloat {
                            CGFloat((Double(ms - bounds.startMs) / durD) * Double(w))
                        }

                        // Dimmed restricted region outside viewer's recWindow
                        if let eMs = earliest, eMs > bounds.startMs {
                            let rx = min(w, max(0, msToX(min(eMs, bounds.endMs))))
                            if rx > 0 {
                                context.fill(
                                    Path(CGRect(x: 0, y: 0, width: rx, height: h)),
                                    with: .color(Color.black.opacity(0.4))
                                )
                            }
                        }

                        // Subtle vertical grid lines
                        for i in 1..<4 {
                            let gx = w * CGFloat(i) / 4.0
                            var line = Path()
                            line.move(to: CGPoint(x: gx, y: 0))
                            line.addLine(to: CGPoint(x: gx, y: h))
                            context.stroke(line, with: .color(Color.white.opacity(0.11)), lineWidth: 1)
                        }

                        // Spans (SSD blue #0A84FF, HDD purple #BF5AF2)
                        let barTop = h * 0.22
                        let barH = h * 0.56
                        for span in spans {
                            let sMs = span.startEpochMs
                            let eMs = span.endEpochMs
                            if eMs <= bounds.startMs || sMs >= bounds.endMs { continue }
                            let x0 = min(w, max(0, msToX(max(sMs, bounds.startMs))))
                            let x1 = min(w, max(0, msToX(min(eMs, bounds.endMs))))
                            let segW = min(w - x0, max(2.5, x1 - x0))
                            let rect = CGRect(x: x0, y: barTop, width: segW, height: barH)
                            let color = span.tier == "hdd" ? hddPurple : ssdBlue
                            context.fill(
                                Path(roundedRect: rect, cornerRadius: 3),
                                with: .color(color)
                            )
                        }

                        // Red playhead needle + top handle dot
                        if cursor >= bounds.startMs && cursor <= bounds.endMs {
                            let px = min(w - 2, max(2, msToX(cursor)))
                            var needle = Path()
                            needle.move(to: CGPoint(x: px, y: 2))
                            needle.addLine(to: CGPoint(x: px, y: h - 2))
                            context.stroke(needle, with: .color(playheadRed), lineWidth: 2)
                            let dot = CGRect(x: px - 4, y: 2, width: 8, height: 8)
                            context.fill(Path(ellipseIn: dot), with: .color(playheadRed))
                        }
                    }

                    if recState.loadingTimeline {
                        HStack(spacing: 6) {
                            ProgressView().scaleEffect(0.7)
                            Text("Loading spans…")
                                .font(.caption2)
                                .foregroundColor(.white)
                        }
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .background(Color(red: 0.08, green: 0.09, blue: 0.12).opacity(0.85))
                        .cornerRadius(8)
                    }
                }
                .background(trackBg)
                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .stroke(hairline, lineWidth: 0.5)
                )
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { value in
                            if dragLockedBounds == nil {
                                dragLockedBounds = bounds
                            }
                            let activeBounds = dragLockedBounds ?? bounds
                            let spanMs = max(Int64(60_000), activeBounds.endMs - activeBounds.startMs)
                            let frac = min(1.0, max(0.0, Double(value.location.x / width)))
                            let target = activeBounds.startMs + Int64(frac * Double(spanMs))
                            scrubEpochMs = target
                        }
                        .onEnded { value in
                            let activeBounds = dragLockedBounds ?? bounds
                            let spanMs = max(Int64(60_000), activeBounds.endMs - activeBounds.startMs)
                            let frac = min(1.0, max(0.0, Double(value.location.x / width)))
                            let finalTarget = activeBounds.startMs + Int64(frac * Double(spanMs))
                            dragLockedBounds = nil
                            scrubEpochMs = nil
                            UIImpactFeedbackGenerator(style: .light).impactOccurred()
                            onSeekAndPlay(resolveSeekTarget(finalTarget))
                        }
                )
            }
            .frame(height: 48)

            HStack {
                ForEach(0..<5, id: \.self) { idx in
                    let tickMs = bounds.startMs + (durationMs * Int64(idx)) / 4
                    Text(RecProtocol.formatLocalTimeHm(tickMs, tzOffsetMin: tzOffsetMin))
                        .font(.system(size: 9, weight: .regular, design: .monospaced))
                        .foregroundColor(.secondary)
                    if idx < 4 {
                        Spacer()
                    }
                }
            }
        }
    }

    private var transportControlsRow: some View {
        HStack(spacing: 6) {
            Button(action: {
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                onSeekAndPlay(resolveSeekTarget(displayCursorMs - 15_000))
            }) {
                HStack(spacing: 2) {
                    Image(systemName: "gobackward.15")
                        .font(.system(size: 11, weight: .semibold))
                    Text("-15s")
                        .font(.caption2.bold())
                }
                .foregroundColor(.white)
                .padding(.horizontal, 8)
                .padding(.vertical, 6)
                .background(cardSurface)
                .clipShape(Capsule())
                .overlay(Capsule().stroke(hairline, lineWidth: 0.75))
            }

            if recState.activeClipURL != nil {
                Button(action: onTogglePause) {
                    Image(systemName: isPaused ? "play.fill" : "pause.fill")
                        .font(.system(size: 12, weight: .bold))
                        .foregroundColor(.white)
                        .frame(width: 30, height: 30)
                        .background(ssdBlue)
                        .clipShape(Circle())
                }
            }

            Button(action: {
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                onSeekAndPlay(resolveSeekTarget(displayCursorMs + 15_000))
            }) {
                HStack(spacing: 2) {
                    Text("+15s")
                        .font(.caption2.bold())
                    Image(systemName: "goforward.15")
                        .font(.system(size: 11, weight: .semibold))
                }
                .foregroundColor(.white)
                .padding(.horizontal, 8)
                .padding(.vertical, 6)
                .background(cardSurface)
                .clipShape(Capsule())
                .overlay(Capsule().stroke(hairline, lineWidth: 0.75))
            }

            HStack(spacing: 1) {
                ForEach(speeds, id: \.self) { spd in
                    let active = playbackSpeed == spd
                    Button(action: { onSpeedChange(spd) }) {
                        Text(speedText(spd))
                            .font(.caption2.weight(active ? .bold : .medium))
                            .foregroundColor(active ? .white : .secondary)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 4)
                            .background(
                                RoundedRectangle(cornerRadius: 6, style: .continuous)
                                    .fill(active ? ssdBlue : Color.clear)
                            )
                    }
                }
            }
            .padding(2)
            .background(
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .fill(Color(red: 0.14, green: 0.15, blue: 0.19))
            )

            Spacer()

            Button(action: {
                if !recState.exportingClip {
                    onExportClip(resolveSeekTarget(displayCursorMs))
                }
            }) {
                HStack(spacing: 4) {
                    if recState.exportingClip {
                        ProgressView().scaleEffect(0.65)
                    } else {
                        Image(systemName: "square.and.arrow.up")
                            .font(.system(size: 11, weight: .semibold))
                    }
                    Text("MP4")
                        .font(.caption2.bold())
                }
                .foregroundColor(filteredSpans.isEmpty ? .secondary : .white)
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(cardSurface)
                .clipShape(Capsule())
                .overlay(Capsule().stroke(hairline, lineWidth: 0.75))
            }
            .disabled(recState.exportingClip || filteredSpans.isEmpty)
        }
    }
}
