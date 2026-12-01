import Foundation
import Security

final class KeychainStore {
    static let shared = KeychainStore()
    static let defaultServer = "https://fuss-cam.us"

    private let service = "us.fusscam.app"
    private let defaults = UserDefaults.standard

    var token: String {
        get { readKeychain(account: "token") ?? "" }
        set { writeKeychain(account: "token", value: newValue) }
    }

    var userHash: String {
        get { readKeychain(account: "user_hash") ?? "" }
        set { writeKeychain(account: "user_hash", value: newValue) }
    }

    var emailHint: String {
        get { defaults.string(forKey: "fc_email_hint") ?? "" }
        set { defaults.set(newValue, forKey: "fc_email_hint") }
    }

    var serverUrl: String {
        get { defaults.string(forKey: "fc_server_url") ?? Self.defaultServer }
        set { defaults.set(newValue.trimmingCharacters(in: .whitespacesAndNewlines).trimmingCharacters(in: CharacterSet(charactersIn: "/")), forKey: "fc_server_url") }
    }

    var aspectMode: AspectMode {
        get { AspectMode(rawValue: defaults.string(forKey: "fc_aspect_mode") ?? "") ?? .fit }
        set { defaults.set(newValue.rawValue, forKey: "fc_aspect_mode") }
    }

    var wallLayout: WallLayout {
        get { WallLayout(rawValue: defaults.string(forKey: "fc_wall_layout") ?? "") ?? .quad }
        set { defaults.set(newValue.rawValue, forKey: "fc_wall_layout") }
    }

    func clearSession() {
        deleteKeychain(account: "token")
        deleteKeychain(account: "user_hash")
        defaults.removeObject(forKey: "fc_email_hint")
    }

    func loadLanProfiles() -> [LanRtspProfile] {
        guard let data = defaults.data(forKey: "fc_lan_profiles"),
              let list = try? JSONDecoder().decode([LanRtspProfile].self, from: data) else {
            return []
        }
        return list
    }

    func saveLanProfiles(_ list: [LanRtspProfile]) {
        if let data = try? JSONEncoder().encode(list) {
            defaults.set(data, forKey: "fc_lan_profiles")
        }
    }

    private func readKeychain(account: String) -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var out: AnyObject?
        guard SecItemCopyMatching(query as CFDictionary, &out) == errSecSuccess,
              let data = out as? Data else {
            return nil
        }
        return String(data: data, encoding: .utf8)
    }

    private func writeKeychain(account: String, value: String) {
        deleteKeychain(account: account)
        guard !value.isEmpty, let data = value.data(using: .utf8) else { return }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        SecItemAdd(query as CFDictionary, nil)
    }

    private func deleteKeychain(account: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
    }
}
