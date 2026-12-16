import SwiftUI
import UniformTypeIdentifiers

private let formTokenMaxAgeSec: TimeInterval = 12 * 60
private let minFormElapsedSec: TimeInterval = 2.6

struct SignInView: View {
    let api: FussCamAPI
    let onSignedIn: (UserProfile) -> Void
    let onOfflineLan: () -> Void

    @AppStorage("fc_theme_mode") private var themeMode: String = "system"
    @Environment(\.colorScheme) private var colorScheme
    @State private var email = ""
    @State private var otpCode = ""
    @State private var step = "email"
    @State private var busy = false
    @State private var statusText: String?
    @State private var errorText: String?
    @State private var formToken: String?
    @State private var formTokenIssuedAt: Date?
    @State private var resendCooldownSec: Int = 0
    @State private var cooldownTask: Task<Void, Never>?

    var body: some View {
        ZStack {
            Color(.systemGroupedBackground).ignoresSafeArea()

            ScrollView {
                VStack(spacing: 18) {
                    HStack {
                        HStack(spacing: 8) {
                            Image("FussCamLogo")
                                .resizable()
                                .scaledToFit()
                                .frame(width: 28, height: 28)
                            Text("Fuss-Cam")
                                .font(.headline.bold())
                            Text("Zero-PII")
                                .font(.caption2.bold())
                                .padding(.horizontal, 8)
                                .padding(.vertical, 3)
                                .background(Color.green.opacity(0.16))
                                .foregroundColor(.green)
                                .clipShape(Capsule())
                        }
                        Spacer()
                        Button(action: {
                            themeMode = (colorScheme == .dark) ? "light" : "dark"
                        }) {
                            Image(systemName: colorScheme == .dark ? "sun.max.fill" : "moon.fill")
                                .font(.system(size: 15, weight: .semibold))
                                .foregroundColor(.primary)
                                .frame(width: 34, height: 34)
                                .background(Color(.secondarySystemGroupedBackground))
                                .clipShape(Circle())
                                .overlay(Circle().stroke(Color(.separator).opacity(0.4), lineWidth: 0.5))
                        }
                    }
                    .padding(.bottom, 10)

                    VStack(spacing: 16) {
                        Image("FussCamLogo")
                            .resizable()
                            .scaledToFit()
                            .frame(width: 84, height: 84)
                            .padding(.top, 4)

                        Text("Sign in to Fuss-Cam")
                            .font(.title2.bold())
                        Text("Passwordless Email + 6-digit OTP · Direct P2P WebRTC · Zero-PII")
                            .font(.footnote)
                            .foregroundColor(.secondary)
                            .multilineTextAlignment(.center)

                        if step == "email" {
                            TextField("Email address", text: $email)
                                .keyboardType(.emailAddress)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                                .padding(14)
                                .background(Color(.tertiarySystemGroupedBackground))
                                .cornerRadius(12)

                            Button(action: sendOtp) {
                                Group {
                                    if busy {
                                        ProgressView().tint(.white)
                                    } else {
                                        Text("Continue with Email OTP").fontWeight(.semibold)
                                    }
                                }
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 14)
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(Color(red: 0.0, green: 0.443, blue: 0.89))
                            .clipShape(Capsule())
                            .disabled(busy || !email.contains("@"))
                        } else {
                            TextField("6-Digit Verification Code", text: $otpCode)
                                .keyboardType(.numberPad)
                                .padding(14)
                                .background(Color(.tertiarySystemGroupedBackground))
                                .cornerRadius(12)

                            Button(action: verifyOtp) {
                                Group {
                                    if busy {
                                        ProgressView().tint(.white)
                                    } else {
                                        Text("Verify & Sign In").fontWeight(.semibold)
                                    }
                                }
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 14)
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(Color(red: 0.0, green: 0.443, blue: 0.89))
                            .clipShape(Capsule())
                            .disabled(busy || otpCode.trimmingCharacters(in: .whitespaces).count != 6)

                            HStack {
                                Button(resendCooldownSec > 0 ? "Resend Code (\(resendCooldownSec)s)" : "Resend Code") {
                                    sendOtp()
                                }
                                .font(.footnote.weight(.medium))
                                .disabled(busy || resendCooldownSec > 0)

                                Spacer()

                                Button("Use a different email") {
                                    step = "email"
                                    otpCode = ""
                                    statusText = nil
                                    errorText = nil
                                    resendCooldownSec = 0
                                    cooldownTask?.cancel()
                                }
                                .font(.footnote)
                                .disabled(busy)
                            }
                        }

                        if let st = statusText {
                            Text(st).font(.footnote).foregroundColor(.green)
                        }
                        if let err = errorText {
                            Text(err).font(.footnote).foregroundColor(.red)
                        }

                        Divider().padding(.vertical, 4)

                        Button(action: onOfflineLan) {
                            Label("Local LAN RTSP Wall (No Sign-In)", systemImage: "square.grid.2x2")
                                .font(.subheadline.weight(.semibold))
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 12)
                        }
                        .buttonStyle(.bordered)
                        .clipShape(Capsule())
                    }
                    .padding(22)
                    .background(Color(.secondarySystemGroupedBackground))
                    .cornerRadius(22)
                    .overlay(
                        RoundedRectangle(cornerRadius: 22)
                            .stroke(Color(.separator).opacity(0.35), lineWidth: 0.5)
                    )
                }
                .padding(20)
                .frame(maxWidth: 480)
                .frame(maxWidth: .infinity)
            }
        }
        .onAppear {
            prefetchFormToken()
        }
        .onDisappear {
            cooldownTask?.cancel()
        }
    }

    private func prefetchFormToken() {
        Task {
            if let fresh = try? await api.fetchFormToken() {
                await MainActor.run {
                    formToken = fresh
                    formTokenIssuedAt = Date()
                }
            }
        }
    }

    private func startCooldownCountdown(_ seconds: Int) {
        cooldownTask?.cancel()
        resendCooldownSec = max(15, seconds)
        cooldownTask = Task {
            while !Task.isCancelled {
                let remaining = await MainActor.run { resendCooldownSec }
                if remaining <= 0 { break }
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                if Task.isCancelled { break }
                await MainActor.run {
                    if resendCooldownSec > 0 { resendCooldownSec -= 1 }
                }
            }
        }
    }

    private func ensureFormToken() async throws -> (String, Date) {
        let cached = await MainActor.run { (formToken, formTokenIssuedAt) }
        if let t = cached.0, !t.isEmpty,
           let ts = cached.1,
           Date().timeIntervalSince(ts) < formTokenMaxAgeSec {
            return (t, ts)
        }
        let fresh = try await api.fetchFormToken()
        let now = Date()
        await MainActor.run {
            formToken = fresh
            formTokenIssuedAt = now
        }
        return (fresh, now)
    }

    private func sendOtp() {
        guard !busy else { return }
        busy = true
        errorText = nil
        statusText = "Preparing security verification…"
        Task {
            var tokenConsumed = false
            do {
                let (token, issuedAt) = try await ensureFormToken()

                let fp = api.deviceFingerprint
                await MainActor.run { statusText = "Checking Anubis Shield gate…" }
                let gate = try await api.emailOtpGate(fp: fp)
                await MainActor.run {
                    statusText = gate.spikeActive
                        ? "High traffic — solving stronger Anubis Shield PoW…"
                        : "Solving Anubis Shield PoW…"
                }
                let nonce = try await AnubisPowSolver.solve(challenge: gate.challenge, difficulty: gate.difficulty)

                let elapsedSec = Date().timeIntervalSince(issuedAt)
                if elapsedSec < minFormElapsedSec {
                    await MainActor.run { statusText = "Finalizing security check…" }
                    let waitSec = minFormElapsedSec - elapsedSec
                    try await Task.sleep(nanoseconds: UInt64(waitSec * 1_000_000_000))
                }
                let finalElapsedMs = max(2600, Int(Date().timeIntervalSince(issuedAt) * 1000.0))

                await MainActor.run {
                    statusText = "Sending 6-digit code…"
                    formToken = nil
                    formTokenIssuedAt = nil
                }
                tokenConsumed = true

                let cooldown = try await api.startEmailOtp(
                    email: email,
                    powNonce: nonce,
                    powChallenge: gate.challenge,
                    formToken: token,
                    fp: fp,
                    elapsedMs: finalElapsedMs
                )
                await MainActor.run {
                    step = "otp"
                    statusText = "6-digit code sent! Check your email."
                    busy = false
                    startCooldownCountdown(cooldown)
                }
            } catch {
                await MainActor.run {
                    errorText = error.localizedDescription
                    statusText = nil
                    busy = false
                }
            }
            if tokenConsumed {
                prefetchFormToken()
            }
        }
    }

    private func verifyOtp() {
        guard !busy else { return }
        busy = true
        errorText = nil
        statusText = "Verifying code…"
        Task {
            do {
                let profile = try await api.verifyEmailOtp(email: email, code: otpCode)
                await MainActor.run {
                    busy = false
                    onSignedIn(profile)
                }
            } catch {
                await MainActor.run {
                    errorText = error.localizedDescription
                    statusText = nil
                    busy = false
                }
            }
        }
    }
}

struct CamerasTabView: View {
    let api: FussCamAPI
    let cameras: [CameraItem]
    let watchers: [LiveWatcher]
    let loading: Bool
    @Binding var pendingDeepLink: (kind: String, code: String)?
    let onRefresh: () -> Void
    let onWatch: (CameraItem) -> Void
    let onWatchAll: () -> Void
    let onUnauthorized: () -> Void
    let onBanner: (String) -> Void

    @State private var showPairSheet = false
    @State private var showScanner = false
    @State private var pendingScannedRaw: String?
    @State private var isShareMode = false
    @State private var codeInput = ""
    @State private var labelInput = ""
    @State private var cameraPendingUnlink: CameraItem?
    @State private var watcherPendingKick: LiveWatcher?

    var body: some View {
        NavigationView {
            List {
                if cameras.count > 1 {
                    Section {
                        Button(action: onWatchAll) {
                            Label("Open All \(cameras.count) Cameras on Multi-Tile Wall", systemImage: "square.grid.2x2")
                                .font(.subheadline.bold())
                        }
                    }
                }

                Section(header: Text("Linked NVRs & Cameras")) {
                    if loading && cameras.isEmpty {
                        HStack { Spacer(); ProgressView(); Spacer() }
                    } else if cameras.isEmpty {
                        Text("No cameras linked yet. Tap + or Scan QR to pair your OpenWrt CCTV-NVR or standalone camera.")
                            .font(.footnote)
                            .foregroundColor(.secondary)
                    } else {
                        ForEach(cameras) { cam in
                            VStack(alignment: .leading, spacing: 8) {
                                HStack {
                                    Text(cam.label).font(.headline)
                                    if cam.isNvr {
                                        Text("NVR")
                                            .font(.caption2.bold())
                                            .padding(.horizontal, 6)
                                            .padding(.vertical, 2)
                                            .background(Color.blue.opacity(0.18))
                                            .foregroundColor(.blue)
                                            .cornerRadius(6)
                                    }
                                    if !cam.isOwner && cam.canPtz {
                                        Text("PTZ")
                                            .font(.caption2.bold())
                                            .padding(.horizontal, 6)
                                            .padding(.vertical, 2)
                                            .background(Color.blue.opacity(0.18))
                                            .foregroundColor(.blue)
                                            .cornerRadius(6)
                                    }
                                    Spacer()
                                    Text(cam.online ? "Live" : "Standby")
                                        .font(.caption.bold())
                                        .foregroundColor(cam.online ? .green : .secondary)
                                }
                                if cam.supportsRecordingsDevice {
                                    HStack(spacing: 6) {
                                        if cam.canAccessRecordings {
                                            Text("Rec: \(cam.recWindow.shortLabel)")
                                                .font(.caption2.bold())
                                                .padding(.horizontal, 7)
                                                .padding(.vertical, 2)
                                                .background(Color.purple.opacity(0.18))
                                                .foregroundColor(.purple)
                                                .clipShape(Capsule())
                                        } else {
                                            Text("Live only")
                                                .font(.caption2.bold())
                                                .padding(.horizontal, 7)
                                                .padding(.vertical, 2)
                                                .background(Color.secondary.opacity(0.15))
                                                .foregroundColor(.secondary)
                                                .clipShape(Capsule())
                                        }
                                    }
                                }
                                Text("\(cam.isOwner ? "Owned" : "Shared · \(ShareScope.displayLabel(cam.scope)) (\(cam.allowedChannels))") · \(cam.camId.prefix(10))")
                                    .font(.caption)
                                    .foregroundColor(.secondary)
                                HStack {
                                    Button(action: { onWatch(cam) }) {
                                        Label(cam.isNvr ? "Open NVR (P2P)" : "Watch P2P", systemImage: "play.fill")
                                            .font(.subheadline.bold())
                                    }
                                    .buttonStyle(.borderedProminent)

                                    if cam.role == "owner" {
                                        Spacer()
                                        Button("Unlink", role: .destructive) {
                                            cameraPendingUnlink = cam
                                        }
                                        .font(.footnote)
                                    }
                                }
                            }
                            .padding(.vertical, 4)
                        }
                    }
                }

                if cameras.contains(where: { $0.role == "owner" }) {
                    Section(header: Text("Live Viewers (\(watchers.count) watching)")) {
                        if watchers.isEmpty {
                            Text("No one is watching right now.")
                                .font(.footnote)
                                .foregroundColor(.secondary)
                        } else {
                            ForEach(watchers) { w in
                                HStack {
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text((w.viewerHint.isEmpty ? "\(w.viewerHashPrefix)…" : w.viewerHint) + (w.isOwner ? " (Owner)" : " (Shared)"))
                                            .font(.subheadline.bold())
                                        Text("\(w.camLabel)\(w.channel.isEmpty ? "" : " · \(w.channel)") · \(w.plane == "relay" ? "VIP fMP4" : "Direct P2P")")
                                            .font(.caption)
                                            .foregroundColor(.secondary)
                                    }
                                    Spacer()
                                    Button("Disconnect", role: .destructive) {
                                        watcherPendingKick = w
                                    }
                                    .font(.caption.bold())
                                }
                            }
                        }
                    }
                }
            }
            .refreshable { onRefresh() }
            .navigationTitle("Fuss-Cam")
            .toolbar {
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    Button(action: { showScanner = true }) {
                        Image(systemName: "qrcode.viewfinder")
                    }
                    Button(action: {
                        isShareMode = false
                        codeInput = ""
                        labelInput = ""
                        showPairSheet = true
                    }) {
                        Image(systemName: "plus")
                    }
                }
            }
            .confirmationDialog(
                "Unlink Camera?",
                isPresented: Binding(
                    get: { cameraPendingUnlink != nil },
                    set: { if !$0 { cameraPendingUnlink = nil } }
                ),
                titleVisibility: .visible,
                presenting: cameraPendingUnlink
            ) { cam in
                Button("Unlink \(cam.label)", role: .destructive) {
                    Task {
                        do {
                            try await api.unlinkCamera(camId: cam.camId)
                            onBanner("Unlinked \(cam.label)")
                            onRefresh()
                        } catch FussCamAPIError.httpError(let statusCode, _) where statusCode == 401 {
                            onUnauthorized()
                        } catch {
                            onBanner("Unlink failed: \(error.localizedDescription)")
                        }
                    }
                }
                Button("Cancel", role: .cancel) {}
            } message: { cam in
                Text("This removes \(cam.label) and revokes active viewer access.")
            }
            .confirmationDialog(
                "Disconnect Viewer?",
                isPresented: Binding(
                    get: { watcherPendingKick != nil },
                    set: { if !$0 { watcherPendingKick = nil } }
                ),
                titleVisibility: .visible,
                presenting: watcherPendingKick
            ) { watcher in
                Button("Disconnect", role: .destructive) {
                    Task {
                        do {
                            try await api.kickViewer(camId: watcher.camId, peerId: watcher.peerId)
                            onBanner("Viewer disconnected")
                            onRefresh()
                        } catch FussCamAPIError.httpError(let statusCode, _) where statusCode == 401 {
                            onUnauthorized()
                        } catch {
                            onBanner("Disconnect failed: \(error.localizedDescription)")
                        }
                    }
                }
                Button("Cancel", role: .cancel) {}
            } message: { watcher in
                Text("Disconnect active viewer from \(watcher.camLabel)?")
            }
            .sheet(
                isPresented: $showScanner,
                onDismiss: {
                    if let raw = pendingScannedRaw {
                        pendingScannedRaw = nil
                        let parsed = WallStateLogic.parseQrCode(raw)
                        if parsed.code.isEmpty {
                            onBanner("Unsupported or invalid Fuss-Cam QR code")
                        } else {
                            isShareMode = parsed.kind == "share"
                            codeInput = parsed.code
                            showPairSheet = true
                        }
                    }
                }
            ) {
                QRScannerSheet { raw in
                    pendingScannedRaw = raw
                }
            }
            .sheet(isPresented: $showPairSheet) {
                NavigationView {
                    Form {
                        Picker("Mode", selection: $isShareMode) {
                            Text("Pair Camera / NVR").tag(false)
                            Text("Accept Share Invite").tag(true)
                        }
                        .pickerStyle(.segmented)

                        TextField("8-Character OTP Code", text: $codeInput)
                            .textInputAutocapitalization(.characters)
                            .autocorrectionDisabled()

                        if !isShareMode {
                            TextField("Optional Label (e.g. CCTV-NVR)", text: $labelInput)
                        }
                    }
                    .navigationTitle(isShareMode ? "Accept Share" : "Pair Device")
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Cancel") { showPairSheet = false }
                        }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("Confirm") {
                                Task {
                                    do {
                                        if isShareMode {
                                            try await api.acceptShare(inviteCode: codeInput)
                                            onBanner("Shared camera added!")
                                        } else {
                                            let lbl = try await api.claimCamera(pairCode: codeInput, label: labelInput)
                                            onBanner("Linked \(lbl)!")
                                        }
                                        await MainActor.run {
                                            showPairSheet = false
                                            onRefresh()
                                        }
                                    } catch FussCamAPIError.httpError(let statusCode, _) where statusCode == 401 {
                                        await MainActor.run { showPairSheet = false }
                                        onUnauthorized()
                                    } catch {
                                        onBanner("Failed: \(error.localizedDescription)")
                                    }
                                }
                            }
                            .disabled(codeInput.trimmingCharacters(in: .whitespaces).count < 6)
                        }
                    }
                }
                .navigationViewStyle(.stack)
            }
            .onAppear {
                consumePendingDeepLink()
            }
            .onChange(of: pendingDeepLink?.code) { _ in
                consumePendingDeepLink()
            }
        }
        .navigationViewStyle(.stack)
    }

    private func consumePendingDeepLink() {
        guard let dl = pendingDeepLink, !dl.code.isEmpty else { return }
        isShareMode = dl.kind == "share"
        codeInput = dl.code
        showPairSheet = true
        pendingDeepLink = nil
    }
}

struct LanRtspTabView: View {
    let profiles: [LanRtspProfile]
    let onSave: ([LanRtspProfile]) -> Void
    let onLaunchWall: ([LanRtspProfile]) -> Void
    var onBackToSignIn: (() -> Void)? = nil

    @State private var showAdd = false
    @State private var name = ""
    @State private var subUrl = "rtsp://"
    @State private var mainUrl = ""
    @State private var transport: RtspTransport = .tcp

    private var activeWallProfiles: [LanRtspProfile] {
        let enabled = profiles.filter { $0.enabledOnWall }
        return enabled.isEmpty ? profiles : enabled
    }

    var body: some View {
        NavigationView {
            List {
                if !profiles.isEmpty {
                    Section {
                        let toLaunch = activeWallProfiles
                        Button(action: { onLaunchWall(toLaunch) }) {
                            Label("Launch Multi-Camera Wall (\(toLaunch.count))", systemImage: "square.grid.2x2")
                                .font(.headline)
                        }
                    }
                }

                Section(header: Text("Saved Local LAN RTSP Streams")) {
                    if profiles.isEmpty {
                        Text("Add local MediaMTX or IP camera RTSP URLs (substream for grid wall + optional HD stream on focus). Stored locally in Keychain on this device only.")
                            .font(.footnote)
                            .foregroundColor(.secondary)
                    } else {
                        ForEach(profiles) { p in
                            HStack {
                                VStack(alignment: .leading, spacing: 3) {
                                    HStack {
                                        Text(p.name).font(.headline)
                                        Text(p.transport.rawValue)
                                            .font(.caption2.bold())
                                            .padding(.horizontal, 6)
                                            .padding(.vertical, 2)
                                            .background(Color.blue.opacity(0.15))
                                            .foregroundColor(.blue)
                                            .cornerRadius(6)
                                    }
                                    Text(WallStateLogic.maskRtspPassword(p.subUrl))
                                        .font(.caption)
                                        .foregroundColor(.secondary)
                                    if !p.mainUrl.isEmpty {
                                        Text("HD: \(WallStateLogic.maskRtspPassword(p.mainUrl))")
                                            .font(.caption2)
                                            .foregroundColor(.green)
                                    }
                                }
                                Spacer()
                                Button(action: { onLaunchWall([p]) }) {
                                    Image(systemName: "play.circle.fill").font(.title2)
                                }
                            }
                        }
                        .onDelete { offsets in
                            var copy = profiles
                            copy.remove(atOffsets: offsets)
                            onSave(copy)
                        }
                    }
                }
            }
            .navigationTitle("LAN RTSP Wall")
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    if let back = onBackToSignIn {
                        Button("Sign In", action: back)
                    }
                }
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button(action: {
                        name = ""
                        subUrl = "rtsp://"
                        mainUrl = ""
                        transport = .tcp
                        showAdd = true
                    }) {
                        Image(systemName: "plus")
                    }
                }
            }
            .sheet(isPresented: $showAdd) {
                NavigationView {
                    Form {
                        TextField("Camera Name", text: $name)
                        TextField("Substream / Primary RTSP URL", text: $subUrl)
                            .autocorrectionDisabled()
                            .textInputAutocapitalization(.never)
                        TextField("Optional HD Focused RTSP URL", text: $mainUrl)
                            .autocorrectionDisabled()
                            .textInputAutocapitalization(.never)
                        Picker("Transport", selection: $transport) {
                            ForEach(RtspTransport.allCases, id: \.self) { t in
                                Text("RTSP \(t.rawValue)").tag(t)
                            }
                        }
                        .pickerStyle(.segmented)
                    }
                    .navigationTitle("Add RTSP Stream")
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Cancel") { showAdd = false }
                        }
                        ToolbarItem(placement: .confirmationAction) {
                            let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
                            let trimmedSub = subUrl.trimmingCharacters(in: .whitespacesAndNewlines)
                            let trimmedMain = mainUrl.trimmingCharacters(in: .whitespacesAndNewlines)
                            let valid = !trimmedName.isEmpty
                                && WallStateLogic.isValidRtspUrl(trimmedSub)
                                && WallStateLogic.isValidRtspUrl(trimmedMain, allowEmpty: true)
                            Button("Save") {
                                onSave(
                                    profiles + [
                                        LanRtspProfile(
                                            name: trimmedName,
                                            subUrl: trimmedSub,
                                            mainUrl: trimmedMain,
                                            transport: transport
                                        )
                                    ]
                                )
                                showAdd = false
                            }
                            .disabled(!valid)
                        }
                    }
                }
                .navigationViewStyle(.stack)
            }
        }
        .navigationViewStyle(.stack)
    }
}

struct ShareTabView: View {
    let api: FussCamAPI
    let ownedCameras: [CameraItem]
    let onUnauthorized: () -> Void
    let onBanner: (String) -> Void

    @State private var selectedCamId = ""
    @State private var friendEmail = ""
    @State private var allowedChannels = ""
    @State private var selectedScope: ShareScope = .viewAudio
    @State private var selectedDuration: ShareDuration = .forever
    @State private var selectedRecWindow: RecWindow = .none
    @State private var allowOwnerVip = false
    @State private var created: ShareCreateResult?
    @State private var shares: [ShareItem] = []
    @State private var sharePendingRevoke: ShareItem?

    private var selectedCam: CameraItem? {
        ownedCameras.first(where: { $0.camId == selectedCamId }) ?? ownedCameras.first
    }

    var body: some View {
        NavigationView {
            Form {
                if ownedCameras.isEmpty {
                    Text("Pair an NVR or camera first to share access.")
                        .foregroundColor(.secondary)
                } else {
                    Section(header: Text("Create Single-Use Share Invite")) {
                        Picker("Camera / NVR", selection: $selectedCamId) {
                            ForEach(ownedCameras) { c in
                                Text(c.label).tag(c.camId)
                            }
                        }
                        TextField("Friend Email (optional)", text: $friendEmail)
                            .keyboardType(.emailAddress)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        if selectedCam?.isNvr == true {
                            TextField("Allowed NVR Channels (blank = all, e.g. cam1)", text: $allowedChannels)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                        }
                        Picker("Access Scope", selection: $selectedScope) {
                            ForEach(ShareScope.allCases, id: \.self) { scopeOption in
                                Text(scopeOption.label).tag(scopeOption)
                            }
                        }
                        Picker("Access Duration", selection: $selectedDuration) {
                            ForEach(ShareDuration.allCases) { dur in
                                Text(dur.label).tag(dur)
                            }
                        }
                        if selectedCam?.supportsRecordingsDevice == true {
                            Picker("Recording History Access", selection: $selectedRecWindow) {
                                ForEach(RecWindow.allCases) { win in
                                    Text(win.label).tag(win)
                                }
                            }
                        }
                        Toggle("Allow My VIP Quota", isOn: $allowOwnerVip)
                        Button("Create Invite") { createShare() }
                    }

                    if let res = created {
                        Section(header: Text("Invite Ready")) {
                            Text("Code: \(res.inviteCode)").font(.headline.monospaced())
                            Text(res.inviteUrl).font(.caption).foregroundColor(.secondary)
                            Button("Copy Invite Link") {
                                UIPasteboard.general.setItems(
                                    [[UTType.utf8PlainText.identifier: res.inviteUrl]],
                                    options: [
                                        .localOnly: true,
                                        .expirationDate: Date().addingTimeInterval(300),
                                    ]
                                )
                                onBanner("Invite link copied (local only, 5m)")
                            }
                        }
                    }

                    Section(header: Text("Active Shares (\(shares.count))")) {
                        ForEach(shares) { s in
                            HStack {
                                VStack(alignment: .leading, spacing: 5) {
                                    Text(s.claimedHint.isEmpty ? (s.recipientHint.isEmpty ? s.recipientPrefix : s.recipientHint) : s.claimedHint)
                                        .font(.subheadline.bold())
                                    HStack(spacing: 6) {
                                        let isPtzScope = ShareScope.allowsPtz(scope: s.scope)
                                        Text(ShareScope.displayLabel(s.scope))
                                            .font(.caption2.bold())
                                            .padding(.horizontal, 7)
                                            .padding(.vertical, 2)
                                            .background(isPtzScope ? Color.blue.opacity(0.18) : Color.secondary.opacity(0.15))
                                            .foregroundColor(isPtzScope ? .blue : .secondary)
                                            .clipShape(Capsule())
                                        if s.allowRecordings && s.recWindow != .none {
                                            Text("Rec: \(s.recWindow.shortLabel)")
                                                .font(.caption2.bold())
                                                .padding(.horizontal, 7)
                                                .padding(.vertical, 2)
                                                .background(Color.purple.opacity(0.18))
                                                .foregroundColor(.purple)
                                                .clipShape(Capsule())
                                        } else {
                                            Text("Live only")
                                                .font(.caption2.bold())
                                                .padding(.horizontal, 7)
                                                .padding(.vertical, 2)
                                                .background(Color.secondary.opacity(0.15))
                                                .foregroundColor(.secondary)
                                                .clipShape(Capsule())
                                        }
                                    }
                                    Text("Ch: \(s.allowedChannels) · \(s.claimed ? "Active" : "Pending") · \(RecProtocol.formatExpirySummary(s.expiresAtMs))")
                                        .font(.caption)
                                        .foregroundColor(.secondary)
                                }
                                Spacer()
                                Button("Revoke", role: .destructive) {
                                    sharePendingRevoke = s
                                }
                                .font(.caption.bold())
                            }
                        }
                    }
                }
            }
            .navigationTitle("Share")
            .confirmationDialog(
                "Revoke Share Invite?",
                isPresented: Binding(
                    get: { sharePendingRevoke != nil },
                    set: { if !$0 { sharePendingRevoke = nil } }
                ),
                titleVisibility: .visible,
                presenting: sharePendingRevoke
            ) { item in
                Button("Revoke Access", role: .destructive) {
                    guard let cid = selectedCam?.camId else { return }
                    Task {
                        do {
                            try await api.revokeShare(camId: cid, shareId: item.shareId)
                            onBanner("Share revoked")
                            await reloadShares()
                        } catch FussCamAPIError.httpError(let statusCode, _) where statusCode == 401 {
                            onUnauthorized()
                        } catch {
                            onBanner("Revoke failed: \(error.localizedDescription)")
                        }
                    }
                }
                Button("Cancel", role: .cancel) {}
            } message: { _ in
                Text("This immediately revokes the share and disconnects active viewers using it.")
            }
            .onAppear {
                if selectedCamId.isEmpty { selectedCamId = ownedCameras.first?.camId ?? "" }
                if selectedCam?.supportsRecordingsDevice != true { selectedRecWindow = .none }
                Task { await reloadShares() }
            }
            .onChange(of: selectedCamId) { _ in
                if selectedCam?.supportsRecordingsDevice != true { selectedRecWindow = .none }
                Task { await reloadShares() }
            }
        }
        .navigationViewStyle(.stack)
    }

    private func createShare() {
        guard let cam = selectedCam else { return }
        Task {
            do {
                let res = try await api.createShare(
                    camId: cam.camId,
                    friendEmail: friendEmail.isEmpty ? nil : friendEmail,
                    scope: selectedScope.rawValue,
                    allowedChannels: allowedChannels.isEmpty ? nil : allowedChannels,
                    expiresHours: selectedDuration.expiresInHours,
                    allowOwnerVip: allowOwnerVip,
                    recWindow: cam.supportsRecordingsDevice ? selectedRecWindow : .none
                )
                await MainActor.run {
                    created = res
                    friendEmail = ""
                    allowedChannels = ""
                    onBanner(res.delivered ? "Share invite emailed!" : "Share invite created!")
                }
                await reloadShares()
            } catch FussCamAPIError.httpError(let statusCode, _) where statusCode == 401 {
                onUnauthorized()
            } catch {
                onBanner("Share failed: \(error.localizedDescription)")
            }
        }
    }

    private func reloadShares() async {
        guard let cid = selectedCam?.camId else { return }
        do {
            let list = try await api.listShares(camId: cid)
            await MainActor.run { shares = list }
        } catch FussCamAPIError.httpError(let statusCode, _) where statusCode == 401 {
            onUnauthorized()
        } catch {
            onBanner("Failed to load shares: \(error.localizedDescription)")
        }
    }
}

struct AccountTabView: View {
    let profile: UserProfile
    let store: KeychainStore
    let api: FussCamAPI
    let onSignOut: () -> Void
    let onSignedOutEverywhere: (String) -> Void
    let onUnauthorized: () -> Void
    let onBanner: (String) -> Void

    @AppStorage("fc_theme_mode") private var themeMode: String = "system"
    @State private var showSignOutAll = false
    @State private var removePasskeys = false
    @State private var signingOutAll = false

    /// How long this device stays signed in, or why it only has 24 hours.
    private var signedInCaption: String {
        DeviceKeyProtocol.signedInCaption(
            expiresAt: store.deviceKeyExpiresAt,
            note: store.deviceKeyNote,
            timeZone: .current
        )
    }

    var body: some View {
        NavigationView {
            List {
                Section(header: Text("Appearance")) {
                    Picker("Appearance", selection: $themeMode) {
                        Text("System").tag("system")
                        Text("Light").tag("light")
                        Text("Dark").tag("dark")
                    }
                    .pickerStyle(.segmented)
                }

                Section(header: Text("Zero-PII Identity")) {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Opaque User Hash").font(.caption).foregroundColor(.secondary)
                        Text(profile.userHash).font(.caption2.monospaced())
                    }
                    Button("Copy User Hash") {
                        UIPasteboard.general.string = profile.userHash
                        onBanner("User hash copied")
                    }
                    if !profile.emailHint.isEmpty {
                        HStack {
                            Text("Masked Hint")
                            Spacer()
                            Text(profile.emailHint).font(.footnote.monospaced()).foregroundColor(.secondary)
                        }
                    }
                }

                Section(header: Text("Streaming Tier")) {
                    if profile.isVip {
                        let usedMin = Double(profile.usedSecToday) / 60.0
                        let remMin = (profile.remainingSecToday + 59) / 60
                        Text("Hand-Picked VIP · \(remMin)m left today").foregroundColor(.purple).bold()
                        ProgressView(value: min(1.0, usedMin / Double(max(1, profile.dailyMinutesLimit))))
                        Text(String(format: "%.1f / %d min used today", usedMin, profile.dailyMinutesLimit))
                            .font(.caption)
                            .foregroundColor(.secondary)
                    } else {
                        Text("Standard Direct P2P (STUN only · zero video relay)")
                            .foregroundColor(.green)
                    }
                }

                Section(footer: Text(signedInCaption)) {
                    Button("Sign Out", role: .destructive, action: onSignOut)
                    Button("Sign Out All Devices", role: .destructive) {
                        removePasskeys = false
                        showSignOutAll = true
                    }
                }
            }
            .navigationTitle("Account")
            .sheet(isPresented: $showSignOutAll) {
                NavigationView {
                    Form {
                        Section(
                            footer: Text("Every phone, tablet and browser signed in to this account will have to sign in again.")
                        ) {
                            Toggle("Also remove all passkeys", isOn: $removePasskeys)
                        }
                    }
                    .navigationTitle("Sign out all devices?")
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Cancel") { showSignOutAll = false }
                                .disabled(signingOutAll)
                        }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("Sign Out All", role: .destructive) { signOutEverywhere() }
                                .disabled(signingOutAll)
                        }
                    }
                }
                .navigationViewStyle(.stack)
                .interactiveDismissDisabled(signingOutAll)
            }
        }
        .navigationViewStyle(.stack)
    }

    private func signOutEverywhere() {
        guard !signingOutAll else { return }
        signingOutAll = true
        let alsoPasskeys = removePasskeys
        Task {
            do {
                let result = try await api.signOutEverywhere(removePasskeys: alsoPasskeys)
                let message = DeviceKeyProtocol.signedOutEverywhereMessage(
                    passkeysLeft: result.left,
                    passkeysRemoved: result.removed
                )
                await MainActor.run {
                    signingOutAll = false
                    showSignOutAll = false
                    onSignedOutEverywhere(message)
                }
            } catch FussCamAPIError.httpError(let statusCode, _) where statusCode == 401 {
                await MainActor.run {
                    signingOutAll = false
                    showSignOutAll = false
                }
                onUnauthorized()
            } catch {
                // Nothing was signed out: say so, and leave this device as it is.
                await MainActor.run {
                    signingOutAll = false
                    showSignOutAll = false
                }
                onBanner("Could not sign out other devices: \(error.localizedDescription)")
            }
        }
    }
}

/// Shown when a session is saved but the profile has not loaded. The person is still signed in; the server
/// has simply not answered yet. The screen starts the loading when it appears and keeps trying while it
/// fails, because a tablet on a wall has nobody to tap Retry.
struct SessionRestoreView: View {
    let loading: Bool
    let errorText: String?
    let onRetry: () -> Void
    let onOfflineLan: () -> Void
    let onSignOut: () -> Void

    var body: some View {
        ZStack {
            Color(.systemGroupedBackground).ignoresSafeArea()

            VStack(spacing: 12) {
                if let reason = errorText {
                    Text("Can't reach Fuss-Cam")
                        .font(.title2.bold())
                    Text("You're still signed in on this device.")
                    Text(reason)
                        .font(.footnote)
                        .foregroundColor(.secondary)
                        .multilineTextAlignment(.center)

                    Button(action: onRetry) {
                        Text(loading ? "Trying…" : "Retry")
                            .fontWeight(.semibold)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 14)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(Color(red: 0.0, green: 0.443, blue: 0.89))
                    .clipShape(Capsule())
                    .disabled(loading)
                    .padding(.top, 8)

                    Button(action: onOfflineLan) {
                        Label("Local LAN RTSP Wall", systemImage: "square.grid.2x2")
                            .font(.subheadline.weight(.semibold))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                    }
                    .buttonStyle(.bordered)
                    .clipShape(Capsule())

                    Button("Sign Out", role: .destructive, action: onSignOut)
                        .padding(.top, 4)
                } else {
                    ProgressView()
                    Text("Connecting to Fuss-Cam…")
                        .foregroundColor(.secondary)
                }
            }
            .padding(24)
            .frame(maxWidth: 480)
        }
        .onAppear {
            // Never left waiting for nothing: when no attempt is on its way and none has failed, start one.
            // That is the case at the start of the app, and after a sign-in whose profile could not be loaded.
            if !loading && errorText == nil {
                onRetry()
            }
        }
        .task(id: errorText != nil) {
            // Only while the error is showing. Leaving this screen, or the error clearing, ends the loop.
            guard errorText != nil else { return }
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 15_000_000_000)
                if Task.isCancelled { break }
                onRetry()
            }
        }
    }
}
