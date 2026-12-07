import SwiftUI

@main
struct FussCamApp: App {
    private let store = KeychainStore.shared
    private let api = FussCamAPI(store: KeychainStore.shared)

    @AppStorage("fc_theme_mode") private var themeMode: String = "system"
    @State private var profile: UserProfile?
    @State private var cameras: [CameraItem] = []
    @State private var watchers: [LiveWatcher] = []
    @State private var lanProfiles: [LanRtspProfile] = KeychainStore.shared.loadLanProfiles()
    @State private var loadingCams = false
    @State private var offlineLanMode = false
    @State private var activeWallSources: [WallSource]?
    @State private var pendingDeepLink: (kind: String, code: String)?
    @State private var bannerText: String?

    var body: some Scene {
        WindowGroup {
            ZStack(alignment: .top) {
                if let sources = activeWallSources, !sources.isEmpty {
                    WallViewerView(
                        api: api,
                        sources: sources,
                        initialLayout: store.wallLayout,
                        initialAspect: store.aspectMode,
                        onAspectChanged: { store.aspectMode = $0 },
                        onLayoutChanged: { store.wallLayout = $0 },
                        onUnauthorized: handleUnauthorized,
                        onExit: { activeWallSources = nil }
                    )
                } else if let me = profile {
                    TabView {
                        CamerasTabView(
                            api: api,
                            cameras: cameras,
                            watchers: watchers,
                            loading: loadingCams,
                            pendingDeepLink: $pendingDeepLink,
                            onRefresh: { refreshCloud() },
                            onWatch: { cam in activeWallSources = [.cloudWebRtc(camera: cam)] },
                            onWatchAll: {
                                let eligible = cameras.filter { $0.supportsWebRtc }
                                if eligible.isEmpty {
                                    showBanner("No WebRTC cameras available")
                                } else {
                                    activeWallSources = eligible.map { .cloudWebRtc(camera: $0) }
                                }
                            },
                            onUnauthorized: handleUnauthorized,
                            onBanner: showBanner
                        )
                        .tabItem { Label("Cameras", systemImage: "video.fill") }

                        LanRtspTabView(
                            profiles: lanProfiles,
                            onSave: { list in
                                lanProfiles = list
                                store.saveLanProfiles(list)
                            },
                            onLaunchWall: { list in
                                if list.isEmpty {
                                    showBanner("Add at least one LAN RTSP camera first")
                                } else {
                                    activeWallSources = list.map { .localRtsp(profile: $0) }
                                }
                            }
                        )
                        .tabItem { Label("LAN Wall", systemImage: "square.grid.2x2.fill") }

                        ShareTabView(
                            api: api,
                            ownedCameras: cameras.filter { $0.role == "owner" },
                            onUnauthorized: handleUnauthorized,
                            onBanner: showBanner
                        )
                        .tabItem { Label("Share", systemImage: "person.2.fill") }

                        AccountTabView(
                            profile: me,
                            store: store,
                            onSignOut: {
                                store.clearSession()
                                profile = nil
                                cameras = []
                                watchers = []
                            },
                            onBanner: showBanner
                        )
                        .tabItem { Label("Account", systemImage: "person.crop.circle.fill") }
                    }
                } else if offlineLanMode {
                    LanRtspTabView(
                        profiles: lanProfiles,
                        onSave: { list in
                            lanProfiles = list
                            store.saveLanProfiles(list)
                        },
                        onLaunchWall: { list in
                            if list.isEmpty {
                                showBanner("Add at least one LAN RTSP camera first")
                            } else {
                                activeWallSources = list.map { .localRtsp(profile: $0) }
                            }
                        },
                        onBackToSignIn: { offlineLanMode = false }
                    )
                } else {
                    SignInView(
                        api: api,
                        onSignedIn: { p in
                            profile = p
                            offlineLanMode = false
                            refreshCloud()
                        },
                        onOfflineLan: { offlineLanMode = true }
                    )
                }

                if let msg = bannerText {
                    Text(msg)
                        .font(.footnote.bold())
                        .foregroundColor(.white)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(Color.black.opacity(0.82))
                        .cornerRadius(20)
                        .padding(.top, 12)
                        .transition(.move(edge: .top).combined(with: .opacity))
                }
            }
            .preferredColorScheme(themeMode == "dark" ? .dark : (themeMode == "light" ? .light : nil))
            .onAppear {
                if !store.token.isEmpty { refreshCloud() }
            }
            .onOpenURL { url in
                let parsed = WallStateLogic.parseQrCode(url.absoluteString)
                if (parsed.kind == "claim" || parsed.kind == "share"), !parsed.code.isEmpty {
                    pendingDeepLink = parsed
                }
            }
        }
    }

    private func showBanner(_ msg: String) {
        DispatchQueue.main.async {
            withAnimation { bannerText = msg }
            DispatchQueue.main.asyncAfter(deadline: .now() + 3.0) {
                if bannerText == msg {
                    withAnimation { bannerText = nil }
                }
            }
        }
    }

    private func handleUnauthorized() {
        DispatchQueue.main.async {
            store.clearSession()
            profile = nil
            cameras = []
            watchers = []
            activeWallSources = nil
            loadingCams = false
            showBanner("Session expired — please sign in again")
        }
    }

    private func refreshCloud() {
        guard !store.token.isEmpty else { return }
        loadingCams = true
        Task {
            do {
                let me = try await api.getMe()
                let cams = try await api.listCameras()
                let watch: [LiveWatcher]
                if cams.contains(where: { $0.role == "owner" }) {
                    do {
                        watch = try await api.listWatchers()
                    } catch FussCamAPIError.httpError(let statusCode, let msg) where statusCode == 401 {
                        throw FussCamAPIError.httpError(statusCode: statusCode, message: msg)
                    } catch {
                        watch = []
                    }
                } else {
                    watch = []
                }
                await MainActor.run {
                    profile = me
                    cameras = cams
                    watchers = watch
                    loadingCams = false
                }
            } catch FussCamAPIError.httpError(let statusCode, _) where statusCode == 401 {
                handleUnauthorized()
            } catch {
                await MainActor.run {
                    loadingCams = false
                }
            }
        }
    }
}
