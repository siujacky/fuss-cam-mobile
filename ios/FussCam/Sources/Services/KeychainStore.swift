import Foundation
import Security

final class KeychainStore: SessionState {
    static let shared = KeychainStore()
    static let defaultServer = "https://fuss-cam.us"

    private let service = "us.fusscam.app"
    private let defaults = UserDefaults.standard
    private let fpLock = NSLock()
    private let legacyLanProfilesKey = "fc_lan_profiles"
    private let keychainLanProfilesAccount = "lan_profiles_json"
    private let keychainDeviceFpAccount = "device_fp"
    private let keychainDeviceKeyIdAccount = "device_key_id"
    private let keychainDeviceKeyExpiryAccount = "device_key_expires_at"
    private let keychainDeviceKeyNoteAccount = "device_key_note"
    private let keychainDeviceKeyDataAccount = "device_key_data"

    var token: String {
        get { readKeychainString(account: "token") ?? "" }
        set {
            if newValue.isEmpty {
                deleteKeychain(account: "token")
            } else {
                _ = writeKeychainString(account: "token", value: newValue)
            }
        }
    }

    var userHash: String {
        get { readKeychainString(account: "user_hash") ?? "" }
        set {
            if newValue.isEmpty {
                deleteKeychain(account: "user_hash")
            } else {
                _ = writeKeychainString(account: "user_hash", value: newValue)
            }
        }
    }

    var emailHint: String {
        get { defaults.string(forKey: "fc_email_hint") ?? "" }
        set { defaults.set(newValue, forKey: "fc_email_hint") }
    }

    /// The id the server gave this device's key at sign-in; empty when there is none.
    var deviceKeyId: String {
        get { readKeychainString(account: keychainDeviceKeyIdAccount) ?? "" }
        set {
            if newValue.isEmpty {
                deleteKeychain(account: keychainDeviceKeyIdAccount)
            } else {
                _ = writeKeychainString(account: keychainDeviceKeyIdAccount, value: newValue)
            }
        }
    }

    /// When the key stops renewing sessions; nil when there is none. Kept as seconds since 1970.
    var deviceKeyExpiresAt: Date? {
        get {
            guard let text = readKeychainString(account: keychainDeviceKeyExpiryAccount),
                  let seconds = Double(text), seconds > 0 else {
                return nil
            }
            return Date(timeIntervalSince1970: seconds)
        }
        set {
            if let date = newValue {
                _ = writeKeychainString(
                    account: keychainDeviceKeyExpiryAccount,
                    value: String(date.timeIntervalSince1970)
                )
            } else {
                deleteKeychain(account: keychainDeviceKeyExpiryAccount)
            }
        }
    }

    /// Why this device has no 30-day key, as a short code for the Account screen; empty when it has one.
    var deviceKeyNote: String {
        get { readKeychainString(account: keychainDeviceKeyNoteAccount) ?? "" }
        set {
            if newValue.isEmpty {
                deleteKeychain(account: keychainDeviceKeyNoteAccount)
            } else {
                _ = writeKeychainString(account: keychainDeviceKeyNoteAccount, value: newValue)
            }
        }
    }

    /// This device's signing key, in the form `KeychainDeviceSigner` stores it; nil when there is none.
    /// For a Secure Enclave key this is a wrapped form that only this device's Secure Enclave can use.
    var deviceKeyData: Data? {
        get { readKeychainData(account: keychainDeviceKeyDataAccount) }
        set {
            if let data = newValue, !data.isEmpty {
                _ = writeKeychainData(account: keychainDeviceKeyDataAccount, data: data)
            } else {
                deleteKeychain(account: keychainDeviceKeyDataAccount)
            }
        }
    }

    var serverUrl: String {
        get {
            let raw = (defaults.string(forKey: "fc_server_url") ?? Self.defaultServer)
                .trimmingCharacters(in: .whitespacesAndNewlines)
                .trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            return WallStateLogic.isValidServerUrl(raw) ? raw : Self.defaultServer
        }
        set {
            let cleaned = newValue
                .trimmingCharacters(in: .whitespacesAndNewlines)
                .trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            guard WallStateLogic.isValidServerUrl(cleaned) else { return }
            defaults.set(cleaned, forKey: "fc_server_url")
        }
    }

    var aspectMode: AspectMode {
        get { AspectMode(rawValue: defaults.string(forKey: "fc_aspect_mode") ?? "") ?? .fit }
        set { defaults.set(newValue.rawValue, forKey: "fc_aspect_mode") }
    }

    var wallLayout: WallLayout {
        get { WallLayout(rawValue: defaults.string(forKey: "fc_wall_layout") ?? "") ?? .quad }
        set { defaults.set(newValue.rawValue, forKey: "fc_wall_layout") }
    }

    /// Persistent non-PII 32-hex device fingerprint for v1.1.0 Email OTP risk scoring.
    var deviceFingerprint: String {
        fpLock.lock()
        defer { fpLock.unlock() }
        if let existing = readKeychainString(account: keychainDeviceFpAccount),
           existing.count == 32,
           existing.allSatisfy({ ($0 >= "0" && $0 <= "9") || ($0 >= "a" && $0 <= "f") }) {
            return existing
        }
        var bytes = [UInt8](repeating: 0, count: 16)
        let rc = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        if rc != errSecSuccess {
            var rng = SystemRandomNumberGenerator()
            for i in 0..<bytes.count {
                bytes[i] = UInt8.random(in: 0...255, using: &rng)
            }
        }
        let fp = bytes.map { String(format: "%02x", $0) }.joined()
        _ = writeKeychainString(account: keychainDeviceFpAccount, value: fp)
        return fp
    }

    /// Forgets the session, and with it this device's key and what is known about it.
    func clearSession() {
        deleteKeychain(account: "token")
        deleteKeychain(account: "user_hash")
        defaults.removeObject(forKey: "fc_email_hint")
        deleteKeychain(account: keychainDeviceKeyIdAccount)
        deleteKeychain(account: keychainDeviceKeyExpiryAccount)
        deleteKeychain(account: keychainDeviceKeyNoteAccount)
        deleteKeychain(account: keychainDeviceKeyDataAccount)
    }

    func loadLanProfiles() -> [LanRtspProfile] {
        var loaded: [LanRtspProfile] = []
        if let data = readKeychainData(account: keychainLanProfilesAccount),
           let list = try? JSONDecoder().decode([LanRtspProfile].self, from: data) {
            loaded = list
            // Remove any leftover legacy plaintext entry in UserDefaults.
            if defaults.object(forKey: legacyLanProfilesKey) != nil {
                defaults.removeObject(forKey: legacyLanProfilesKey)
            }
        } else if let legacyData = defaults.data(forKey: legacyLanProfilesKey),
                  let legacyList = try? JSONDecoder().decode([LanRtspProfile].self, from: legacyData) {
            loaded = legacyList
            if writeKeychainData(account: keychainLanProfilesAccount, data: legacyData) {
                defaults.removeObject(forKey: legacyLanProfilesKey)
            }
        }
        return loaded.compactMap { p in
            let sub = p.subUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            let main = p.mainUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            guard WallStateLogic.isValidRtspUrl(sub) else { return nil }
            let safeMain = WallStateLogic.isValidRtspUrl(main, allowEmpty: true) ? main : ""
            return LanRtspProfile(
                id: p.id,
                name: p.name.trimmingCharacters(in: .whitespacesAndNewlines),
                subUrl: sub,
                mainUrl: safeMain,
                transport: p.transport,
                enabledOnWall: p.enabledOnWall
            )
        }
    }

    func saveLanProfiles(_ list: [LanRtspProfile]) {
        let sanitized = list.compactMap { p -> LanRtspProfile? in
            let sub = p.subUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            let main = p.mainUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            guard WallStateLogic.isValidRtspUrl(sub),
                  WallStateLogic.isValidRtspUrl(main, allowEmpty: true) else {
                return nil
            }
            return LanRtspProfile(
                id: p.id,
                name: p.name.trimmingCharacters(in: .whitespacesAndNewlines),
                subUrl: sub,
                mainUrl: main,
                transport: p.transport,
                enabledOnWall: p.enabledOnWall
            )
        }
        if let data = try? JSONEncoder().encode(sanitized) {
            _ = writeKeychainData(account: keychainLanProfilesAccount, data: data)
        }
        defaults.removeObject(forKey: legacyLanProfilesKey)
    }

    private func readKeychainData(account: String) -> Data? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var out: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &out)
        guard status == errSecSuccess, let data = out as? Data else {
            return nil
        }
        return data
    }

    private func readKeychainString(account: String) -> String? {
        guard let data = readKeychainData(account: account) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    @discardableResult
    private func writeKeychainString(account: String, value: String) -> Bool {
        guard let data = value.data(using: .utf8) else { return false }
        return writeKeychainData(account: account, data: data)
    }

    /// Atomic Keychain update with errSecItemNotFound fallback to SecItemAdd.
    @discardableResult
    private func writeKeychainData(account: String, data: Data) -> Bool {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        let attributes: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
        ]
        let updateStatus = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if updateStatus == errSecSuccess {
            return true
        }
        if updateStatus == errSecItemNotFound {
            var addQuery = query
            addQuery[kSecValueData as String] = data
            addQuery[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
            return addStatus == errSecSuccess
        }
        return false
    }

    private func deleteKeychain(account: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        _ = SecItemDelete(query as CFDictionary)
    }
}
