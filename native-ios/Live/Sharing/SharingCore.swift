import DriveCore
import Foundation
import Security
import UniformTypeIdentifiers

extension DriveError {
    static let unshareable = DriveError(
        kind: .refused, code: "key_unavailable",
        text: "Files someone else sent in and some older files can't be shared from this iPhone yet. You can share them in the web app.")
}

/// What sharing and requests have in common.
extension LiveContext {
    /// The web origin links open.
    var webApp: String {
        let host = apiBase.host() ?? ""
        if ["localhost", "127.0.0.1"].contains(host) { return "http://\(host):5173" }
        return host.hasPrefix("api.") ? "https://app." + host.dropFirst(4) : "https://app.beebeeb.io"
    }

    /// A core call of the share service; a refusal says why.
    func shares<T: Sendable>(_ work: @escaping @Sendable (ShareServiceHandle) throws -> T) async throws -> T {
        do { return try await core { try work($0.shares()) } } catch let error as DriveError {
            let text: String? = switch error.code {
            case "key_unavailable": DriveError.unshareable.text
            case "too_many_links": "This folder has the most links it can have. Revoke one first."
            case "peer_key_changed": "This person's key changed. Nothing was shared."
            case "sharing_paused": "Sharing is paused on this account while we review it. Your files are unaffected."
            case "email_unverified": "Verify your email address to share or receive files."
            case "plan_required": "You need a plan for this."
            case "trial_sharing_unavailable": "Sharing starts with a plan. Your trial keeps your files private."
            case "trial_share_limit_reached": "A trial can hold 5 active share links. Revoke one, or choose a plan for more."
            case "account_lapsed", "trial_ended", "trial_cancelled_read_only": "Your trial or plan has ended. Choose a plan to share."
            case "billing_read_only", "billing_suspended": "An invoice is unpaid, so you can't share now. Update your payment method first."
            case "account_frozen": "Your account is frozen. Unfreeze it to share."
            case "folder_too_large": "This folder holds too much to share at once. Share a folder inside it instead."
            case "folder_needs_upgrade", "upgrade_required": "The owner must convert this folder first."
            case "folder_approval": "Approve this on the web."
            case "folder_keys_unavailable", "folder_key_unverified": "This folder's keys are unavailable."
            default: nil
            }
            guard let text else { throw error }
            throw DriveError(kind: error.kind, code: error.code, text: text)
        }
    }

    func openStore() throws -> StoreHandle {
        guard let store else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        return store
    }
}

extension FileKind {
    init(name: String, mime: String?) {
        self = switch previewKind(name: name, mime: mime) {
        case .image: .image
        case .raw: .raw
        case .svg: .svg
        case .video: .video
        case .audio: .audio
        case .pdf: .pdf
        case .word: .word
        case .excel: .excel
        case .powerpoint: .powerpoint
        case .markdown: .markdown
        case .code: .code
        case .text: .text
        case .html: .html
        case .zip: .zip
        case .archive: .archive
        case .other: .other
        }
    }
}

func unixDate(_ seconds: Int64?) -> Date? { seconds.map { Date(timeIntervalSince1970: TimeInterval($0)) } }

/// The shared folders whose keys this iPhone has seen (core's custody memory). The old app's keychain item and
/// marker file; one set for the device, never removed, not by sign-out either.
final class FolderCustody: FolderCustodyCallback, @unchecked Sendable {
    static let shared = FolderCustody()

    private struct Record: Codable {
        var v = 1
        var folders: [String] = []
        var upgrade: [String]?
    }

    private let lock = NSLock()

    /// `unreadable`: there is or was a set that cannot be read. That is not "never seen".
    func memory() -> (seen: [String], unreadable: Bool) {
        lock.withLock {
            guard let record = read() else { return ([], true) }
            return (record.folders, false)
        }
    }

    func recordCustodySeen(folderId: String) -> Bool {
        lock.withLock {
            guard var record = read(), let id = UUID(uuidString: folderId)?.uuidString.lowercased() else { return false }
            if !record.folders.contains(id) || record.upgrade?.contains(id) == true {
                record.folders = Set(record.folders + [id]).sorted()
                record.upgrade?.removeAll { $0 == id }
                guard write(record) else { return false }
            }
            do { try CustodyMarker.write() } catch { return false }
            return true
        }
    }

    private func query(_ service: String) -> [CFString: Any] {
        let key = Data("beebeeb.custody-seen.v1".utf8)
        return [kSecClass: kSecClassGenericPassword, kSecAttrService: service, kSecAttrAccount: key, kSecAttrGeneric: key]
    }

    private func read() -> Record? {
        for service in ["app:no-auth", "app"] {
            var search = query(service)
            search[kSecReturnData] = true
            var found: CFTypeRef?
            let status = SecItemCopyMatching(search as CFDictionary, &found)
            if status == errSecItemNotFound { continue }
            guard status == errSecSuccess, let data = found as? Data,
                  let record = try? JSONDecoder().decode(Record.self, from: data), record.v == 1 else { return nil }
            return record
        }
        return CustodyMarker.exists() ? nil : Record()
    }

    private func write(_ record: Record) -> Bool {
        guard let data = try? JSONEncoder().encode(record) else { return false }
        let item = query("app:no-auth")
        var status = SecItemUpdate(item as CFDictionary, [kSecValueData: data] as CFDictionary)
        if status == errSecItemNotFound {
            var new = item
            new[kSecValueData] = data
            new[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            status = SecItemAdd(new as CFDictionary, nil)
        }
        return status == errSecSuccess
    }
}
