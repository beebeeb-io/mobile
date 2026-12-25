import CoreGraphics
import Foundation

public enum SharedFolderNote: Hashable, Sendable {
    case readOnly
    /// Its key does not open here: no file in it has a name.
    case unreadable
}

@MainActor public protocol FilesService: AnyObject {
    /// Folders that changed (nil = My files). Each read is a new stream.
    var changes: AsyncStream<FileID?> { get }
    var syncState: SyncState { get }
    /// The natural order of `sort` is A to Z, newest first, largest first, kind A to Z; `reversed` turns it round.
    func children(of folder: FileID?, sort: FileSort, reversed: Bool, after: String?) async throws -> Page<FileItem>
    /// The newest files of the whole drive, newest first.
    func recent() async throws -> [FileItem]
    /// Asks Face ID or the password for a locked item; false = cancelled. Until it succeeds, reading the item throws `.locked`.
    func unlock(_ id: FileID) async throws -> Bool
    func refresh(folder: FileID?) async throws
    /// An empty query lists what the filter allows.
    func search(_ query: String, filter: SearchFilter, after: String?) async throws -> Page<FileItem>
    func item(_ id: FileID) async throws -> FileItem
    /// The folders above the item, top first, without the item itself.
    func path(_ id: FileID) async throws -> [FileItem]
    /// What to say above a folder somebody else shares with this account; nil for the person's own.
    func sharedWithMe(_ folder: FileID) -> SharedFolderNote?
    func pins() async throws -> [FileItem]
    /// `trail`, here and in the calls below: the folders the person tapped their way through to the folder it goes into,
    /// that one last (`Router.trail`, `FolderPick.trail`). Members of the nearest shared folder in it can open what is put there.
    func newFolder(_ name: String, in folder: FileID?, trail: [FileID]) async throws -> FileItem
    func rename(_ id: FileID, to name: String) async throws
    func move(_ ids: [FileID], to folder: FileID?, trail: [FileID]) async throws
    /// `trail`: of the folder the file was shown in.
    func duplicate(_ id: FileID, trail: [FileID]) async throws
    func setPinned(_ id: FileID, _ on: Bool) async throws
    func setLocked(_ id: FileID, _ on: Bool) async throws
    func setOffline(_ id: FileID, _ on: Bool) async throws
    func trash(_ ids: [FileID]) async throws
    func trashed(after: String?) async throws -> Page<FileItem>
    func restore(_ ids: [FileID]) async throws
    func deleteForever(_ ids: [FileID]) async throws
    func emptyTrash() async throws
    func details(_ id: FileID) async throws -> FileDetails
    func restoreVersion(_ id: FileID, _ versionID: String) async throws
    func thumbnail(_ id: FileID, _ size: ThumbSize) async throws -> Data?
    /// A small blurred square to stretch over the place of the thumbnail until that is there, nil = none.
    func placeholder(_ id: FileID) async -> CGImage?
    func exportCopy(_ ids: [FileID], zip: Bool) async throws -> [URL]
    /// The copies of `exportCopy` or `exportVersion` that are done with.
    func discardCopies(_ urls: [URL])
    var firstLoad: FirstLoad? { get }
    /// Set while Trash is being emptied.
    var emptying: TrashProgress? { get }
    func trashSummary() async throws -> TrashSummary
    /// As `children(of:sort:reversed:after:)`; false mixes folders in with the files.
    func children(of folder: FileID?, sort: FileSort, reversed: Bool, foldersFirst: Bool, after: String?) async throws -> Page<FileItem>
    /// Everything kept available offline.
    func offlineItems() async throws -> [FileItem]
    /// How far an item is kept on this iPhone, as `changes` reports it.
    func offline(_ id: FileID) -> OfflineState
    /// A readable copy of an earlier version.
    func exportVersion(_ id: FileID, _ versionID: String) async throws -> URL
    func syncProblems() async throws -> [SyncProblem]
    /// nil = all of them.
    func retrySync(_ id: String?) async throws
    /// `.overwrite` keeps this iPhone's version, `.skip` the other one.
    func resolveSync(_ id: String, _ choice: ConflictChoice) async throws
}

public extension FilesService {
    func discardCopies(_ urls: [URL]) {}
    func sharedWithMe(_ folder: FileID) -> SharedFolderNote? { nil }
    func placeholder(_ id: FileID) async -> CGImage? { nil }
    func children(of folder: FileID?, sort: FileSort, after: String?) async throws -> Page<FileItem> {
        try await children(of: folder, sort: sort, reversed: false, after: after)
    }
}

public extension FilesService {
    /// Something changed, for who does not care where: changes that wait count as one.
    var anyChange: AsyncStream<Void> {
        let all = changes
        let (stream, continuation) = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let task = Task { for await _ in all { continuation.yield() }; continuation.finish() }
        continuation.onTermination = { _ in task.cancel() }
        return stream
    }
}

/// Also takes in, by itself, the files an older install left waiting from the share sheet.
@MainActor public protocol TransfersService: AnyObject {
    var items: [UploadItem] { get }
    var conflicts: [UploadConflict] { get }
    /// `conflicts` is filled by the time this returns. A `.file` URL may be security-scoped. `trail` as in
    /// `FilesService.newFolder`.
    func add(_ sources: [UploadSource], to folder: FileID?, trail: [FileID]) async throws
    /// `base` if no item in the folder has it, else core's keep-both name for it.
    func freeName(_ base: String, in folder: FileID?) async throws -> String
    /// `folder`, or nil (Files itself) when it is in Trash or gone. Throws when the server cannot be asked.
    func usable(_ folder: FileID?) async throws -> FileID?
    func newText(_ name: String, _ kind: FileKind, in folder: FileID?, trail: [FileID]) async throws -> FileItem
    func pause(_ id: String) async throws
    func resume(_ id: String) async throws
    func cancel(_ id: String) async throws
    func retry(_ id: String) async throws
    func drop(_ id: String) async throws
    func resolve(_ id: String, _ choice: ConflictChoice, all: Bool) async throws
    /// Before a sign-out: sends what members of shared folders still need to open what was added, for a few seconds at
    /// most, and answers how many items still wait. 0 when that cannot be known.
    func sendWaitingKeys() async -> Int
}

@MainActor public protocol PreviewService: AnyObject {
    /// Download and decrypt progress (0 to 1) of what is being opened.
    var progress: [FileID: Double] { get }
    /// Pictures `open` gave smaller than the file; `openOriginal` gives the file itself.
    var reduced: Set<FileID> { get }
    func open(_ id: FileID) async throws -> PreviewContent
    func openOriginal(_ id: FileID) async throws -> PreviewContent
    func close(_ id: FileID)
    func prefetch(_ ids: [FileID])
    /// Throws `.conflict` when the file changed since `baseVersion`.
    func saveText(_ document: TextDocument) async throws -> TextDocument
    /// The version a save made here became once it was sent: not one of somebody else.
    func sentVersion(_ id: FileID) -> String?
    /// What was typed and not saved, kept encrypted on this iPhone until it is saved or discarded; nil removes it.
    func keepDraft(_ draft: TextDocument?, of id: FileID)
    func draft(of id: FileID) -> TextDocument?
    func extract(_ entry: ArchiveEntry, from id: FileID, to folder: FileID?, trail: [FileID]) async throws
    func openEntry(_ entry: ArchiveEntry, from id: FileID) async throws -> URL
    /// Takes everything out, keeping the archive's folders; core's limits are checked before anything is written.
    func extractAll(from id: FileID, to folder: FileID?, trail: [FileID]) async throws
    /// What the file itself says: camera, size in pixels, where it came from.
    func mediaInfo(_ id: FileID) async throws -> MediaInfo
}
