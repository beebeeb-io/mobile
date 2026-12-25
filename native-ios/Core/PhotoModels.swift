import Foundation

public struct PhotoSection: Identifiable, Hashable, Sendable {
    public var day: Date
    public var count: Int
    public var id: Date { day }
    public init(day: Date, count: Int) { self.day = day; self.count = count }
}

/// One of the chips over the grid.
public enum PhotoSource: Hashable, Sendable { case all, cameraRoll, folder(FileID) }

public struct PhotoListingNotice: Hashable, Sendable {
    public var text: String
    /// Nothing is running: reading the sections again tries again.
    public var canRetry: Bool
    public init(text: String, canRetry: Bool) { self.text = text; self.canRetry = canRetry }
}

public struct CameraRoll: Hashable, Sendable {
    public struct Device: Identifiable, Hashable, Sendable {
        public var id: FileID
        public var name: String
        /// Photos and videos in its backup.
        public var count: Int?
        public var thisDevice: Bool
        public init(id: FileID, name: String, count: Int? = nil, thisDevice: Bool = false) {
            self.id = id; self.name = name; self.count = count; self.thisDevice = thisDevice
        }
    }
    public var enabled: Bool
    /// Every device that has backed up its camera roll.
    public var devices: [Device]
    /// nil = all devices, also ones added later.
    public var selected: [FileID]?
    public init(enabled: Bool, devices: [Device] = [], selected: [FileID]? = nil) {
        self.enabled = enabled; self.devices = devices; self.selected = selected
    }
}

public struct PreviewUsage: Hashable, Sendable {
    public var photos: Int
    /// nil = not known yet.
    public var estimatedBytes: Int64?
    /// Not on this iPhone, so no preview can be made.
    public var skipped: Int
    public var cacheBytes: Int64
    public var cacheLimit: Int64
    public var cacheLimitRange: ClosedRange<Int64>
    /// Previews stored in the account, counted toward storage.
    public var storedPhotos: Int?
    public var storedBytes: Int64?
    public init(photos: Int, estimatedBytes: Int64? = nil, skipped: Int = 0, cacheBytes: Int64, cacheLimit: Int64,
                cacheLimitRange: ClosedRange<Int64>, storedPhotos: Int? = nil, storedBytes: Int64? = nil) {
        self.storedPhotos = storedPhotos; self.storedBytes = storedBytes
        self.photos = photos; self.estimatedBytes = estimatedBytes; self.skipped = skipped; self.cacheBytes = cacheBytes
        self.cacheLimit = cacheLimit; self.cacheLimitRange = cacheLimitRange
    }
}

public struct PreviewSettings: Hashable, Sendable {
    public enum Format: Hashable, Sendable, CaseIterable { case heic, jpeg }
    public var enabled: Bool
    public var format: Format
    public var pixels: Int
    public init(enabled: Bool, format: Format, pixels: Int) { self.enabled = enabled; self.format = format; self.pixels = pixels }
}

public extension PreviewSettings {
    /// The sizes a preview can be made in, with their names.
    static let sizes: [(pixels: Int, name: String)] = [(1280, "720p"), (1920, "1080p"), (2560, "2K"), (3840, "4K")]
    static func sizeName(_ pixels: Int) -> String { sizes.first { $0.pixels == pixels }?.name ?? "\(pixels)" }
    /// "4K HEIC"
    var name: String { "\(Self.sizeName(pixels)) \(format == .heic ? "HEIC" : "JPEG")" }
}

public struct RebuildState: Hashable, Sendable {
    public enum Phase: Hashable, Sendable { case idle, running, stopped, partial, done }
    public var phase: Phase
    public var done: Int
    public var total: Int
    public var failed: Int
    public init(phase: Phase = .idle, done: Int = 0, total: Int = 0, failed: Int = 0) {
        self.phase = phase; self.done = done; self.total = total; self.failed = failed
    }
}

public struct BackupStatus: Hashable, Sendable {
    public enum Phase: Hashable, Sendable { case off, idle, scanning, uploading, waitingForWifi, paused, blocked }
    public enum Fix: Hashable, Sendable { case retry, anyway, openSettings }
    public enum Kind: Hashable, Sendable { case contacts, calendar }
    public struct Category: Hashable, Sendable {
        public var count: Int
        public var lastBackup: Date?
        public var problem: String?
        public var running: Bool
        /// What the person can do about `problem`: `.retry` is `runNow(force: false)`, `.anyway` is `replaceRefused`.
        public var fix: Fix?
        /// A run that starts by itself on Wi-Fi.
        public var waitingForWifi: Bool
        /// There is nothing on this iPhone to back up; `problem` says so, and nothing failed.
        public var nothing: Bool
        public init(count: Int, lastBackup: Date? = nil, problem: String? = nil, running: Bool = false, fix: Fix? = nil,
                    waitingForWifi: Bool = false, nothing: Bool = false) {
            self.count = count; self.lastBackup = lastBackup; self.problem = problem; self.running = running; self.fix = fix
            self.waitingForWifi = waitingForWifi; self.nothing = nothing
        }
        var failing: Bool { problem != nil && !nothing }
        var waiting: Bool { waitingForWifi || (!nothing && lastBackup == nil) }
    }
    public var phase: Phase
    public var done: Int
    public var total: Int
    public var failed: Int
    public var current: String?
    public var lastBackup: Date?
    /// Ready to show: why nothing is being backed up.
    public var blocked: String?
    public var contacts: Category?
    public var calendar: Category?
    /// Uploads wait until the person opens the app.
    public var waitingForApp: Bool
    /// Known on this iPhone and not sent yet.
    public var waiting: Int
    /// `blocked` because iOS does not let Beebeeb read the photos.
    public var noAccess: Bool
    public init(phase: Phase = .off, done: Int = 0, total: Int = 0, failed: Int = 0, current: String? = nil, lastBackup: Date? = nil,
                blocked: String? = nil, contacts: Category? = nil, calendar: Category? = nil, waitingForApp: Bool = false,
                waiting: Int = 0, noAccess: Bool = false) {
        self.phase = phase; self.done = done; self.total = total; self.failed = failed; self.current = current
        self.lastBackup = lastBackup; self.blocked = blocked; self.contacts = contacts; self.calendar = calendar; self.waitingForApp = waitingForApp
        self.waiting = waiting; self.noAccess = noAccess
    }
}

/// How the backup is doing: photos, contacts and calendar together. Decided once, in `BackupService.summary`; every
/// screen that shows a backup state reads that, so none says it is fine while another does not.
public enum BackupSummary: Hashable, Sendable {
    case off, noAccess, blocked, paused, waitingForWifi, scanning, failed, waiting, done
    /// `left` photos; 0 while it is contacts or calendar.
    case uploading(left: Int)

    public var title: String {
        switch self {
        case .off: "Photo backup is off"
        case .noAccess: "Paused · no access to Photos"
        case .blocked: "Not backing up"
        case .paused: "Paused"
        case .waitingForWifi: "Waiting for Wi-Fi"
        case .scanning: "Looking for new photos"
        case .failed: "Some items couldn't back up"
        case .waiting: "Waiting to back up"
        case .done: "All backed up"
        case .uploading(0): "Backing up"
        case .uploading(let left): "Backing up \(left.formatted()) \(left == 1 ? "photo" : "photos")"
        }
    }
}

public struct BackupSettings: Hashable, Sendable {
    /// What the contacts and calendar copies do not hold.
    public static let copiesLeaveOut = "Contact photos, contact notes and event guests are not saved. Repeating events are saved as separate events, up to two years ahead."
    public var photos: Bool
    public var contacts: Bool
    public var calendar: Bool
    public var videos: Bool
    public var wifiOnly: Bool
    /// nil = all photos.
    public var albums: [String]?
    /// Keep the backup key usable while the app is locked.
    public var whileLocked: Bool
    /// The person paused backup: nothing new is sent until they resume.
    public var paused: Bool
    public init(photos: Bool = false, contacts: Bool = false, calendar: Bool = false, videos: Bool = true, wifiOnly: Bool = true,
                albums: [String]? = nil, whileLocked: Bool = false, paused: Bool = false) {
        self.photos = photos; self.contacts = contacts; self.calendar = calendar; self.videos = videos
        self.wifiOnly = wifiOnly; self.albums = albums; self.whileLocked = whileLocked; self.paused = paused
    }
}

public struct BackupAlbum: Identifiable, Hashable, Sendable {
    public var id: String
    public var name: String
    public var count: Int
    public init(id: String, name: String, count: Int) { self.id = id; self.name = name; self.count = count }
}

public struct BackupInsights: Hashable, Sendable {
    public struct Day: Identifiable, Hashable, Sendable {
        public var day: Date
        public var count: Int
        public var bytes: Int64
        public var id: Date { day }
        public init(day: Date, count: Int, bytes: Int64) { self.day = day; self.count = count; self.bytes = bytes }
    }
    public struct Failure: Identifiable, Hashable, Sendable {
        public var id: String
        public var name: String
        public var reason: String
        public init(id: String, name: String, reason: String) { self.id = id; self.name = name; self.reason = reason }
    }
    public var onDevice: Int
    public var backedUp: Int
    public var waiting: Int
    public var localMissing: Int
    public var bytes: Int64
    public var lastScan: Date?
    public var lastVerified: Date?
    public var recent: [Day]
    public var failures: [Failure]
    public init(onDevice: Int, backedUp: Int, waiting: Int, localMissing: Int = 0, bytes: Int64, lastScan: Date? = nil,
                lastVerified: Date? = nil, recent: [Day] = [], failures: [Failure] = []) {
        self.onDevice = onDevice; self.backedUp = backedUp; self.waiting = waiting; self.localMissing = localMissing; self.bytes = bytes
        self.lastScan = lastScan; self.lastVerified = lastVerified; self.recent = recent; self.failures = failures
    }
}

/// The line under the Photos title: "12,430 photos · 842 videos · 216 GB".
public struct PhotoTotals: Hashable, Sendable {
    public var photos: Int
    public var videos: Int
    public var bytes: Int64
    public init(photos: Int, videos: Int, bytes: Int64) { self.photos = photos; self.videos = videos; self.bytes = bytes }
}

/// One device's folder under Backups.
public struct BackupDevice: Identifiable, Hashable, Sendable {
    public enum Kind: Hashable, Sendable { case phone, tablet, computer, other }
    /// Its folder: `children(of:)` lists what it backs up.
    public var id: FileID
    public var name: String
    public var kind: Kind
    public var thisDevice: Bool
    /// nil = not known.
    public var signedIn: Bool?
    public var photos: Int?
    public var bytes: Int64?
    public var lastBackup: Date?
    public init(id: FileID, name: String, kind: Kind = .other, thisDevice: Bool = false, signedIn: Bool? = nil,
                photos: Int? = nil, bytes: Int64? = nil, lastBackup: Date? = nil) {
        self.id = id; self.name = name; self.kind = kind; self.thisDevice = thisDevice; self.signedIn = signedIn
        self.photos = photos; self.bytes = bytes; self.lastBackup = lastBackup
    }
}

/// Mail Backup as the iPhone sees it. A Mac runs it.
public struct MailBackup: Hashable, Sendable {
    public var on: Bool
    /// Its folder, also the kept one after turning off.
    public var folder: FileID?
    public var bytes: Int64
    public var lastBackup: Date?
    public init(on: Bool, folder: FileID? = nil, bytes: Int64 = 0, lastBackup: Date? = nil) {
        self.on = on; self.folder = folder; self.bytes = bytes; self.lastBackup = lastBackup
    }
}
