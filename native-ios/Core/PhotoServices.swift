import Foundation

@MainActor public protocol PhotosService: AnyObject {
    var changes: AsyncStream<Void> { get }
    var rebuildState: RebuildState { get }
    /// Set while the library is still being listed, or could not be listed whole.
    var listingNotice: PhotoListingNotice? { get }
    func sections(_ source: PhotoSource) async throws -> [PhotoSection]
    func photos(_ section: PhotoSection, from source: PhotoSource, after: String?) async throws -> Page<FileItem>
    /// The Drive folders that show in Photos.
    func sources() async throws -> [FileID]
    func setSources(_ folders: [FileID]) async throws
    /// The camera roll backups that show in Photos, for the whole account.
    func cameraRoll() async throws -> CameraRoll
    func setCameraRoll(_ cameraRoll: CameraRoll) async throws
    func previewSettings() async throws -> PreviewSettings
    func apply(_ settings: PreviewSettings) async throws
    func rebuild() async throws
    /// Stops a running apply or rebuild; what is made stays.
    func stopRebuild()
    func clear() async throws
    /// nil = with the saved settings.
    func compare(_ id: FileID, as settings: PreviewSettings?) async throws -> (original: Data, preview: Data)
    func usage(of settings: PreviewSettings) async throws -> PreviewUsage
    /// Room for previews on this iPhone; lowering it trims at once.
    func setCacheLimit(_ bytes: Int64) async throws
    func totals(_ source: PhotoSource) async throws -> PhotoTotals
}

public extension PhotosService {
    func sections() async throws -> [PhotoSection] { try await sections(.all) }
    func photos(_ section: PhotoSection, after: String?) async throws -> Page<FileItem> { try await photos(section, from: .all, after: after) }
    func compare(_ id: FileID) async throws -> (original: Data, preview: Data) { try await compare(id, as: nil) }
}

@MainActor public protocol BackupService: AnyObject {
    var status: BackupStatus { get }
    var settings: BackupSettings { get }
    func update(_ settings: BackupSettings) async throws
    func albums() async throws -> [BackupAlbum]
    /// `force` allows mobile data for this run, nothing else.
    func runNow(force: Bool) async throws
    /// Replaces a contacts or calendar backup that was refused (`Category.fix` `.anyway`), with the network it is allowed.
    func replaceRefused(_ category: BackupStatus.Kind) async throws
    func insights() async throws -> BackupInsights
    func retryFailed() async throws
    func exportLog() async throws -> URL
    func requestGuide(_ app: String) async throws
    /// The devices with a folder under Backups.
    func devices() async throws -> [BackupDevice]
    /// nil = this account never had Mail Backup.
    func mailBackup() async throws -> MailBackup?
    func turnOffMailBackup(moveToTrash: Bool) async throws
    /// One item of `insights().failures`.
    func retry(_ failureID: String) async throws
    /// Stops sending after the item on its way, or starts again.
    func setPaused(_ on: Bool) async
}

public extension BackupService {
    /// Services without a pause (fixtures) have nothing to stop.
    func setPaused(_ on: Bool) async {}

    /// `.done` only when the library was looked through, nothing waits and nothing that is on failed.
    var summary: BackupSummary {
        let s = status
        switch s.phase {
        case .blocked: return s.noAccess ? .noAccess : .blocked
        case .paused: return .paused
        case .waitingForWifi: return .waitingForWifi
        case .scanning: return .scanning
        case .uploading: return .uploading(left: max(s.total - s.done, 0))
        case .idle where s.failed > 0: return .failed
        case .idle, .off: break
        }
        if others.contains(where: \.failing) { return .failed }
        if others.contains(where: \.waitingForWifi) { return .waitingForWifi }
        if others.contains(where: \.running) { return .uploading(left: 0) }
        if s.phase == .off { return .off }
        return restIsBackedUp ? .done : .waiting
    }

    /// Everything but the photos in `status.failed` is backed up.
    var restIsBackedUp: Bool {
        status.phase == .idle && status.waiting == 0 && !status.waitingForApp
            && !others.contains { $0.failing || $0.waiting || $0.running }
    }

    private var others: [BackupStatus.Category] {
        [settings.contacts ? status.contacts : nil, settings.calendar ? status.calendar : nil].compactMap(\.self)
    }
}
