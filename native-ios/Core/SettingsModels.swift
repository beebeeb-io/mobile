import Foundation

public struct DeviceSession: Identifiable, Hashable, Sendable {
    public var id: String
    public var name: String
    public var platform: String
    public var lastSeen: Date?
    public var current: Bool
    /// Two letters.
    public var country: String?
    public init(id: String, name: String, platform: String, lastSeen: Date? = nil, current: Bool = false, country: String? = nil) {
        self.country = country
        self.id = id; self.name = name; self.platform = platform; self.lastSeen = lastSeen; self.current = current
    }
}

public struct ExportState: Hashable, Sendable {
    public enum Phase: Hashable, Sendable { case none, building, ready, failed, limited }
    public var phase: Phase
    public var files: Int?
    public var bytes: Int64?
    public var expires: Date?
    public init(phase: Phase, files: Int? = nil, bytes: Int64? = nil, expires: Date? = nil) {
        self.phase = phase; self.files = files; self.bytes = bytes; self.expires = expires
    }
}

/// The store that bills a plan, as core names it.
public enum BillingStore: String, Hashable, Sendable {
    case appStore = "apple"
    case googlePlay = "google_play"
}

/// The answer to a deletion request while a store goes on charging for the plan. Nothing was mailed and no code was used.
public struct AppleRenewal: Error, Hashable, Sendable {
    /// Which store bills it; nil when the answer did not say.
    public let store: BillingStore?
    /// Apple's page to stop it; nil for a store the app opens no page of.
    public let manageURL: URL?
    /// The same request goes through once the person knows.
    public let canContinue: Bool

    /// `manageURL` is taken only when it is an https address on apple.com, and only for Apple's store.
    public init(manageURL: String?, canContinue: Bool, store: BillingStore? = nil) {
        self.store = store
        let url = manageURL.flatMap { URL(string: $0, encodingInvalidCharacters: false) }
        let host = url?.host()?.lowercased() ?? ""
        let isApple = url?.scheme?.lowercased() == "https" && url?.user() == nil && (host == "apple.com" || host.hasSuffix(".apple.com"))
        self.manageURL = store == .googlePlay ? nil : (isApple ? url! : URL(string: "https://apps.apple.com/account/subscriptions")!)
        self.canContinue = canContinue
    }
}

public struct DeletionOverview: Hashable, Sendable {
    public var email: String
    public var files: Int?
    public var bytes: Int64?
    /// The email with the link is out.
    public var emailSent: Bool
    /// The account has two-step on: asking and asking again need a code.
    public var needsCode: Bool
    /// Set once deletion is scheduled: it can be undone until then.
    public var scheduledUntil: Date?
    public init(email: String, files: Int? = nil, bytes: Int64? = nil, emailSent: Bool = false, needsCode: Bool = false,
                scheduledUntil: Date? = nil) {
        self.scheduledUntil = scheduledUntil
        self.email = email; self.files = files; self.bytes = bytes; self.emailSent = emailSent; self.needsCode = needsCode
    }
}

/// Where the 12 words are kept (core's KeyEntryStatus).
public enum WordsStatus: Hashable, Sendable { case stored, notStored, hidden }

public enum AppTheme: Hashable, Sendable, CaseIterable { case system, light, dark }
public enum ViewMode: Hashable, Sendable, CaseIterable { case list, grid }

/// How hard photo grids load: data saver, balanced, smooth.
public enum PhotoLoading: Hashable, Sendable, CaseIterable { case dataSaver, balanced, smooth }

/// What first-run setup can leave open.
public enum SetupItem: Hashable, Sendable, CaseIterable { case appLock, photoBackup, contacts, calendar, notifications }

/// First-run setup of this account on this iPhone. Once `done`, `.firstRun` is not sent again.
public struct FirstRunState: Hashable, Sendable {
    public var done: Bool
    /// Skipped, still shown under "Finish setup".
    public var remaining: Set<SetupItem>
    public var cardDismissed: Bool
    public init(done: Bool = false, remaining: Set<SetupItem> = [], cardDismissed: Bool = false) {
        self.done = done; self.remaining = remaining; self.cardDismissed = cardDismissed
    }
}

public struct NotificationSettings: Hashable, Sendable {
    public var fileUpdated: Bool
    public var shareReceived: Bool
    public var storageWarning: Bool
    public var newDeviceLogin: Bool
    public var backupComplete: Bool
    /// The app's own switch over all of them; off also unregisters this iPhone from push.
    public var push: Bool
    /// The three below are made on this iPhone by photo backup.
    public var dailySummary: Bool
    public var weeklyCheckIn: Bool
    public var needsAttention: Bool
    public init(fileUpdated: Bool, shareReceived: Bool, storageWarning: Bool, newDeviceLogin: Bool, backupComplete: Bool,
                push: Bool = true, dailySummary: Bool = true, weeklyCheckIn: Bool = true, needsAttention: Bool = true) {
        self.push = push; self.dailySummary = dailySummary; self.weeklyCheckIn = weeklyCheckIn; self.needsAttention = needsAttention
        self.fileUpdated = fileUpdated; self.shareReceived = shareReceived; self.storageWarning = storageWarning
        self.newDeviceLogin = newDeviceLogin; self.backupComplete = backupComplete
    }
}

public struct StorageLocation: Identifiable, Hashable, Sendable {
    public var id: String
    public var name: String
    public var selected: Bool
    public var subtitle: String?
    public var isDefault: Bool
    /// Listed, cannot be picked yet.
    public var comingSoon: Bool
    /// Countries are grouped under the Europe row.
    public var isCountry: Bool
    /// A ready line under the list, e.g. "only store in" set on web or desktop.
    public var note: String?
    public init(id: String, name: String, selected: Bool, subtitle: String? = nil, isDefault: Bool = false, comingSoon: Bool = false,
                isCountry: Bool = false, note: String? = nil) {
        self.id = id; self.name = name; self.selected = selected; self.subtitle = subtitle; self.isDefault = isDefault
        self.comingSoon = comingSoon; self.isCountry = isCountry; self.note = note
    }
}

public enum CacheKind: Hashable, Sendable, CaseIterable { case thumbnails, previews, offline, temporary }

public struct CacheUse: Identifiable, Hashable, Sendable {
    public var kind: CacheKind
    public var bytes: Int64
    public var id: CacheKind { kind }
    public init(kind: CacheKind, bytes: Int64) { self.kind = kind; self.bytes = bytes }
}

public struct ThumbnailJob: Hashable, Sendable {
    public enum Phase: Hashable, Sendable { case waiting, running, paused, failed, done }
    public var phase: Phase
    public var done: Int
    public var total: Int
    public var failed: Int
    public init(phase: Phase = .waiting, done: Int = 0, total: Int = 0, failed: Int = 0) {
        self.phase = phase; self.done = done; self.total = total; self.failed = failed
    }
}

public struct SpeedResult: Hashable, Sendable {
    public enum Phase: Hashable, Sendable { case connecting, latency, download, upload, encryption, done }
    public var phase: Phase
    /// Milliseconds for latency, bytes per second for the rest.
    public var value: Double?
    public var progress: Double
    /// The line under the value: "Ping 3/5", "Downloading 5 MB sample (2/3)".
    public var detail: String?
    /// The test stopped: why, ready to show.
    public var error: String?
    public init(phase: Phase, value: Double? = nil, progress: Double = 0, detail: String? = nil, error: String? = nil) {
        self.error = error
        self.phase = phase; self.value = value; self.progress = progress; self.detail = detail
    }
}

public struct UsageSlice: Identifiable, Hashable, Sendable {
    public var name: String
    public var bytes: Int64
    public var id: String { name }
    public init(name: String, bytes: Int64) { self.name = name; self.bytes = bytes }
}

public enum Permission: Hashable, Sendable { case photos, contacts, calendar, notifications, camera }
public enum PermissionState: Hashable, Sendable {
    /// `.limited` is photos (selected photos only) and contacts (selected contacts only).
    case granted, limited, denied, notAsked
    public var allows: Bool { self == .granted || self == .limited }
}

public struct Announcement: Identifiable, Hashable, Sendable {
    public var id: String
    public var text: String
    public var url: URL?
    public init(id: String, text: String, url: URL? = nil) { self.id = id; self.text = text; self.url = url }
}

/// The last finished speed test on this iPhone. Speeds in bytes per second, times in milliseconds.
public struct SpeedSummary: Hashable, Sendable {
    public var date: Date
    public var onWifi: Bool
    public var latency: Double
    public var latencyMin: Double
    public var latencyMax: Double
    public var jitter: Double
    public var download: Double
    /// nil = skipped on mobile data.
    public var upload: Double?
    public var encryption: Double?
    public init(date: Date, onWifi: Bool, latency: Double, latencyMin: Double, latencyMax: Double, jitter: Double,
                download: Double, upload: Double?, encryption: Double?) {
        self.date = date; self.onWifi = onWifi; self.latency = latency; self.latencyMin = latencyMin; self.latencyMax = latencyMax
        self.jitter = jitter; self.download = download; self.upload = upload; self.encryption = encryption
    }
}

/// How one folder is shown, remembered per folder.
public struct FolderView: Hashable, Sendable {
    public var mode: ViewMode
    public var sort: FileSort
    public var reversed: Bool
    public var foldersFirst: Bool
    public init(mode: ViewMode = .list, sort: FileSort = .name, reversed: Bool = false, foldersFirst: Bool = true) {
        self.mode = mode; self.sort = sort; self.reversed = reversed; self.foldersFirst = foldersFirst
    }
}

/// Room for downloaded files on this iPhone; the oldest go first.
public struct DownloadLimit: Hashable, Sendable {
    public var limit: Int64
    public var range: ClosedRange<Int64>
    public var used: Int64
    public init(limit: Int64, range: ClosedRange<Int64>, used: Int64) { self.limit = limit; self.range = range; self.used = used }
}

public struct FilesAppStatus: Hashable, Sendable {
    public var syncing: Bool
    public var problems: [SyncProblem]
    /// Made in the Files app and not uploaded yet: lost when Beebeeb leaves Files. nil = something waits, how much is not known.
    public var waitingCount: Int?
    public var waitingBytes: Int64
    public init(syncing: Bool = false, problems: [SyncProblem] = [], waitingCount: Int? = 0, waitingBytes: Int64 = 0) {
        self.syncing = syncing; self.problems = problems; self.waitingCount = waitingCount; self.waitingBytes = waitingBytes
    }
}

public struct TwoStepStatus: Hashable, Sendable {
    public var on: Bool
    public var added: Date?
    public var lastUsed: Date?
    public var codesLeft: Int?
    public var codesTotal: Int?
    public init(on: Bool, added: Date? = nil, lastUsed: Date? = nil, codesLeft: Int? = nil, codesTotal: Int? = nil) {
        self.on = on; self.added = added; self.lastUsed = lastUsed; self.codesLeft = codesLeft; self.codesTotal = codesTotal
    }
}

/// The values on the rows of Sign-in and security.
public struct SecurityOverview: Hashable, Sendable {
    public var passwordChanged: Date?
    public var twoStepOn: Bool
    public var sessions: Int
    public init(passwordChanged: Date? = nil, twoStepOn: Bool, sessions: Int) {
        self.passwordChanged = passwordChanged; self.twoStepOn = twoStepOn; self.sessions = sessions
    }
}

/// One line of the security checkup; `key` is the server's name for the factor.
public struct CheckupFactor: Identifiable, Hashable, Sendable {
    public var key: String
    public var done: Bool
    public var id: String { key }
    public init(key: String, done: Bool) { self.key = key; self.done = done }
}

/// One row of Sign-in activity, never about files.
public struct AccountEvent: Identifiable, Hashable, Sendable {
    public var id: String
    public var what: String
    public var at: Date
    public var country: String?
    /// The device as it reports itself.
    public var device: String?
    /// The server's name for the event, for the row's icon; empty = not known.
    public var type: String
    public init(id: String, what: String, at: Date, country: String? = nil, device: String? = nil, type: String = "") {
        self.type = type
        self.id = id; self.what = what; self.at = at; self.country = country; self.device = device
    }
}

/// Another device asking to sign in, found by the code it shows.
public struct ApprovalRequest: Hashable, Sendable {
    public var code: String
    /// Measured by Beebeeb.
    public var country: String?
    public var address: String
    public var requested: Date?
    public var expires: Date?
    /// Reported by the device, not verified.
    public var device: String?
    public var app: String?
    public var os: String?
    public init(code: String, country: String? = nil, address: String, requested: Date? = nil, expires: Date? = nil,
                device: String? = nil, app: String? = nil, os: String? = nil) {
        self.code = code; self.country = country; self.address = address; self.requested = requested; self.expires = expires
        self.device = device; self.app = app; self.os = os
    }
}

public struct PasswordVerdict: Hashable, Sendable {
    public var strong: Bool
    /// Ready to show: "Strong.", or what is wrong with it.
    public var text: String
    public init(strong: Bool, text: String) { self.strong = strong; self.text = text }
}
