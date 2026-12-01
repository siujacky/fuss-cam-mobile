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
struct WallViewerView: View {
    let api: FussCamAPI
    let sources: [WallSource]
    @State var layout: WallLayout
    @State var aspectMode: AspectMode
    let onAspectChanged: (AspectMode) -> Void
    let onLayoutChanged: (WallLayout) -> Void
    let onExit: () -> Void

    @Environment(\.scenePhase) private var scenePhase
    @State private var focusedId: String?
    @State private var immersive: Bool = false
    @State private var showOverlay: Bool = true
    @State private var muted: Bool = true
    @State private var reconnectNonce: Int = 0

    init(
        api: FussCamAPI,
        sources: [WallSource],
        initialLayout: WallLayout,
        initialAspect: AspectMode,
        onAspectChanged: @escaping (AspectMode) -> Void,
        onLayoutChanged: @escaping (WallLayout) -> Void,
        onExit: @escaping () -> Void
    ) {
        self.api = api
        self.sources = sources
        self._layout = State(initialValue: sources.count <= 1 ? .single : initialLayout)
        self._aspectMode = State(initialValue: initialAspect)
        self._focusedId = State(initialValue: sources.count == 1 ? sources.first?.id : nil)
        self.onAspectChanged = onAspectChanged
        self.onLayoutChanged = onLayoutChanged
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
                                        tileView(for: src)
                                            .frame(width: cellW, height: cellH)
                                            .clipped()
                                            .contentShape(Rectangle())
                                            .onTapGesture {
                                                if immersive {
                                                    showOverlay.toggle()
                                                } else if sources.count > 1 && focusedId == nil {
                                                    focusedId = src.id
                                                } else {
                                                    showOverlay.toggle()
                                                }
                                            }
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
            UIApplication.shared.isIdleTimerDisabled = true
        }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
        }
        .onChange(of: scenePhase) { phase in
            UIApplication.shared.isIdleTimerDisabled = (phase == .active)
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
    private func tileView(for src: WallSource) -> some View {
        switch src {
        case .cloudWebRtc(let cam, let initCh):
            CloudWebRTCTileView(
                api: api,
                camera: cam,
                preferHd: isSingleView,
                initialChannel: initCh,
                aspectMode: aspectMode,
                muted: muted || !isSingleView,
                reconnectNonce: reconnectNonce,
                showChannelBar: isSingleView && (!immersive || showOverlay)
            )
            .id(src.id)
        case .localRtsp(let profile):
            LocalRtspTileView(
                profile: profile,
                preferHd: isSingleView,
                aspectMode: aspectMode,
                muted: muted || !isSingleView,
                reconnectNonce: reconnectNonce
            )
            .id(src.id)
        }
    }
}

private struct CloudWebRTCTileView: View {
    @StateObject private var client: WebRTCCameraClient
    let title: String
    let aspectMode: AspectMode
    let muted: Bool
    let reconnectNonce: Int
    let showChannelBar: Bool

    init(
        api: FussCamAPI,
        camera: CameraItem,
        preferHd: Bool,
        initialChannel: String,
        aspectMode: AspectMode,
        muted: Bool,
        reconnectNonce: Int,
        showChannelBar: Bool
    ) {
        _client = StateObject(wrappedValue: WebRTCCameraClient(
            api: api,
            camera: camera,
            preferHd: preferHd,
            initialChannel: initialChannel,
            initialMuted: muted
        ))
        self.title = camera.label
        self.aspectMode = aspectMode
        self.muted = muted
        self.reconnectNonce = reconnectNonce
        self.showChannelBar = showChannelBar
    }

    var body: some View {
        ZStack(alignment: .bottom) {
            Color.black
            WebRTCVideoRepresentable(client: client, aspectMode: aspectMode)

            VStack(spacing: 6) {
                if showChannelBar && client.channels.count > 1 {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 6) {
                            ForEach(client.channels) { ch in
                                let active = ch.name == client.activeChannel
                                Button(action: { client.switchChannel(ch.name) }) {
                                    Text(ch.res.isEmpty ? ch.name : "\(ch.name) · \(ch.res)")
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

                HStack {
                    Text(client.activeChannel.isEmpty ? title : "\(title) · \(client.activeChannel)")
                        .font(.caption.weight(.semibold))
                        .foregroundColor(.white)
                        .lineLimit(1)
                    Spacer()
                    Text([client.transportBadge, client.statsBadge.isEmpty ? client.status : client.statsBadge].joined(separator: " · "))
                        .font(.caption2)
                        .foregroundColor(client.connected ? .green : .yellow)
                        .lineLimit(1)
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 5)
                .background(Color.black.opacity(0.65))
            }

            if let err = client.errorMessage {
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
        .onAppear { client.start() }
        .onDisappear { client.close() }
        .onChange(of: muted) { client.setMuted($0) }
        .onChange(of: reconnectNonce) { _ in client.start() }
    }
}

private struct LocalRtspTileView: View {
    @StateObject private var controller: VLCRtspTileController
    let profile: LanRtspProfile
    let preferHd: Bool
    let aspectMode: AspectMode
    let muted: Bool
    let reconnectNonce: Int

    init(profile: LanRtspProfile, preferHd: Bool, aspectMode: AspectMode, muted: Bool, reconnectNonce: Int) {
        _controller = StateObject(wrappedValue: VLCRtspTileController(
            profile: profile,
            preferHd: preferHd,
            initialMuted: muted
        ))
        self.profile = profile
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
        }
        .onAppear { controller.start(preferHd: preferHd) }
        .onDisappear { controller.stop() }
        .onChange(of: preferHd) { controller.start(preferHd: $0) }
        .onChange(of: muted) { controller.setMuted($0) }
        .onChange(of: reconnectNonce) { _ in controller.start(preferHd: preferHd) }
    }
}
