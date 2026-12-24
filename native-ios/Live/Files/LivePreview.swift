import AVFoundation
import DriveCore
import Foundation
import ImageIO

/// Opening a file: core downloads, reads ranges and lists archives; readable copies go under `FileCore.cache`.
@MainActor @Observable final class LivePreview: PreviewService {
    let reduced: Set<FileID> = []
    var progress: [FileID: Double] { core.progress }

    @ObservationIgnored private let c: LiveContext
    @ObservationIgnored private let core: FileCore
    @ObservationIgnored private var loaders: [FileID: StreamLoader] = [:]
    /// Core's archive service: one per temporary folder.
    @ObservationIgnored private var service: ArchiveServiceHandle?
    @ObservationIgnored private var archives: [FileID: UInt64] = [:]
    /// Each listed entry's number in core's listing, by path.
    @ObservationIgnored private var entries: [FileID: [String: UInt32]] = [:]
    /// The one readable copy of a kept video or sound, for the player and its details alike.
    @ObservationIgnored private var copies: [FileID: Task<URL, Error>] = [:]
    /// What a player has open, until `close`.
    @ObservationIgnored private var playing: Set<FileID> = []
    /// The text files opened, for a save when the server cannot be asked.
    @ObservationIgnored private var texts: [FileID: FileItem] = [:]
    /// Pictures put in core's cache for the pages next to the one shown.
    @ObservationIgnored private var ahead: [FileID: Task<Void, Never>] = [:]
    /// The pictures the last round asked for.
    @ObservationIgnored private var last: [FileID] = []

    init(_ c: LiveContext) {
        self.c = c
        core = .of(c)
        c.onClose { [weak self] in
            guard let self else { return }
            copies.values.forEach { $0.cancel() }
            ahead.values.forEach { $0.cancel() }
            (loaders, service, archives, entries, copies, playing, ahead, last) = ([:], nil, [:], [:], [:], [], [:], [])
        }
        c.onSignOut("unsaved text") { [weak self] in
            self?.texts = [:]
            if FileManager.default.fileExists(atPath: Self.drafts.path) { try FileManager.default.removeItem(at: Self.drafts) }
        }
    }

    private static func folder(_ id: FileID) -> URL { FileCore.cache.appending(path: "open/\(id)", directoryHint: .isDirectory) }
    private static func tooLarge() -> DriveError { DriveError(kind: .tooLarge, text: "This file is too large to preview here.") }

    /// ImageIO reads the type of a picture in the file's first bytes.
    private nonisolated static func imageIOKnows(_ url: URL) -> Bool {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil) else { return false }
        return CGImageSourceGetType(source) != nil
    }

    /// AVFoundation can play it.
    private nonisolated static func playable(_ url: URL) async -> Bool {
        (try? await AVURLAsset(url: url).load(.isPlayable)) ?? false
    }

    /// AVFoundation opens no Matroska, WebM or Windows Media, whatever is inside: today's app's own list.
    private nonisolated static func plays(_ name: String, _ mime: String?) -> Bool {
        let type = (mime ?? "").split(separator: ";").first.map { $0.trimmingCharacters(in: .whitespaces).lowercased() } ?? ""
        return !["mkv", "webm", "wmv"].contains((name as NSString).pathExtension.lowercased())
            && !["video/x-matroska", "video/matroska", "video/webm", "video/x-ms-wmv"].contains(type)
    }

    /// The extension iOS needs to open this file, read from its first bytes; nil = ImageIO's or unknown.
    private nonisolated static func found(_ url: URL) -> String? {
        guard let handle = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? handle.close() }
        guard let read = try? handle.read(upToCount: 64) else { return nil }
        let head = [UInt8](read)
        func at(_ offset: Int, _ text: String) -> Bool { head.dropFirst(offset).starts(with: Array(text.utf8)) }
        if at(0, "%PDF") { return "pdf" }
        if at(4, "ftyp") {
            let brand = String(decoding: head.dropFirst(8).prefix(4), as: UTF8.self)
            if ["heic", "heix", "heim", "heis", "hevc", "hevx", "mif1", "msf1", "avif", "avis", "crx "].contains(brand) { return nil }
            return brand == "qt  " ? "mov" : brand.hasPrefix("M4A") || brand.hasPrefix("M4B") ? "m4a" : brand.hasPrefix("3g") ? "3gp" : "mp4"
        }
        if ["moov", "mdat", "wide", "free", "skip"].contains(where: { at(4, $0) }) { return "mov" }
        if at(0, "RIFF") { return at(8, "WAVE") ? "wav" : at(8, "AVI ") ? "avi" : nil }
        if at(0, "fLaC") { return "flac" }
        if at(0, "caff") { return "caf" }
        if head.count > 1, head[0] == 0xFF, head[1] & 0xF6 == 0xF0 { return "aac" }
        if at(0, "ID3") || head.count > 1 && head[0] == 0xFF && head[1] & 0xE0 == 0xE0 { return "mp3" }
        return nil
    }

    /// The same temporary copy under a name with that extension: AVFoundation and QuickLook go by it.
    private nonisolated static func typed(_ url: URL, _ ext: String) -> URL {
        if url.pathExtension.lowercased() == ext { return url }
        let to = url.deletingLastPathComponent().appending(path: "file.\(ext)")
        return (try? FileManager.default.moveItem(at: url, to: to)) == nil ? url : to
    }

    /// The bytes decide. PDF comes first: ImageIO may call one a picture.
    private nonisolated static func looked(_ url: URL) async throws -> PreviewContent {
        let ext = found(url)
        if ext == "pdf" { return .file(typed(url, "pdf")) }
        if ext == nil, imageIOKnows(url) { return .image(try Data(contentsOf: url, options: .mappedIfSafe)) }
        let named = ext.map { typed(url, $0) } ?? url
        if await playable(named) { return .file(named) }
        // A brand not listed in `found` can still be a picture.
        return imageIOKnows(named) ? .image(try Data(contentsOf: named, options: .mappedIfSafe)) : .unsupported
    }

    private func readable(_ id: FileID) async throws -> (url: URL, data: FileData?) {
        try await core.readable(id, in: Self.folder(id))
    }

    private func copy(_ id: FileID) async throws -> URL {
        if let task = copies[id] { return try await task.value }
        let task = Task {
            let url = try await readable(id).url
            // Closed meanwhile: nothing else would remove it.
            if Task.isCancelled {
                try? FileManager.default.removeItem(at: url.deletingLastPathComponent())
                throw CancellationError()
            }
            return url
        }
        copies[id] = task
        do { return try await task.value } catch {
            if copies[id] == task { copies[id] = nil }
            throw error
        }
    }

    // MARK: Opening

    func open(_ id: FileID) async throws -> PreviewContent {
        try await core.gate(id)
        let item: FileItem
        var raw: String
        var mime: String?
        do {
            // `current` reads the record from the server: a name that could not be read is asked once more here.
            var data = try await core.current(id)
            if data.name.isEmpty, let again = try? await core.current(id) { data = again }
            raw = data.name
            mime = data.mimeType
            item = core.item(data)
        } catch {            // Offline and not read since the unlock: the copy on this iPhone still opens.
            guard core.hasCopy(id), let kept = core.keptItem(id),
                  [.offline, .unreachable, .signedOut].contains(DriveError(error).kind) else { throw error }
            item = kept
            raw = kept.name
        }
        switch item.kind {
        case .video, .audio:
            if item.kind == .video, !Self.plays(item.name, mime) { return .unsupported }
            playing.insert(id)
            if core.hasCopy(id) { return .file(try await copy(id)) }
            let h = try await core.handles()
            let file = try core.downloadData(try await core.get(id))
            let loader = StreamLoader(try await c.core { _ in try h.downloads.rangeReader(file: file) }, file, name: item.name)
            loaders[id] = loader
            return .stream(loader.asset(name: item.name))
        case .image, .raw, .svg:
            let url = try await readable(id).url
            // An image whose first bytes ImageIO does not know is looked at as a file: a video under an image name plays.
            if item.kind == .image, Self.found(url) == "pdf" || !Self.imageIOKnows(url) { return try await Self.looked(url) }
            return .image(try Data(contentsOf: url, options: .mappedIfSafe))
        case .pdf, .word, .excel, .powerpoint:
            return .file(try await readable(id).url)
        case .markdown, .code, .text, .html:
            return .text(try await text(item))
        case .zip, .archive:
            return .archive(try await list(item))
        case .other:
            // A file with no readable name or no extension is looked at before it is refused: the first bytes decide.
            let unnamed = raw.isEmpty || (raw as NSString).pathExtension.isEmpty
            guard unnamed else { return .unsupported }
            let url = try await readable(id).url
            return try await Self.looked(url)
        case .folder:
            return .unsupported
        }
    }

    func openOriginal(_ id: FileID) async throws -> PreviewContent { try await open(id) }

    func close(_ id: FileID) {
        loaders[id] = nil
        playing.remove(id)
        copies.removeValue(forKey: id)?.cancel()
        if let number = archives.removeValue(forKey: id) { service?.close(archiveId: number) }
        entries[id] = nil
        try? FileManager.default.removeItem(at: Self.folder(id))
    }

    /// Puts the neighbouring pictures in core's cache.
    func prefetch(_ ids: [FileID]) {
        // One round of grace: the photo just swiped to was in the round before, and its page now waits for that download.
        for (id, task) in ahead where !ids.contains(id) && !last.contains(id) { task.cancel(); ahead[id] = nil }
        last = ids
        // A kept file is here already; core's cache would hold a second, readable one.
        for id in ids where ahead[id] == nil && core.isOpen(id) && !core.hasCopy(id) {
            ahead[id] = Task {
                defer { if !Task.isCancelled { ahead[id] = nil } }
                guard let data = try? await core.get(id), !Task.isCancelled, core.item(data).kind == .image, data.sizeBytes < 30 << 20,
                      let h = try? await core.handles(), let file = try? core.downloadData(data) else { return }
                _ = try? await core.cached(file, h)
            }
        }
    }

    // MARK: What the file says

    private struct Stored: Decodable {
        let hasPreview: Bool?
        let previewFormat: String?
        let previewPx: Int?
        let previewBytes: Int64?
    }

    func mediaInfo(_ id: FileID) async throws -> MediaInfo {
        try await core.gate(id)
        let data = try await core.current(id)
        let kind = core.item(data).kind
        var info = MediaInfo()
        // A video is read only when it is already here: it is not fetched for its details.
        if kind == .image || kind == .raw {
            // Of its own: the page can close while this reads.
            let own = Self.folder("\(id)-\(UUID().uuidString)")
            defer { try? FileManager.default.removeItem(at: own) }
            Self.picture(try await core.readable(id, in: own).url, into: &info)
        } else if kind == .video, core.hasCopy(id) {
            try Task.checkCancellation()
            // No player has it open: it goes when this is done.
            defer { if !playing.contains(id) { close(id) } }
            try await Self.video(try await copy(id), into: &info)
        }
        info.from = await backupDevice(of: data)
        if let stored: Stored = try? await c.json("GET", "/api/v1/files/\(id)", nil), stored.hasPreview == true,
           let px = stored.previewPx, let format = stored.previewFormat {
            info.preview = "\(px == 3840 ? "4K" : "\(px) px") \(format.uppercased())"
            info.previewBytes = stored.previewBytes
        }
        return info
    }

    /// The device whose folder under Backups holds the file.
    private func backupDevice(of data: FileData) async -> String? {
        var chain: [FileData] = [], next = data.parentId
        while let parent = next, chain.count < 64, let folder = try? await core.known(parent) {
            chain.insert(folder, at: 0)
            next = folder.parentId
        }
        return chain.count > 1 && chain[0].systemRole == "backups_root" ? chain[1].name : nil
    }

    private static func picture(_ url: URL, into info: inout MediaInfo) {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let all = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any] else { return }
        let exif = all[kCGImagePropertyExifDictionary] as? [CFString: Any] ?? [:]
        let tiff = all[kCGImagePropertyTIFFDictionary] as? [CFString: Any] ?? [:]
        info.camera = camera(tiff[kCGImagePropertyTIFFMake] as? String, tiff[kCGImagePropertyTIFFModel] as? String)
        info.lens = exif[kCGImagePropertyExifLensModel] as? String
        var width = all[kCGImagePropertyPixelWidth] as? Int, height = all[kCGImagePropertyPixelHeight] as? Int
        // Stored on its side.
        if let orientation = all[kCGImagePropertyOrientation] as? Int, orientation > 4 { (width, height) = (height, width) }
        (info.width, info.height) = (width, height)
        var exposure: [String] = []
        if let iso = (exif[kCGImagePropertyExifISOSpeedRatings] as? [Int])?.first { exposure.append("ISO \(iso)") }
        if let time = exif[kCGImagePropertyExifExposureTime] as? Double, time > 0 {
            exposure.append(time < 1 ? "1/\(Int((1 / time).rounded())) s" : "\(time.formatted()) s")
        }
        if let f = exif[kCGImagePropertyExifFNumber] as? Double { exposure.append("f/\(f.formatted(.number.precision(.fractionLength(0...1))))") }
        info.exposure = exposure.isEmpty ? nil : exposure.joined(separator: " · ")
        info.focalLength = (exif[kCGImagePropertyExifFocalLength] as? Double).map {
            "\($0.formatted(.number.precision(.fractionLength(0...1)))) mm"
        }
        if let text = exif[kCGImagePropertyExifDateTimeOriginal] as? String {
            let format = DateFormatter()
            format.locale = Locale(identifier: "en_US_POSIX")
            format.dateFormat = "yyyy:MM:dd HH:mm:ss"
            if let offset = exif[kCGImagePropertyExifOffsetTimeOriginal] as? String {
                format.dateFormat += "xxx"
                info.taken = format.date(from: text + offset)
            } else {
                info.taken = format.date(from: text)
            }
        }
    }

    private static func video(_ url: URL, into info: inout MediaInfo) async throws {
        let asset = AVURLAsset(url: url)
        if let track = try await asset.loadTracks(withMediaType: .video).first {
            let (size, turn) = try await track.load(.naturalSize, .preferredTransform)
            let shown = size.applying(turn)
            (info.width, info.height) = (Int(abs(shown.width)), Int(abs(shown.height)))
        }
        info.taken = try await asset.load(.creationDate)?.load(.dateValue)
        let metadata = try await asset.load(.commonMetadata)
        func text(_ key: AVMetadataIdentifier) async -> String? {
            guard let item = AVMetadataItem.metadataItems(from: metadata, filteredByIdentifier: key).first else { return nil }
            return try? await item.load(.stringValue)
        }
        info.camera = camera(await text(.commonIdentifierMake), await text(.commonIdentifierModel))
    }

    /// "Apple" + "iPhone 17" is one name; a model that already starts with its maker is not repeated.
    private static func camera(_ make: String?, _ model: String?) -> String? {
        guard let model else { return make }
        guard let make, !model.lowercased().hasPrefix(make.lowercased()) else { return model }
        return "\(make) \(model)"
    }

    // MARK: Text

    private func text(_ item: FileItem) async throws -> TextDocument {
        texts[item.id] = item
        // Core makes no new version of a file that somebody else sent.
        let mayEdit = !item.readOnly && (try? isForeignItemId(itemId: item.id)) != true
        // What was saved here and is still on its way is the newest there is; it stays on the version it was made from.
        if let saved = c.transfers?.waitingSave(item.id), let text = try? String(contentsOf: saved.url, encoding: .utf8) {
            return TextDocument(id: item.id, text: text, baseVersion: String(saved.base), kind: item.kind, editable: mayEdit)
        }
        let limits = previewLimits()
        guard item.size <= Int64(limits.textBytes) else { throw Self.tooLarge() }
        let copy = try await readable(item.id)
        let version = copy.data?.versionNumber
        let bytes = try Data(contentsOf: copy.url)
        guard let all = String(data: bytes, encoding: .utf8), !bytes.contains(0) else {
            return TextDocument(id: item.id, text: "", baseVersion: version.map(String.init), kind: item.kind, editable: false,
                                versionNumber: version.map(Int.init), readOnlyReason: bytes.contains(0) ? .binary : .notUTF8)
        }
        let whole = all.count <= Int(limits.textChars)
        return TextDocument(id: item.id, text: whole ? all : String(all.prefix(Int(limits.textChars))),
                            baseVersion: version.map(String.init), kind: item.kind,
                            editable: whole && copy.data != nil && mayEdit, versionNumber: version.map(Int.init),
                            totalLines: whole ? nil : all.split(omittingEmptySubsequences: false, whereSeparator: \.isNewline).count,
                            readOnlyReason: whole ? nil : .tooLarge)
    }

    /// A new version of the file, through the upload queue Transfers sends.
    func saveText(_ document: TextDocument) async throws -> TextDocument {
        let changed = DriveError(kind: .conflict, text: "This file was changed somewhere else.")
        let id = document.id
        guard let transfers = c.transfers else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        let remote: FileData
        do { remote = try await core.get(id) } catch let error as DriveError where [.offline, .unreachable].contains(error.kind) {
            // It waits on this iPhone, on the version it was made from: the server refuses it over a newer one.
            guard let item = texts[id], let base = document.baseVersion.flatMap(Int32.init) else { throw error }
            let number = transfers.sentSave(id) == base ? base + 1 : base
            var saved = document
            let done = try await transfers.save(Data(document.text.utf8), name: item.name, over: id, in: item.parent, base: number)
            saved.versionNumber = done.sent ? Int(done.base) + 1 : nil
            saved.baseVersion = String(done.sent ? done.base + 1 : done.base)
            return saved
        }
        if remote.isTrashed {
            transfers.asks(id, base: document.baseVersion.flatMap(Int32.init))
            throw DriveError(kind: .refused, text: "This file is in Trash. Save your text as a new file.")
        }
        // One version further can be this editor's own last save, sent after it was told that it waits.
        guard let number = remote.versionNumber, let base = document.baseVersion.flatMap(Int32.init),
              number == base || number == base + 1 && transfers.sentSave(id) == base else {
            // What is opened next is the newer version, not an earlier save of this editor that still waits.
            transfers.outdated(id, base: document.baseVersion.flatMap(Int32.init))
            throw changed
        }
        var saved = document
        let done = try await transfers.save(Data(document.text.utf8), name: remote.name, over: id, in: remote.parentId, base: number)
        guard done.sent else {
            // It waits in the uploads and is sent from there. No version has it yet.
            saved.versionNumber = nil
            saved.baseVersion = String(done.base)
            return saved
        }
        // It is sent, also when the server cannot be asked again.
        saved.versionNumber = Int((try? await core.get(id))?.versionNumber ?? done.base + 1)
        saved.baseVersion = saved.versionNumber.map(String.init)
        await core.wrote([id])
        return saved
    }

    func sentVersion(_ id: FileID) -> String? { c.transfers?.sentSave(id).map { String($0 + 1) } }

    // MARK: Drafts

    private nonisolated static let drafts = URL.applicationSupportDirectory.appending(path: "DriveLive/drafts", directoryHint: .isDirectory)

    private struct Draft: Codable {
        let text: String
        let base: String?
    }

    /// Core makes it from the vault key, for drafts only: never the key of a file.
    private func draftKey(_ id: FileID) throws -> FileKeyHandle? {
        try c.vaultKey?.deriveFileKey(fileId: Data("draft \(id)".utf8))
    }

    func keepDraft(_ draft: TextDocument?, of id: FileID) {
        let url = Self.drafts.appending(path: id)
        guard let draft else {
            try? FileManager.default.removeItem(at: url)
            c.transfers?.editorDone(id)
            return
        }
        guard let key = try? draftKey(id), let text = try? JSONEncoder().encode(Draft(text: draft.text, base: draft.baseVersion)),
              let sealed = try? key.encryptChunk(plaintext: text), (try? FileCore.make(Self.drafts)) != nil else { return }
        try? (sealed.nonce + sealed.ciphertext).write(to: url, options: .atomic)
    }

    func draft(of id: FileID) -> TextDocument? {
        guard let sealed = try? Data(contentsOf: Self.drafts.appending(path: id)), sealed.count > 12, let key = try? draftKey(id),
              let text = try? key.decryptChunk(nonce: Data(sealed.prefix(12)), ciphertext: Data(sealed.dropFirst(12))),
              let draft = try? JSONDecoder().decode(Draft.self, from: text) else { return nil }
        return TextDocument(id: id, text: draft.text, baseVersion: draft.base, kind: .text, editable: true)
    }

    // MARK: Archives

    private func list(_ item: FileItem) async throws -> [DriveCore.ArchiveEntry] {
        // Core lists an archive from memory, so only one of this size.
        guard item.size <= 100 << 20 else { throw Self.tooLarge() }
        let url = try await readable(item.id).url
        let result = try await c.core { _ in
            try archiveList(bytes: Data(contentsOf: url, options: .mappedIfSafe), platform: "mobile_app")
        }
        guard case .listed(let listing) = result else {
            guard case .refused(_, let text) = result else { throw Self.tooLarge() }
            throw DriveError(kind: .unreadable, text: text.text)
        }
        // An archive that was added to can hold a path twice: the last one counts, and only that one is listed.
        var numbers: [String: UInt32] = [:]
        for entry in listing.entries where entry.skip == nil { numbers[entry.path ?? entry.displayPath] = entry.index }
        let found: [DriveCore.ArchiveEntry] = listing.entries.compactMap { entry in
            // What core leaves behind is listed too, with why.
            let refused = entry.skip.map(Self.words)
            let path = entry.path ?? entry.displayPath
            if refused == nil, entry.kind != .folder, numbers[path] != entry.index { return nil }
            return DriveCore.ArchiveEntry(path: path, name: (path as NSString).lastPathComponent, isFolder: entry.kind == .folder,
                                          size: Int64(clamping: entry.size), modified: entry.modified.flatMap(Self.date),
                                          encrypted: entry.cipher != .none, refused: refused)
        }
        entries[item.id] = numbers
        return found
    }

    /// Core's words for why an entry is left behind.
    private static func words(_ skip: ArchiveSkipReason) -> String {
        let (key, args): (String, [ArchiveTextArg]) = switch skip {
        case .link: ("entry_link", [])
        case .device: ("entry_device", [])
        case .outsideFolder: ("entry_outside", [])
        case .unusableName: ("entry_bad_name", [])
        case .method(let name): ("entry_method", [.init(name: "method", value: name)])
        case .tooLarge: ("entry_too_large", [])
        case .bomb: ("entry_bomb", [])
        case .macResource: ("entry_mac_resource", [])
        case .corrupt: ("entry_corrupt", [])
        case .otherPassword: ("entry_other_password", [])
        case .unsupported(let what): ("entry_unsupported", [.init(name: "what", value: what)])
        }
        return (try? archiveText(key: key, args: args))?.text ?? "Can't be taken out"
    }

    private static func date(_ time: ArchiveTime) -> Date? {
        switch time {
        case .utc(let ms): Date(timeIntervalSince1970: Double(ms) / 1000)
        case .local(let year, let month, let day, let hour, let minute, let second):
            Calendar.current.date(from: DateComponents(year: Int(year), month: Int(month), day: Int(day), hour: Int(hour),
                                                       minute: Int(minute), second: Int(second)))
        }
    }

    /// The archive open in core's service, once its listing is read.
    private func archive(_ id: FileID) async throws -> (ArchiveServiceHandle, UInt64) {
        try await core.gate(id)
        if let service, let number = archives[id] { return (service, number) }
        let h = try await core.handles()
        let temp = try FileCore.make(FileCore.cache.appending(path: "open/archives", directoryHint: .isDirectory)).path
        let made: ArchiveServiceHandle
        if let service { made = service } else {
            made = try await c.core { try $0.archives(downloads: h.downloads, uploads: h.uploads, tempRoot: temp, platform: "mobile_app") }
            service = made
        }
        let data = try await core.get(id)
        let file = try core.downloadData(data)
        let number = try await Self.words { try made.open(file: file, name: data.name, parentId: data.parentId) }
        // Read in the background; asking answers "reading" until the listing is there.
        for _ in 0..<600 {
            do {
                _ = try await Task.detached { try made.preview(archiveId: number, folder: [], selection: []) }.value
                break
            } catch ArchiveError.Reading {
                try await Task.sleep(for: .milliseconds(100))
            } catch { throw Self.error(error) }
        }
        archives[id] = number
        return (made, number)
    }

    private static func words<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
        do { return try await Task.detached(operation: work).value } catch { throw self.error(error) }
    }

    /// Core's words for what an archive call refused.
    private static func error(_ error: Error) -> DriveError {
        switch error {
        case ArchiveError.Refused(_, let text), ArchiveError.Unreadable(_, let text): DriveError(kind: .refused, text: text.text)
        case ArchiveError.PasswordNeeded, ArchiveError.WrongPassword:
            DriveError(kind: .refused, text: "This file is protected with a password, so it can't be opened here yet.")
        case ArchiveError.TooLarge: tooLarge()
        case ArchiveError.Corrupt: DriveError(kind: .unreadable, text: "This entry is damaged.")
        default: DriveError(kind: .other, text: "This archive could not be read. Try again.")
        }
    }

    func openEntry(_ entry: DriveCore.ArchiveEntry, from id: FileID) async throws -> URL {
        if entries[id] == nil { _ = try await list(core.item(try await core.current(id))) }
        guard let index = entries[id]?[entry.path] else { throw DriveError(kind: .notFound, text: "This entry is not in the archive.") }
        let (service, number) = try await archive(id)
        let bytes = try await Self.words { try service.openEntry(archiveId: number, index: index, passwordText: nil) }
        let folder = Self.folder(id).appending(path: UUID().uuidString, directoryHint: .isDirectory)
        let url = try FileCore.make(folder).appending(path: FileCore.safe(entry.name))
        try bytes.write(to: url)
        return url
    }

    func extract(_ entry: DriveCore.ArchiveEntry, from id: FileID, to folder: FileID?, trail: [FileID]) async throws {
        try await takeOut([entry.path], from: id, to: folder, trail: trail)
    }

    func extractAll(from id: FileID, to folder: FileID?, trail: [FileID]) async throws {
        try await takeOut(nil, from: id, to: folder, trail: trail)
    }

    private func takeOut(_ selection: [String]?, from id: FileID, to folder: FileID?, trail: [FileID]) async throws {
        let shared = await core.sharedFolder(in: trail)
        let (service, number) = try await archive(id)
        // Core gives an archive to one run and never back. It is this run's from here: leaving the screen does not
        // stop it, and what the person does next opens the archive anew.
        archives[id] = nil
        defer { service.close(archiveId: number) }
        let free = try? URL.cachesDirectory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
            .volumeAvailableCapacityForImportantUsage
        let options = ArchiveExtractOptions(selection: selection, destination: .folder(parentId: folder),
                                            deviceFreeBytes: free.map { UInt64(max($0, 0)) }, sharedFolderId: shared)
        let events = service.observe()
        let run = try await Self.words { try service.extract(archiveId: number, options: options, passwordText: nil) }
        var quiet = 0, stopped = false, uploads = c.transfers?.items
        // Ten minutes in which nothing moved end it; a large file says nothing until it is sent.
        while quiet < (stopped ? 10 : 600) {
            // Locked or signed out: core stops, and says what is there.
            if !stopped, Task.isCancelled || self.service !== service {
                service.cancel(extractionId: run)
                stopped = true
            }
            let event = await Task.detached { try? events.next(timeoutMs: 1000) }.value
            let now = c.transfers?.items
            quiet = event == nil && (stopped || now == uploads) ? quiet + 1 : 0
            uploads = now
            if case .needsPassword? = event?.model?.state {
                service.cancel(extractionId: run)
                throw Self.error(ArchiveError.PasswordNeeded)
            }
            guard event?.kind == "finished", event?.extractionId == run, let summary = event?.summary else { continue }
            // The new files are not known by id: one catch-up brings them, without waiting for a whole walk.
            await core.pull(atMost: .seconds(5))
            core.announce()
            if case .done = summary.outcome { return }
            throw DriveError(kind: .other, text: "Only \(summary.filesDone) of \(summary.filesTotal) files were taken out.")
        }
        service.cancel(extractionId: run)
        throw DriveError(kind: .other, text: "Taking the files out did not finish. Try again.")
    }
}
