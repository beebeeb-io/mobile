import Foundation

public enum FolderRole: Hashable, Sendable, CaseIterable { case view, add, edit }

public struct SharedWithMe: Identifiable, Hashable, Sendable {
    public var id: String
    public var item: FileItem
    public var from: String
    public var date: Date?
    public var role: FolderRole?
    public var expires: Date?
    /// The sender's name, where the service knows it.
    public var fromName: String?
    public init(id: String, item: FileItem, from: String, date: Date? = nil, role: FolderRole? = nil, expires: Date? = nil,
                fromName: String? = nil) {
        self.fromName = fromName
        self.id = id; self.item = item; self.from = from; self.date = date; self.role = role; self.expires = expires
    }
}

public struct ShareLink: Identifiable, Hashable, Sendable {
    public enum State: Hashable, Sendable { case active, expired, revoked }
    public var id: String
    public var item: FileItem?
    /// nil = the link is not on this device.
    public var url: URL?
    public var state: State
    public var created: Date?
    public var expires: Date?
    public var maxOpens: Int?
    public var opens: Int
    public var hasPassphrase: Bool
    /// The fields below are for folder links.
    public var label: String?
    public var role: FolderRole?
    public var maxBytes: Int64?
    public var usedBytes: Int64?
    public var paused: Bool
    /// File links: whether the person may download, not only look.
    public var canDownload: Bool
    /// A link to several files, or a folder's snapshot: `item` is only the first of them, or nil.
    public var isBundle: Bool
    /// Just made for a folder: how many items in it are not in the link.
    public var leftOut: Int
    public init(id: String, item: FileItem? = nil, url: URL?, state: State = .active, created: Date? = nil, expires: Date? = nil,
                maxOpens: Int? = nil, opens: Int = 0, hasPassphrase: Bool = false, label: String? = nil, role: FolderRole? = nil,
                maxBytes: Int64? = nil, usedBytes: Int64? = nil, paused: Bool = false, canDownload: Bool = true,
                isBundle: Bool = false, leftOut: Int = 0) {
        self.isBundle = isBundle; self.leftOut = leftOut; self.canDownload = canDownload
        self.id = id; self.item = item; self.url = url; self.state = state; self.created = created; self.expires = expires
        self.maxOpens = maxOpens; self.opens = opens; self.hasPassphrase = hasPassphrase
        self.label = label; self.role = role; self.maxBytes = maxBytes; self.usedBytes = usedBytes; self.paused = paused
    }
}

public struct LinkPreparing: Hashable, Sendable {
    public var done: Int
    public var total: Int
    public init(done: Int, total: Int) { self.done = done; self.total = total }
}

public struct LinkOptions: Hashable, Sendable {
    public var expiresInHours: Int?
    public var maxOpens: Int?
    public var passphrase: String?
    /// Folders only.
    public var role: FolderRole?
    /// Folders only.
    public var label: String?
    /// Folders only: the storage limit.
    public var maxBytes: Int64?
    /// Files only: false = "Can view".
    public var canDownload: Bool
    public init(expiresInHours: Int? = nil, maxOpens: Int? = nil, passphrase: String? = nil, role: FolderRole? = nil,
                label: String? = nil, maxBytes: Int64? = nil, canDownload: Bool = true) {
        self.canDownload = canDownload
        self.expiresInHours = expiresInHours; self.maxOpens = maxOpens; self.passphrase = passphrase; self.role = role
        self.label = label; self.maxBytes = maxBytes
    }
}

public struct Invite: Identifiable, Hashable, Sendable {
    public enum Status: Hashable, Sendable { case pending, claimed, approved, denied, expired, revoked }
    public var id: String
    public var name: String
    public var isFolder: Bool
    /// The other person.
    public var email: String
    public var incoming: Bool
    public var status: Status
    public var created: Date?
    public var expires: Date?
    /// The shared file or folder, when this account can open it.
    public var itemID: FileID?
    /// The other person's name, where the service knows it.
    public var personName: String?
    public init(id: String, name: String, isFolder: Bool, email: String, incoming: Bool, status: Status, created: Date? = nil, expires: Date? = nil,
                itemID: FileID? = nil, personName: String? = nil) {
        self.personName = personName
        self.id = id; self.name = name; self.isFolder = isFolder; self.email = email; self.incoming = incoming
        self.status = status; self.created = created; self.expires = expires; self.itemID = itemID
    }
}

public struct ShareMember: Identifiable, Hashable, Sendable {
    public var id: String
    public var folder: FileID
    public var email: String
    public var role: FolderRole
    public var isOwner: Bool
    public var name: String?
    /// Invited, not accepted yet.
    public var pending: Bool
    /// Pending, and accepted by the person: it waits for this account's approval.
    public var claimed: Bool
    public init(id: String, folder: FileID, email: String, role: FolderRole, isOwner: Bool = false, name: String? = nil,
                pending: Bool = false, claimed: Bool = false) {
        self.name = name; self.pending = pending; self.claimed = claimed
        self.id = id; self.folder = folder; self.email = email; self.role = role; self.isOwner = isOwner
    }
}

public struct FolderEvent: Identifiable, Hashable, Sendable {
    public enum Kind: Hashable, Sendable { case added, renamed, moved, deleted }
    public var id: String
    public var kind: Kind
    /// For `.added` through a link: the link's label.
    public var who: String
    public var count: Int
    public var first: Date
    public var last: Date
    /// The folder's name, set when the events are of all folders.
    public var folder: String?
    public init(id: String, kind: Kind, who: String, count: Int, first: Date, last: Date, folder: String? = nil) {
        self.id = id; self.kind = kind; self.who = who; self.count = count; self.first = first; self.last = last; self.folder = folder
    }
}

public struct ReceivedLink: Hashable, Sendable {
    public var token: String
    public var name: String
    public var size: Int64
    public var kind: FileKind
    public var expires: Date?
    /// Set when the link must be opened in the browser (a folder).
    public var browserURL: URL?
    /// The sender's e-mail address, when the link gives it.
    public var from: String?
    public init(token: String, name: String, size: Int64, kind: FileKind, expires: Date? = nil, browserURL: URL? = nil, from: String? = nil) {
        self.token = token; self.name = name; self.size = size; self.kind = kind; self.expires = expires; self.browserURL = browserURL
        self.from = from
    }
}

public struct KeyWarning: Identifiable, Hashable, Sendable {
    public var id: String { email }
    public var email: String
    public var name: String?
    public init(email: String, name: String? = nil) {
        self.email = email; self.name = name
    }
}

public struct FileRequest: Identifiable, Hashable, Sendable {
    public var id: String
    public var title: String
    public var note: String?
    public var folder: FileID?
    public var maxFiles: Int
    public var maxBytes: Int64?
    public var files: Int
    public var bytes: Int64
    public var created: Date?
    public var expires: Date?
    public var closed: Bool
    public init(id: String, title: String, note: String? = nil, folder: FileID? = nil, maxFiles: Int, maxBytes: Int64? = nil,
                files: Int = 0, bytes: Int64 = 0, created: Date? = nil, expires: Date? = nil, closed: Bool = false) {
        self.id = id; self.title = title; self.note = note; self.folder = folder; self.maxFiles = maxFiles; self.maxBytes = maxBytes
        self.files = files; self.bytes = bytes; self.created = created; self.expires = expires; self.closed = closed
    }
}

public struct RequestOptions: Hashable, Sendable {
    public var title: String
    public var note: String?
    public var folder: FileID?
    public var maxFiles: Int?
    public var maxBytes: Int64?
    public var expiresInSeconds: Int?
    public init(title: String, note: String? = nil, folder: FileID? = nil, maxFiles: Int? = nil, maxBytes: Int64? = nil, expiresInSeconds: Int? = nil) {
        self.title = title; self.note = note; self.folder = folder; self.maxFiles = maxFiles; self.maxBytes = maxBytes; self.expiresInSeconds = expiresInSeconds
    }
}

public struct SafetyNumber: Hashable, Sendable {
    /// Twelve groups of five digits, the same on both people's devices.
    public var groups: [String]
    public var compared: Bool
    /// "They don't match" was chosen: nothing new goes to this person.
    public var stopped: Bool
    /// false = no contact now: the number is of the account this address had when it was last compared.
    public var contact: Bool
    public init(groups: [String], compared: Bool = false, stopped: Bool = false, contact: Bool = true) {
        self.groups = groups; self.compared = compared; self.stopped = stopped; self.contact = contact
    }
}
