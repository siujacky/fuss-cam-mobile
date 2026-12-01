import SwiftUI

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

                            Button("Use a different email") {
                                step = "email"
                                otpCode = ""
                                statusText = nil
                            }
                            .font(.footnote)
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
    }

    private func sendOtp() {
        busy = true
        errorText = nil
        statusText = "Solving Anubis Shield PoW & sending OTP…"
        Task {
            do {
                _ = try await api.startEmailOtp(email: email)
                await MainActor.run {
                    step = "otp"
                    statusText = "6-digit code sent! Check your email."
                    busy = false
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

    private func verifyOtp() {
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
    let onBanner: (String) -> Void

    @State private var showPairSheet = false
    @State private var showScanner = false
    @State private var isShareMode = false
    @State private var codeInput = ""
    @State private var labelInput = ""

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
                                    Spacer()
                                    Text(cam.online ? "Live" : "Standby")
                                        .font(.caption.bold())
                                        .foregroundColor(cam.online ? .green : .secondary)
                                }
                                Text("\(cam.role == "owner" ? "Owned" : "Shared (\(cam.allowedChannels))") · \(cam.camId.prefix(10))")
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
                                            Task {
                                                try? await api.unlinkCamera(camId: cam.camId)
                                                onBanner("Unlinked \(cam.label)")
                                                onRefresh()
                                            }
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
                                        Task {
                                            try? await api.kickViewer(camId: w.camId, peerId: w.peerId)
                                            onBanner("Viewer disconnected")
                                            onRefresh()
                                        }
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
            .sheet(isPresented: $showScanner) {
                QRScannerSheet { raw in
                    let parsed = WallStateLogic.parseQrCode(raw)
                    isShareMode = parsed.kind == "share"
                    codeInput = parsed.code
                    showPairSheet = true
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
            .onChange(of: pendingDeepLink?.code) { _ in
                if let dl = pendingDeepLink {
                    isShareMode = dl.kind == "share"
                    codeInput = dl.code
                    showPairSheet = true
                    pendingDeepLink = nil
                }
            }
        }
        .navigationViewStyle(.stack)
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

    var body: some View {
        NavigationView {
            List {
                if !profiles.isEmpty {
                    Section {
                        Button(action: { onLaunchWall(profiles) }) {
                            Label("Launch Multi-Camera Wall (\(profiles.count))", systemImage: "square.grid.2x2")
                                .font(.headline)
                        }
                    }
                }

                Section(header: Text("Saved Local LAN RTSP Streams")) {
                    if profiles.isEmpty {
                        Text("Add local MediaMTX or IP camera RTSP URLs (substream for grid wall + optional HD stream on focus). Stored locally on this device only.")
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
                                    Text(p.subUrl).font(.caption).foregroundColor(.secondary)
                                    if !p.mainUrl.isEmpty {
                                        Text("HD: \(p.mainUrl)").font(.caption2).foregroundColor(.green)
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
                            Button("Save") {
                                onSave(profiles + [LanRtspProfile(name: name, subUrl: subUrl, mainUrl: mainUrl, transport: transport)])
                                showAdd = false
                            }
                            .disabled(name.trimmingCharacters(in: .whitespaces).isEmpty || !subUrl.hasPrefix("rtsp://"))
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
    let onBanner: (String) -> Void

    @State private var selectedCamId = ""
    @State private var friendEmail = ""
    @State private var allowedChannels = ""
    @State private var includeAudio = true
    @State private var allowOwnerVip = false
    @State private var created: ShareCreateResult?
    @State private var shares: [ShareItem] = []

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
                            TextField("Allowed NVR Channels (e.g. cam1_sub)", text: $allowedChannels)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                        }
                        Toggle("Include Audio", isOn: $includeAudio)
                        Toggle("Allow My VIP Quota", isOn: $allowOwnerVip)
                        Button("Create Invite") { createShare() }
                    }

                    if let res = created {
                        Section(header: Text("Invite Ready")) {
                            Text("Code: \(res.inviteCode)").font(.headline.monospaced())
                            Text(res.inviteUrl).font(.caption).foregroundColor(.secondary)
                            Button("Copy Invite Link") {
                                UIPasteboard.general.string = res.inviteUrl
                                onBanner("Invite link copied")
                            }
                        }
                    }

                    Section(header: Text("Active Shares (\(shares.count))")) {
                        ForEach(shares) { s in
                            HStack {
                                VStack(alignment: .leading) {
                                    Text(s.claimedHint.isEmpty ? (s.recipientHint.isEmpty ? s.recipientPrefix : s.recipientHint) : s.claimedHint)
                                        .font(.subheadline.bold())
                                    Text("Ch: \(s.allowedChannels) · \(s.claimed ? "Active" : "Pending")")
                                        .font(.caption)
                                        .foregroundColor(.secondary)
                                }
                                Spacer()
                                Button("Revoke", role: .destructive) {
                                    guard let cid = selectedCam?.camId else { return }
                                    Task {
                                        try? await api.revokeShare(camId: cid, shareId: s.shareId)
                                        onBanner("Share revoked")
                                        await reloadShares()
                                    }
                                }
                                .font(.caption.bold())
                            }
                        }
                    }
                }
            }
            .navigationTitle("Share")
            .onAppear {
                if selectedCamId.isEmpty { selectedCamId = ownedCameras.first?.camId ?? "" }
                Task { await reloadShares() }
            }
            .onChange(of: selectedCamId) { _ in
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
                    scope: includeAudio ? "view_audio" : "view",
                    allowedChannels: allowedChannels.isEmpty ? nil : allowedChannels,
                    expiresHours: 24,
                    allowOwnerVip: allowOwnerVip
                )
                await MainActor.run {
                    created = res
                    friendEmail = ""
                    allowedChannels = ""
                    onBanner(res.delivered ? "Share invite emailed!" : "Share invite created!")
                }
                await reloadShares()
            } catch {
                onBanner("Share failed: \(error.localizedDescription)")
            }
        }
    }

    private func reloadShares() async {
        guard let cid = selectedCam?.camId else { return }
        if let list = try? await api.listShares(camId: cid) {
            await MainActor.run { shares = list }
        }
    }
}

struct AccountTabView: View {
    let profile: UserProfile
    let store: KeychainStore
    let onSignOut: () -> Void
    let onBanner: (String) -> Void

    @AppStorage("fc_theme_mode") private var themeMode: String = "system"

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

                Section {
                    Button("Sign Out", role: .destructive, action: onSignOut)
                }
            }
            .navigationTitle("Account")
        }
        .navigationViewStyle(.stack)
    }
}
