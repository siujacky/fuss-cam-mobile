import SwiftUI

@main
struct FussCamApp: App {
    private let store = KeychainStore.shared
    // Watched, unlike the saved token itself: `api.hasSession` changes when a session is stored or cleared.
    // When that happens while no profile is loaded (a refusal at start, or Sign Out on the reconnect screen)
    // nothing else changes that would redraw the root screen.
    @StateObject private var api = FussCamAPI(store: KeychainStore.shared)

    @AppStorage("fc_theme_mode") private var themeMode: String = "system"
    @State private var profile: UserProfile?
    @State private var cameras: [CameraItem] = []
    @State private var watchers: [LiveWatcher] = []
    @State private var lanProfiles: [LanRtspProfile] = KeychainStore.shared.loadLanProfiles()
    @State private var loadingCams = false
    /// Why the profile could not be loaded although a session is saved; nil while there is nothing to report.
    @State private var cloudLoadError: String?
    @State private var offlineLanMode = false
    @State private var activeWallSources: [WallSource]?
    @State private var pendingDeepLink: (kind: String, code: String)?
    @State private var bannerText: String?

    private var rootScreen: RootScreen {
        DeviceKeyProtocol.rootScreen(
            hasProfile: profile != nil,
            hasStoredSession: api.hasSession,
            offlineLanMode: offlineLanMode
        )
    }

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
                            api: api,
                            onSignOut: signOut,
                            onSignedOutEverywhere: { message in
                                showSignedOut()
                                showBanner(message)
                            },
                            onUnauthorized: handleUnauthorized,
                            onBanner: showBanner
                        )
                        .tabItem { Label("Account", systemImage: "person.crop.circle.fill") }
                    }
                } else if rootScreen == .lan {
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
                } else if rootScreen == .restoring {
                    // A session is saved and its profile is not loaded: at the start of the app, or after a
                    // sign-in whose profile could not be fetched. This screen starts the loading itself.
                    SessionRestoreView(
                        loading: loadingCams,
                        errorText: cloudLoadError,
                        onRetry: {
                            // The screen also asks every 15 seconds; one attempt at a time is enough.
                            if !loadingCams { refreshCloud() }
                        },
                        onOfflineLan: { offlineLanMode = true },
                        onSignOut: signOut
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

    /// What every way of ending the session leaves on screen. The session itself is cleared by `api`,
    /// whose `hasSession` then takes the root view to the sign-in form.
    private func showSignedOut() {
        profile = nil
        cameras = []
        watchers = []
        cloudLoadError = nil
    }

    private func handleUnauthorized() {
        DispatchQueue.main.async {
            // Renewal has already been tried by the time a 401 reaches the screens: this session is over.
            api.clearLocalSession()
            showSignedOut()
            activeWallSources = nil
            loadingCams = false
            showBanner("Session expired — please sign in again")
        }
    }

    private func signOut() {
        Task {
            await api.signOut()
            await MainActor.run {
                showSignedOut()
            }
        }
    }

    private func refreshCloud() {
        guard api.hasSession else { return }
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
                    loadingCams = false
                    // Signed out while this was on its way: there is no session left to show a profile for.
                    guard api.hasSession else { return }
                    profile = me
                    cameras = cams
                    watchers = watch
                    cloudLoadError = nil
                }
            } catch FussCamAPIError.httpError(let statusCode, _) where statusCode == 401 {
                handleUnauthorized()
            } catch {
                let described = error.localizedDescription.trimmingCharacters(in: .whitespacesAndNewlines)
                let reason = described.isEmpty ? "Could not reach Fuss-Cam" : described
                await MainActor.run {
                    loadingCams = false
                    // Still signed in; the server just could not be reached. The reconnect screen says so.
                    // Not after a sign-out that happened meanwhile: there is nothing left to reconnect.
                    if profile == nil && api.hasSession {
                        cloudLoadError = reason
                    }
                }
            }
        }
    }
}
