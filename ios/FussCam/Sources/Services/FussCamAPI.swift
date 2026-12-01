import Foundation

enum FussCamAPIError: LocalizedError {
    case httpError(String)
    case invalidResponse

    var errorDescription: String? {
        switch self {
        case .httpError(let msg): return msg
        case .invalidResponse: return "Invalid server response"
        }
    }
}

final class FussCamAPI {
    let store: KeychainStore
    let session: URLSession
    private let userAgent = "FussCamApp/1.0 (iOS; Mobile)"

    init(store: KeychainStore = .shared) {
        self.store = store
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 30
        self.session = URLSession(configuration: cfg)
    }

    func baseUrl() -> String {
        store.serverUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    func wsUrl(path: String) -> URL? {
        let base = baseUrl()
        let wsBase: String
        if base.hasPrefix("https://") {
            wsBase = "wss://" + base.dropFirst("https://".count)
        } else if base.hasPrefix("http://") {
            wsBase = "ws://" + base.dropFirst("http://".count)
        } else {
            wsBase = base
        }
        return URL(string: wsBase + path)
    }

    private func requestJSON(
        method: String,
        path: String,
        body: [String: Any]? = nil,
        auth: Bool = true
    ) async throws -> [String: Any] {
        guard let url = URL(string: baseUrl() + path) else {
            throw FussCamAPIError.invalidResponse
        }
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        req.setValue("en-US,en;q=0.9", forHTTPHeaderField: "Accept-Language")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        if auth && !store.token.isEmpty {
            req.setValue("Bearer \(store.token)", forHTTPHeaderField: "Authorization")
        }
        if let body = body {
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = try JSONSerialization.data(withJSONObject: body)
        } else if method == "POST" || method == "PUT" {
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = Data("{}".utf8)
        }

        let (data, resp) = try await session.data(for: req)
        let http = resp as? HTTPURLResponse
        let parsed = (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
        let code = http?.statusCode ?? 0
        if code < 200 || code >= 300 {
            let msg = (parsed["error"] as? String) ?? "HTTP \(code)"
            throw FussCamAPIError.httpError(msg)
        }
        return parsed
    }

    func startEmailOtp(email: String) async throws -> Int {
        let gate = try await requestJSON(method: "POST", path: "/v1/auth/email-otp/gate", body: [:], auth: false)
        guard let challenge = gate["challenge"] as? String else {
            throw FussCamAPIError.invalidResponse
        }
        let difficulty = (gate["difficulty"] as? Int) ?? 16
        let nonce = await AnubisPowSolver.solve(challenge: challenge, difficulty: difficulty)
        let res = try await requestJSON(
            method: "POST",
            path: "/v1/auth/email-otp/start",
            body: [
                "email": email.trimmingCharacters(in: .whitespacesAndNewlines),
                "pow_challenge": challenge,
                "pow_nonce": nonce,
                "website": "",
            ],
            auth: false
        )
        return (res["cooldown_sec"] as? Int) ?? 60
    }

    func verifyEmailOtp(email: String, code: String) async throws -> UserProfile {
        let res = try await requestJSON(
            method: "POST",
            path: "/v1/auth/email-otp/verify",
            body: [
                "email": email.trimmingCharacters(in: .whitespacesAndNewlines),
                "code": code.trimmingCharacters(in: .whitespacesAndNewlines),
            ],
            auth: false
        )
        guard let token = res["token"] as? String, let hash = res["user_hash"] as? String else {
            throw FussCamAPIError.invalidResponse
        }
        store.token = token
        store.userHash = hash
        if let hint = res["email_hint"] as? String { store.emailHint = hint }
        return try await getMe()
    }

    func getMe() async throws -> UserProfile {
        let o = try await requestJSON(method: "GET", path: "/v1/me")
        let vip = o["vip"] as? [String: Any]
        let q = o["quota_today"] as? [String: Any]
        let hint = (o["email_hint"] as? String) ?? store.emailHint
        if !hint.isEmpty { store.emailHint = hint }
        return UserProfile(
            userHash: (o["user_hash"] as? String) ?? store.userHash,
            emailHint: hint,
            isVip: (o["is_vip"] as? Bool) ?? false,
            isOwner: (o["is_owner"] as? Bool) ?? false,
            allowTurn: (vip?["allow_turn"] as? Bool) ?? false,
            allowWsFmp4: (vip?["allow_ws_fmp4"] as? Bool) ?? false,
            dailyMinutesLimit: (vip?["daily_minutes_limit"] as? Int) ?? 0,
            usedSecToday: (q?["used_sec"] as? Int) ?? 0,
            remainingSecToday: (q?["remaining_sec"] as? Int) ?? 0
        )
    }

    func listCameras() async throws -> [CameraItem] {
        let o = try await requestJSON(method: "GET", path: "/v1/cams")
        let arr = (o["cameras"] as? [[String: Any]]) ?? []
        return arr.compactMap { c in
            guard let id = c["cam_id"] as? String else { return nil }
            return CameraItem(
                camId: id,
                label: (c["label"] as? String) ?? "Camera",
                role: (c["role"] as? String) ?? "owner",
                scope: (c["scope"] as? String) ?? "owner",
                streamModes: (c["stream_modes"] as? String) ?? "webrtc",
                allowedChannels: (c["allowed_channels"] as? String) ?? "*",
                online: (c["online"] as? Bool) ?? false
            )
        }
    }

    func claimCamera(pairCode: String, label: String? = nil) async throws -> String {
        var body: [String: Any] = ["pair_code": pairCode.trimmingCharacters(in: .whitespacesAndNewlines)]
        if let l = label?.trimmingCharacters(in: .whitespacesAndNewlines), !l.isEmpty {
            body["label"] = l
        }
        let res = try await requestJSON(method: "POST", path: "/v1/cams/pair/claim", body: body)
        return (res["label"] as? String) ?? "Camera"
    }

    func unlinkCamera(camId: String) async throws {
        _ = try await requestJSON(method: "DELETE", path: "/v1/cams/\(camId)")
    }

    func fetchIceServers(camId: String) async throws -> IceConfig {
        let o = try await requestJSON(method: "POST", path: "/v1/cams/\(camId)/ice", body: [:])
        let arr = (o["iceServers"] as? [[String: Any]]) ?? []
        var servers: [IceServerEntry] = []
        for entry in arr {
            let urls: [String]
            if let list = entry["urls"] as? [String] {
                urls = list
            } else if let one = entry["urls"] as? String {
                urls = [one]
            } else {
                continue
            }
            if !urls.isEmpty {
                servers.append(
                    IceServerEntry(
                        urls: urls,
                        username: entry["username"] as? String,
                        credential: entry["credential"] as? String
                    )
                )
            }
        }
        if servers.isEmpty {
            servers = [IceServerEntry(urls: ["stun:stun.cloudflare.com:3478"], username: nil, credential: nil)]
        }
        return IceConfig(
            mode: (o["mode"] as? String) ?? "stun_only",
            vipTurn: (o["vip_turn"] as? Bool) ?? false,
            remainingSec: (o["remaining_sec"] as? Int) ?? 0,
            iceServers: servers
        )
    }

    func mintSignalTicket(camId: String) async throws -> String {
        let o = try await requestJSON(method: "POST", path: "/v1/cams/\(camId)/ticket", body: ["plane": "signal"])
        guard let tkt = o["ticket"] as? String else { throw FussCamAPIError.invalidResponse }
        return tkt
    }

    func listWatchers() async throws -> [LiveWatcher] {
        let o = try await requestJSON(method: "GET", path: "/v1/cams/watchers")
        let arr = (o["watchers"] as? [[String: Any]]) ?? []
        return arr.compactMap { w in
            guard let camId = w["cam_id"] as? String, let peerId = w["peer_id"] as? String else { return nil }
            return LiveWatcher(
                camId: camId,
                camLabel: (w["cam_label"] as? String) ?? "Camera",
                isNvr: (w["is_nvr"] as? Bool) ?? false,
                peerId: peerId,
                viewerHashPrefix: (w["viewer_hash_prefix"] as? String) ?? "",
                viewerHint: (w["viewer_hint"] as? String) ?? "",
                isOwner: (w["is_owner"] as? Bool) ?? false,
                plane: (w["plane"] as? String) ?? "signal",
                mode: (w["mode"] as? String) ?? "webrtc_p2p",
                channel: (w["channel"] as? String) ?? "",
                connectedAtMs: (w["connected_at"] as? Double) ?? Date().timeIntervalSince1970 * 1000
            )
        }
    }

    func kickViewer(camId: String, peerId: String) async throws {
        _ = try await requestJSON(method: "POST", path: "/v1/cams/\(camId)/kick-viewer", body: ["peer_id": peerId])
    }

    func createShare(
        camId: String,
        friendEmail: String?,
        scope: String,
        allowedChannels: String?,
        expiresHours: Int?,
        allowOwnerVip: Bool
    ) async throws -> ShareCreateResult {
        var body: [String: Any] = ["scope": scope, "allow_owner_vip": allowOwnerVip]
        if let e = friendEmail?.trimmingCharacters(in: .whitespacesAndNewlines), !e.isEmpty { body["friend_email"] = e }
        if let ch = allowedChannels?.trimmingCharacters(in: .whitespacesAndNewlines), !ch.isEmpty { body["allowed_channels"] = ch }
        if let h = expiresHours, h > 0 { body["expires_in_hours"] = h }
        let o = try await requestJSON(method: "POST", path: "/v1/cams/\(camId)/shares", body: body)
        let d = o["email_delivery"] as? [String: Any]
        return ShareCreateResult(
            shareId: (o["share_id"] as? String) ?? "",
            inviteCode: (o["invite_code"] as? String) ?? "",
            inviteUrl: (o["invite_url"] as? String) ?? "",
            delivered: (d?["delivered"] as? Bool) ?? false,
            provider: (d?["provider"] as? String) ?? "manual_link"
        )
    }

    func listShares(camId: String) async throws -> [ShareItem] {
        let o = try await requestJSON(method: "GET", path: "/v1/cams/\(camId)/shares")
        let arr = (o["shares"] as? [[String: Any]]) ?? []
        return arr.compactMap { s in
            guard let id = s["share_id"] as? String else { return nil }
            return ShareItem(
                shareId: id,
                recipientPrefix: (s["recipient_prefix"] as? String) ?? "",
                recipientHint: (s["recipient_hint"] as? String) ?? "",
                claimed: (s["claimed"] as? Bool) ?? false,
                claimedPrefix: s["claimed_prefix"] as? String,
                claimedHint: (s["claimed_hint"] as? String) ?? "",
                scope: (s["scope"] as? String) ?? "view",
                allowedChannels: (s["allowed_channels"] as? String) ?? "*",
                allowOwnerVip: (s["allow_owner_vip"] as? Bool) ?? false
            )
        }
    }

    func revokeShare(camId: String, shareId: String) async throws {
        _ = try await requestJSON(method: "DELETE", path: "/v1/cams/\(camId)/shares/\(shareId)")
    }

    func acceptShare(inviteCode: String) async throws {
        _ = try await requestJSON(method: "POST", path: "/v1/shares/accept", body: ["invite_code": inviteCode.trimmingCharacters(in: .whitespacesAndNewlines)])
    }
}
