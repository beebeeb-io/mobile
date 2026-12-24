import Foundation
import Security

/// The items the React Native app wrote with expo-secure-store, under the same names, so it can be put back.
enum AppKeychain {
    /// The item's name, not a value.
    static var token: String { "beebeeb_session_token" }
    static let owner = "io.beebeeb.master-key-owner"
    static let check = "io.beebeeb.master-key-check"
    static let fallback = "io.beebeeb.master-key.fallback"
    static let phrase = "beebeeb_phrase_verified"
    /// Who is signed in, for a start without a connection.
    static let account = "beebeeb_account"
    /// The words of a sign-up that are not confirmed yet, by e-mail (`LiveSession.keepSignUp`).
    static let signUp = "beebeeb_signup_words"
    /// The old app's settings were taken over on this iPhone, or on the one its backup came from.
    static let takenOver = "beebeeb_native_taken_over"
    private static var all = [token, owner, check, fallback, phrase, account,
                              "beebeeb_device_confirmation_secret", "beebeeb_mobile_ios_backup_client_session_id"]

    private static func query(_ key: String, _ service: String) -> [CFString: Any] {
        [kSecClass: kSecClassGenericPassword, kSecAttrService: service,
         kSecAttrAccount: Data(key.utf8), kSecAttrGeneric: Data(key.utf8)]
    }

    /// nil = not there. Throws when the keychain could not be asked.
    static func read(_ key: String) throws -> String? {
        for service in ["app:no-auth", "app"] {
            var q = query(key, service)
            q[kSecReturnData] = true
            q[kSecMatchLimit] = kSecMatchLimitOne
            var out: CFTypeRef?
            let status = SecItemCopyMatching(q as CFDictionary, &out)
            if status == errSecSuccess, let data = out as? Data { return String(data: data, encoding: .utf8) }
            guard status == errSecItemNotFound else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
        }
        return nil
    }

    static func write(_ key: String, _ value: String, thisDeviceOnly: Bool = false) throws {
        let q = query(key, "app:no-auth")
        var status = SecItemUpdate(q as CFDictionary, [kSecValueData: Data(value.utf8)] as CFDictionary)
        if status == errSecItemNotFound {
            var new = q
            new[kSecValueData] = Data(value.utf8)
            new[kSecAttrAccessible] = thisDeviceOnly ? kSecAttrAccessibleWhenUnlockedThisDeviceOnly : kSecAttrAccessibleWhenUnlocked
            status = SecItemAdd(new as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
    }

    @discardableResult
    static func delete(_ key: String) -> Bool {
        ["app:no-auth", "app:auth", "app"].allSatisfy {
            let status = SecItemDelete(query(key, $0) as CFDictionary)
            return status == errSecSuccess || status == errSecItemNotFound
        }
    }

    /// False when something stayed.
    static func clear() -> Bool { all.map { delete($0) }.allSatisfy { $0 } }
}
