import Combine
import CryptoKit
import XCTest
@testable import FussCam

// The app's real network code, driven against a stand-in for fuss-cam.us that lives inside URLSession.
// The Keychain and the Secure Enclave do not work in an unsigned test bundle, so the stored session is
// held in memory and the device key is an ordinary CryptoKit key. Both produce what the real ones do.

/// One request, as the stand-in server saw it.
private struct SeenRequest {
    let method: String
    let path: String
    let bearer: String?
    let body: [String: Any]
}

/// What the stand-in server answers: a status with a JSON body, or no connection at all.
private struct StubReply {
    let status: Int
    let body: String
    let transportFailure: URLError.Code?
}

private func reply(_ status: Int, _ body: String) -> StubReply {
    StubReply(status: status, body: body, transportFailure: nil)
}

private func refusal(_ status: Int, _ code: String) -> StubReply {
    reply(status, #"{"error":"\#(code)"}"#)
}

private func noConnection() -> StubReply {
    StubReply(status: 0, body: "", transportFailure: .notConnectedToInternet)
}

/// Plays the server for one test. Each test gets a host name of its own, so nothing leaks between tests.
private final class FakeServer {
    let host = "\(UUID().uuidString.lowercased()).fuss-cam.test"
    var baseUrl: String { "https://\(host)" }

    private let lock = NSLock()
    private var handler: (SeenRequest) -> StubReply? = { _ in nil }
    private var requests: [SeenRequest] = []

    /// `handler` answers the routes a test cares about; anything else is a 404.
    func serve(_ handler: @escaping (SeenRequest) -> StubReply?) {
        lock.lock()
        self.handler = handler
        lock.unlock()
    }

    func answer(_ request: SeenRequest) -> StubReply {
        lock.lock()
        requests.append(request)
        let current = handler
        lock.unlock()
        return current(request) ?? refusal(404, "not_found")
    }

    var seen: [SeenRequest] {
        lock.lock()
        defer { lock.unlock() }
        return requests
    }

    func forget() {
        lock.lock()
        requests.removeAll()
        lock.unlock()
    }

    func paths() -> [String] {
        seen.map { $0.path }
    }

    func count(_ path: String) -> Int {
        paths().filter { $0 == path }.count
    }
}

/// Hands every request of the test's URLSession to the `FakeServer` registered for its host.
private final class StubProtocol: URLProtocol {
    private static let registryLock = NSLock()
    private static var servers: [String: FakeServer] = [:]

    static func register(_ server: FakeServer) {
        registryLock.lock()
        servers[server.host] = server
        registryLock.unlock()
    }

    static func unregister(_ server: FakeServer) {
        registryLock.lock()
        servers[server.host] = nil
        registryLock.unlock()
    }

    private static func server(for host: String) -> FakeServer? {
        registryLock.lock()
        defer { registryLock.unlock() }
        return servers[host]
    }

    /// URLSession hands a request's body to a protocol as a stream, never as `httpBody`.
    private static func bodyData(of request: URLRequest) -> Data {
        if let data = request.httpBody { return data }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open()
        defer { stream.close() }
        let capacity = 4096
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: capacity)
        while stream.hasBytesAvailable {
            let count = stream.read(&buffer, maxLength: capacity)
            if count <= 0 { break }
            data.append(contentsOf: buffer[0..<count])
        }
        return data
    }

    override class func canInit(with request: URLRequest) -> Bool {
        true
    }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest {
        request
    }

    override func startLoading() {
        guard let url = request.url, let host = url.host else {
            client?.urlProtocol(self, didFailWithError: URLError(.badURL))
            return
        }
        let authorization = request.value(forHTTPHeaderField: "Authorization")
        let parsedBody = try? JSONSerialization.jsonObject(with: StubProtocol.bodyData(of: request))
        let seen = SeenRequest(
            method: request.httpMethod ?? "GET",
            path: url.path,
            bearer: authorization.map { $0.hasPrefix("Bearer ") ? String($0.dropFirst(7)) : $0 },
            body: (parsedBody as? [String: Any]) ?? [:]
        )
        let answer = StubProtocol.server(for: host)?.answer(seen) ?? refusal(404, "not_found")
        if let code = answer.transportFailure {
            client?.urlProtocol(self, didFailWithError: URLError(code))
            return
        }
        guard let response = HTTPURLResponse(
            url: url,
            statusCode: answer.status,
            httpVersion: "HTTP/1.1",
            headerFields: ["Content-Type": "application/json"]
        ) else {
            client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
            return
        }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(answer.body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

/// The stored session, held in memory. Calls arrive from several tasks at once, hence the lock.
private final class MemoryState: SessionState {
    let serverUrl: String
    let deviceFingerprint = String(repeating: "f", count: 32)

    private let lock = NSLock()
    private var texts: [String: String] = [:]
    private var keyExpiry: Date?
    private var keepsEverything = false

    init(serverUrl: String) {
        self.serverUrl = serverUrl
    }

    /// Plays a Keychain that fails to delete: from now on `clearSession()` forgets nothing.
    func refuseToForget() {
        lock.lock()
        keepsEverything = true
        lock.unlock()
    }

    private func read(_ name: String) -> String {
        lock.lock()
        defer { lock.unlock() }
        return texts[name] ?? ""
    }

    private func write(_ name: String, _ value: String) {
        lock.lock()
        texts[name] = value
        lock.unlock()
    }

    var token: String {
        get { read("token") }
        set { write("token", newValue) }
    }

    var userHash: String {
        get { read("user_hash") }
        set { write("user_hash", newValue) }
    }

    var emailHint: String {
        get { read("email_hint") }
        set { write("email_hint", newValue) }
    }

    var deviceKeyId: String {
        get { read("device_key_id") }
        set { write("device_key_id", newValue) }
    }

    var deviceKeyNote: String {
        get { read("device_key_note") }
        set { write("device_key_note", newValue) }
    }

    var deviceKeyExpiresAt: Date? {
        get {
            lock.lock()
            defer { lock.unlock() }
            return keyExpiry
        }
        set {
            lock.lock()
            keyExpiry = newValue
            lock.unlock()
        }
    }

    func clearSession() {
        lock.lock()
        defer { lock.unlock() }
        if keepsEverything { return }
        texts.removeAll()
        keyExpiry = nil
    }
}

/// Plays the Secure Enclave with an ordinary P-256 key, through the same encoders the real signer uses.
private final class SoftwareSigner: DeviceSigner {
    private struct NoKey: Error {}

    private let lock = NSLock()
    private var key: P256.Signing.PrivateKey?
    private var createCount = 0
    private var deleteCount = 0

    /// The public half of the key held now; nil when there is none.
    var publicKeySpki: String? {
        lock.lock()
        defer { lock.unlock() }
        return key.map { DeviceKeyProtocol.spki(of: $0.publicKey) }
    }

    var creates: Int {
        lock.lock()
        defer { lock.unlock() }
        return createCount
    }

    var deletes: Int {
        lock.lock()
        defer { lock.unlock() }
        return deleteCount
    }

    func create() throws -> String {
        let made = P256.Signing.PrivateKey()
        lock.lock()
        key = made
        createCount += 1
        lock.unlock()
        return DeviceKeyProtocol.spki(of: made.publicKey)
    }

    func sign(_ message: String) throws -> String {
        lock.lock()
        let held = key
        lock.unlock()
        guard let current = held else { throw NoKey() }
        let signature = try current.signature(for: Data(message.utf8))
        return DeviceKeyProtocol.encode(signature)
    }

    func delete() {
        lock.lock()
        key = nil
        deleteCount += 1
        lock.unlock()
    }
}

/// Counts requests from whichever thread they arrive on.
private final class Counter {
    private let lock = NSLock()
    private var value = 0

    func next() -> Int {
        lock.lock()
        defer { lock.unlock() }
        value += 1
        return value
    }

    var total: Int {
        lock.lock()
        defer { lock.unlock() }
        return value
    }
}

private let sampleKeyId = String(repeating: "ab", count: 16)
private let sampleChallenge = String(repeating: "c1", count: 24)
private let verifyOk =
    #"{"ok":true,"token":"t-otp","user_hash":"u1","email_hint":"a***b","device_key":{"key_id":"\#(sampleKeyId)","device_id":"0123456789abcdef","expires_in_sec":2592000}}"#
private let meOk = #"{"user_hash":"u1","email_hint":"a***b"}"#
private let challengeOk = #"{"challenge":"\#(sampleChallenge)","expires_in_sec":120}"#
private let loggedOut = #"{"ok":true}"#
private let renewalFailedText = "Could not refresh your sign-in. Check your connection and try again."

private func refreshOk(_ token: String) -> String {
    #"{"ok":true,"user_hash":"u1","auth_kind":"device_key","token":"\#(token)","expires_in_sec":86400}"#
}

private func decodeB64u(_ text: String) -> Data? {
    var padded = text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
    while padded.count % 4 != 0 {
        padded.append("=")
    }
    return Data(base64Encoded: padded)
}

/// True when `signature` (base64url, raw r||s) is this key's signature over the UTF-8 bytes of `message`:
/// the check the server makes.
private func verifies(spki: String, message: String, signature: String) -> Bool {
    guard let keyBytes = decodeB64u(spki),
          let signatureBytes = decodeB64u(signature),
          let key = try? P256.Signing.PublicKey(derRepresentation: keyBytes),
          let parsed = try? P256.Signing.ECDSASignature(rawRepresentation: signatureBytes) else {
        return false
    }
    return key.isValidSignature(parsed, for: Data(message.utf8))
}

final class DeviceKeyTests: XCTestCase {
    private var server: FakeServer!
    private var state: MemoryState!
    private var signer: SoftwareSigner!
    private var api: FussCamAPI!

    override func setUp() {
        super.setUp()
        let server = FakeServer()
        StubProtocol.register(server)
        let state = MemoryState(serverUrl: server.baseUrl)
        let signer = SoftwareSigner()
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [StubProtocol.self]
        self.server = server
        self.state = state
        self.signer = signer
        self.api = FussCamAPI(store: state, signer: signer, configuration: configuration)
    }

    override func tearDown() {
        api.session.invalidateAndCancel()
        StubProtocol.unregister(server)
        api = nil
        signer = nil
        state = nil
        server = nil
        super.tearDown()
    }

    /// A device that signed in earlier: a session, a registered key, and the key itself.
    private func signedInWithKey(token: String) throws {
        _ = try signer.create()
        state.token = token
        state.userHash = "u1"
        state.deviceKeyId = sampleKeyId
        state.deviceKeyExpiresAt = Date().addingTimeInterval(1_000)
        state.deviceKeyNote = ""
    }

    /// `/v1/me` answers 401 to `stale` and 200 to anything else; the device-key routes renew to `fresh`.
    /// `refresh`, when given, answers the n-th renewal request instead.
    private func serveRenewal(stale: String, fresh: String, refresh: ((Int) -> StubReply)? = nil) {
        let renewals = Counter()
        server.serve { request in
            switch request.path {
            case "/v1/me":
                return request.bearer == stale ? refusal(401, "invalid_or_expired_token") : reply(200, meOk)
            case "/v1/auth/device-key/challenge":
                return reply(200, challengeOk)
            case "/v1/auth/device-key/refresh":
                let attempt = renewals.next()
                if let custom = refresh {
                    return custom(attempt)
                }
                return reply(200, refreshOk(fresh))
            default:
                return nil
            }
        }
    }

    /// Runs `work`, which has to be refused, and returns the status and the code of that refusal.
    private func refusalOf(
        _ work: () async throws -> Void,
        file: StaticString = #filePath,
        line: UInt = #line
    ) async -> (status: Int, message: String)? {
        do {
            try await work()
            XCTFail("expected the call to fail", file: file, line: line)
        } catch FussCamAPIError.httpError(let statusCode, let message) {
            return (status: statusCode, message: message)
        } catch {
            XCTFail("expected an answer from the server, got \(error)", file: file, line: line)
        }
        return nil
    }

    // MARK: - What is signed, and how it is written

    func testDeviceKeyMessagesMatchTheServer() {
        XCTAssertEqual(DeviceKeyProtocol.enrollMessage("AbC"), "fuss-cam-device-key:AbC")
        XCTAssertEqual(DeviceKeyProtocol.refreshMessage(keyId: "k1", challenge: "c9"), "fuss-cam-device-refresh:k1:c9")
        XCTAssertEqual(DeviceKeyProtocol.alg, "ECDSA_P256")
    }

    func testB64uIsUrlSafeWithoutPadding() {
        XCTAssertEqual(DeviceKeyProtocol.b64u(Data([0xFB, 0xFF, 0xFE])), "-__-")
        XCTAssertEqual(DeviceKeyProtocol.b64u(Data([1])), "AQ")
    }

    func testSoftwareSignerProducesAVerifiableProof() throws {
        let spki = try signer.create()
        let message = DeviceKeyProtocol.enrollMessage(spki)
        let proof = try signer.sign(message)

        // The public key is X.509 SubjectPublicKeyInfo and the signature is the raw 64-byte r||s:
        // exactly what the server parses, with no conversion in between.
        XCTAssertEqual(decodeB64u(proof)?.count, 64)
        XCTAssertTrue(verifies(spki: spki, message: message, signature: proof))
        XCTAssertFalse(verifies(spki: spki, message: message + "x", signature: proof))
        XCTAssertFalse(proof.contains("="))
        XCTAssertFalse(spki.contains("="))

        signer.delete()
        XCTAssertThrowsError(try signer.sign(message))
    }

    func testDefinitiveRejectionsAreOnlyTheKeyIsFinishedCodes() {
        for code in ["unknown_device_key", "device_key_expired", "invalid_device_signature"] {
            XCTAssertTrue(DeviceKeyProtocol.isDefinitiveRejection(code), code)
        }
        let temporary = [
            "invalid_or_expired_device_challenge", "http_500", "HTTP 500", "", "otp_invalid", "session_renewal_failed",
        ]
        for code in temporary {
            XCTAssertFalse(DeviceKeyProtocol.isDefinitiveRejection(code), code)
        }
    }

    // MARK: - What the screens show

    func testSignedInCaptionShowsTheDateOrThe24HourFallback() throws {
        let utc = try XCTUnwrap(TimeZone(identifier: "UTC"))
        XCTAssertEqual(
            DeviceKeyProtocol.signedInCaption(expiresAt: Date(timeIntervalSince1970: 1_800_000_000), note: "", timeZone: utc),
            "Stays signed in on this device until 15 Jan 2027"
        )
        XCTAssertEqual(
            DeviceKeyProtocol.signedInCaption(expiresAt: nil, note: "", timeZone: utc),
            "This device signs out after 24 hours"
        )
        XCTAssertEqual(
            DeviceKeyProtocol.signedInCaption(expiresAt: nil, note: "invalid_device_key", timeZone: utc),
            "This device signs out after 24 hours (invalid_device_key)"
        )
    }

    func testSignedOutEverywhereMessageCountsPasskeys() {
        XCTAssertEqual(
            DeviceKeyProtocol.signedOutEverywhereMessage(passkeysLeft: 0, passkeysRemoved: 0),
            "Signed out on all devices."
        )
        XCTAssertEqual(
            DeviceKeyProtocol.signedOutEverywhereMessage(passkeysLeft: 1, passkeysRemoved: 0),
            "Signed out on all devices. 1 passkey remains on this account."
        )
        XCTAssertEqual(
            DeviceKeyProtocol.signedOutEverywhereMessage(passkeysLeft: 0, passkeysRemoved: 2),
            "Signed out on all devices. 2 passkeys removed."
        )
        XCTAssertEqual(
            DeviceKeyProtocol.signedOutEverywhereMessage(passkeysLeft: 3, passkeysRemoved: 1),
            "Signed out on all devices. 1 passkey removed. 3 passkeys remain on this account."
        )
    }

    func testRootScreenShowsReconnectForAStoredSession() {
        // A saved session whose profile has not loaded: the server could not be reached, nobody signed out.
        XCTAssertEqual(
            DeviceKeyProtocol.rootScreen(hasProfile: false, hasStoredSession: true, offlineLanMode: false),
            .restoring
        )
        XCTAssertEqual(
            DeviceKeyProtocol.rootScreen(hasProfile: false, hasStoredSession: false, offlineLanMode: false),
            .signIn
        )
        // The LAN wall can be opened from either of those two.
        XCTAssertEqual(
            DeviceKeyProtocol.rootScreen(hasProfile: false, hasStoredSession: true, offlineLanMode: true),
            .lan
        )
        XCTAssertEqual(
            DeviceKeyProtocol.rootScreen(hasProfile: false, hasStoredSession: false, offlineLanMode: true),
            .lan
        )
        for stored in [true, false] {
            for lan in [true, false] {
                XCTAssertEqual(
                    DeviceKeyProtocol.rootScreen(hasProfile: true, hasStoredSession: stored, offlineLanMode: lan),
                    .main
                )
            }
        }
    }

    // MARK: - Signing in

    func testSignInEnrollsADeviceKeyAndChecksItOnce() async throws {
        // An earlier sign-in left a key behind, and the first try uses a wrong code:
        // nothing of the old key, or of the one made for that try, is left.
        _ = try signer.create()
        state.deviceKeyId = String(repeating: "cd", count: 16)
        state.deviceKeyExpiresAt = Date(timeIntervalSince1970: 123)
        server.serve { request in
            request.path == "/v1/auth/email-otp/verify" ? refusal(401, "otp_invalid") : nil
        }
        let wrongCode = await refusalOf { _ = try await self.api.verifyEmailOtp(email: "a@b.example", code: "000000") }
        XCTAssertEqual(wrongCode?.status, 401)
        XCTAssertEqual(wrongCode?.message, "otp_invalid")
        XCTAssertEqual(state.deviceKeyId, "")
        XCTAssertNil(state.deviceKeyExpiresAt)
        XCTAssertNil(signer.publicKeySpki)
        XCTAssertEqual(state.token, "")

        // The right code.
        server.forget()
        server.serve { request in
            switch request.path {
            case "/v1/auth/email-otp/verify": return reply(200, verifyOk)
            case "/v1/auth/device-key/challenge": return reply(200, challengeOk)
            case "/v1/auth/device-key/refresh": return reply(200, refreshOk("t-check"))
            case "/v1/me": return reply(200, meOk)
            default: return nil
            }
        }
        let profile = try await api.verifyEmailOtp(email: " a@b.example ", code: "123456")
        XCTAssertEqual(profile.userHash, "u1")

        let verify = try XCTUnwrap(server.seen.first { $0.path == "/v1/auth/email-otp/verify" })
        let offered = try XCTUnwrap(verify.body["device_key"] as? [String: Any])
        let spki = try XCTUnwrap(signer.publicKeySpki)
        XCTAssertEqual(verify.body["email"] as? String, "a@b.example")
        XCTAssertEqual(offered["alg"] as? String, "ECDSA_P256")
        XCTAssertEqual(offered["pubkey_spki"] as? String, spki)
        XCTAssertTrue(
            verifies(
                spki: spki,
                message: DeviceKeyProtocol.enrollMessage(spki),
                signature: (offered["proof_sig"] as? String) ?? ""
            )
        )
        XCTAssertNil(verify.bearer)

        // The key is proved once, straight away.
        let refresh = try XCTUnwrap(server.seen.first { $0.path == "/v1/auth/device-key/refresh" })
        XCTAssertEqual(refresh.body["key_id"] as? String, sampleKeyId)
        XCTAssertEqual(refresh.body["challenge"] as? String, sampleChallenge)
        XCTAssertTrue(
            verifies(
                spki: spki,
                message: DeviceKeyProtocol.refreshMessage(keyId: sampleKeyId, challenge: sampleChallenge),
                signature: (refresh.body["signature"] as? String) ?? ""
            )
        )
        XCTAssertNil(refresh.bearer)
        XCTAssertEqual(server.count("/v1/auth/device-key/challenge"), 1)
        XCTAssertEqual(server.count("/v1/auth/device-key/refresh"), 1)

        // The session from the email code stays; the one the check returned is thrown away.
        XCTAssertEqual(state.token, "t-otp")
        XCTAssertEqual(state.userHash, "u1")
        XCTAssertEqual(state.deviceKeyId, sampleKeyId)
        XCTAssertEqual(state.deviceKeyNote, "")
        let expiry = try XCTUnwrap(state.deviceKeyExpiresAt)
        XCTAssertEqual(expiry.timeIntervalSinceNow, 2_592_000, accuracy: 5)
        XCTAssertEqual(server.seen.last?.path, "/v1/me")
        XCTAssertEqual(server.seen.last?.bearer, "t-otp")
    }

    func testSignInSucceedsWhenTheDayZeroRenewalIsRejected() async throws {
        // The server registered the key, then refuses both tries to renew with it.
        server.serve { request in
            switch request.path {
            case "/v1/auth/email-otp/verify": return reply(200, verifyOk)
            case "/v1/auth/device-key/challenge": return reply(200, challengeOk)
            case "/v1/auth/device-key/refresh": return refusal(401, "invalid_device_signature")
            case "/v1/me": return reply(200, meOk)
            default: return nil
            }
        }
        let profile = try await api.verifyEmailOtp(email: "a@b.example", code: "123456")
        XCTAssertEqual(profile.userHash, "u1")
        XCTAssertEqual(state.token, "t-otp")
        XCTAssertEqual(state.deviceKeyId, "")
        XCTAssertNil(state.deviceKeyExpiresAt)
        XCTAssertEqual(state.deviceKeyNote, "invalid_device_signature")
        XCTAssertEqual(server.count("/v1/auth/device-key/refresh"), 2)
        XCTAssertNil(signer.publicKeySpki)

        // The server would not register the key at all: signed in for 24 hours, with the reason kept.
        server.forget()
        state.clearSession()
        server.serve { request in
            switch request.path {
            case "/v1/auth/email-otp/verify":
                return reply(200, #"{"ok":true,"token":"t-otp","user_hash":"u1","device_key_error":"invalid_device_key"}"#)
            case "/v1/me": return reply(200, meOk)
            default: return nil
            }
        }
        _ = try await api.verifyEmailOtp(email: "a@b.example", code: "123456")
        XCTAssertEqual(state.token, "t-otp")
        XCTAssertEqual(state.deviceKeyId, "")
        XCTAssertNil(state.deviceKeyExpiresAt)
        XCTAssertEqual(state.deviceKeyNote, "invalid_device_key")
        XCTAssertNil(signer.publicKeySpki)
        XCTAssertEqual(server.count("/v1/auth/device-key/challenge"), 0)
    }

    // MARK: - Renewing

    func testAnExpiredSessionIsRenewedAndTheCallRetried() async throws {
        try signedInWithKey(token: "t-old")
        serveRenewal(stale: "t-old", fresh: "t-new")
        let me = try await api.getMe()
        XCTAssertEqual(me.userHash, "u1")
        XCTAssertEqual(state.token, "t-new")
        XCTAssertEqual(
            server.paths(),
            ["/v1/me", "/v1/auth/device-key/challenge", "/v1/auth/device-key/refresh", "/v1/me"]
        )
        XCTAssertEqual(server.seen.map { $0.bearer }, ["t-old", nil, nil, "t-new"])
        XCTAssertEqual(state.deviceKeyId, sampleKeyId)

        // A signature refused once is tried again with a fresh challenge, and the key stays.
        server.forget()
        state.token = "t-old"
        serveRenewal(stale: "t-old", fresh: "t-new", refresh: { attempt in
            attempt == 1 ? refusal(401, "invalid_device_signature") : reply(200, refreshOk("t-new"))
        })
        let again = try await api.getMe()
        XCTAssertEqual(again.userHash, "u1")
        XCTAssertEqual(state.token, "t-new")
        XCTAssertEqual(state.deviceKeyId, sampleKeyId)
        XCTAssertEqual(server.count("/v1/auth/device-key/challenge"), 2)
        XCTAssertNotNil(signer.publicKeySpki)
    }

    func testParallelUnauthorizedCallsRenewOnce() async throws {
        try signedInWithKey(token: "t-old")
        serveRenewal(stale: "t-old", fresh: "t-new")
        let client = try XCTUnwrap(api)
        let hashes = try await withThrowingTaskGroup(of: String.self) { group -> [String] in
            for _ in 0..<4 {
                group.addTask {
                    try await client.getMe().userHash
                }
            }
            var collected: [String] = []
            for try await hash in group {
                collected.append(hash)
            }
            return collected
        }
        XCTAssertEqual(hashes, ["u1", "u1", "u1", "u1"])
        XCTAssertEqual(server.count("/v1/auth/device-key/refresh"), 1)
        XCTAssertEqual(state.token, "t-new")
    }

    func testRenewalKeepsTheSessionWhenTheServerCannotBeReached() async throws {
        // The server fails while renewing.
        try signedInWithKey(token: "t-old")
        serveRenewal(stale: "t-old", fresh: "t-new", refresh: { _ in refusal(500, "internal_error") })
        let serverFault = await refusalOf { _ = try await self.api.getMe() }
        XCTAssertEqual(serverFault?.status, 503)
        XCTAssertEqual(serverFault?.message, renewalFailedText)
        XCTAssertEqual(state.token, "t-old")
        XCTAssertEqual(state.deviceKeyId, sampleKeyId)
        XCTAssertNotNil(state.deviceKeyExpiresAt)
        XCTAssertNotNil(signer.publicKeySpki)

        // No connection at all.
        server.forget()
        server.serve { request in
            request.path == "/v1/me" ? refusal(401, "invalid_or_expired_token") : noConnection()
        }
        let offline = await refusalOf { _ = try await self.api.getMe() }
        XCTAssertEqual(offline?.status, 503)
        XCTAssertEqual(offline?.message, renewalFailedText)
        XCTAssertEqual(state.token, "t-old")
        XCTAssertEqual(state.deviceKeyId, sampleKeyId)
        XCTAssertNotNil(signer.publicKeySpki)
        XCTAssertEqual(server.count("/v1/auth/device-key/challenge"), 1)

        // The challenge is refused twice (it timed out, or another request replaced it): still not the key's fault.
        server.forget()
        serveRenewal(stale: "t-old", fresh: "t-new", refresh: { _ in
            refusal(401, "invalid_or_expired_device_challenge")
        })
        let staleChallenge = await refusalOf { _ = try await self.api.getMe() }
        XCTAssertEqual(staleChallenge?.status, 503)
        XCTAssertEqual(state.token, "t-old")
        XCTAssertEqual(state.deviceKeyId, sampleKeyId)
        XCTAssertEqual(state.deviceKeyNote, "")
        XCTAssertNotNil(signer.publicKeySpki)
        XCTAssertEqual(server.count("/v1/auth/device-key/refresh"), 2)
    }

    func testARejectedDeviceKeyIsForgottenAndTheCallerSeesUnauthorized() async throws {
        // The server does not know the key: final at once.
        try signedInWithKey(token: "t-old")
        server.serve { request in
            switch request.path {
            case "/v1/me": return refusal(401, "invalid_or_expired_token")
            case "/v1/auth/device-key/challenge": return refusal(404, "unknown_device_key")
            default: return nil
            }
        }
        let unknown = await refusalOf { _ = try await self.api.getMe() }
        XCTAssertEqual(unknown?.status, 401)
        XCTAssertEqual(unknown?.message, "invalid_or_expired_token")
        XCTAssertEqual(state.deviceKeyId, "")
        XCTAssertNil(state.deviceKeyExpiresAt)
        XCTAssertEqual(state.deviceKeyNote, "unknown_device_key")
        XCTAssertNil(signer.publicKeySpki)
        XCTAssertEqual(server.count("/v1/auth/device-key/challenge"), 1)

        // The signature is refused twice: one more try with a fresh challenge, then final.
        server.forget()
        try signedInWithKey(token: "t-old")
        serveRenewal(stale: "t-old", fresh: "t-new", refresh: { _ in refusal(401, "invalid_device_signature") })
        let refused = await refusalOf { _ = try await self.api.getMe() }
        XCTAssertEqual(refused?.status, 401)
        XCTAssertEqual(state.deviceKeyId, "")
        XCTAssertEqual(state.deviceKeyNote, "invalid_device_signature")
        XCTAssertNil(signer.publicKeySpki)
        XCTAssertEqual(server.count("/v1/auth/device-key/challenge"), 2)
        XCTAssertEqual(server.count("/v1/auth/device-key/refresh"), 2)

        // With no key there is nothing to renew with: the 401 is passed on after a single request.
        server.forget()
        state.token = "t-old"
        server.serve { request in
            request.path == "/v1/me" ? refusal(401, "invalid_or_expired_token") : nil
        }
        let plain = await refusalOf { _ = try await self.api.getMe() }
        XCTAssertEqual(plain?.status, 401)
        XCTAssertEqual(server.seen.count, 1)
        XCTAssertEqual(state.token, "t-old")
    }

    // MARK: - Signing out

    func testSignOutTellsTheServerThenClearsEvenIfItFails() async throws {
        // The server accepts.
        try signedInWithKey(token: "t-old")
        server.serve { request in
            request.path == "/v1/auth/logout" ? reply(200, loggedOut) : nil
        }
        await api.signOut()
        XCTAssertEqual(server.seen.count, 1)
        let logout = try XCTUnwrap(server.seen.first)
        XCTAssertEqual(logout.path, "/v1/auth/logout")
        XCTAssertEqual(logout.method, "POST")
        XCTAssertEqual(logout.bearer, "t-old")
        XCTAssertNil(logout.body["key_id"])
        XCTAssertEqual(state.token, "")
        XCTAssertEqual(state.userHash, "")
        XCTAssertEqual(state.deviceKeyId, "")
        XCTAssertNil(state.deviceKeyExpiresAt)
        XCTAssertNil(signer.publicKeySpki)

        // The server fails: this device is signed out all the same.
        server.forget()
        try signedInWithKey(token: "t-old")
        server.serve { request in
            request.path == "/v1/auth/logout" ? refusal(500, "internal_error") : nil
        }
        await api.signOut()
        XCTAssertEqual(state.token, "")
        XCTAssertEqual(state.deviceKeyId, "")
        XCTAssertNil(signer.publicKeySpki)

        // The session had expired: it is renewed once so the server can drop this device from its list.
        server.forget()
        try signedInWithKey(token: "t-old")
        server.serve { request in
            switch request.path {
            case "/v1/auth/logout":
                return request.bearer == "t-old" ? refusal(401, "invalid_or_expired_token") : reply(200, loggedOut)
            case "/v1/auth/device-key/challenge": return reply(200, challengeOk)
            case "/v1/auth/device-key/refresh": return reply(200, refreshOk("t-new"))
            default: return nil
            }
        }
        await api.signOut()
        XCTAssertEqual(
            server.seen.filter { $0.path == "/v1/auth/logout" }.map { $0.bearer },
            ["t-old", "t-new"]
        )
        XCTAssertEqual(server.count("/v1/auth/device-key/refresh"), 1)
        XCTAssertEqual(state.token, "")
        XCTAssertEqual(state.deviceKeyId, "")

        // A renewal is on its way when the person signs out: Sign Out waits for it, tells the server
        // with the session that renewal produced, and the device ends signed out.
        server.forget()
        try signedInWithKey(token: "t-old")
        server.serve { request in
            switch request.path {
            case "/v1/me":
                return request.bearer == "t-old" ? refusal(401, "invalid_or_expired_token") : reply(200, meOk)
            case "/v1/auth/device-key/challenge": return reply(200, challengeOk)
            case "/v1/auth/device-key/refresh":
                Thread.sleep(forTimeInterval: 0.3)
                return reply(200, refreshOk("t-new"))
            case "/v1/auth/logout": return reply(200, loggedOut)
            default: return nil
            }
        }
        let client = try XCTUnwrap(api)
        let loading = Task {
            try? await client.getMe()
        }
        var waits = 0
        while server.count("/v1/auth/device-key/refresh") == 0 && waits < 500 {
            try await Task.sleep(nanoseconds: 10_000_000)
            waits += 1
        }
        XCTAssertEqual(server.count("/v1/auth/device-key/refresh"), 1)
        await client.signOut()
        _ = await loading.value
        XCTAssertEqual(
            server.seen.filter { $0.path == "/v1/auth/logout" }.map { $0.bearer },
            ["t-new"]
        )
        XCTAssertEqual(state.token, "")
        XCTAssertEqual(state.deviceKeyId, "")
        XCTAssertNil(signer.publicKeySpki)
    }

    func testSignOutEverywhereKeepsTheSessionWhenItFails() async throws {
        // The server could not be told: nothing is signed out, here or anywhere.
        try signedInWithKey(token: "t-old")
        server.serve { request in
            request.path == "/v1/auth/logout-all" ? refusal(500, "internal_error") : nil
        }
        let failed = await refusalOf { _ = try await self.api.signOutEverywhere(removePasskeys: true) }
        XCTAssertEqual(failed?.status, 500)
        XCTAssertEqual(server.seen.first?.body["remove_passkeys"] as? Bool, true)
        XCTAssertEqual(state.token, "t-old")
        XCTAssertEqual(state.deviceKeyId, sampleKeyId)
        XCTAssertNotNil(signer.publicKeySpki)

        // The server confirmed.
        server.forget()
        server.serve { request in
            request.path == "/v1/auth/logout-all"
                ? reply(200, #"{"ok":true,"passkeys":2,"passkeys_removed":0}"#)
                : nil
        }
        let result = try await api.signOutEverywhere(removePasskeys: false)
        XCTAssertEqual(result.left, 2)
        XCTAssertEqual(result.removed, 0)
        XCTAssertEqual(server.seen.count, 1)
        let call = try XCTUnwrap(server.seen.first)
        XCTAssertEqual(call.method, "POST")
        XCTAssertEqual(call.bearer, "t-old")
        XCTAssertEqual(call.body["remove_passkeys"] as? Bool, false)
        XCTAssertEqual(state.token, "")
        XCTAssertEqual(state.deviceKeyId, "")
        XCTAssertNil(state.deviceKeyExpiresAt)
        XCTAssertNil(signer.publicKeySpki)
    }

    // MARK: - What the root view watches

    func testTheApiReportsWhetherASessionIsSaved() async throws {
        // The root view watches this to choose between the sign-in form and the reconnect screen. The saved
        // token itself cannot be watched, so a view reading it directly would not notice it being cleared.
        XCTAssertFalse(api.hasSession)

        // SwiftUI is told through `objectWillChange`, which has to be sent on the main thread.
        let told = XCTestExpectation(description: "the root view is told when a session is saved and when it is cleared")
        told.expectedFulfillmentCount = 2
        let toldOnMain = Counter()
        let watching = api.objectWillChange.sink { _ in
            if Thread.isMainThread {
                _ = toldOnMain.next()
            }
            told.fulfill()
        }

        server.serve { request in
            switch request.path {
            case "/v1/auth/email-otp/verify": return reply(200, verifyOk)
            case "/v1/auth/device-key/challenge": return reply(200, challengeOk)
            case "/v1/auth/device-key/refresh": return reply(200, refreshOk("t-check"))
            case "/v1/me": return reply(200, meOk)
            case "/v1/auth/logout-all": return refusal(500, "internal_error")
            default: return nil
            }
        }
        _ = try await api.verifyEmailOtp(email: "a@b.example", code: "123456")
        XCTAssertTrue(api.hasSession)

        // "Sign out all" failed, so this device is still signed in.
        let failed = await refusalOf { _ = try await self.api.signOutEverywhere(removePasskeys: false) }
        XCTAssertEqual(failed?.status, 500)
        XCTAssertTrue(api.hasSession)

        // What the screens call when the server refuses the session for good.
        api.clearLocalSession()
        XCTAssertFalse(api.hasSession)

        await fulfillment(of: [told], timeout: 5)
        XCTAssertEqual(toldOnMain.total, 2)
        watching.cancel()

        // A device that was signed in when the app started, and then signs out.
        try signedInWithKey(token: "t-old")
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [StubProtocol.self]
        let restarted = FussCamAPI(store: state, signer: signer, configuration: configuration)
        XCTAssertTrue(restarted.hasSession)
        await restarted.signOut()
        XCTAssertFalse(restarted.hasSession)
        XCTAssertEqual(state.token, "")
        restarted.session.invalidateAndCancel()

        // Signing out sticks on screen even if the store should fail to forget the token: the root view
        // must not be left on the reconnect screen for a session the person has ended.
        state.token = "t-stuck"
        state.refuseToForget()
        let stubborn = FussCamAPI(store: state, signer: signer, configuration: configuration)
        XCTAssertTrue(stubborn.hasSession)
        stubborn.clearLocalSession()
        XCTAssertEqual(state.token, "t-stuck")
        XCTAssertFalse(stubborn.hasSession)
        stubborn.session.invalidateAndCancel()
    }
}
