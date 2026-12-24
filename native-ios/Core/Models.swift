import Foundation

public typealias FileID = String

public struct DriveError: Error, Hashable, Sendable {
    public enum Kind: Hashable, Sendable {
        case offline, unreachable, waitSeconds(Int), signedOut, locked, needsPassword, conflict, storageFull, readOnly, needsPlan,
             notFound, tooLarge, unreadable, updateNeeded, refused, other
    }
    public let kind: Kind
    public let code: String
    public let text: String
    public init(kind: Kind, code: String = "", text: String) { self.kind = kind; self.code = code; self.text = text }
}

public struct Page<T> {
    public let items: [T]
    public let next: String?
    public init(items: [T], next: String? = nil) { self.items = items; self.next = next }
}
extension Page: Sendable where T: Sendable {}

public enum FileKind: Hashable, Sendable {
    case folder, image, raw, svg, video, audio, pdf, word, excel, powerpoint, markdown, code, text, html, zip, archive, other
}
public enum OfflineState: Hashable, Sendable { case no, queued, loading(Double), ready, failed }
public enum FileSort: Hashable, Sendable, CaseIterable { case name, modified, size, kind }
/// What the file list is doing; `updated` is when it was last read whole.
public enum SyncState: Hashable, Sendable { case idle(updated: Date?), reading, reconnecting }
public enum SearchFilter: Hashable, Sendable, CaseIterable { case all, folders, photos, videos, documents }
public enum ThumbSize: Hashable, Sendable { case row, tile, screen }

public struct FileItem: Identifiable, Hashable, Sendable {
    public var id: FileID
    public var name: String
    public var isFolder: Bool
    public var parent: FileID?
    public var size: Int64
    public var created: Date?
    public var modified: Date?
    public var kind: FileKind
    public var versionID: String?
    public var pinned: Bool
    public var locked: Bool
    public var shared: Bool
    public var readOnly: Bool
    public var offline: OfflineState
    public var waitingUpload: Bool
    /// Came in through a camera roll backup.
    public var fromBackup: Bool
    /// Folders: how many items are in it, nil = not known.
    public var itemCount: Int?
    /// When it was moved to Trash.
    public var trashed: Date?
    /// The Beebeeb service that manages it ("mail_backup"), nil for the person's own.
    public var managedBy: String?
    /// Length of a video, nil = not known.
    public var duration: TimeInterval?
    /// The Backups folder at the top of Files: it cannot be renamed, moved or trashed, and nothing is added to it.
    /// A folder a service manages says so in `managedBy`.
    public var isBackupsRoot: Bool
    /// The `UploadItem.id` of a file that is still waiting to upload.
    public var uploadID: String?
    /// Somebody else's, shared with this account, itself or in a folder: only to read, and not to share on.
    public var sharedWithMe: Bool
    /// Its thumbnail reached the server; the list carries it, so a tile asks again when it changes.
    public var hasThumbnail: Bool
    public init(id: FileID, name: String, isFolder: Bool = false, parent: FileID? = nil, size: Int64 = 0, created: Date? = nil,
                modified: Date? = nil, kind: FileKind = .other, versionID: String? = nil, pinned: Bool = false, locked: Bool = false,
                shared: Bool = false, readOnly: Bool = false, offline: OfflineState = .no, waitingUpload: Bool = false,
                fromBackup: Bool = false, itemCount: Int? = nil, trashed: Date? = nil, managedBy: String? = nil,
                duration: TimeInterval? = nil, isBackupsRoot: Bool = false, uploadID: String? = nil,
                sharedWithMe: Bool = false, hasThumbnail: Bool = false) {
        self.hasThumbnail = hasThumbnail
        self.sharedWithMe = sharedWithMe
        self.isBackupsRoot = isBackupsRoot; self.uploadID = uploadID
        self.itemCount = itemCount; self.trashed = trashed; self.managedBy = managedBy; self.duration = duration
        self.id = id; self.name = name; self.isFolder = isFolder; self.parent = parent; self.size = size; self.created = created
        self.modified = modified; self.kind = kind; self.versionID = versionID; self.pinned = pinned; self.locked = locked
        self.shared = shared; self.readOnly = readOnly; self.offline = offline; self.waitingUpload = waitingUpload; self.fromBackup = fromBackup
    }
}

/// What `Router.pickFolder` gives back. A nil `id` is My files.
public struct FolderPick: Hashable, Sendable {
    public let id: FileID?
    /// The folders tapped on the way to it, itself last.
    public let trail: [FileID]
    public init(id: FileID?, trail: [FileID] = []) { self.id = id; self.trail = trail }
}

public struct FileVersion: Identifiable, Hashable, Sendable {
    public let id: String
    public let number: Int
    public let date: Date
    public let size: Int64
    public let device: String?
    public let current: Bool
    public init(id: String, number: Int, date: Date, size: Int64, device: String? = nil, current: Bool = false) {
        self.id = id; self.number = number; self.date = date; self.size = size; self.device = device; self.current = current
    }
}

public struct ProofInfo: Hashable, Sendable {
    public var cipher: String
    public var chunks: Int
    public var place: String
    public init(cipher: String, chunks: Int, place: String) {
        self.cipher = cipher; self.chunks = chunks; self.place = place
    }
}

public struct FileDetails: Hashable, Sendable {
    public var item: FileItem
    public var path: [FileItem]
    public var versions: [FileVersion]
    public var proof: ProofInfo
    public init(item: FileItem, path: [FileItem], versions: [FileVersion], proof: ProofInfo) {
        self.item = item; self.path = path; self.versions = versions; self.proof = proof
    }
}

public struct AccountSummary: Hashable, Sendable {
    public var userID: String
    public var email: String
    public var name: String
    /// nil = not known.
    public var emailVerified: Bool?
    public var frozen: Bool
    /// Set while the account is scheduled to be deleted on this date.
    public var deletionDate: Date?
    public init(userID: String, email: String, name: String, emailVerified: Bool? = nil, frozen: Bool = false, deletionDate: Date? = nil) {
        self.frozen = frozen; self.deletionDate = deletionDate
        self.userID = userID; self.email = email; self.name = name; self.emailVerified = emailVerified
    }
}

public struct PlanInfo: Hashable, Sendable {
    public var name: String
    public var used: Int64
    public var limit: Int64
    public var mayUpload: Bool
    public var readOnly: Bool
    public var needsPlan: Bool
    public var notice: String?
    public enum Billing: Hashable, Sendable { case monthly, yearly }
    public var renews: Date?
    public var billing: Billing?
    public init(name: String, used: Int64, limit: Int64, mayUpload: Bool = true, readOnly: Bool = false, needsPlan: Bool = false,
                notice: String? = nil, renews: Date? = nil, billing: Billing? = nil) {
        self.renews = renews; self.billing = billing
        self.name = name; self.used = used; self.limit = limit; self.mayUpload = mayUpload
        self.readOnly = readOnly; self.needsPlan = needsPlan; self.notice = notice
    }
}

public enum AccountStep: Hashable, Sendable { case confirmEmail, acceptTerms, updateNeeded, unknown }

public enum SessionState: Hashable, Sendable {
    case starting, unreachable(DriveError), wait(until: Date), storageError(DriveError), signedOut, needsWords, wordsNotConfirmed,
         accountStep(AccountStep), locked, open(AccountSummary)
}

public extension DriveError {
    /// `code` of a Face ID that did not match, as opposed to a cancelled prompt (empty `text`).
    static let biometricFailed = "biometric_failed"
    /// What a call answers while its live class does not have it yet.
    static let notAvailable = DriveError(kind: .other, code: "not_available", text: "This is not available yet.")
}

/// The line over Trash and its row in Files: "12 items · 240 MB".
public struct TrashSummary: Hashable, Sendable {
    public var count: Int
    public var bytes: Int64
    public init(count: Int, bytes: Int64) { self.count = count; self.bytes = bytes }
}

/// Emptying Trash: "5 of 12 items deleted for good".
public struct TrashProgress: Hashable, Sendable {
    /// The most one password confirmation deletes for good.
    public static let part = 500
    /// Said before more than one part is deleted.
    public static let partsNote = "This goes \(part) items at a time, and each time you confirm with your password."
    public var done: Int
    public var total: Int
    public init(done: Int, total: Int) { self.done = done; self.total = total }
}

/// The first read of the file list after signing in: "18,240 of 40,112 · about 1 min left".
public struct FirstLoad: Hashable, Sendable {
    public var done: Int
    public var total: Int
    public var secondsLeft: Int?
    public var thumbnailsWaitingForWifi: Bool
    public init(done: Int, total: Int, secondsLeft: Int? = nil, thumbnailsWaitingForWifi: Bool = false) {
        self.done = done; self.total = total; self.secondsLeft = secondsLeft; self.thumbnailsWaitingForWifi = thumbnailsWaitingForWifi
    }
}

/// One thing that did not sync, with why in plain words.
public struct SyncProblem: Identifiable, Hashable, Sendable {
    public struct Side: Hashable, Sendable {
        /// nil = this iPhone.
        public var device: String?
        public var date: Date
        public var size: Int64
        public init(device: String? = nil, date: Date, size: Int64) { self.device = device; self.date = date; self.size = size }
    }
    /// Changed in two places at once: the two versions to choose from.
    public struct Conflict: Hashable, Sendable {
        public var mine: Side
        public var theirs: Side
        public init(mine: Side, theirs: Side) { self.mine = mine; self.theirs = theirs }
    }
    public var id: String
    public var name: String
    public var reason: String
    public var conflict: Conflict?
    public var kind: FileKind
    public init(id: String, name: String, reason: String, conflict: Conflict? = nil, kind: FileKind = .other) {
        self.kind = kind; self.id = id; self.name = name; self.reason = reason; self.conflict = conflict
    }
}
