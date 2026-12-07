import Foundation

enum FussCamAPIError: LocalizedError {
    case httpError(statusCode: Int, message: String)
    case invalidResponse
    case invalidInput(String)

    var errorDescription: String? {
        switch self {
        case .httpError(_, let msg): return msg
        case .invalidResponse: return "Invalid server response"
        case .invalidInput(let msg): return msg
        }
    }
}

final class FussCamAPI {
    let store: KeychainStore
    let session: URLSession
    private let userAgent = "FussCamApp/1.1 (iOS; Mobile)"

    init(store: KeychainStore = .shared) {
        self.store = store
        let cfg = URLSessionConfiguration.ephemeral
        cfg.httpCookieStorage = nil
        cfg.urlCache = nil
        cfg.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 30
        self.session = URLSession(configuration: cfg)
    }

    var deviceFingerprint: String {
        store.deviceFingerprint
    }

    func baseUrl() -> String {
        store.serverUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    private func buildURL(
        pathSegments: [String],
        queryItems: [URLQueryItem]? = nil,
        webSocket: Bool = false
    ) throws -> URL {
        let base = baseUrl()
        guard WallStateLogic.isValidServerUrl(base),
              var comps = URLComponents(string: base),
              comps.scheme?.lowercased() == "https",
              let host = comps.host, !host.isEmpty else {
            throw FussCamAPIError.invalidInput("Server URL must use https://")
        }
        if webSocket {
            comps.scheme = "wss"
        }
        let basePath = comps.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let allSegments = (basePath.isEmpty ? [] : [basePath]) + pathSegments
        comps.path = "/" + allSegments.joined(separator: "/")
        comps.queryItems = queryItems
        guard let url = comps.url else {
            throw FussCamAPIError.invalidResponse
        }
        return url
    }

    private func requireValidCamId(_ camId: String) throws {
        guard WallStateLogic.isValidCamId(camId) else {
            throw FussCamAPIError.invalidInput("Invalid camera ID")
        }
    }

    private func requireValidShareId(_ shareId: String) throws {
        guard WallStateLogic.isValidShareId(shareId) else {
            throw FussCamAPIError.invalidInput("Invalid share ID")
        }
    }

    func signalWebSocketURL(camId: String, ticket: String) throws -> URL {
        try requireValidCamId(camId)
        return try buildURL(
            pathSegments: ["v1", "signal", camId],
            queryItems: [URLQueryItem(name: "ticket", value: ticket)],
            webSocket: true
        )
    }

    func relayWebSocketURL(camId: String, ticket: String, channel: String = "") throws -> URL {
        try requireValidCamId(camId)
        var items = [URLQueryItem(name: "ticket", value: ticket)]
        let cleanCh = channel.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanCh.isEmpty {
            items.append(URLQueryItem(name: "channel", value: cleanCh))
        }
        return try buildURL(
            pathSegments: ["v1", "relay", camId],
            queryItems: items,
            webSocket: true
        )
    }

    private func requestJSON(
        method: String,
        pathSegments: [String],
        queryItems: [URLQueryItem]? = nil,
        body: [String: Any]? = nil,
        auth: Bool = true
    ) async throws -> [String: Any] {
        let url = try buildURL(pathSegments: pathSegments, queryItems: queryItems, webSocket: false)
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.cachePolicy = .reloadIgnoringLocalAndRemoteCacheData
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
            throw FussCamAPIError.httpError(statusCode: code, message: msg)
        }
        return parsed
    }

    func fetchFormToken() async throws -> String {
        let o = try await requestJSON(method: "GET", pathSegments: ["v1", "auth", "form-token"], auth: false)
        guard let token = o["form_token"] as? String, !token.isEmpty else {
            throw FussCamAPIError.invalidResponse
        }
        return token
    }

    func emailOtpGate(fp: String) async throws -> OtpGateResult {
        let gate = try await requestJSON(
            method: "POST",
            pathSegments: ["v1", "auth", "email-otp", "gate"],
            body: ["fp": fp],
            auth: false
        )
        guard let challenge = gate["challenge"] as? String, !challenge.isEmpty else {
            throw FussCamAPIError.invalidResponse
        }
        let difficulty = (gate["difficulty"] as? Int) ?? 16
        let siteKey = (gate["turnstile_site_key"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        let spikeActive = (gate["spike_active"] as? Bool) ?? false
        return OtpGateResult(
            challenge: challenge,
            difficulty: difficulty,
            turnstileSiteKey: siteKey,
            spikeActive: spikeActive
        )
    }

    func startEmailOtp(
        email: String,
        powNonce: String,
        powChallenge: String,
        formToken: String,
        fp: String,
        elapsedMs: Int
    ) async throws -> Int {
        let clientSignals: [String: Any] = [
            "fp": fp,
            "elapsed_ms": elapsedMs,
            "webdriver": false,
            "headless_markers": false,
            "has_subtle": true,
            "viewport_ok": true,
            "honeypot": "",
        ]
        let res = try await requestJSON(
            method: "POST",
            pathSegments: ["v1", "auth", "email-otp", "start"],
            body: [
                "email": email.trimmingCharacters(in: .whitespacesAndNewlines),
                "pow_challenge": powChallenge,
                "pow_nonce": powNonce,
                "form_token": formToken,
                "website": "",
                "client_signals": clientSignals,
            ],
            auth: false
        )
        if let delivery = res["delivery"] as? [String: Any] {
            let delivered = (delivery["delivered"] as? Bool) ?? false
            if !delivered {
                let reason = (delivery["reason"] as? String) ?? "delivery_failed"
                throw FussCamAPIError.httpError(
                    statusCode: 502,
                    message: "Email delivery failed (\(reason)). Please try again later."
                )
            }
        }
        return (res["cooldown_sec"] as? Int) ?? 60
    }

    func verifyEmailOtp(email: String, code: String) async throws -> UserProfile {
        let res = try await requestJSON(
            method: "POST",
            pathSegments: ["v1", "auth", "email-otp", "verify"],
            body: [
                "email": email.trimmingCharacters(in: .whitespacesAndNewlines),
                "code": code.trimmingCharacters(in: .whitespacesAndNewlines),
            ],
            auth: false
        )
        guard let token = res["token"] as? String, !token.isEmpty,
              let hash = res["user_hash"] as? String, !hash.isEmpty else {
            throw FussCamAPIError.invalidResponse
        }
        store.token = token
        store.userHash = hash
        if let hint = res["email_hint"] as? String { store.emailHint = hint }
        return try await getMe()
    }

    func getMe() async throws -> UserProfile {
        let o = try await requestJSON(method: "GET", pathSegments: ["v1", "me"])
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
        let o = try await requestJSON(method: "GET", pathSegments: ["v1", "cams"])
        let arr = (o["cameras"] as? [[String: Any]]) ?? []
        return arr.compactMap { PtzProtocol.parseCameraItem($0) }
    }

    func claimCamera(pairCode: String, label: String? = nil) async throws -> String {
        var body: [String: Any] = ["pair_code": pairCode.trimmingCharacters(in: .whitespacesAndNewlines)]
        if let l = label?.trimmingCharacters(in: .whitespacesAndNewlines), !l.isEmpty {
            body["label"] = l
        }
        let res = try await requestJSON(method: "POST", pathSegments: ["v1", "cams", "pair", "claim"], body: body)
        return (res["label"] as? String) ?? "Camera"
    }

    func unlinkCamera(camId: String) async throws {
        try requireValidCamId(camId)
        _ = try await requestJSON(method: "DELETE", pathSegments: ["v1", "cams", camId])
    }

    func fetchIceServers(camId: String) async throws -> IceConfig {
        try requireValidCamId(camId)
        let o = try await requestJSON(method: "POST", pathSegments: ["v1", "cams", camId, "ice"], body: [:])
        let arr = (o["iceServers"] as? [[String: Any]]) ?? []
        var servers: [IceServerEntry] = []
        for entry in arr {
            let urls: [String]
            if let list = entry["urls"] as? [String] {
                urls = list
            } else if let one = entry["urls"] as? String, !one.isEmpty {
                urls = [one]
            } else {
                continue
            }
            if !urls.isEmpty {
                servers.append(
                    IceServerEntry(
                        urls: urls,
                        username: (entry["username"] as? String).flatMap { $0.isEmpty ? nil : $0 },
                        credential: (entry["credential"] as? String).flatMap { $0.isEmpty ? nil : $0 }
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
        try requireValidCamId(camId)
        let o = try await requestJSON(method: "POST", pathSegments: ["v1", "cams", camId, "ticket"], body: ["plane": "signal"])
        guard let tkt = o["ticket"] as? String, !tkt.isEmpty else { throw FussCamAPIError.invalidResponse }
        return tkt
    }

    func mintRelayTicket(camId: String, channel: String = "") async throws -> String {
        try requireValidCamId(camId)
        var body: [String: Any] = ["plane": "relay", "mode": "ws_fmp4"]
        let cleanCh = channel.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanCh.isEmpty {
            body["channel"] = cleanCh
        }
        let o = try await requestJSON(method: "POST", pathSegments: ["v1", "cams", camId, "ticket"], body: body)
        guard let tkt = o["ticket"] as? String, !tkt.isEmpty else { throw FussCamAPIError.invalidResponse }
        return tkt
    }

    func listWatchers() async throws -> [LiveWatcher] {
        let o = try await requestJSON(method: "GET", pathSegments: ["v1", "cams", "watchers"])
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
        try requireValidCamId(camId)
        _ = try await requestJSON(method: "POST", pathSegments: ["v1", "cams", camId, "kick-viewer"], body: ["peer_id": peerId])
    }

    func createShare(
        camId: String,
        friendEmail: String?,
        scope: String,
        allowedChannels: String?,
        expiresHours: Int?,
        allowOwnerVip: Bool,
        recWindow: RecWindow = .none
    ) async throws -> ShareCreateResult {
        try requireValidCamId(camId)
        var body: [String: Any] = [
            "scope": scope,
            "allow_owner_vip": allowOwnerVip,
            "allow_recordings": recWindow.allowRecordings,
            "rec_window": recWindow.wireValue,
            "rec_window_hours": recWindow.hours,
        ]
        if let e = friendEmail?.trimmingCharacters(in: .whitespacesAndNewlines), !e.isEmpty { body["friend_email"] = e }
        if let ch = allowedChannels?.trimmingCharacters(in: .whitespacesAndNewlines), !ch.isEmpty { body["allowed_channels"] = ch }
        if let h = expiresHours, h > 0 { body["expires_in_hours"] = h }
        let o = try await requestJSON(method: "POST", pathSegments: ["v1", "cams", camId, "shares"], body: body)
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
        try requireValidCamId(camId)
        let o = try await requestJSON(method: "GET", pathSegments: ["v1", "cams", camId, "shares"])
        let arr = (o["shares"] as? [[String: Any]]) ?? []
        return arr.compactMap { RecProtocol.parseShareItem($0) }
    }

    func revokeShare(camId: String, shareId: String) async throws {
        try requireValidCamId(camId)
        try requireValidShareId(shareId)
        _ = try await requestJSON(method: "DELETE", pathSegments: ["v1", "cams", camId, "shares", shareId])
    }

    func acceptShare(inviteCode: String) async throws {
        _ = try await requestJSON(
            method: "POST",
            pathSegments: ["v1", "shares", "accept"],
            body: ["invite_code": inviteCode.trimmingCharacters(in: .whitespacesAndNewlines)]
        )
    }
}
