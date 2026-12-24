import CryptoKit
import DriveCore
import Foundation
import Security

/// Once, at the first start after the update: what the old app kept in its keychain store, its key-value store and the share
/// inbox is copied into `LiveDefaults`. Of the old app's only readable copies go before sign-out. No value is ever logged.
/// Untouched because today's code reads them where they are: UserDefaults, the backup and Files databases, the offline blobs.
@MainActor final class LiveTakeover: TakeoverService {
    private let c: LiveContext

    init(_ c: LiveContext) {
        self.c = c
        c.onSignOut("lists and caches of the previous version") { try LiveTakeover.signOut() }
    }

    /// The final mark is written with everything else at once, so a start that was cut off begins again.
    func run() async throws -> [String] {
        if let done = try takeOver() {
            // Reads both copies of every shared file in full, seconds for a long video: never on the main thread.
            await Task.detached(priority: .userInitiated) { Self.clean(done.copied, waiting: done.waiting) }.value
        }
        // Told once, and only when there is a screen to tell it on.
        guard c.userID != nil else { return [] }
        let unread = LiveDefaults.shared.unread
        if !unread.isEmpty { LiveDefaults.shared.unread = [] }
        return unread
    }

    /// Everything is saved: the shares that are here twice now, and the files that still wait to be sent.
    private func takeOver() throws -> (copied: [(from: URL, note: URL, to: URL)], waiting: [String])? {
        let marked = ((try? AppKeychain.read(AppKeychain.takenOver)) ?? nil) != nil
        guard !LiveDefaults.shared.takenOver else {
            // Only once the values are really on disk.
            if !marked, LiveDefaults.shared.update({ _ in }) { try? AppKeychain.write(AppKeychain.takenOver, "1") }
            return nil
        }
        var old = try OldApp()
        let user = c.userID ?? BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.sessionUserIdKey)

        struct Offline: Decodable { let fileId, fileName: String; let savedAt, nameEncrypted: String?; let sizeBytes: Int64?; let chunkCount, chunkSize: Int? }
        struct Pin: Decodable { let id: String }
        struct Resume: Decodable { let fileId, sourceUri, name: String; let parentId, mimeType: String?; let plaintextSizeBytes: Int64; let selfMinted: Bool? }
        struct Setup: Decodable { let completed: Bool; let remaining: [String]; let finishCardDismissed: Bool }
        struct Speed: Decodable { let profile: String }

        let offline = old.read([Offline].self, old.keys["beebeeb_offline_files"], "offline files") ?? []
        let offlineFolders = old.read([String].self, old.keys["beebeeb_offline_folders"], "offline folders") ?? []
        let pins = old.read([Pin].self, old.keys["beebeeb_pinned_folders"], "pinned folders") ?? []
        let locked = old.read([String].self, old.keys["beebeeb.locked_files"], "locked files") ?? []
        let notices = old.read([String: Bool].self, old.keys["beebeeb_backup_notification_settings"], "notification settings")
        let speed = old.read(Speed.self, old.value("beebeeb:performance-storage-settings:v1"), "photo loading setting")

        var waiting: [LiveDefaults.WaitingUpload] = []
        for (key, raw) in old.keys where key.hasPrefix("beebeeb_upload_resume_file_") {
            guard let r = old.read(Resume.self, raw, "waiting uploads") else { continue }
            waiting.append(.init(fileID: r.fileId, name: r.name, parent: r.parentId, mimeType: r.mimeType, size: r.plaintextSizeBytes,
                                 path: Self.path(r.sourceUri), selfMinted: r.selfMinted))
        }
        waiting += old.sharedFiles()
        // The path names the row in the upload list.
        var paths: Set<String> = []
        waiting = waiting.filter { paths.insert($0.path).inserted }
        // Taken over before, and back from a backup or installed again: only what can still be sent.
        if marked { waiting = waiting.filter { FileManager.default.fileExists(atPath: $0.path) } }

        var accounts: [String: LiveDefaults.Account] = [:]
        let backup: [(String, WritableKeyPath<LiveDefaults.Account, Bool?>)] = [
            ("beebeeb_camera_backup", \.backupPhotos), ("beebeeb_contacts_backup", \.backupContacts),
            ("beebeeb_calendar_backup", \.backupCalendar), ("beebeeb_camera_include_videos", \.backupVideos),
            ("beebeeb_camera_wifi_only", \.backupWifiOnly),
        ]
        for (base, field) in backup {
            for (key, raw) in old.keys where key.hasPrefix(base + "__") {
                accounts[String(key.dropFirst(base.count + 2)), default: .init()][keyPath: field] = raw == "true"
            }
            // From before these were per account: the recorded owner's, else this session's.
            if let user, accounts[user]?[keyPath: field] == nil, old.keys["beebeeb_backup_pref_owner"] ?? user == user, let raw = old.keys[base] {
                accounts[user, default: .init()][keyPath: field] = raw == "true"
            }
        }
        // The old app backed up over mobile data until told otherwise, and stored only what was touched.
        for (id, account) in accounts where (account.backupPhotos ?? account.backupContacts ?? account.backupCalendar) != nil && account.backupWifiOnly == nil { accounts[id]?.backupWifiOnly = false }
        let firstRun = "beebeeb.first_run_setup.v1."
        for (key, raw) in old.keys where key.hasPrefix(firstRun) {
            guard let setup = old.read(Setup.self, raw, "setup progress") else { continue }
            let id = String(key.dropFirst(firstRun.count))
            accounts[id, default: .init()].firstRunDone = setup.completed
            accounts[id, default: .init()].firstRunRemaining = setup.remaining
            accounts[id, default: .init()].firstRunCardDismissed = setup.finishCardDismissed
        }
        // The old app's key for "Files off" is two FNV-1a passes over the account id.
        if let user {
            let digest = [UInt32(0x811c_9dc5), 0x050c_5d1f].map { basis in
                String(format: "%08x", "beebeeb-files-mount:\(user)".utf8.reduce(basis) { ($0 ^ UInt32($1)) &* 0x0100_0193 })
            }.joined()
            // Builds before that key left only this: Files was on once and is off now.
            if old.keys["beebeeb.files-mount-off.v1.\(digest)"] == "1"
                || (old.keys["beebeeb.files-mount-default.legacy-checked.v1"] != "1" && FilesLocation.everMounted && !FilesLocation.isOn) {
                accounts[user, default: .init()].filesOff = true
            }
        }

        let registered = old.value("beebeeb_registered_device_id")
        let keepUnlocked = old.value("bb_keep_vault_unlocked").map { $0 == "true" }
        let previewApply = user.flatMap { old.value("beebeeb.preview-apply.v1.\($0)") }
        let keys = old.keys, unread = old.failed.sorted()

        let saved = LiveDefaults.shared.update { d in
            d.welcomeSeen = d.welcomeSeen || keys["beebeeb_welcome_seen"] == "1"
            d.syncDeviceID = keys["bb_sync_device_id"] ?? keys["beebeeb_device_id"] ?? d.syncDeviceID
            d.pushDeviceID = keys["beebeeb_push_device_id"] ?? d.pushDeviceID
            d.registeredDeviceID = registered ?? d.registeredDeviceID
            d.backupClientSessionID = keys["beebeeb_mobile_ios_backup_client_session_id"] ?? d.backupClientSessionID
            d.wordsPending = keys["beebeeb_phrase_verified"] == "pending"
            d.lockedFiles.formUnion(locked)
            d.waitingUploads = waiting
            d.unread = unread
            // Without an account there is nothing of an account's to take yet: look again at the next start.
            d.takenOver = user != nil
            for (id, account) in accounts where account.filesOff == true { d.accounts[id, default: .init()].filesOff = true }
            // Taken over before, and back from a backup or installed again: newer choices were made since, so the old
            // ones stay out.
            if marked { return }
            d.theme = keys["beebeeb_theme_pref"] ?? d.theme
            d.viewMode = keys["beebeeb_view_mode"] ?? d.viewMode
            d.lockOn = keys["beebeeb_biometric_lock"].map { $0 != "false" } ?? d.lockOn
            d.lockDelay = keys["beebeeb_biometric_delay"].flatMap { Int($0) }.map { $0 / 1000 } ?? d.lockDelay
            d.notificationsOff = keys["beebeeb_notifications_opt_out"] == "true"
            d.backupNotices = notices ?? d.backupNotices
            d.photoLoading = speed?.profile ?? d.photoLoading
            d.previewCacheLimit = keys["beebeeb.preview-cache-limit.v1"].flatMap { Int64($0) } ?? d.previewCacheLimit
            d.accounts.merge(accounts) { _, imported in imported }
            d.pins = pins.map(\.id)
            d.offlineFiles = Dictionary(offline.map {
                ($0.fileId, .init(name: $0.fileName, savedAt: $0.savedAt, size: $0.sizeBytes, chunkCount: $0.chunkCount,
                                  chunkSize: $0.chunkSize, nameEncrypted: $0.nameEncrypted))
            }) { $1 }
            d.offlineFolders = Set(offlineFolders)
            d.syncSeq = keys["bb_sync_last_seq"].flatMap { Int($0) }
            d.pendingOps = keys["bb_sync_pending_ops"]
            d.keepUnlocked = keepUnlocked
            d.backupFolders = keys["beebeeb_backup_folders"]
            d.reconcileHash = keys["beebeeb_reconcile_index_hash"]
            d.previewApply = previewApply
        }
        guard saved, user != nil else { return nil }
        try? AppKeychain.write(AppKeychain.takenOver, "1")
        return (old.copied, waiting.map(\.path))
    }

    /// What is readable twice now: the share inbox's originals with a good copy, and the old app's caches of opened files.
    private nonisolated static func clean(_ copied: [(from: URL, note: URL, to: URL)], waiting: [String]) {
        let files = FileManager.default
        for share in copied where files.contentsEqual(atPath: share.from.path, andPath: share.to.path) {
            if (try? files.removeItem(at: share.from)) != nil { try? files.removeItem(at: share.note) }
        }
        for cache in ["preview", "beebeeb-photo-cache"].map({ URL.cachesDirectory.appending(path: $0) })
        where !waiting.contains(where: { $0.hasPrefix(cache.path + "/") }) {
            try? files.removeItem(at: cache)
        }
    }

    /// A file the old app named by absolute path: the app's container has another path after an update.
    private static func path(_ uri: String) -> String {
        let path = URL(string: uri)?.path ?? uri
        guard let container = path.range(of: "^.*/Data/Application/[^/]+", options: .regularExpression) else { return path }
        return NSHomeDirectory() + path[container.upperBound...]
    }

    /// The old app's readable copies, and its lists that hold names. Locks stay, as they did in the old app.
    private static func signOut() throws {
        LiveDefaults.shared.clearAccount()
        var failed = false

        let lists = ["beebeeb_offline_files", "beebeeb_offline_folders", "beebeeb_pinned_folders", "beebeeb_backup_folders",
                     "beebeeb_reconcile_index_hash", "beebeeb_phrase_verified", "bb_sync_last_seq", "bb_sync_pending_ops"]
        if let old = try? OldApp() {
            failed = !old.failed.isEmpty
            for key in old.keys.keys where lists.contains(key) || key.hasPrefix("beebeeb_upload_resume_") {
                for service in OldApp.services {
                    let status = SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service,
                                                kSecAttrAccount: Data(key.utf8)] as [CFString: Any] as CFDictionary)
                    if status != errSecSuccess && status != errSecItemNotFound { failed = true }
                }
            }
        } else {
            failed = true
        }

        let files = FileManager.default
        let cached = #"^(shared-publish-|shared-adopted-|shared_|thumb_|upload-|new-|beebeeb-(photos|scan|data-export|proof)-|device_manifest_|(preview|beebeeb-previews-v1|beebeeb-photo-cache|zip-extract|beebeeb-export|beebeeb-vault-mirror|beebeeb-transfer|DocumentPicker|ImagePicker)$|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}_)|\.beebeeb\.enc$"#
        var doomed = ((try? files.contentsOfDirectory(at: .cachesDirectory, includingPropertiesForKeys: nil)) ?? [])
            .filter { $0.lastPathComponent.range(of: cached, options: .regularExpression) != nil }
        doomed += ["beebeeb-name-cache-v1.json", "beebeeb-file-index-cache-v1.json", "beebeeb-file-index-cache-v2", "local-id-map.json",
                   "offline", "PendingShareUploads"].map { URL.documentsDirectory.appending(path: $0) }
        doomed += [OldApp.keyValueFolder, .temporaryDirectory.appending(path: "beebeeb-backup-log.txt")]
        if let group = OldApp.group { doomed += ["IncomingShares", "share-parent-map.json"].map { group.appending(path: $0) } }
        for url in doomed where files.fileExists(atPath: url.path) {
            do { try files.removeItem(at: url) } catch { failed = true }
        }

        if failed { throw DriveError(kind: .other, text: "Some data of the previous version could not be removed.") }
    }
}

/// The old app's stores, only read. `failed` collects the names of what could not be read.
private struct OldApp {
    /// expo-secure-store without Face ID, older name first so that the newer one wins. The account is the key's UTF-8 bytes.
    static let services = ["app", "app:no-auth"]
    static var group: URL? { FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: "group.io.beebeeb.shared") }
    /// AsyncStorage: a manifest, and a file named by the key's MD5 for each large value.
    static var keyValueFolder: URL {
        URL.applicationSupportDirectory.appending(path: "\(Bundle.main.bundleIdentifier ?? "io.beebeeb.app")/RCTAsyncLocalStorage_V1")
    }

    var keys: [String: String] = [:]
    var failed: Set<String> = []
    /// The shares `sharedFiles` copied: the original, its description and the copy.
    var copied: [(from: URL, note: URL, to: URL)] = []
    private var manifest: [String: Any] = [:]

    /// Throws only while the keychain is closed, so that nothing is marked as taken over.
    init() throws {
        for service in Self.services {
            var found: CFTypeRef?
            let status = SecItemCopyMatching([kSecClass: kSecClassGenericPassword, kSecAttrService: service, kSecMatchLimit: kSecMatchLimitAll,
                                              kSecReturnAttributes: true, kSecReturnData: true] as [CFString: Any] as CFDictionary, &found)
            if status == errSecItemNotFound { continue }
            if status == errSecInteractionNotAllowed { throw DriveError(kind: .locked, text: "Unlock your iPhone and open Beebeeb Drive again.") }
            guard status == errSecSuccess, let items = found as? [[CFString: Any]] else { failed.insert("saved settings and lists"); continue }
            for item in items {
                let account = item[kSecAttrAccount]
                guard let key = (account as? Data).map({ String(decoding: $0, as: UTF8.self) }) ?? account as? String,
                      let value = (item[kSecValueData] as? Data).flatMap({ String(data: $0, encoding: .utf8) }) else { continue }
                keys[key] = value
            }
        }
        let file = Self.keyValueFolder.appending(path: "manifest.json")
        if FileManager.default.fileExists(atPath: file.path) {
            if let data = try? Data(contentsOf: file), let all = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                manifest = all
            } else {
                failed.insert("app preferences")
            }
        }
    }

    mutating func value(_ key: String) -> String? {
        guard let entry = manifest[key] else { return nil }
        if let inline = entry as? String { return inline }
        let name = Insecure.MD5.hash(data: Data(key.utf8)).map { String(format: "%02x", $0) }.joined()
        guard let large = try? String(contentsOf: Self.keyValueFolder.appending(path: name), encoding: .utf8) else {
            failed.insert("app preferences")
            return nil
        }
        return large
    }

    mutating func read<T: Decodable>(_ type: T.Type, _ raw: String?, _ name: String) -> T? {
        guard let raw else { return nil }
        let value = try? JSONDecoder().decode(type, from: Data(raw.utf8))
        if value == nil { failed.insert(name) }
        return value
    }

    /// What the share extension left for the app to upload: copied to where the old app staged it (sign-out clears it).
    mutating func sharedFiles() -> [LiveDefaults.WaitingUpload] {
        struct Share: Decodable { let id, filename, relativePath: String; let mimeType: String?; let sizeBytes: Int64 }
        let files = FileManager.default
        guard let group = Self.group else { return [] }
        let inbox = group.appending(path: "IncomingShares")
        guard files.fileExists(atPath: inbox.path) else { return [] }
        guard let found = try? files.contentsOfDirectory(at: inbox, includingPropertiesForKeys: nil) else {
            failed.insert("files shared into Beebeeb Drive")
            return []
        }
        let parents = (try? Data(contentsOf: group.appending(path: "share-parent-map.json")))
            .flatMap { try? JSONDecoder().decode([String: String].self, from: $0) } ?? [:]
        let staging = URL.documentsDirectory.appending(path: "PendingShareUploads", directoryHint: .isDirectory)
        var waiting: [LiveDefaults.WaitingUpload] = []
        for url in found where url.pathExtension == "json" {
            guard let data = try? Data(contentsOf: url), let share = try? JSONDecoder().decode(Share.self, from: data),
                  !share.relativePath.contains("/"), share.relativePath != ".." else {
                failed.insert("files shared into Beebeeb Drive")
                continue
            }
            let copy = staging.appending(path: share.relativePath)
            do {
                try files.createDirectory(at: staging, withIntermediateDirectories: true)
                _ = PlaintextStorageProtection.protect(staging)
                try? files.removeItem(at: copy)
                try files.copyItem(at: inbox.appending(path: share.relativePath), to: copy)
            } catch {
                failed.insert("\(share.filename) (shared into Beebeeb Drive)")
                continue
            }
            copied.append((inbox.appending(path: share.relativePath), url, copy))
            waiting.append(.init(name: share.filename, parent: parents[share.id], mimeType: share.mimeType, size: share.sizeBytes, path: copy.path))
        }
        return waiting
    }
}
