import SwiftUI

private struct ImmersiveSystemBarsModifier: ViewModifier {
    let hidden: Bool

    func body(content: Content) -> some View {
        if #available(iOS 16.0, *) {
            content
                .statusBarHidden(hidden)
                .persistentSystemOverlays(hidden ? .hidden : .automatic)
        } else {
            content.statusBar(hidden: hidden)
        }
    }
}

/// Multi-camera Wall + True Immersive Full-Screen Viewer for iPhone & iPad.
/// Clean native SwiftUI design:
/// - True immersive mode hides app chrome + status bar + home indicator (restores cleanly on Back).
/// - UIApplication.shared.isIdleTimerDisabled active strictly during playback & cleared on exit/background.
/// - Independent Fit vs Fill aspect toggle (never stretched).
/// - Muted by default in multi-tile grid; substream in wall & HD main stream when focused.
/// - Pauses/disconnects tiles when scenePhase == .background and reconnects on .active.
struct WallViewerView: View {
    let api: FussCamAPI
    let sources: [WallSource]
    @State var layout: WallLayout
    @State var aspectMode: AspectMode
    let onAspectChanged: (AspectMode) -> Void
    let onLayoutChanged: (WallLayout) -> Void
    let onUnauthorized: () -> Void
    let onExit: () -> Void

    @Environment(\.scenePhase) private var scenePhase
    @State private var focusedId: String?
    @State private var immersive: Bool = false
    @State private var showOverlay: Bool = true
    @State private var muted: Bool = true
    @State private var reconnectNonce: Int = 0
    @State private var isSceneActive: Bool = true
    @State private var ptzOpen: Bool = false
    @State private var activeTilePtzAvailable: Bool = false
    @State private var timelineOpen: Bool = false
    @State private var activeTileRecAvailable: Bool = false

    init(
        api: FussCamAPI,
        sources: [WallSource],
        initialLayout: WallLayout,
        initialAspect: AspectMode,
        onAspectChanged: @escaping (AspectMode) -> Void,
        onLayoutChanged: @escaping (WallLayout) -> Void,
        onUnauthorized: @escaping () -> Void = {},
        onExit: @escaping () -> Void
    ) {
        self.api = api
        self.sources = sources
        self._layout = State(initialValue: sources.count <= 1 ? .single : initialLayout)
        self._aspectMode = State(initialValue: initialAspect)
        self._focusedId = State(initialValue: sources.count == 1 ? sources.first?.id : nil)
        self.onAspectChanged = onAspectChanged
        self.onLayoutChanged = onLayoutChanged
        self.onUnauthorized = onUnauthorized
        self.onExit = onExit
    }

    private var visibleSources: [WallSource] {
        if let f = focusedId {
            let matched = sources.filter { $0.id == f }
            return matched.isEmpty ? Array(sources.prefix(1)) : matched
        }
        return Array(sources.prefix(layout.maxTiles))
    }

    private var effectiveCols: Int {
        (focusedId != nil || visibleSources.count <= 1) ? 1 : layout.cols
    }

    private var isSingleView: Bool { visibleSources.count <= 1 }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            VStack(spacing: 0) {
                if !immersive {
                    topBar
                }

                GeometryReader { geo in
                    let cols = effectiveCols
                    let items = visibleSources
                    let rowCount = max(1, Int(ceil(Double(items.count) / Double(cols))))
                    let cellW = geo.size.width / CGFloat(cols)
                    let cellH = geo.size.height / CGFloat(rowCount)

                    VStack(spacing: 1) {
                        ForEach(0..<rowCount, id: \.self) { r in
                            HStack(spacing: 1) {
                                ForEach(0..<cols, id: \.self) { c in
                                    let idx = r * cols + c
                                    if idx < items.count {
                                        let src = items[idx]
                                        tileView(for: src) {
                                            if immersive {
                                                showOverlay.toggle()
                                            } else if sources.count > 1 && focusedId == nil {
                                                focusedId = src.id
                                            } else {
                                                showOverlay.toggle()
                                            }
                                        }
                                        .frame(width: cellW, height: cellH)
                                        .clipped()
                                    } else {
                                        Color(white: 0.05)
                                            .frame(width: cellW, height: cellH)
                                    }
                                }
                            }
                        }
                    }
                }
                .ignoresSafeArea(edges: immersive ? .all : .bottom)
            }

            if immersive && showOverlay {
                VStack {
                    immersiveOverlayBar
                    Spacer()
                }
            }
        }
        .modifier(ImmersiveSystemBarsModifier(hidden: immersive))
        .onAppear {
            isSceneActive = (scenePhase != .background)
            UIApplication.shared.isIdleTimerDisabled = true
        }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
        }
        .onChange(of: focusedId) { _ in
            ptzOpen = false
            timelineOpen = false
            if !isSingleView {
                activeTilePtzAvailable = false
                activeTileRecAvailable = false
            }
        }
        .onChange(of: isSingleView) { single in
            if !single {
                ptzOpen = false
                timelineOpen = false
                activeTilePtzAvailable = false
                activeTileRecAvailable = false
            }
        }
        .onChange(of: scenePhase) { phase in
            UIApplication.shared.isIdleTimerDisabled = (phase == .active)
            if phase == .background {
                isSceneActive = false
            } else if phase == .active {
                isSceneActive = true
            }
        }
    }

    private var topBar: some View {
        HStack(spacing: 10) {
            Button(action: {
                if focusedId != nil && sources.count > 1 {
                    focusedId = nil
                } else {
                    onExit()
                }
            }) {
                Image(systemName: "chevron.left")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundColor(.white)
                    .padding(8)
            }

            Text(isSingleView ? (visibleSources.first?.title ?? "Stream") : "Camera Wall (\(visibleSources.count))")
                .font(.headline)
                .foregroundColor(.white)
                .lineLimit(1)

            Spacer()

            if sources.count > 1 && focusedId == nil {
                Button(action: {
                    layout = layout.next
                    onLayoutChanged(layout)
                }) {
                    Label(layout.rawValue, systemImage: "square.grid.2x2")
                        .font(.caption.bold())
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(Color.white.opacity(0.15))
                        .foregroundColor(.white)
                        .cornerRadius(10)
                }
            }

            if isSingleView && activeTileRecAvailable {
                Button(action: {
                    let next = !timelineOpen
                    timelineOpen = next
                    if next { ptzOpen = false }
                }) {
                    Label("Timeline", systemImage: "clock.arrow.circlepath")
                        .font(.caption.bold())
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(timelineOpen ? Color(red: 0.04, green: 0.518, blue: 1.0) : Color.white.opacity(0.15))
                        .foregroundColor(.white)
                        .clipShape(Capsule())
                }
            }

            if isSingleView && activeTilePtzAvailable {
                Button(action: {
                    let next = !ptzOpen
                    ptzOpen = next
                    if next { timelineOpen = false }
                }) {
                    Label("PTZ", systemImage: "arrow.up.and.down.and.arrow.left.and.right")
                        .font(.caption.bold())
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(ptzOpen ? Color(red: 0.04, green: 0.518, blue: 1.0) : Color.white.opacity(0.15))
                        .foregroundColor(.white)
                        .clipShape(Capsule())
                }
            }

            Button(action: {
                aspectMode = aspectMode.toggled
                onAspectChanged(aspectMode)
            }) {
                Text(aspectMode.rawValue)
                    .font(.caption.bold())
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(Color.white.opacity(0.15))
                    .foregroundColor(.white)
                    .cornerRadius(10)
            }

            Button(action: { muted.toggle() }) {
                Image(systemName: muted ? "speaker.slash.fill" : "speaker.wave.2.fill")
                    .foregroundColor(muted ? .gray : .green)
                    .padding(6)
            }

            Button(action: { reconnectNonce += 1 }) {
                Image(systemName: "arrow.clockwise")
                    .foregroundColor(.white)
                    .padding(6)
            }

            Button(action: {
                immersive = true
                showOverlay = false
            }) {
                Image(systemName: "arrow.up.left.and.arrow.down.right")
                    .foregroundColor(.white)
                    .padding(6)
            }
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(Color(red: 0.07, green: 0.08, blue: 0.12))
    }

    private var immersiveOverlayBar: some View {
        HStack(spacing: 10) {
            Button(action: {
                immersive = false
                showOverlay = true
            }) {
                Label("Back", systemImage: "chevron.left")
                    .font(.subheadline.bold())
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .background(.ultraThinMaterial, in: Capsule())
                    .overlay(Capsule().stroke(Color.white.opacity(0.2), lineWidth: 0.5))
                    .foregroundColor(.white)
            }

            Spacer()

            if isSingleView && activeTileRecAvailable {
                Button(action: {
                    let next = !timelineOpen
                    timelineOpen = next
                    if next { ptzOpen = false }
                }) {
                    Label("Timeline", systemImage: "clock.arrow.circlepath")
                        .font(.subheadline.bold())
                        .padding(.horizontal, 13)
                        .padding(.vertical, 9)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(Capsule().stroke(timelineOpen ? Color(red: 0.04, green: 0.518, blue: 1.0) : Color.white.opacity(0.2), lineWidth: timelineOpen ? 1.0 : 0.5))
                        .foregroundColor(timelineOpen ? Color(red: 0.04, green: 0.518, blue: 1.0) : .white)
                }
            }

            if isSingleView && activeTilePtzAvailable {
                Button(action: {
                    let next = !ptzOpen
                    ptzOpen = next
                    if next { timelineOpen = false }
                }) {
                    Label("PTZ", systemImage: "arrow.up.and.down.and.arrow.left.and.right")
                        .font(.subheadline.bold())
                        .padding(.horizontal, 13)
                        .padding(.vertical, 9)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(Capsule().stroke(ptzOpen ? Color(red: 0.04, green: 0.518, blue: 1.0) : Color.white.opacity(0.2), lineWidth: ptzOpen ? 1.0 : 0.5))
                        .foregroundColor(ptzOpen ? Color(red: 0.04, green: 0.518, blue: 1.0) : .white)
                }
            }

            if sources.count > 1 {
                Button(action: {
                    if focusedId != nil {
                        focusedId = nil
                    } else {
                        layout = layout.next
                        onLayoutChanged(layout)
                    }
                }) {
                    Label(focusedId != nil ? "Wall" : layout.rawValue, systemImage: "square.grid.2x2")
                        .font(.subheadline.bold())
                        .padding(.horizontal, 13)
                        .padding(.vertical, 9)
                        .background(.ultraThinMaterial, in: Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.2), lineWidth: 0.5))
                        .foregroundColor(.white)
                }
            }

            Button(action: {
                aspectMode = aspectMode.toggled
                onAspectChanged(aspectMode)
            }) {
                Text(aspectMode.rawValue)
                    .font(.subheadline.bold())
                    .padding(.horizontal, 13)
                    .padding(.vertical, 9)
                    .background(.ultraThinMaterial, in: Capsule())
                    .overlay(Capsule().stroke(Color.white.opacity(0.2), lineWidth: 0.5))
                    .foregroundColor(.white)
            }

            Button(action: { muted.toggle() }) {
                Image(systemName: muted ? "speaker.slash.fill" : "speaker.wave.2.fill")
                    .font(.subheadline)
                    .padding(10)
                    .background(.ultraThinMaterial, in: Circle())
                    .overlay(Circle().stroke(Color.white.opacity(0.2), lineWidth: 0.5))
                    .foregroundColor(muted ? .white : .green)
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, 14)
        .environment(\.colorScheme, .dark)
    }

    @ViewBuilder
    private func tileView(for src: WallSource, onVideoTap: @escaping () -> Void) -> some View {
        switch src {
        case .cloudWebRtc(let cam, let initCh):
            CloudWebRTCTileView(
                api: api,
                camera: cam,
                isActive: isSceneActive,
                preferHd: isSingleView,
                initialChannel: initCh,
                aspectMode: aspectMode,
                muted: muted || !isSingleView,
                reconnectNonce: reconnectNonce,
                showChannelBar: isSingleView && (!immersive || showOverlay),
                isSingleView: isSingleView,
                ptzOpen: ptzOpen && isSingleView,
                onPtzOpenChange: { open in
                    ptzOpen = open
                    if open { timelineOpen = false }
                },
                onPtzAvailabilityChanged: { available in
                    if isSingleView { activeTilePtzAvailable = available }
                },
                timelineOpen: timelineOpen && isSingleView,
                onTimelineOpenChange: { open in
                    timelineOpen = open
                    if open { ptzOpen = false }
                },
                onRecAvailabilityChanged: { available in
                    if isSingleView { activeTileRecAvailable = available }
                },
                onVideoTap: onVideoTap,
                onUnauthorized: onUnauthorized
            )
            .id(src.id)
        case .localRtsp(let profile):
            LocalRtspTileView(
                profile: profile,
                isActive: isSceneActive,
                preferHd: isSingleView,
                aspectMode: aspectMode,
                muted: muted || !isSingleView,
                reconnectNonce: reconnectNonce
            )
            .contentShape(Rectangle())
            .onTapGesture(perform: onVideoTap)
            .id(src.id)
        }
    }
}

private struct CloudWebRTCTileView: View {
    @StateObject private var client: WebRTCCameraClient
    let camera: CameraItem
    let isActive: Bool
    let preferHd: Bool
    let aspectMode: AspectMode
    let muted: Bool
    let reconnectNonce: Int
    let showChannelBar: Bool
    let isSingleView: Bool
    let ptzOpen: Bool
    let onPtzOpenChange: (Bool) -> Void
    let onPtzAvailabilityChanged: (Bool) -> Void
    let timelineOpen: Bool
    let onTimelineOpenChange: (Bool) -> Void
    let onRecAvailabilityChanged: (Bool) -> Void
    let onVideoTap: () -> Void

    @State private var playbackSpeed: Float = 1.0
    @State private var clipPaused: Bool = false
    @State private var clipPlayOffsetMs: Int64 = 0
    @State private var lastRequestedEpochMs: Int64? = nil
    @State private var lastPlayDurationSec: Double = RecProtocol.defaultPlayDurationSec
    @State private var lastSharedExportSeq: UInt64 = 0
    @State private var exportShareURL: URL? = nil
    @State private var clipFailure: String? = nil
    @State private var soundFallback = ClipSoundFallback()

    init(
        api: FussCamAPI,
        camera: CameraItem,
        isActive: Bool,
        preferHd: Bool,
        initialChannel: String,
        aspectMode: AspectMode,
        muted: Bool,
        reconnectNonce: Int,
        showChannelBar: Bool,
        isSingleView: Bool,
        ptzOpen: Bool,
        onPtzOpenChange: @escaping (Bool) -> Void,
        onPtzAvailabilityChanged: @escaping (Bool) -> Void,
        timelineOpen: Bool,
        onTimelineOpenChange: @escaping (Bool) -> Void,
        onRecAvailabilityChanged: @escaping (Bool) -> Void,
        onVideoTap: @escaping () -> Void,
        onUnauthorized: @escaping () -> Void
    ) {
        _client = StateObject(wrappedValue: WebRTCCameraClient(
            api: api,
            camera: camera,
            preferHd: preferHd,
            initialChannel: initialChannel,
            initialMuted: muted,
            onUnauthorized: onUnauthorized
        ))
        self.camera = camera
        self.isActive = isActive
        self.preferHd = preferHd
        self.aspectMode = aspectMode
        self.muted = muted
        self.reconnectNonce = reconnectNonce
        self.showChannelBar = showChannelBar
        self.isSingleView = isSingleView
        self.ptzOpen = ptzOpen
        self.onPtzOpenChange = onPtzOpenChange
        self.onPtzAvailabilityChanged = onPtzAvailabilityChanged
        self.timelineOpen = timelineOpen
        self.onTimelineOpenChange = onTimelineOpenChange
        self.onRecAvailabilityChanged = onRecAvailabilityChanged
        self.onVideoTap = onVideoTap
    }

    private var effectiveCaps: EffectivePtzCaps {
        client.effectivePtzCaps
    }

    private var ptzAvailable: Bool {
        isSingleView && camera.canPtz && effectiveCaps.supported
    }

    private var recAvailable: Bool {
        isSingleView && camera.canAccessRecordings
    }

    private var playheadEpochMs: Int64? {
        guard let base = client.recState.activeClipStartEpochMs ?? lastRequestedEpochMs else { return nil }
        return base + clipPlayOffsetMs
    }

    private var allowedSpans: [RecordingSpan] {
        RecProtocol.filterSpans(client.recState.spans, window: camera.recWindow)
    }

    /// Never asks the NVR for a moment before a recording really starts; it answers "no footage".
    /// When the spans don't cover the moment, it is asked for as it is and the NVR says.
    private func safeStart(for targetEpochMs: Int64) -> Int64 {
        RecProtocol.safeStartMs(requestedMs: targetEpochMs, spans: allowedSpans) ?? targetEpochMs
    }

    private func requestPiece(startMs: Int64, durationSec: Double, withSound: Bool) {
        lastRequestedEpochMs = startMs
        lastPlayDurationSec = durationSec
        clipPlayOffsetMs = 0
        clipPaused = false
        clipFailure = nil
        client.playRecording(
            startIso: RecProtocol.formatIso8601Utc(startMs),
            durationSec: durationSec,
            withAudio: withSound,
            download: false
        )
    }

    private func startRecording(at targetEpochMs: Int64, durationSec: Double = RecProtocol.defaultPlayDurationSec) {
        requestPiece(startMs: safeStart(for: targetEpochMs), durationSec: durationSec, withSound: soundFallback.withSound)
    }

    private func advanceToNextSegment() {
        guard let currentStart = client.recState.activeClipStartEpochMs ?? lastRequestedEpochMs else { return }
        let durSec = client.recState.activeClipDurationSec > 0.0
            ? client.recState.activeClipDurationSec
            : RecProtocol.defaultPlayDurationSec
        if let nextStartMs = RecProtocol.nextPieceStartMs(pieceStartMs: currentStart, pieceDurationSec: durSec, spans: allowedSpans) {
            requestPiece(startMs: nextStartMs, durationSec: RecProtocol.autoAdvanceDurationSec, withSound: soundFallback.withSound)
        } else {
            clipPaused = true
        }
    }

    private func handleClipFailed(_ reason: String) {
        let rec = client.recState
        if rec.loadingClip { return } // a newer piece is on its way and replaces this one
        guard let startMs = lastRequestedEpochMs ?? rec.activeClipStartEpochMs else { return }
        if soundFallback.shouldRetryWithoutSound(failedClipHadSound: rec.activeClipHasAudio) {
            requestPiece(startMs: startMs, durationSec: lastPlayDurationSec, withSound: false)
            client.postRecordingNotice("This clip would not play with sound, so it is loading again without sound.", isError: false)
        } else {
            clipFailure = RecProtocol.clipFailedMessage(reason)
        }
    }

    private func handleClipPlaying() {
        soundFallback.clipPlaying(hadSound: client.recState.activeClipHasAudio)
    }

    private func leaveRecordings() {
        clipPaused = false
        clipPlayOffsetMs = 0
        clipFailure = nil
        soundFallback.reset()
        client.stopRecordingPlayback()
    }

    /// A recording on screen gets the audio session as `.playback` while its clip plays with sound.
    private func updateRecordingAudio(muted isMuted: Bool) {
        let rec = client.recState
        RecordingAudioSession.shared.update(
            owner: ObjectIdentifier(client),
            recordingOnScreen: rec.isPlayingRecording,
            clipAudible: rec.isPlayingRecording && rec.activeClipURL != nil && !isMuted
        )
    }

    private var videoSurface: some View {
        let recState = client.recState
        let showingRecordedClip = recState.isPlayingRecording && recState.activeClipURL != nil
        let showChannelsNow = showChannelBar && !(timelineOpen && recAvailable)

        return ZStack(alignment: .bottom) {
            Color.black
            WebRTCVideoRepresentable(client: client, aspectMode: aspectMode)
                .opacity(showingRecordedClip ? 0.0 : 1.0)
                .contentShape(Rectangle())
                .onTapGesture(perform: onVideoTap)

            if showingRecordedClip, let clipURL = recState.activeClipURL {
                RecordedClipPlayerView(
                    clipURL: clipURL,
                    clipSeq: recState.activeClipSeq,
                    aspectMode: aspectMode,
                    muted: muted,
                    playbackSpeed: playbackSpeed,
                    isPaused: clipPaused,
                    onPositionChangedMs: { posMs in clipPlayOffsetMs = posMs },
                    onClipEnded: { advanceToNextSegment() },
                    onClipPlaying: { handleClipPlaying() },
                    onClipFailed: { reason in handleClipFailed(reason) }
                )
                .contentShape(Rectangle())
                .onTapGesture(perform: onVideoTap)
            }

            // A clip the phone could not play: say so instead of leaving the picture black.
            if showingRecordedClip, let failure = clipFailure {
                Text(failure)
                    .font(.caption)
                    .foregroundColor(Color(red: 1.0, green: 0.41, blue: 0.38))
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(Color.black.opacity(0.82))
                    .cornerRadius(10)
                    .padding(.horizontal, 24)
                    .frame(maxHeight: .infinity)
            }

            if recState.isPlayingRecording {
                VStack {
                    HStack {
                        HStack(spacing: 6) {
                            if recState.loadingClip {
                                ProgressView()
                                    .scaleEffect(0.7)
                                    .tint(.blue)
                                Text(
                                    recState.downloadProgressBytes > 0
                                        ? "Loading clip… \(RecProtocol.formatBytes(recState.downloadProgressBytes))"
                                        : "Loading clip…"
                                )
                                .font(.caption2.bold())
                                .foregroundColor(.white)
                            } else {
                                Circle()
                                    .fill(Color.red)
                                    .frame(width: 7, height: 7)
                                if let ph = playheadEpochMs {
                                    Text("REC · \(RecProtocol.formatLocalTimeHms(ph, tzOffsetMin: RecProtocol.localTzOffsetMin()))")
                                        .font(.caption2.bold().monospaced())
                                        .foregroundColor(.white)
                                } else {
                                    Text("RECORDING")
                                        .font(.caption2.bold().monospaced())
                                        .foregroundColor(.white)
                                }
                            }
                        }
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(Color(red: 0.08, green: 0.09, blue: 0.12).opacity(0.84))
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.24), lineWidth: 0.5))
                        Spacer()
                    }
                    .padding(10)
                    Spacer()
                }
            }

            VStack(spacing: 6) {
                if showChannelsNow && client.channels.count > 1 {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 6) {
                            ForEach(client.channels) { ch in
                                let active = ch.name == client.activeChannel
                                let baseText = ch.res.isEmpty ? ch.name : "\(ch.name) · \(ch.res)"
                                let withRec = ch.recording ? "\(baseText) · REC" : baseText
                                let chipText = (ch.ptz && camera.canPtz) ? "\(withRec) · PTZ" : withRec
                                Button(action: { client.switchChannel(ch.name) }) {
                                    Text(chipText)
                                        .font(.caption.bold())
                                        .padding(.horizontal, 12)
                                        .padding(.vertical, 6)
                                        .background(active ? Color.blue : Color.black.opacity(0.75))
                                        .foregroundColor(.white)
                                        .cornerRadius(16)
                                }
                            }
                        }
                        .padding(.horizontal, 8)
                    }
                }

                if isSingleView && (client.effectiveDeviceCaps != nil || !client.liveEvents.isEmpty) {
                    DeviceControlsBarView(
                        caps: client.effectiveDeviceCaps,
                        state: client.effectiveDeviceState,
                        liveEvents: client.liveEvents,
                        canControl: camera.canPtz,
                        isOwner: camera.isOwner,
                        notice: client.ctrlNotice,
                        noticeIsError: client.ctrlNoticeIsError,
                        onSendControl: { action, params in
                            client.sendDeviceControl(action: action, params: params)
                        }
                    )
                    .padding(.horizontal, 8)
                    .padding(.bottom, 4)
                }

                HStack {
                    Text(client.activeChannel.isEmpty ? camera.label : "\(camera.label) · \(client.activeChannel)")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white)
                        .lineLimit(1)
                    Spacer()
                    if recState.isPlayingRecording {
                        Text("\(recState.transportMode.label) · Recording")
                            .font(.caption2)
                            .foregroundColor(Color(red: 0.04, green: 0.518, blue: 1.0))
                            .lineLimit(1)
                    } else {
                        Text([client.transportBadge, client.statsBadge.isEmpty ? client.status : client.statsBadge].joined(separator: " · "))
                            .font(.caption2)
                            .foregroundColor(client.connected ? .green : .yellow)
                            .lineLimit(1)
                    }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 5)
                .background(Color.black.opacity(0.65))
            }

            if let err = client.errorMessage, !showingRecordedClip {
                Text(err)
                    .font(.caption)
                    .foregroundColor(.red)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(Color.black.opacity(0.82))
                    .cornerRadius(10)
                    .frame(maxHeight: .infinity)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func ptzDock(isLandscapeDock: Bool) -> some View {
        PtzControlDockView(
            caps: effectiveCaps,
            ptzState: client.ptzState,
            isOwner: camera.isOwner,
            isLandscapeDock: isLandscapeDock,
            onStartMove: { dir, spd in client.startPtzMove(dir, speed: spd) },
            onStopMove: { client.stopPtzMove(forceSendStop: true) },
            onStopMoveIfActive: { client.stopPtzMove(forceSendStop: false) },
            onHome: { spd in client.ptzHome(speed: spd) },
            onSetHome: { client.ptzSetHome() },
            onPresetGoto: { tok, spd in client.ptzPresetGoto(token: tok, speed: spd) },
            onPresetSet: { tok in client.ptzPresetSet(token: tok) },
            onPresetRemove: { tok in client.ptzPresetRemove(token: tok) },
            onCalibrate: { client.ptzCalibrate() },
            onCalibrateAbort: { client.ptzCalibrateAbort() },
            onClose: { onPtzOpenChange(false) }
        )
    }

    private func timelineDock(isCompactLandscape: Bool) -> some View {
        TimelineControlDockView(
            allowedWindow: camera.recWindow,
            recState: client.recState,
            playheadEpochMs: playheadEpochMs,
            playbackSpeed: playbackSpeed,
            isPaused: clipPaused,
            isCompactLandscape: isCompactLandscape,
            onSelectDate: { dateStr in client.requestRecTimeline(date: dateStr) },
            onRefreshDays: { client.requestRecDays() },
            onSeekAndPlay: { targetMs in startRecording(at: targetMs) },
            onGoLive: { leaveRecordings() },
            onTogglePause: { clipPaused.toggle() },
            onSpeedChange: { playbackSpeed = $0 },
            onExportClip: { startMs in
                client.playRecording(
                    startIso: RecProtocol.formatIso8601Utc(safeStart(for: startMs)),
                    durationSec: RecProtocol.exportClipDurationSec,
                    withAudio: true,
                    download: true
                )
            },
            onClose: {
                leaveRecordings()
                onTimelineOpenChange(false)
            }
        )
    }

    var body: some View {
        let showTimelineDock = timelineOpen && recAvailable
        let showPtzDock = ptzOpen && ptzAvailable && !showTimelineDock
        GeometryReader { geo in
            let isLandscapeDock = geo.size.width >= 600 && geo.size.width > geo.size.height
            if isLandscapeDock && showPtzDock {
                HStack(spacing: 0) {
                    videoSurface
                    ptzDock(isLandscapeDock: true)
                }
            } else {
                VStack(spacing: 0) {
                    videoSurface
                    if showTimelineDock {
                        timelineDock(isCompactLandscape: isLandscapeDock)
                    } else if showPtzDock {
                        ptzDock(isLandscapeDock: false)
                    }
                }
            }
        }
        .background(Color.black)
        .sheet(
            isPresented: Binding(
                get: { exportShareURL != nil },
                set: { if !$0 { exportShareURL = nil } }
            )
        ) {
            if let url = exportShareURL {
                ActivityShareSheet(activityItems: [url])
            }
        }
        .onAppear {
            if isSingleView {
                onPtzAvailabilityChanged(ptzAvailable)
                onRecAvailabilityChanged(recAvailable)
            }
            if isActive { client.start() }
        }
        .onDisappear {
            onPtzAvailabilityChanged(false)
            onRecAvailabilityChanged(false)
            RecordingAudioSession.shared.release(owner: ObjectIdentifier(client))
            client.close()
        }
        .onChange(of: isActive) { active in
            if active {
                client.resume()
            } else {
                client.pause()
            }
        }
        .onChange(of: preferHd) { hd in
            client.updatePreferHd(hd)
        }
        .onChange(of: muted) { newMuted in
            client.setMuted(newMuted || client.recState.isPlayingRecording)
            updateRecordingAudio(muted: newMuted)
        }
        .onChange(of: client.recState.isPlayingRecording) { playingRec in
            client.setMuted(muted || playingRec)
            updateRecordingAudio(muted: muted)
        }
        .onChange(of: client.recState.activeClipURL) { _ in
            updateRecordingAudio(muted: muted)
        }
        .onChange(of: reconnectNonce) { _ in
            if isActive { client.start() }
        }
        .onChange(of: ptzAvailable) { available in
            if isSingleView {
                onPtzAvailabilityChanged(available)
                if !available && ptzOpen {
                    onPtzOpenChange(false)
                }
            }
        }
        .onChange(of: recAvailable) { available in
            if isSingleView {
                onRecAvailabilityChanged(available)
                if !available && timelineOpen {
                    leaveRecordings()
                    onTimelineOpenChange(false)
                }
            }
        }
        .onChange(of: ptzOpen) { open in
            if open && ptzAvailable && isActive {
                client.requestPtzStatus()
            } else if !open {
                client.stopPtzMove(forceSendStop: false)
            }
        }
        .onChange(of: timelineOpen) { open in
            if open && recAvailable && isActive {
                client.requestRecDays()
            } else if !open && client.recState.isPlayingRecording {
                leaveRecordings()
            }
        }
        .onChange(of: client.activeChannel) { _ in
            // Another channel may carry another sound format, so give sound another chance there.
            soundFallback.reset()
            if ptzOpen && ptzAvailable && isActive {
                client.requestPtzStatus()
            }
            if timelineOpen && recAvailable && isActive {
                client.requestRecDays()
            }
        }
        .onChange(of: client.connected) { connected in
            if connected && ptzOpen && ptzAvailable && isActive {
                client.requestPtzStatus()
            }
            if connected && timelineOpen && recAvailable && isActive && client.recState.availableDates.isEmpty {
                client.requestRecDays()
            }
        }
        .onChange(of: client.recState.activeClipSeq) { seq in
            if seq > 0 {
                clipPlayOffsetMs = 0
                clipPaused = false
                clipFailure = nil
            }
        }
        .onChange(of: client.recState.exportSeq) { seq in
            if seq > lastSharedExportSeq, let url = client.recState.exportedClipURL {
                lastSharedExportSeq = seq
                exportShareURL = url
            }
        }
    }
}

private struct LocalRtspTileView: View {
    @StateObject private var controller: VLCRtspTileController
    let profile: LanRtspProfile
    let isActive: Bool
    let preferHd: Bool
    let aspectMode: AspectMode
    let muted: Bool
    let reconnectNonce: Int

    init(
        profile: LanRtspProfile,
        isActive: Bool,
        preferHd: Bool,
        aspectMode: AspectMode,
        muted: Bool,
        reconnectNonce: Int
    ) {
        _controller = StateObject(wrappedValue: VLCRtspTileController(
            profile: profile,
            preferHd: preferHd,
            initialMuted: muted
        ))
        self.profile = profile
        self.isActive = isActive
        self.preferHd = preferHd
        self.aspectMode = aspectMode
        self.muted = muted
        self.reconnectNonce = reconnectNonce
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            Color.black
            VLCRtspVideoView(controller: controller, aspectMode: aspectMode)
            HStack {
                Text(profile.name)
                    .font(.caption.weight(.semibold))
                    .foregroundColor(.white)
                    .lineLimit(1)
                Spacer()
                Text(["RTSP \(profile.transport.rawValue)", controller.resolution, controller.status]
                    .filter { !$0.isEmpty }
                    .joined(separator: " · "))
                    .font(.caption2)
                    .foregroundColor(controller.playing ? .green : .yellow)
                    .lineLimit(1)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 5)
            .background(Color.black.opacity(0.65))

            if let err = controller.errorMessage {
                Text(err)
                    .font(.caption)
                    .foregroundColor(.red)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(Color.black.opacity(0.82))
                    .cornerRadius(10)
                    .frame(maxHeight: .infinity)
            }
        }
        .onAppear {
            if isActive { controller.start(preferHd: preferHd) }
        }
        .onDisappear { controller.stop() }
        .onChange(of: isActive) { active in
            if active {
                controller.start(preferHd: preferHd)
            } else {
                controller.pause()
            }
        }
        .onChange(of: preferHd) { hd in
            if isActive { controller.start(preferHd: hd) }
        }
        .onChange(of: muted) { controller.setMuted($0) }
        .onChange(of: reconnectNonce) { _ in
            if isActive { controller.start(preferHd: preferHd) }
        }
    }
}
