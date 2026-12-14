import CryptoKit
import Foundation
import Security

/// 30-day sign-in without a long-lived token.
///
/// At sign-in the app creates a P-256 key that cannot leave this device and registers its public half with
/// the server. Sessions still last 24 hours; when one expires the app signs a one-time server challenge
/// with the key and receives a new session. Nothing that lasts longer than a day can be copied off the device.
enum DeviceKeyProtocol {
    static let alg = "ECDSA_P256"

    /// What the key signs to prove, at sign-in, that the device really holds it.
    static func enrollMessage(_ spkiB64u: String) -> String {
        "fuss-cam-device-key:\(spkiB64u)"
    }

    /// What the key signs to renew a session. The challenge comes from the server and works once.
    static func refreshMessage(keyId: String, challenge: String) -> String {
        "fuss-cam-device-refresh:\(keyId):\(challenge)"
    }

    /// Base64 in the URL-safe alphabet without padding, which is how the server reads keys and signatures.
    static func b64u(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    /// A public key as the server stores it: X.509 SubjectPublicKeyInfo, which is what CryptoKit's DER form is.
    static func spki(of publicKey: P256.Signing.PublicKey) -> String {
        b64u(publicKey.derRepresentation)
    }

    /// A signature as the server verifies it: the raw 64 bytes r||s, which is what CryptoKit's raw form is.
    static func encode(_ signature: P256.Signing.ECDSASignature) -> String {
        b64u(signature.rawRepresentation)
    }

    /// True when the server's answer means this device's key is finished: it is unknown, it has expired, or
    /// its signature was refused. The app then forgets the key and asks for a new sign-in. Every other
    /// failure (no network, a server error, a challenge that timed out) keeps the key for another try.
    static func isDefinitiveRejection(_ code: String) -> Bool {
        definitiveRejections.contains(code.trimmingCharacters(in: .whitespacesAndNewlines).lowercased())
    }

    private static let definitiveRejections: Set<String> = [
        "unknown_device_key", "device_key_expired", "invalid_device_signature",
    ]

    /// The line on the Account screen. `note` says why there is no 30-day key.
    static func signedInCaption(expiresAt: Date?, note: String, timeZone: TimeZone = .current) -> String {
        if let until = expiresAt {
            return "Stays signed in on this device until \(day(until, timeZone: timeZone))"
        }
        let reason = String(note.trimmingCharacters(in: .whitespacesAndNewlines).prefix(maxNoteChars))
        if reason.isEmpty {
            return "This device signs out after 24 hours"
        }
        return "This device signs out after 24 hours (\(reason))"
    }

    static func signedOutEverywhereMessage(passkeysLeft: Int, passkeysRemoved: Int) -> String {
        var text = "Signed out on all devices."
        if passkeysRemoved > 0 {
            text += " \(passkeyCount(passkeysRemoved)) removed."
        }
        if passkeysLeft > 0 {
            let verb = passkeysLeft == 1 ? "remains" : "remain"
            text += " \(passkeyCount(passkeysLeft)) \(verb) on this account."
        }
        return text
    }

    /// Which of the app's top-level screens to show.
    ///
    /// A saved session whose profile has not loaded yet means "the server has not answered", not "signed out".
    /// Showing the sign-in form there would look like the daily sign-out this whole feature removes, because
    /// the daily renewal usually happens on exactly that first call.
    static func rootScreen(hasProfile: Bool, hasStoredSession: Bool, offlineLanMode: Bool) -> RootScreen {
        if hasProfile { return .main }
        if offlineLanMode { return .lan }
        if hasStoredSession { return .restoring }
        return .signIn
    }

    private static func passkeyCount(_ count: Int) -> String {
        count == 1 ? "1 passkey" : "\(count) passkeys"
    }

    private static func day(_ date: Date, timeZone: TimeZone) -> String {
        let formatter = DateFormatter()
        formatter.calendar = Calendar(identifier: .gregorian)
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = timeZone
        formatter.dateFormat = "d MMM yyyy"
        return formatter.string(from: date)
    }

    private static let maxNoteChars = 48
}

enum RootScreen {
    case signIn, restoring, lan, main
}

/// The key that proves "this is the same device". Faked in unit tests; on a device it is `KeychainDeviceSigner`.
protocol DeviceSigner {
    /// Makes a new key, replacing any earlier one, and returns its public half as base64url SPKI.
    func create() throws -> String

    /// Signs `message` and returns base64url of the raw r||s signature. Throws when there is no usable key.
    func sign(_ message: String) throws -> String

    func delete()
}

enum DeviceKeyError: Error {
    /// There is no key on this device to sign with.
    case noKey
    /// The Keychain did not keep the key that was just made.
    case notStored
    /// What the Keychain holds is not a key this app wrote.
    case unreadable
    /// The Secure Enclave would not make a key.
    case keyStoreUnavailable
}

/// What `FussCamAPI` needs from storage. `KeychainStore` is the real one; unit tests use one held in memory.
protocol SessionState: AnyObject {
    var token: String { get set }
    var userHash: String { get set }
    var emailHint: String { get set }
    var serverUrl: String { get }
    var deviceFingerprint: String { get }

    /// The id the server gave this device's key at sign-in; empty when there is none.
    var deviceKeyId: String { get set }

    /// When the key stops renewing sessions; nil when there is none.
    var deviceKeyExpiresAt: Date? { get set }

    /// Why this device has no 30-day key, as a short code for the Account screen; empty when it has one.
    var deviceKeyNote: String { get set }

    /// Forgets the session and the device-key values.
    func clearSession()
}

/// This device's signing key. On an iPhone or iPad it is made inside the Secure Enclave, which signs with it
/// but never gives it out; what the Keychain keeps is a wrapped form only this device's Secure Enclave can
/// use. Where there is no Secure Enclave (a simulator) it is an ordinary key in the Keychain.
final class KeychainDeviceSigner: DeviceSigner {
    private let store: KeychainStore

    init(store: KeychainStore = .shared) {
        self.store = store
    }

    func create() throws -> String {
        delete()
        let key = try HeldKey.make()
        let stored = key.stored
        store.deviceKeyData = stored
        guard store.deviceKeyData == stored else {
            // The Keychain did not keep it. A key registered now would be lost at once, so there is none.
            delete()
            throw DeviceKeyError.notStored
        }
        return DeviceKeyProtocol.spki(of: key.publicKey)
    }

    func sign(_ message: String) throws -> String {
        guard let stored = store.deviceKeyData else {
            throw DeviceKeyError.noKey
        }
        let key = try HeldKey(stored: stored)
        let signature = try key.signature(for: Data(message.utf8))
        return DeviceKeyProtocol.encode(signature)
    }

    func delete() {
        store.deviceKeyData = nil
    }
}

/// The two kinds of key, and the one-byte mark that says which kind the Keychain is holding.
private enum HeldKey {
    case enclave(SecureEnclave.P256.Signing.PrivateKey)
    case software(P256.Signing.PrivateKey)

    private static let enclaveMark: UInt8 = 1
    private static let softwareMark: UInt8 = 2

    static func make() throws -> HeldKey {
        guard SecureEnclave.isAvailable else {
            return .software(P256.Signing.PrivateKey())
        }
        // Usable while the device is unlocked, on this device only: the same rule the session token has.
        var failure: Unmanaged<CFError>?
        guard let access = SecAccessControlCreateWithFlags(
            kCFAllocatorDefault,
            kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            .privateKeyUsage,
            &failure
        ) else {
            failure?.release()
            throw DeviceKeyError.keyStoreUnavailable
        }
        let key = try SecureEnclave.P256.Signing.PrivateKey(accessControl: access)
        return .enclave(key)
    }

    init(stored: Data) throws {
        guard let mark = stored.first else {
            throw DeviceKeyError.unreadable
        }
        let body = Data(stored.dropFirst())
        if mark == HeldKey.enclaveMark {
            let key = try SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: body)
            self = .enclave(key)
        } else if mark == HeldKey.softwareMark {
            let key = try P256.Signing.PrivateKey(rawRepresentation: body)
            self = .software(key)
        } else {
            throw DeviceKeyError.unreadable
        }
    }

    var stored: Data {
        switch self {
        case .enclave(let key):
            return Data([HeldKey.enclaveMark]) + key.dataRepresentation
        case .software(let key):
            return Data([HeldKey.softwareMark]) + key.rawRepresentation
        }
    }

    var publicKey: P256.Signing.PublicKey {
        switch self {
        case .enclave(let key):
            return key.publicKey
        case .software(let key):
            return key.publicKey
        }
    }

    /// ECDSA over SHA-256 of `data`, whichever kind of key this is.
    func signature(for data: Data) throws -> P256.Signing.ECDSASignature {
        switch self {
        case .enclave(let key):
            return try key.signature(for: data)
        case .software(let key):
            return try key.signature(for: data)
        }
    }
}
