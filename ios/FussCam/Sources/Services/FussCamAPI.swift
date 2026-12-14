import Combine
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

/// Lets one task at a time renew or end the session. Unlike an actor's own methods, whoever holds it may
/// wait for the server while holding it, and the others queue up behind in the order they arrived.
private actor SessionGate {
    private var held = false
    private var waiting: [CheckedContinuation<Void, Never>] = []

    func acquire() async {
        if !held {
            held = true
            return
        }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            waiting.append(continuation)
        }
    }

    func release() {
        if waiting.isEmpty {
            held = false
        } else {
            // Handed straight to the next in line, so nobody can slip in between.
            waiting.removeFirst().resume()
        }
    }
}

final class FussCamAPI: ObservableObject {
    /// Sent on the main thread each time `hasSession` has changed, which is what lets SwiftUI watch it.
    let objectWillChange = ObservableObjectPublisher()

    let store: SessionState
    let session: URLSession
    private let signer: DeviceSigner
    private let userAgent = "FussCamApp/1.1 (iOS; Mobile)"

    /// Held while the session is renewed or ended, so the two can never overlap.
    private let renewGate = SessionGate()

    private let sessionFlagLock = NSLock()
    private var sessionSaved: Bool

    /// `configuration` is only ever given by unit tests, which answer the requests themselves.
    init(
        store: SessionState = KeychainStore.shared,
        signer: DeviceSigner = KeychainDeviceSigner(),
        configuration: URLSessionConfiguration = .ephemeral
    ) {
        self.store = store
        self.signer = signer
        self.sessionSaved = !store.token.isEmpty
        let cfg = configuration
        cfg.httpCookieStorage = nil
        cfg.urlCache = nil
        cfg.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 30
        self.session = URLSession(configuration: cfg)
    }

    /// Whether a session is saved on this device. The root view watches this to choose between the sign-in
    /// form and the reconnect screen. The saved token itself cannot be watched, so a view that read it
    /// directly would not notice it being cleared and would stay where it was.
    var hasSession: Bool {
        sessionFlagLock.lock()
        defer { sessionFlagLock.unlock() }
        return sessionSaved
    }

    /// To be called after anything that writes the saved token.
    private func sessionChanged() {
        announceSession(saved: !store.token.isEmpty)
    }

    private func announceSession(saved: Bool) {
        sessionFlagLock.lock()
        let changed = sessionSaved != saved
        sessionSaved = saved
        sessionFlagLock.unlock()
        guard changed else { return }
        // SwiftUI may only be told on the main thread, and calls to the server finish on other threads.
        // The view reads `hasSession` when it redraws, by which time the new value is in place.
        if Thread.isMainThread {
            objectWillChange.send()
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.objectWillChange.send()
            }
        }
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

    /// A call to the server. With `auth` it carries the session, and a 401 is answered by renewing the session
    /// with this device's key and sending the call once more. Callers therefore only see a 401 when the
    /// session is really over.
    private func requestJSON(
        method: String,
        pathSegments: [String],
        queryItems: [URLQueryItem]? = nil,
        body: [String: Any]? = nil,
        auth: Bool = true
    ) async throws -> [String: Any] {
        if auth {
            return try await sendWithSession(
                method: method,
                pathSegments: pathSegments,
                queryItems: queryItems,
                body: body,
                gateHeld: false
            )
        }
        return try await sendJSON(
            method: method,
            pathSegments: pathSegments,
            queryItems: queryItems,
            body: body,
            bearer: nil
        )
    }

    /// `gateHeld` says the caller already holds `renewGate`, which cannot be taken twice.
    private func sendWithSession(
        method: String,
        pathSegments: [String],
        queryItems: [URLQueryItem]? = nil,
        body: [String: Any]? = nil,
        gateHeld: Bool,
        timeout: TimeInterval? = nil
    ) async throws -> [String: Any] {
        let used = store.token
        do {
            return try await sendJSON(
                method: method,
                pathSegments: pathSegments,
                queryItems: queryItems,
                body: body,
                bearer: used,
                timeout: timeout
            )
        } catch FussCamAPIError.httpError(let statusCode, let message) where statusCode == 401 {
            let unauthorized = FussCamAPIError.httpError(statusCode: statusCode, message: message)
            if used.isEmpty {
                throw unauthorized
            }
            let fresh: String?
            if gateHeld {
                fresh = try await tokenAfterUnauthorized(failed: used)
            } else {
                fresh = try await withRenewGate { try await self.tokenAfterUnauthorized(failed: used) }
            }
            guard let renewed = fresh else {
                throw unauthorized
            }
            return try await sendJSON(
                method: method,
                pathSegments: pathSegments,
                queryItems: queryItems,
                body: body,
                bearer: renewed,
                timeout: timeout
            )
        }
    }

    /// One HTTP exchange. `bearer` is sent exactly as given; nothing here knows about renewing a session.
    private func sendJSON(
        method: String,
        pathSegments: [String],
        queryItems: [URLQueryItem]? = nil,
        body: [String: Any]? = nil,
        bearer: String?,
        timeout: TimeInterval? = nil
    ) async throws -> [String: Any] {
        let url = try buildURL(pathSegments: pathSegments, queryItems: queryItems, webSocket: false)
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.cachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        if let timeout = timeout {
            req.timeoutInterval = timeout
        }
        req.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        req.setValue("en-US,en;q=0.9", forHTTPHeaderField: "Accept-Language")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        if let bearer = bearer, !bearer.isEmpty {
            req.setValue("Bearer \(bearer)", forHTTPHeaderField: "Authorization")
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

    // MARK: - 30-day sign-in: renewing the session with this device's key

    private static let deviceKeyPath = ["v1", "auth", "device-key"]
    private static let logoutPath = ["v1", "auth", "logout"]

    /// Signing out must not hang on a dead connection.
    private static let signOutTimeout: TimeInterval = 4
    private static let defaultDeviceKeyLifetime: TimeInterval = 2_592_000

    /// Screens show an error's message as it is, so this has to be a sentence.
    private static let renewalFailedMessage = "Could not refresh your sign-in. Check your connection and try again."

    private enum Renewal {
        case token(String)

        /// The key is of no more use: the server does not know it, it has expired, or it cannot sign.
        case finished(code: String, tryAgain: Bool)

        /// Nothing is known about the key: the server or the network did not cooperate.
        case unavailable(tryAgain: Bool)
    }

    /// Runs `work` while holding `renewGate`. Renewing, signing in and signing out all go through here,
    /// so a second 401 waits for the first renewal instead of starting its own, and Sign Out waits for both.
    private func withRenewGate<T>(_ work: () async throws -> T) async rethrows -> T {
        await renewGate.acquire()
        do {
            let result = try await work()
            await renewGate.release()
            return result
        } catch {
            await renewGate.release()
            throw error
        }
    }

    /// Called with `renewGate` held, after `failed` was answered with a 401. Returns the session to send the
    /// call again with, or nil when the caller has to report the 401: there is nothing to renew with, the
    /// person signed out meanwhile, or the key turned out to be finished.
    private func tokenAfterUnauthorized(failed: String) async throws -> String? {
        let current = store.token
        if current.isEmpty {
            return nil
        }
        // Another call was refused at the same moment and has renewed already.
        if current != failed {
            return current
        }
        if store.deviceKeyId.isEmpty {
            return nil
        }
        let outcome = await renewWithDeviceKey()
        switch outcome {
        case .token(let token):
            // Only replace the session that failed. If it is gone, somebody signed out; if it changed,
            // somebody signed in again. Either way this renewal must not overwrite it.
            if store.token == failed {
                store.token = token
            }
            sessionChanged()
            let stored = store.token
            return stored.isEmpty ? nil : stored
        case .finished(let code, _):
            forgetDeviceKey(note: code)
            return nil
        case .unavailable:
            // Not a 401: the person is still signed in, and the key is kept for the next try.
            throw FussCamAPIError.httpError(statusCode: 503, message: Self.renewalFailedMessage)
        }
    }

    /// One renewal: at most two tries. A second try is only worth it when the first failure could be a fluke.
    private func renewWithDeviceKey() async -> Renewal {
        let keyId = store.deviceKeyId
        let first = await renewOnce(keyId: keyId)
        let again: Bool
        switch first {
        case .token:
            again = false
        case .finished(_, let tryAgain):
            again = tryAgain
        case .unavailable(let tryAgain):
            again = tryAgain
        }
        if again {
            return await renewOnce(keyId: keyId)
        }
        return first
    }

    private func renewOnce(keyId: String) async -> Renewal {
        let challenge: String
        do {
            let res = try await sendJSON(
                method: "POST",
                pathSegments: Self.deviceKeyPath + ["challenge"],
                body: ["key_id": keyId],
                bearer: nil
            )
            guard let issued = res["challenge"] as? String, !issued.isEmpty else {
                return .unavailable(tryAgain: false)
            }
            challenge = issued
        } catch {
            return classifyRenewalFailure(error)
        }
        guard let signature = try? signer.sign(DeviceKeyProtocol.refreshMessage(keyId: keyId, challenge: challenge)) else {
            return .finished(code: "keystore_error", tryAgain: true)
        }
        do {
            let res = try await sendJSON(
                method: "POST",
                pathSegments: Self.deviceKeyPath + ["refresh"],
                body: ["key_id": keyId, "challenge": challenge, "signature": signature],
                bearer: nil
            )
            guard let token = res["token"] as? String, !token.isEmpty else {
                return .unavailable(tryAgain: false)
            }
            return .token(token)
        } catch {
            return classifyRenewalFailure(error)
        }
    }

    private func classifyRenewalFailure(_ error: Error) -> Renewal {
        // Anything that is not an answer from the server (no network, a timeout) says nothing about the key.
        guard let apiError = error as? FussCamAPIError, case .httpError(_, let message) = apiError else {
            return .unavailable(tryAgain: false)
        }
        let code = message.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        // A refused signature can be one unlucky signature; a second refusal is the key itself.
        if code == "invalid_device_signature" {
            return .finished(code: code, tryAgain: true)
        }
        if DeviceKeyProtocol.isDefinitiveRejection(code) {
            return .finished(code: code, tryAgain: false)
        }
        // The challenge timed out, or another request replaced it: ask for a new one, once.
        if code == "invalid_or_expired_device_challenge" {
            return .unavailable(tryAgain: true)
        }
        return .unavailable(tryAgain: false)
    }

    private func forgetDeviceKey(note: String) {
        signer.delete()
        store.deviceKeyId = ""
        store.deviceKeyExpiresAt = nil
        store.deviceKeyNote = note
    }

    /// Makes the key this sign-in will offer. A new sign-in first abandons any earlier key, so that a failed
    /// attempt can never leave a stored key id pointing at a different private key.
    /// Returns nil, with the reason noted, when this device cannot have a 30-day key.
    private func prepareDeviceKey() -> [String: Any]? {
        forgetDeviceKey(note: "")
        do {
            let spki = try signer.create()
            let proof = try signer.sign(DeviceKeyProtocol.enrollMessage(spki))
            return ["alg": DeviceKeyProtocol.alg, "pubkey_spki": spki, "proof_sig": proof]
        } catch {
            signer.delete()
            store.deviceKeyNote = "keystore_unavailable"
            return nil
        }
    }

    /// Stores what the server said about the key offered at sign-in, then proves the key once. Never throws.
    private func adoptDeviceKey(_ res: [String: Any]) async {
        guard let accepted = res["device_key"] as? [String: Any],
              let keyId = accepted["key_id"] as? String, !keyId.isEmpty else {
            forgetDeviceKey(note: (res["device_key_error"] as? String) ?? "")
            return
        }
        let lifetime = (accepted["expires_in_sec"] as? Double) ?? Self.defaultDeviceKeyLifetime
        store.deviceKeyId = keyId
        store.deviceKeyExpiresAt = Date().addingTimeInterval(lifetime)
        store.deviceKeyNote = ""
        // Prove the key now, while the person is still looking at the screen, instead of finding out tomorrow.
        // The session this check returns is thrown away: the one from the email code stays in use, because a
        // renewed session is never allowed to add a passkey.
        await withRenewGate { await self.checkDeviceKey() }
    }

    /// One renewal whose session is thrown away. A final refusal forgets the key; a temporary failure is ignored.
    private func checkDeviceKey() async {
        let outcome = await renewWithDeviceKey()
        if case .finished(let code, _) = outcome {
            forgetDeviceKey(note: code)
        }
    }

    /// Forgets the session and this device's key, here only. Nothing is sent to the server.
    func clearLocalSession() {
        signer.delete()
        store.clearSession()
        // Not read back from the store: signed out is signed out, even if the Keychain should fail to
        // forget the token. The root view must never be left waiting on a session nobody wants.
        announceSession(saved: false)
    }

    /// Signs this device out. The server is told first, so it cancels the session and drops this device from
    /// its list; if that fails the device is signed out all the same. An expired session is renewed once for
    /// the purpose. Never throws.
    func signOut() async {
        await withRenewGate { await self.signOutHoldingGate() }
    }

    private func signOutHoldingGate() async {
        if !store.token.isEmpty {
            // Signing out here matters more than telling the server, so a failure is ignored.
            _ = try? await sendWithSession(
                method: "POST",
                pathSegments: Self.logoutPath,
                gateHeld: true,
                timeout: Self.signOutTimeout
            )
        }
        clearLocalSession()
    }

    /// Signs every device of the account out, this one included. Throws, and leaves this device signed in,
    /// when the server could not be told: "all devices" must not be reported unless it happened.
    func signOutEverywhere(removePasskeys: Bool) async throws -> (left: Int, removed: Int) {
        try await withRenewGate { try await self.signOutEverywhereHoldingGate(removePasskeys: removePasskeys) }
    }

    private func signOutEverywhereHoldingGate(removePasskeys: Bool) async throws -> (left: Int, removed: Int) {
        let res = try await sendWithSession(
            method: "POST",
            pathSegments: ["v1", "auth", "logout-all"],
            body: ["remove_passkeys": removePasskeys],
            gateHeld: true
        )
        clearLocalSession()
        return (left: (res["passkeys"] as? Int) ?? 0, removed: (res["passkeys_removed"] as? Int) ?? 0)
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
        // The key for 30-day sign-in travels with the code: the server only registers a key inside a sign-in.
        let offeredKey = await withRenewGate { self.prepareDeviceKey() }
        var payload: [String: Any] = [
            "email": email.trimmingCharacters(in: .whitespacesAndNewlines),
            "code": code.trimmingCharacters(in: .whitespacesAndNewlines),
        ]
        if let offered = offeredKey {
            payload["device_key"] = offered
        }
        let res: [String: Any]
        do {
            res = try await requestJSON(
                method: "POST",
                pathSegments: ["v1", "auth", "email-otp", "verify"],
                body: payload,
                auth: false
            )
        } catch {
            // The key made for this attempt was never registered.
            if offeredKey != nil {
                signer.delete()
            }
            throw error
        }
        guard let token = res["token"] as? String, !token.isEmpty,
              let hash = res["user_hash"] as? String, !hash.isEmpty else {
            if offeredKey != nil {
                signer.delete()
            }
            throw FussCamAPIError.invalidResponse
        }
        store.token = token
        store.userHash = hash
        if let hint = res["email_hint"] as? String { store.emailHint = hint }
        // The root view hears of the new session when this sign-in is over, whichever way it ends. Told now,
        // it would take the sign-in form off the screen while the form is still waiting for this call.
        defer { sessionChanged() }
        if offeredKey != nil {
            await adoptDeviceKey(res)
        }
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
