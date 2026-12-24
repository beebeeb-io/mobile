import Foundation

/// The one store for preferences and small lists. `LiveDefaults.shared.pins` reads and writes a field of `Values`,
/// `LiveDefaults.shared[account: userID]` what one account set on this iPhone. Thread-safe; `update` for a read-then-write.
/// One file, kept out of device backups because it holds file names.
@dynamicMemberLookup
final class LiveDefaults: @unchecked Sendable {
    static let shared = LiveDefaults()

    struct Values: Codable {
        // This iPhone's: sign-out keeps them.
        var takenOver = false
        var welcomeSeen = false
        var theme: String?                       // system | light | dark
        var viewMode: String?                    // list | grid
        var lockOn: Bool?                        // nil = on
        var lockDelay: Int?                      // seconds; nil = 300
        var notificationsOff = false             // the push switch
        var backupNotices: [String: Bool] = [:]  // backupSummaries, noChangeCheckins, actionNeeded; missing = on
        var photoLoading: String?                // light | balanced | smooth
        var previewCacheLimit: Int64?            // bytes
        var downloadLimit: Int64?                // bytes of downloaded files
        var photoColumns: Int?
        var speedTest: SpeedTest?                // the last finished one
        var purging: String?                     // a sign-out under way: the deleted account's id, "" for an ordinary one
        var syncDeviceID: String?                // names this iPhone to sync and photo dedupe: never replace one that is here
        var pushDeviceID: String?
        var accounts: [String: Account] = [:]
        var lockedFiles: Set<String> = []        // per file id, so another account is not affected

        // The signed-in account's: sign-out clears them (`clearAccount`).
        var registeredDeviceID: String?
        var backupClientSessionID: String?
        var wordsPending = false                 // sign-up's words were never confirmed
        var recoverySent = false                 // a recovery was sent from here and its end is not known: it ends every session
        var unread: [String] = []                // what the takeover could not read, until the person was told
        var pins: [String] = []                  // folder ids, in pin order
        var recentSearches: [String] = []
        var folderViews: [String: FolderLook] = [:]  // folder id, "" = My files
        var mailBackupOff: Date?                 // Mail Backup was turned off from this iPhone
        var offlineFiles: [String: OfflineFile] = [:]  // the blob is Documents/offline/<id>: the chunks as downloaded
        var offlineFolders: Set<String> = []
        var offlineShared: [String: String] = [:]  // of both, what others share: the shared item each one came through
        var sharedFolders: Set<String> = []      // the account's own folders that are shared, as last read
        var waitingUploads: [WaitingUpload] = []
        var syncSeq: Int?                        // the old app's position and unsent ops (its JSON)
        var pendingOps: String?
        var keepUnlocked: Bool?                  // backup key stays usable while the app is locked
        var backupFolders: String?               // the old app's JSON: rootId, deviceId, categoryIds
        var reconcileHash: String?
        var previewApply: String?                // the old app's JSON of an unfinished preview run
    }

    /// Camera roll, contacts and calendar backup, first run and Files are chosen per account. nil = never chosen.
    struct Account: Codable {
        var backupPhotos: Bool?
        var backupContacts: Bool?
        var backupCalendar: Bool?
        var backupVideos: Bool?
        var backupAlbums: [String]?              // [] = all photos
        var backupWifiOnly: Bool?
        var firstRunDone: Bool?
        var firstRunRemaining: [String]?         // app-lock, photo-backup, contacts, calendar, notifications
        var firstRunCardDismissed: Bool?
        var filesOff: Bool?                      // the person turned Beebeeb in Files off
        var photoSources: String?                // the photo_sources preference as last read (folder ids)
    }

    struct FolderLook: Codable {
        var grid: Bool
        var sort: String
        var reversed: Bool
        var foldersFirst: Bool
    }

    struct SpeedTest: Codable {
        var date: Date
        var onWifi: Bool
        var latency: Double
        var latencyMin: Double
        var latencyMax: Double
        var jitter: Double
        var download: Double
        var upload: Double?
        var encryption: Double?
    }

    struct OfflineFile: Codable {
        var name: String
        var savedAt: String?
        var size: Int64?
        var chunkCount: Int?
        var chunkSize: Int?
        var nameEncrypted: String?               // the sealed name its content decrypts under
        var version: Int?                        // the version number of its content; nil = the old app's
        var mime: String?                        // the stored type; nil = written before it was kept
    }

    struct WaitingUpload: Codable {
        var fileID: String?                      // the server's pending file; nil = never started
        var uploadID: Int64?                     // core's queue entry; nil = not queued in core
        var name: String
        var parent: String?
        var sharedFolderId: String?              // the shared folder it was added through; nil = none
        var mimeType: String?
        var size: Int64
        var path: String                         // may be gone: iOS empties Caches
        var selfMinted: Bool?                    // not true = upload as a new file, never under `fileID`
    }

    private let lock = NSLock()
    private var values = Values()
    private var loaded = false
    private var folder = URL.applicationSupportDirectory.appending(path: "DriveLive", directoryHint: .isDirectory)
    private var file: URL { folder.appending(path: "defaults.json") }

    subscript<T>(dynamicMember key: WritableKeyPath<Values, T>) -> T {
        get { lock.withLock { load(); return values[keyPath: key] } }
        set { update { $0[keyPath: key] = newValue } }
    }

    subscript(account userID: String) -> Account {
        get { self.accounts[userID] ?? Account() }
        set { update { $0.accounts[userID] = newValue } }
    }

    /// False = the change is not on disk.
    @discardableResult func update(_ change: (inout Values) -> Void) -> Bool {
        lock.withLock {
            load()
            change(&values)
            // A file that is there but cannot be read yet (before the first unlock) is never written over.
            guard loaded, let data = try? JSONEncoder().encode(values) else { return false }
            try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            var keep = URLResourceValues()
            keep.isExcludedFromBackup = true
            try? folder.setResourceValues(keep)
            do { try data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication]) } catch { return false }
            return true
        }
    }

    func clearAccount() {
        update { old in
            var new = Values()
            new.takenOver = old.takenOver; new.welcomeSeen = old.welcomeSeen; new.theme = old.theme; new.viewMode = old.viewMode
            new.lockOn = old.lockOn; new.lockDelay = old.lockDelay; new.notificationsOff = old.notificationsOff
            new.backupNotices = old.backupNotices; new.photoLoading = old.photoLoading; new.previewCacheLimit = old.previewCacheLimit
            new.downloadLimit = old.downloadLimit; new.photoColumns = old.photoColumns; new.speedTest = old.speedTest
            new.syncDeviceID = old.syncDeviceID; new.pushDeviceID = old.pushDeviceID; new.accounts = old.accounts
            new.lockedFiles = old.lockedFiles; new.purging = old.purging
            old = new
        }
    }

    private func load() {
        guard !loaded else { return }
        guard FileManager.default.fileExists(atPath: file.path) else { loaded = true; return }
        guard let data = try? Data(contentsOf: file) else { return }
        loaded = true
        // Laid over the defaults, so that a field added later does not lose the rest.
        let encoder = JSONEncoder()
        guard let saved = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let blank = try? encoder.encode(Values()),
              var all = try? JSONSerialization.jsonObject(with: blank) as? [String: Any] else { return }
        all.merge(saved) { $1 }
        if let merged = try? JSONSerialization.data(withJSONObject: all), let read = try? JSONDecoder().decode(Values.self, from: merged) {
            values = read
        }
    }
}

extension LiveDefaults {
    /// The id the old app gave this iPhone's backup: it is still here when the old keychain list could not be read.
    static var oldBackupDeviceID: String? {
        UserDefaults.standard.string(forKey: BackupDeviceId.defaultsKey).flatMap { $0.isEmpty ? nil : $0 }
    }
}
