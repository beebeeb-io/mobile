import Foundation

@MainActor public protocol SettingsService: AnyObject {
    var theme: AppTheme { get set }
    var viewMode: ViewMode { get set }
    /// false = this iPhone has no Face ID and no passcode, so there is no app lock to offer.
    var canLock: Bool { get }
    /// The two lock settings ask nothing: the App lock page asks Face ID or the passcode before it turns the lock off or
    /// lengthens the delay.
    var lockOn: Bool { get set }
    /// Seconds away before the app locks.
    var lockDelay: Int { get set }
    var notifications: NotificationSettings { get }
    var thumbnailJob: ThumbnailJob { get }
    var photoLoading: PhotoLoading { get set }
    var firstRun: FirstRunState { get set }
    func startThumbnailJob() async throws
    func pauseThumbnailJob() async throws
    func locations() async throws -> [StorageLocation]
    func cacheUse() async throws -> [CacheUse]
    func clear(_ kind: CacheKind) async throws
    func speedTest() async throws -> AsyncStream<SpeedResult>
    func usage() async throws -> [UsageSlice]
    /// Columns of the photo grid: 3, 4, 5 or 7.
    var photoColumns: Int { get set }
    /// Up to 10, newest first, on this iPhone only.
    var recentSearches: [String] { get set }
    /// nil = this folder was never set.
    func folderView(_ folder: FileID?) -> FolderView?
    func setFolderView(_ folder: FileID?, _ view: FolderView)
    func downloadLimit() async throws -> DownloadLimit
    func setDownloadLimit(_ bytes: Int64) async throws
    func lastSpeedTest() async throws -> SpeedSummary?
    /// As `speedTest()`, with the upload also on mobile data.
    func speedTest(includeUpload: Bool) async throws -> AsyncStream<SpeedResult>
    /// Sets `notifications` and throws when the server did not take it, so the switch can go back.
    func saveNotifications(_ new: NotificationSettings) async throws
}

@MainActor public protocol SystemService: AnyObject {
    /// Beebeeb inside Files.
    var filesLocation: Bool { get }
    var routes: AsyncStream<Route> { get }
    var announcement: Announcement? { get }
    var online: Bool { get }
    func setFilesLocation(_ on: Bool) async throws
    func permission(_ permission: Permission) async throws -> PermissionState
    func ask(_ permission: Permission) async throws -> PermissionState
    func openSettings()
    /// iOS's picker for which photos a `.limited` app may read.
    func pickMorePhotos() async throws
    /// true once after the Files app asked for an unlock: the person can go back to Files.
    func takeFilesUnlockRequest() -> Bool
    /// That request waits to be taken.
    var filesAsked: Bool { get }
    /// Copies, and clears the clipboard by itself.
    func copySecret(_ text: String)
    /// Free room on this iPhone, nil = not known.
    var freeSpace: Int64? { get }
    var onMobileData: Bool { get }
    /// The build of the encryption core, for About.
    var coreVersion: String? { get }
    func filesStatus() async throws -> FilesAppStatus
    /// Beebeeb was added to Files and is switched off there (DI-0206b).
    var filesLocationOff: Bool { get }
}
