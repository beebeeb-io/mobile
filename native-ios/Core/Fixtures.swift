import Foundation

/// The content of the frames, for previews and stand-ins.
public enum Fixtures {
    private static func day(_ s: String) -> Date { ISO8601DateFormatter().date(from: s) ?? .now }
    private static let gb: Int64 = 1_000_000_000

    public static let folder = FileItem(id: "documents", name: "Documents", isFolder: true, modified: day("2026-11-07T16:42:00Z"),
                                        kind: .folder, itemCount: 48)
    public static let backupsFolder = FileItem(id: "backups", name: "Backups", isFolder: true, kind: .folder, isBackupsRoot: true)
    public static let trashed = FileItem(id: "quote", name: "Quote 2025.pdf", size: 1_200_000, kind: .pdf, trashed: day("2026-11-01T10:00:00Z"))
    public static let mailFolder = FileItem(id: "mail", name: "beebeeb Mail Backup", isFolder: true, kind: .folder, managedBy: "mail_backup")
    public static let video = FileItem(id: "tram", name: "Tram 28.mov", size: 82_000_000, kind: .video, duration: 24)
    public static let trashSummary = TrashSummary(count: 12, bytes: 240_000_000)
    public static let trashProgress = TrashProgress(done: 5, total: 12)
    public static let firstLoad = FirstLoad(done: 18_240, total: 40_112, secondsLeft: 60, thumbnailsWaitingForWifi: true)
    public static let syncProblems = [
        SyncProblem(id: "1", name: "Budget 2026.xlsx", reason: "Name is already in use", kind: .excel),
        SyncProblem(id: "2", name: "Contract draft.pdf", reason: "Changed while offline",
                    conflict: .init(mine: .init(date: day("2026-11-08T09:12:00Z"), size: 1_200_000),
                                    theirs: .init(device: "Anna's iPad", date: day("2026-11-08T08:50:00Z"), size: 1_300_000)), kind: .pdf),
        SyncProblem(id: "3", name: "Tram 28.mov", reason: "Couldn't reach Beebeeb", kind: .video),
    ]
    public static let mediaInfo = MediaInfo(taken: day("2026-11-08T14:20:00Z"), from: "Anna's iPhone", camera: "Sony A7R V",
                                            lens: "35 mm", width: 9504, height: 6336, preview: "4K HEIC", previewBytes: 1_000_000)
    public static let photoTotals = PhotoTotals(photos: 12_430, videos: 842, bytes: 216 * gb)
    public static let backupDevices = [
        BackupDevice(id: "iphone", name: "Anna's iPhone", kind: .phone, thisDevice: true, signedIn: true, photos: 12_418),
        BackupDevice(id: "ipad", name: "Anna's iPad", kind: .tablet, signedIn: true, photos: 4_120, bytes: 38 * gb,
                     lastBackup: day("2026-10-19T08:00:00Z")),
        BackupDevice(id: "mac", name: "Anna's MacBook Pro", kind: .computer, signedIn: true, bytes: 9_800_000_000),
        BackupDevice(id: "old", name: "Old iPhone", kind: .phone, signedIn: false),
    ]
    public static let mailBackup = MailBackup(on: true, folder: "mail", bytes: 6_200_000_000, lastBackup: day("2026-11-08T08:40:00Z"))
    public static let safetyNumber = SafetyNumber(groups: ["04817", "55260", "19384", "70912", "36645", "82019",
                                                           "47730", "10586", "93421", "26078", "58193", "61402"])
    public static let speed = SpeedSummary(date: day("2026-11-08T09:12:00Z"), onWifi: true, latency: 24, latencyMin: 19, latencyMax: 31,
                                           jitter: 4, download: 11_750_000, upload: 4_400_000, encryption: 412_000_000)
    public static let downloadLimit = DownloadLimit(limit: 5 * gb, range: gb...(93 * gb), used: 1_800_000_000)
    public static let filesStatus = FilesAppStatus()
    public static let twoStep = TwoStepStatus(on: true, added: day("2026-03-14T10:00:00Z"), lastUsed: day("2026-11-07T09:00:00Z"),
                                              codesLeft: 6, codesTotal: 8)
    public static let security = SecurityOverview(passwordChanged: day("2026-06-02T10:00:00Z"), twoStepOn: true, sessions: 4)
    public static let checkup = [CheckupFactor(key: "email_verified", done: true), CheckupFactor(key: "two_factor_enabled", done: true),
                                 CheckupFactor(key: "all_devices_recognized", done: true)]
    public static let activity = [AccountEvent(id: "1", what: "Signed in", at: day("2026-11-08T09:12:00Z"), country: "DE",
                                               device: "Anna's iPhone")]
    public static let passwordVerdict = PasswordVerdict(strong: true, text: "Strong.")
    public static let deviceSignIn = DeviceSignInCode(code: "K7QM-4WTD", link: URL(string: "https://app.beebeeb.io/link")!,
                                                      expires: day("2026-11-08T09:17:00Z"), deviceName: "Anna's iPhone")
    public static let approval = ApprovalRequest(code: "K7QM-4WTD", country: "DE", address: "203.0.113.24",
                                                 requested: day("2026-11-08T09:12:00Z"), device: "Anna's MacBook Pro", app: "Drive", os: "macOS")
}
