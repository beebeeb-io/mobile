import AVFoundation

public enum UploadSource: Sendable {
    case file(URL), photo(assetID: String), data(Data, name: String)
    /// Fetched when its turn comes: a copy in a folder of its own, which goes once it is queued. `name` shows until then.
    case picked(name: String, load: @Sendable () async throws -> URL)
}
public enum UploadState: Hashable, Sendable { case waiting, waitingForWifi, preparing, sending, paused, failed(DriveError), done }
public enum ConflictChoice: Sendable { case keepBoth, overwrite, skip }

public struct UploadItem: Identifiable, Hashable, Sendable {
    public var id: String
    public var name: String
    public var folder: FileID?
    public var progress: Double
    public var state: UploadState
    public var size: Int64?
    /// Why it waits, ready to show; nil = only for its turn.
    public var reason: String?
    public init(id: String, name: String, folder: FileID?, progress: Double = 0, state: UploadState = .waiting, size: Int64? = nil,
                reason: String? = nil) {
        self.size = size; self.reason = reason; self.id = id; self.name = name; self.folder = folder; self.progress = progress; self.state = state
    }
}

public struct UploadConflict: Identifiable, Hashable, Sendable {
    public var id: String
    public var name: String
    public var folder: FileID?
    public var newSize: Int64?
    public var existingSize: Int64?
    public var newDate: Date?
    public var existingDate: Date?
    /// The device that made the existing file.
    public var existingDevice: String?
    public init(id: String, name: String, folder: FileID?, newSize: Int64? = nil, existingSize: Int64? = nil,
                newDate: Date? = nil, existingDate: Date? = nil, existingDevice: String? = nil) {
        self.newDate = newDate; self.existingDate = existingDate; self.existingDevice = existingDevice
        self.id = id; self.name = name; self.folder = folder; self.newSize = newSize; self.existingSize = existingSize
    }
}

public struct TextDocument: Identifiable, Hashable, Sendable {
    public var id: FileID
    public var text: String
    public var baseVersion: String?
    public var kind: FileKind
    public var editable: Bool
    public var versionNumber: Int?
    /// Set when `text` is only the start of a longer file.
    public var totalLines: Int?
    /// Why the file cannot be edited (DI-1527); nil = it can, or `FileItem.readOnly` says why not.
    /// `.binary` and `.notUTF8` come with an empty `text`.
    public enum ReadOnlyReason: Hashable, Sendable { case tooLarge, binary, notUTF8 }
    public var readOnlyReason: ReadOnlyReason?
    public init(id: FileID, text: String, baseVersion: String?, kind: FileKind, editable: Bool, versionNumber: Int? = nil,
                totalLines: Int? = nil, readOnlyReason: ReadOnlyReason? = nil) {
        self.readOnlyReason = readOnlyReason
        self.versionNumber = versionNumber; self.totalLines = totalLines
        self.id = id; self.text = text; self.baseVersion = baseVersion; self.kind = kind; self.editable = editable
    }
}

public struct ArchiveEntry: Identifiable, Hashable, Sendable {
    public var path: String
    public var name: String
    public var isFolder: Bool
    public var size: Int64
    public var modified: Date?
    public var id: String { path }
    /// The archive wants a password for it.
    public var encrypted: Bool
    /// Why taking out leaves it behind (a link, an unsafe name, too large), ready to show.
    public var refused: String?
    public init(path: String, name: String, isFolder: Bool, size: Int64, modified: Date? = nil, encrypted: Bool = false,
                refused: String? = nil) {
        self.encrypted = encrypted; self.refused = refused
        self.path = path; self.name = name; self.isFolder = isFolder; self.size = size; self.modified = modified
    }
}

public enum PreviewContent: Sendable {
    case image(Data), stream(AVURLAsset), file(URL), text(TextDocument), archive([ArchiveEntry]), unsupported
}

/// The rows of Details for a photo or video. Each is nil when the file does not say.
public struct MediaInfo: Hashable, Sendable {
    public var taken: Date?
    /// The device it was backed up from.
    public var from: String?
    public var camera: String?
    public var lens: String?
    /// Ready to show: "ISO 100 · 1/500 s · f/4".
    public var exposure: String?
    public var focalLength: String?
    public var width: Int?
    public var height: Int?
    /// Ready to show: "4K HEIC", or the camera's own preview of a RAW.
    public var preview: String?
    public var previewBytes: Int64?
    public init(taken: Date? = nil, from: String? = nil, camera: String? = nil, lens: String? = nil, exposure: String? = nil,
                focalLength: String? = nil, width: Int? = nil, height: Int? = nil, preview: String? = nil, previewBytes: Int64? = nil) {
        self.taken = taken; self.from = from; self.camera = camera; self.lens = lens; self.exposure = exposure
        self.focalLength = focalLength; self.width = width; self.height = height; self.preview = preview; self.previewBytes = previewBytes
    }
}
