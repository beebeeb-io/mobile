import DriveCore
import Foundation
import Network
import Photos
import UIKit
import UniformTypeIdentifiers

/// The upload queue is core's. Here: a readable copy of each source, the rows the screens show, and the loop that lets
/// core hand out chunks. `LiveDefaults.waitingUploads` holds what is not done; its `path` is the row's id, its
/// `fileID` the file core queued. A path of ours is relative to `sources`: "n/…" a new file, "v/<id>.<n>/…" a new
/// version of version n, so that no retry writes over a version the person has not seen.
@MainActor @Observable final class LiveTransfers: TransfersService {
    private(set) var items: [UploadItem] = []
    private(set) var conflicts: [UploadConflict] = []

    private struct Handles {
        let uploads: UploadServiceHandle
        let thumbnails: ThumbnailServiceHandle?
    }

    @ObservationIgnored private let c: LiveContext
    @ObservationIgnored private let transport: UploadTransport
    @ObservationIgnored private let network = NWPathMonitor()
    @ObservationIgnored private let queue = DispatchQueue(label: "io.beebeeb.uploads")
    @ObservationIgnored private var handles: Handles?
    @ObservationIgnored private var closes = 0
    /// Goes up at every sign-out: work that began before it stops.
    @ObservationIgnored private var clears = 0
    @ObservationIgnored private var loops: [Task<Void, Never>] = []
    @ObservationIgnored private var preparing: [UploadItem] = []
    /// The shared folder that rows still being prepared go into, by row.
    @ObservationIgnored private var preparingShared: [String: FileID] = [:]
    /// Sources whose row was paused before the lock kept them out of core's queue.
    @ObservationIgnored private var pausedSources: Set<String> = []
    @ObservationIgnored private var done: [UploadItem] = []
    /// Sent, and still to get their thumbnails. `queued`: core has been asked for them.
    @ObservationIgnored private var finished: [(path: String, fileID: String, queued: Bool)] = []
    @ObservationIgnored private var coreIDs: [String: Int64] = [:]
    @ObservationIgnored private var errors: [String: DriveError] = [:]
    /// The last round of the loop sent something.
    @ObservationIgnored private var moving = false
    /// New versions the server turned down because the file had changed meanwhile.
    @ObservationIgnored private var clashed: Set<String> = []
    /// The names the person still has to decide about, kept on disk: an app that is killed asks again.
    @ObservationIgnored private var held: [String: Held] = [:] {
        didSet { try? JSONEncoder().encode(held).write(to: root.appending(path: "held.json"), options: .atomic) }
    }
    @ObservationIgnored private var launched = false
    /// The text editor's last save of each file. On disk, like the next one: a kept draft outlives the app too.
    @ObservationIgnored private var saves: [FileID: String] = [:] {
        didSet { if saves != oldValue { try? JSONEncoder().encode(saves).write(to: root.appending(path: "saves.json"), options: .atomic) } }
    }
    /// The version the last save that was sent was made from.
    @ObservationIgnored private var sentSaves: [FileID: Int32] = [:] {
        didSet { if sentSaves != oldValue { try? JSONEncoder().encode(sentSaves).write(to: root.appending(path: "sent.json"), options: .atomic) } }
    }
    /// The waiting save that is part of the text now in the editor.
    @ObservationIgnored private var askedSaves: [FileID: String] = [:]
    /// The version of each file in conflict that the person was shown.
    @ObservationIgnored private var shown: [FileID: Int32] = [:]
    /// Goes up with every change of the queue, so that a list read before it is not applied after it.
    @ObservationIgnored private var revision = 0
    /// When the saves core has not seen were last handed to it.
    @ObservationIgnored private var savesAsked = Date.distantPast
    /// On their way into core's queue.
    @ObservationIgnored private var queueing: Set<String> = []

    private struct Held: Codable {
        var name: String
        var folder: FileID?
        /// The shared folder it was added through.
        var sharedFolderId: FileID?
        /// The file it would replace.
        var existing: FileID
        /// The version of it the person was shown.
        var version: Int32?
    }

    private let root = URL.applicationSupportDirectory.appending(path: "DriveLive/uploads", directoryHint: .isDirectory)
    private var sources: URL { root.appending(path: "sources", directoryHint: .isDirectory) }

    private static let moved = DriveError(kind: .conflict, text: "This file changed since you were asked. Look at it again and choose.")
    private static let gone = DriveError(kind: .notFound, text: "The file is no longer on this iPhone. Add it again.")

    init(_ c: LiveContext) {
        self.c = c
        transport = UploadTransport(base: c.apiBase)
        c.transfers = self
        // Not the uploads' queue: a chunk under way holds that one, and the connection can go meanwhile.
        network.start(queue: DispatchQueue(label: "io.beebeeb.uploads.network"))
        c.onOpen { [weak self] in await self?.open() }
        c.onClose { [weak self] in self?.close() }
        c.onSignOut("uploads") { [weak self] in try self?.clear() }
    }

    // MARK: TransfersService

    func add(_ sources: [UploadSource], to folder: FileID?, trail: [FileID]) async throws {
        let account = clears
        var shared: FileID?
        var existing: [String: FileID] = [:]
        while true {
            try await ready(account)
            let asked = closes
            do {
                try await checkAllowed()
                shared = await FileCore.of(c).sharedFolder(in: trail)
                existing = Dictionary(try await siblings(folder).filter { !$0.isFolder }.map { (Self.fold($0.name), $0.id) }) { first, _ in first }
            } catch where asked == closes && c.session?.state != .locked { throw error } catch {}
            // Locked meanwhile: asked again after the unlock.
            if asked == closes, c.session?.state != .locked { break }
        }
        try same(account)
        forgetDone()
        let rows = sources.map { UploadItem(id: UUID().uuidString, name: Self.name(of: $0), folder: folder, state: .preparing) }
        items.insert(contentsOf: rows, at: min(preparing.count, items.count))
        preparing += rows
        for row in rows { preparingShared[row.id] = shared }
        defer { for row in rows { preparingShared[row.id] = nil } }
        var failure: Error?
        // What this batch queued: one that is sent already is in neither list below.
        var batch: [String] = []
        for (source, row) in zip(sources, rows) where preparing.contains(where: { $0.id == row.id }) {
            var staged: String?, queued: Int64?
            do {
                let file = try await stage(source)
                staged = file.path
                try same(account)
                if !preparing.contains(where: { $0.id == row.id }) {
                    discard(file.path)  // cancelled while it was being prepared
                } else {
                    // On its way to this folder or waiting for an answer: the listing does not show those.
                    let asked = conflicts.filter { $0.folder == folder }.map(\.name) + batch
                    let coming = LiveDefaults.shared.waitingUploads.filter { $0.parent == folder }.map(\.name) + asked
                    if coming.contains(where: { Self.fold($0) == Self.fold(file.name) }) {
                        let name = keepBothName(name: file.name, isFolder: false, taken: try await taken(folder) + asked)
                        try same(account)
                        queued = try await enqueue(file.path, name, folder, shared: preparingShared[row.id])
                        batch.append(name)
                    } else if let match = existing[Self.fold(file.name)] {
                        var taken: Date?
                        if case .photo(let assetID) = source {
                            taken = PHAsset.fetchAssets(withLocalIdentifiers: [assetID], options: nil).firstObject?.modificationDate
                        }
                        held[file.path] = Held(name: file.name, folder: folder, sharedFolderId: preparingShared[row.id], existing: match)
                        await ask(file.path, taken: taken)
                    } else {
                        queued = try await enqueue(file.path, file.name, folder, shared: preparingShared[row.id])
                        batch.append(file.name)
                    }
                    if let queued { await hold(queued, ifPaused: row.id) }
                }
            } catch {
                if account != clears {
                    if let staged { discard(staged) }
                } else if let staged, handles == nil || c.session?.state == .locked, preparing.contains(where: { $0.id == row.id }) {
                    keep(staged, folder, shared: preparingShared[row.id])  // locked meanwhile: queued at the next unlock
                    if isPaused(row.id) { pausedSources.insert(staged) }
                } else {
                    failure = error
                    if let staged { discard(staged) }
                }
            }
            try same(account)
            preparing.removeAll { $0.id == row.id }
            items.removeAll { $0.id == row.id }
        }
        await refresh()
        if let failure { throw failure as? DriveError ?? DriveError(failure) }
    }

    private func isPaused(_ row: String) -> Bool { preparing.contains { $0.id == row && $0.state == .paused } }

    /// A row paused while it was being prepared stays paused in core's queue.
    private func hold(_ upload: Int64, ifPaused row: String) async {
        // The queued row is on the screen before the prepared one goes, so that "Pause all" misses neither.
        if !isPaused(row) { await refresh() }
        guard isPaused(row), let uploads = handles?.uploads else { return }
        _ = try? await c.core { _ in try uploads.pause(id: upload) }
        revision += 1
        await refresh()
    }

    /// Pauses or goes on with a row that is still being prepared; false = it is not one of those.
    private func setPaused(_ id: String, _ paused: Bool) -> Bool {
        guard let index = preparing.firstIndex(where: { $0.id == id }) else { return false }
        preparing[index].state = paused ? .paused : .preparing
        for item in items.indices where items[item].id == id { items[item].state = preparing[index].state }
        return true
    }

    /// Signed out since `account` was read: nothing of that account goes on.
    private func same(_ account: Int) throws { if account != clears { throw DriveError.silent } }

    /// Waits for the unlock, and just after it for the queue to open.
    private func ready(_ account: Int) async throws {
        var opening = 0
        while account == clears, handles == nil {
            switch c.session?.state {
            case nil, .signedOut: _ = try opened()
            case .open:
                opening += 1
                if c.token == nil || opening > 120 { _ = try opened() }
            default: opening = 0
            }
            try await Task.sleep(for: .milliseconds(250))
        }
        try same(account)
    }

    /// Records a staged source that core has not seen yet. `replacing`: a new version of that file.
    private func keep(_ path: String, _ folder: FileID?, shared: FileID? = nil, replacing: FileID? = nil) {
        let name = url(path).lastPathComponent
        let size = (try? url(path).resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0
        LiveDefaults.shared.update {
            $0.waitingUploads.removeAll { $0.path == path }
            $0.waitingUploads.append(.init(fileID: replacing, name: name, parent: folder, sharedFolderId: shared,
                                           mimeType: UTType(filenameExtension: url(path).pathExtension)?.preferredMIMEType,
                                           size: Int64(size), path: path))
        }
    }

    private func ask(_ path: String, taken: Date? = nil) async {
        guard let asked = held[path] else { return }
        let other = try? await c.core { try $0.files().get(id: asked.existing) }
        guard held[path] != nil else { return }  // signed out meanwhile
        let values = try? url(path).resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
        held[path]?.version = other.map { $0.versionNumber ?? 1 }
        // Which device made the existing file is not recorded.
        var question = UploadConflict(
            id: path, name: asked.name, folder: asked.folder, newSize: values?.fileSize.map(Int64.init),
            existingSize: other.map { Int64(clamping: $0.sizeBytes) },
            newDate: taken ?? values?.contentModificationDate,
            existingDate: other?.modifiedAtMs.map { Date(timeIntervalSince1970: Double($0) / 1000) })
        if let index = conflicts.firstIndex(where: { $0.id == path }) {
            question.newDate = taken ?? conflicts[index].newDate
            conflicts[index] = question
        } else {
            conflicts.append(question)
        }
    }

    /// The counts start again with the next batch.
    private func forgetDone() {
        guard !items.contains(where: { $0.state == .waiting || $0.state == .sending || $0.state == .preparing }) else { return }
        done = []
        items.removeAll { $0.state == .done }
    }

    /// A readable file another service made: moved in, queued, and removed once it is sent.
    /// `named`: its name in Beebeeb, when the file on this iPhone has another one.
    func take(_ file: URL, into folder: FileID?, trail: [FileID], named: String? = nil) async throws -> FileItem {
        _ = try opened()
        try await checkAllowed()
        forgetDone()
        let shared = await FileCore.of(c).sharedFolder(in: trail)
        // No question is asked here: both are kept.
        let name = try await freeName(named ?? file.lastPathComponent, in: folder), path = "n/\(UUID().uuidString)/\(FileCore.safe(name))"
        let size = (try? file.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0
        do {
            try FileManager.default.createDirectory(at: url(path).deletingLastPathComponent(), withIntermediateDirectories: true)
            try FileManager.default.moveItem(at: file, to: url(path))
            try await enqueue(path, name, folder, shared: shared)
        } catch {
            discard(path)
            throw error as? DriveError ?? DriveError(error)
        }
        guard let fileID = LiveDefaults.shared.waitingUploads.first(where: { $0.path == path })?.fileID else { throw Self.gone }
        await refresh()
        return FileItem(id: fileID, name: name, parent: folder, size: Int64(size), modified: Date(),
                        kind: FileKind(name: name, mime: UTType(filenameExtension: file.pathExtension)?.preferredMIMEType),
                        waitingUpload: true, uploadID: path)
    }

    func freeName(_ base: String, in folder: FileID?) async throws -> String {
        let taken = try await taken(folder)
        return taken.contains { Self.fold($0) == Self.fold(base) } ? keepBothName(name: base, isFolder: false, taken: taken) : base
    }

    func newText(_ name: String, _ kind: FileKind, in folder: FileID?, trail: [FileID]) async throws -> FileItem {
        let uploads = try opened().uploads
        guard network.currentPath.status == .satisfied else { throw DriveError(kind: .offline, text: "You are offline.") }
        try await checkAllowed()
        let shared = await FileCore.of(c).sharedFolder(in: trail)
        let base = (name as NSString).deletingPathExtension
        let check = checkNewName(name: base, extension: (name as NSString).pathExtension,
                                 kind: kind == .markdown ? .markdown : .text, taken: try await taken(folder))
        if let problem = check.problem { throw DriveError(kind: .refused, text: problem) }
        let file = try await stage(.data(Data((kind == .markdown ? "# \(base)\n\n" : "\n").utf8), name: check.name))
        forgetDone()
        let id: Int64
        do { id = try await enqueue(file.path, file.name, folder, shared: shared) } catch { discard(file.path); throw error }
        await refresh()
        for _ in 0..<200 {
            let upload = try await c.core { _ in try uploads.list() }.first { $0.id == id }
            if upload?.state == "succeeded", let fileID = upload?.fileId {
                await refresh()
                let data = try await c.core { try $0.files().get(id: fileID) }
                return FileItem(id: data.id, name: file.name, parent: folder, size: Int64(data.sizeBytes), created: Date(),
                                modified: Date(), kind: kind, versionID: data.versionNumber.map(String.init))
            }
            if upload == nil || upload?.state == "failed" || upload?.state == "cancelled" { break }
            try await Task.sleep(for: .milliseconds(300))
        }
        // Core sends oldest first: behind a large batch the new file is late, not lost.
        let state = try await c.core { _ in try uploads.list() }.first { $0.id == id }?.state
        if state == "queued" || state == "running" || state == "paused" {
            throw DriveError(kind: .other, text: "\(file.name) is waiting in your uploads and appears when it is sent.")
        }
        try await drop(file.path)
        throw DriveError(kind: .other, text: "The file could not be created. Try again.")
    }

    /// The text of a file whose new version is still on its way, with the version it was made from.
    func waitingSave(_ id: FileID) -> (url: URL, base: Int32)? {
        guard let entry = LiveDefaults.shared.waitingUploads.last(where: { $0.fileID == id && $0.path.hasPrefix("v/") }),
              !clashed.contains(entry.path), let base = Self.base(entry.path),
              FileManager.default.fileExists(atPath: url(entry.path).path) else { return nil }
        saves[id] = entry.path
        return (url(entry.path), base)
    }

    /// The server has a newer version than the save still waiting was made from: that save is no longer the newest text.
    func outdated(_ id: FileID, base: Int32?) {
        asks(id, base: base)
        for entry in LiveDefaults.shared.waitingUploads where entry.fileID == id && entry.path.hasPrefix("v/") { clashed.insert(entry.path) }
    }

    /// The editor hands over a text made from version `base`. A save that waits on the same version is part of that text, and
    /// goes where the person's answer about the text goes.
    func asks(_ id: FileID, base: Int32?) {
        guard let base, let entry = LiveDefaults.shared.waitingUploads.last(where: { $0.fileID == id && Self.base($0.path) == base }) else { return }
        askedSaves[id] = entry.path
    }

    /// The editor has nothing unsaved any more: a save that still waits stands on its own again.
    func editorDone(_ id: FileID) { askedSaves[id] = nil }

    /// The version the editor's last sent save was made from.
    func sentSave(_ id: FileID) -> Int32? { sentSaves[id] }

    /// The text editor's new version, queued like any other, so that neither a lock nor a long queue loses it.
    /// `sent` false = it waits in the uploads. `base`: the version it was made from, one further when the save before it
    /// was sent just now.
    func save(_ text: Data, name: String, over id: FileID, in folder: FileID?, base asked: Int32) async throws -> (sent: Bool, base: Int32) {
        let uploads = try opened().uploads, account = clears
        // A save that is still waiting is part of this one, unless the person has yet to choose about it. Core lets go of it
        // first, since the server takes one new version at a time; its text stays until this one has taken its place.
        asks(id, base: asked)
        let earlier = try await earlierSave(id)
        let base = sentSaves[id] == asked ? asked + 1 : asked
        // Nothing else queues it while this one takes its place.
        if let earlier { queueing.insert(earlier) }
        defer { if let earlier { queueing.remove(earlier) } }
        if let earlier { try await discardQueued(earlier, fileID: id) }
        var path = ""
        var sending: Int64?
        do {
            let file = try await stage(.data(text, name: name))
            path = file.path
            path = try move(path, to: "v", base: base)
            do { sending = try await enqueue(path, file.name, folder, replacing: id) } catch let error as DriveError
                where [.offline, .unreachable].contains(error.kind) {
                try same(account)
                keep(path, folder, replacing: id)
            }
        } catch {
            if !path.isEmpty { discard(path) }
            if let earlier, account == clears { keep(earlier, folder, replacing: id) }
            throw error as? DriveError ?? DriveError(error)
        }
        saves[id] = path
        if let earlier { forget(earlier) }
        await refresh()
        guard let upload = sending else {
            if let earlier { discard(earlier) }
            return (false, base)
        }
        var state: String?
        for _ in 0..<200 {
            state = try await c.core { _ in try uploads.list() }.first { $0.id == upload }?.state
            if state == "succeeded" {
                await refresh()
                if let earlier { discard(earlier) }
                return (true, base)
            }
            if state != "queued" && state != "running" && state != "paused" { break }
            if network.currentPath.status != .satisfied { break }
            try await Task.sleep(for: .milliseconds(300))
        }
        if state == "queued" || state == "running" || state == "paused" {
            if let earlier { discard(earlier) }
            return (false, base)
        }
        await refresh()  // so that core's entry is known to `drop`
        try await drop(path)
        if let earlier {
            keep(earlier, folder, replacing: id)
            (saves[id], savesAsked) = (earlier, .distantPast)
        }
        if try await version(id) != base {
            if let earlier {
                clashed.insert(earlier)
                askedSaves[id] = earlier
            }
            throw DriveError(kind: .conflict, text: "This file was changed somewhere else.")
        }
        throw DriveError(kind: .other, text: "Your changes could not be saved. Try again.")
    }

    /// The editor's save of this file that still waits and that the next one replaces, with core's id known. One on its way
    /// into the queue, or being sent this moment, is waited for.
    private func earlierSave(_ id: FileID) async throws -> String? {
        let account = clears
        var tries = 0
        while let path = saves[id], let entry = LiveDefaults.shared.waitingUploads.first(where: { $0.path == path }),
              !clashed.contains(path) || askedSaves[id] == path {
            if !queueing.contains(path) {
                let uploads = try opened().uploads
                let upload = try await c.core { _ in try uploads.list() }.first { $0.id == entry.uploadID && $0.state != "cancelled" }
                try same(account)
                // Queued while core was asked.
                if queueing.contains(path) || LiveDefaults.shared.waitingUploads.first(where: { $0.path == path })?.uploadID != entry.uploadID { continue }
                if let upload { coreIDs[path] = upload.id }
                if upload?.state == "succeeded" { await refresh() } else if upload?.state != "running" || tries >= 40 { return path }
                tries += 1
            }
            try await Task.sleep(for: .milliseconds(250))
            try same(account)
        }
        return nil
    }

    /// Saves that core has not seen: it takes a new version only with the server's record of the file.
    private func queueSaves() async {
        savesAsked = .now
        for entry in LiveDefaults.shared.waitingUploads where entry.uploadID == nil && entry.path.hasPrefix("v/") && !queueing.contains(entry.path) {
            // `.other` is also a server that is busy for a moment: shown, and tried again.
            if let error = errors[entry.path], !Self.waits(error), error.kind != .other { continue }
            guard entry.fileID != nil, FileManager.default.fileExists(atPath: url(entry.path).path) else { continue }
            do { try await requeue(entry) } catch {
                let error = DriveError(error)
                errors[entry.path] = Self.waits(error) ? nil : error
            }
        }
    }

    /// Without a connection, locked, or told to wait: a save waits on.
    private static func waits(_ error: DriveError) -> Bool {
        switch error.kind {
        case .offline, .unreachable, .locked, .waitSeconds, .signedOut: true
        default: false
        }
    }

    /// Queues a kept source anew; a new version keeps the version it was made from. When its file was deleted for good
    /// meanwhile, it goes in as a new file: this can be the only copy of the text.
    @discardableResult
    private func requeue(_ entry: LiveDefaults.WaitingUpload) async throws -> Int64 {
        let path = entry.path, account = clears
        guard path.hasPrefix("v/"), let fileID = entry.fileID else { return try await enqueue(path, entry.name, entry.parent, shared: entry.sharedFolderId) }
        do { return try await enqueue(path, entry.name, entry.parent, shared: entry.sharedFolderId, replacing: fileID) } catch {
            guard !Self.waits(DriveError(error)), try await inTrash(fileID) == nil else { throw error }
            var new = entry
            new.parent = try await usable(entry.parent)
            if new.parent != entry.parent { new.sharedFolderId = nil }
            // The list on this iPhone can still have the deleted file.
            let taken = try await siblings(new.parent).filter { $0.id != fileID }.map(\.name)
                + LiveDefaults.shared.waitingUploads.filter { $0.parent == new.parent && $0.path != path }.map(\.name)
            try same(account)
            // Cancelled, or done by another try.
            guard LiveDefaults.shared.waitingUploads.contains(where: { $0.path == path }) else { throw DriveError.silent }
            if taken.contains(where: { Self.fold($0) == Self.fold(entry.name) }) {
                new.name = keepBothName(name: entry.name, isFolder: false, taken: taken)
            }
            new.path = try relocate(path, to: "n")
            (new.fileID, new.uploadID) = (nil, nil)
            record(new, for: new.path)
            do {
                let id = try await enqueue(new.path, new.name, new.parent, shared: new.sharedFolderId)
                errors[path] = nil
                clashed.remove(path)
                return id
            } catch {
                if account == clears, let back = try? relocate(new.path, to: "v", base: Self.base(path)) { record(entry, for: back) }
                throw error
            }
        }
    }

    /// Whether the item is in Trash; nil = the server no longer has it. Core's own answer does not tell that apart.
    private func inTrash(_ id: FileID) async throws -> Bool? {
        struct Answer: Decodable { let isTrashed: Bool? }
        do {
            let answer: Answer = try await c.json("GET", "/api/v1/files/\(id)")
            return answer.isTrashed ?? false
        } catch let error as DriveError where error.kind == .notFound { return nil }
    }

    func usable(_ folder: FileID?) async throws -> FileID? {
        guard let folder else { return nil }
        return try await inTrash(folder) == false ? folder : nil
    }

    func pause(_ id: String) async throws {
        if setPaused(id, true) { return }
        let (uploads, core) = try queued(id)
        _ = try await c.core { _ in try uploads.pause(id: core) }
        await refresh()
    }

    func resume(_ id: String) async throws {
        if setPaused(id, false) { return }
        let (uploads, core) = try queued(id)
        _ = try await c.core { _ in try uploads.resume(id: core) }
        await refresh()
    }

    func cancel(_ id: String) async throws { try await drop(id) }

    func drop(_ id: String) async throws {
        preparing.removeAll { $0.id == id }
        done.removeAll { $0.id == id }
        items.removeAll { $0.id == id }
        let entry = LiveDefaults.shared.waitingUploads.first { $0.path == id }
        try await discardQueued(id, fileID: entry?.fileID)
        forget(id)
        if entry != nil { discard(id) }
        await refresh()
    }

    func retry(_ id: String) async throws {
        let uploads = try opened().uploads
        // Being tried this moment.
        if queueing.contains(id) { return }
        if let core = coreIDs[id] {
            // Core keeps the old upload session and cannot get past one the server has dropped, so a failed upload starts
            // over from the kept source. A completion already sent is the exception: only core's record can finish it.
            let last = try await c.core { _ in try uploads.list() }.first { $0.id == core }?.lastError ?? ""
            let kept = !id.hasPrefix("core-") && FileManager.default.fileExists(atPath: url(id).path)
            if !kept || last.contains("completion") || last.contains("426") {
                if try await c.core({ _ in try uploads.retry(id: core) }) {
                    (errors[id], revision) = (nil, revision + 1)
                    return await refresh()
                }
            }
        }
        if id.hasPrefix("core-") { return await refresh() }
        // Queued anew from the kept source; a new version keeps the version it was made from.
        guard let entry = LiveDefaults.shared.waitingUploads.first(where: { $0.path == id }),
              FileManager.default.fileExists(atPath: url(id).path) else { throw Self.gone }
        try await discardQueued(id, fileID: entry.fileID)
        do { try await requeue(entry) } catch {
            errors[id] = DriveError(error)
            throw error
        }
        await refresh()
    }

    func resolve(_ id: String, _ choice: ConflictChoice, all: Bool) async throws {
        var changed = false
        for conflict in conflicts.filter({ all || $0.id == id }) {
            guard let asked = held[conflict.id] else { continue }
            let existing = asked.existing
            switch choice {
            case .skip:
                discard(conflict.id)
            case .keepBoth:
                let name = keepBothName(name: conflict.name, isFolder: false, taken: try await taken(conflict.folder))
                try await enqueue(conflict.id, name, conflict.folder, shared: held[conflict.id]?.sharedFolderId)
            case .overwrite:
                let base = try await version(existing)
                // Not the version on the card: asked again with what is there now.
                guard base == asked.version else {
                    await ask(conflict.id)
                    changed = true
                    continue
                }
                // A version lives under "v/", so that a retry after a restart still makes a version.
                let path = try move(conflict.id, to: "v", base: base)
                // On record before the server is asked: an app that is killed then queues it at the next start.
                keep(path, conflict.folder, shared: asked.sharedFolderId, replacing: existing)
                do { try await enqueue(path, conflict.name, conflict.folder, shared: asked.sharedFolderId, replacing: existing) } catch {
                    forget(path)
                    _ = try? move(path, to: "n")
                    throw error
                }
            }
            held[conflict.id] = nil
            conflicts.removeAll { $0.id == conflict.id }
        }
        await refresh()
        if changed { throw Self.moved }
    }

    // MARK: What did not sync (the Files screens)

    /// Failed uploads. The Files app's extension keeps no record of its own failures.
    func syncProblems() async throws -> [SyncProblem] {
        var problems: [SyncProblem] = []
        for item in items {
            guard case .failed(let error) = item.state else { continue }
            let conflict = await conflict(item.id)
            problems.append(SyncProblem(id: item.id, name: item.name,
                                        reason: conflict == nil ? error.text : "Changed in two places", conflict: conflict,
                                        kind: FileKind(name: item.name, mime: nil)))
        }
        return problems
    }

    /// The two versions, when core says the two have gone apart.
    private func conflict(_ id: String) async -> SyncProblem.Conflict? {
        guard clashed.contains(id), let fileID = LiveDefaults.shared.waitingUploads.first(where: { $0.path == id })?.fileID,
              let values = try? url(id).resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey]),
              let mine = values.contentModificationDate, let size = values.fileSize,
              let remote = try? await c.core({ try $0.files().get(id: fileID) }), let modified = remote.modifiedAtMs else { return nil }
        let theirs = Date(timeIntervalSince1970: Double(modified) / 1000)
        let state = try? await c.core {
            try $0.files().conflictState(
                fileId: fileID, local: VersionData(version: id, modifiedAt: UInt64(max(mine.timeIntervalSince1970, 0))),
                remote: VersionData(version: remote.objectVersionId ?? "", modifiedAt: UInt64(max(theirs.timeIntervalSince1970, 0))),
                base: nil, detectedAt: UInt64(Date().timeIntervalSince1970), now: UInt64(Date().timeIntervalSince1970))
        }
        guard let state, state.status != "clean" else { return nil }
        shown[fileID] = remote.versionNumber ?? 1
        return SyncProblem.Conflict(mine: .init(date: mine, size: Int64(size)),
                                    theirs: .init(device: "Another device", date: theirs, size: Int64(clamping: remote.sizeBytes)))
    }

    /// nil = all. A version in conflict is never sent again by a retry: that would pick a side for the person.
    func retrySync(_ id: String?) async throws {
        if let id {
            if clashed.contains(id) { throw DriveError(kind: .conflict, text: "Choose which version to keep first.") }
            return try await retry(id)
        }
        var failure: Error?
        for item in items where !clashed.contains(item.id) {
            guard case .failed = item.state else { continue }
            do { try await retry(item.id) } catch { failure = failure ?? error }
        }
        if let failure { throw failure }
    }

    /// `.overwrite` keeps this iPhone's version, `.skip` the other one. `asked`: an upload, or the file whose text the
    /// person was asked about in the editor; without a waiting save in that text there is nothing to settle.
    func settle(_ asked: String, _ choice: ConflictChoice) async throws {
        var id = asked
        if !LiveDefaults.shared.waitingUploads.contains(where: { $0.path == asked }), LiveDefaults.shared.waitingUploads.contains(where: { $0.fileID == asked }) {
            guard let path = askedSaves[asked], LiveDefaults.shared.waitingUploads.contains(where: { $0.path == path }) else { return }
            id = path
        }
        switch choice {
        case .skip:
            try await drop(id)
        case .overwrite:
            // The person saw the other version: this one now goes on top of it.
            guard let fileID = LiveDefaults.shared.waitingUploads.first(where: { $0.path == id })?.fileID,
                  id.hasPrefix("v/") else { try await retry(id); break }
            let base = try await version(fileID)
            guard shown[fileID] == base else { throw Self.moved }
            try await discardQueued(id, fileID: fileID)
            try await retry(try relocate(id, to: "v", base: base))
        case .keepBoth:
            _ = try opened()
            guard let entry = LiveDefaults.shared.waitingUploads.first(where: { $0.path == id }),
                  FileManager.default.fileExists(atPath: url(id).path) else { throw Self.gone }
            let name = keepBothName(name: entry.name, isFolder: false, taken: try await taken(entry.parent))
            try await discardQueued(id, fileID: entry.fileID)
            try await enqueue(id.hasPrefix("v/") ? try relocate(id, to: "n") : id, name, entry.parent, shared: entry.sharedFolderId)
        }
        clashed.remove(id)
        await refresh()
    }

    // MARK: Open and close

    private func open() async {
        guard handles == nil, let store = c.store else { return }
        try? FileManager.default.createDirectory(at: sources, withIntermediateDirectories: true)
        _ = PlaintextStorageProtection.protect(root)
        let thumbs = root.appending(path: "thumbs").path
        // Core reads the queue's settings under this id; it names no device anywhere else.
        let device = "00000000-0000-4000-8000-000000000043", product = "mobile-ios"
        if !launched { sweep() }
        launched = true
        let asked = closes
        // The queue's one handle, shared with Files: what waits for an upload hears only of its own handle's.
        guard let uploads = try? await FileCore.of(c).handles().uploads else { return }
        let opened = try? await c.core { client in
            try client.settings(store: store).saveLocal(deviceId: device, product: product, settings: DeviceSettingsData(
                cacheBytes: 200 << 20, thumbnailBytes: 200 << 20, wifiOnly: false, uploadStagingBytes: 512 << 20,
                versionHistoryEnabled: true, versionHistoryDays: 30))
            // "web" for WebP: core's choice for "ios" is HEIC, which most browsers cannot show.
            let thumbnails = try? client.thumbnails(store: store, codec: ThumbnailCodec(), cacheRoot: thumbs, cacheLimitBytes: 200 << 20,
                                                    platformName: "web", deviceId: device, product: product)
            return Handles(uploads: uploads, thumbnails: thumbnails)
        }
        // Locked or signed out meanwhile.
        guard asked == closes, opened != nil else { return }
        handles = opened
        let restarted = await restart(uploads)
        // What a killed app left running would otherwise wait out its lease.
        _ = try? await c.core { _ in
            for upload in try uploads.list() where upload.state == "running" {
                _ = try uploads.pause(id: upload.id)
                _ = try uploads.resume(id: upload.id)
            }
        }
        for path in held.keys where !conflicts.contains(where: { $0.id == path }) { await ask(path) }
        await refresh()
        // Without core's list nothing is queued: it could be queued already.
        let list = try? await c.core { _ in try uploads.list() }
        let known = Set(list?.filter { $0.state != "cancelled" && restarted[$0.id] == nil }.map(\.id) ?? [])
        for waiting in LiveDefaults.shared.waitingUploads where list != nil && !(waiting.uploadID.map(known.contains) ?? false) {
            // Replaced meanwhile by a newer save, or about to be.
            guard FileManager.default.fileExists(atPath: url(waiting.path).path), !queueing.contains(waiting.path),
                  LiveDefaults.shared.waitingUploads.contains(where: { $0.path == waiting.path }) else { continue }
            do {
                guard var entry = try await unfinished(waiting) else { continue }
                // One the lock stopped before it was queued: no question is asked, both are kept.
                if entry.fileID == nil && entry.path.hasPrefix("n/") {
                    let others = LiveDefaults.shared.waitingUploads.filter { $0.parent == entry.parent && $0.path != entry.path }
                    let taken = try await siblings(entry.parent).map(\.name) + others.map(\.name)
                    if taken.contains(where: { Self.fold($0) == Self.fold(entry.name) }) {
                        entry.name = keepBothName(name: entry.name, isFolder: false, taken: taken)
                    }
                }
                let id = try await requeue(entry)
                if entry.uploadID.flatMap({ restarted[$0] }) == true || pausedSources.remove(waiting.path) != nil { _ = try await c.core { _ in try uploads.pause(id: id) } }
                // The half upload of the same file: it is being sent anew.
                if entry.path.hasPrefix("/"), let old = entry.fileID { await abandon(old) }
            } catch { errors[waiting.path] = error as? DriveError ?? DriveError(error) }
        }
        guard asked == closes else { return }
        loops = [Task { [weak self] in await self?.send() }, Task { [weak self] in
            while !Task.isCancelled {
                await self?.refresh()
                try? await Task.sleep(for: .seconds(1))
            }
        }, Task { [weak self] in await self?.fetchThumbnails() }]
    }

    /// The old app's half upload, asked of the server before it goes on: nil = the server is done with it or no longer has
    /// it, and its record goes. The source stays: it can be the only copy. One that replaced a file goes on as that.
    private func unfinished(_ waiting: LiveDefaults.WaitingUpload) async throws -> LiveDefaults.WaitingUpload? {
        guard waiting.uploadID == nil, waiting.path.hasPrefix("/"), let fileID = waiting.fileID else { return waiting }
        struct Answer: Decodable { let status: String; let previousVersionNumber: Int32? }
        var entry = waiting
        do {
            let answer: Answer = try await c.json("POST", "/api/v1/files/\(fileID)/upload/abandon")
            switch answer.status {
            case "deleted":
                entry.fileID = nil
                record(entry, for: waiting.path)
                // Uploaded again since.
                let half = Set(LiveDefaults.shared.waitingUploads.compactMap(\.fileID) + [fileID])
                let again = try await siblings(entry.parent).contains {
                    // The server can count the 28 bytes each encrypted chunk adds.
                    let extra = Int64(clamping: $0.sizeBytes) - entry.size
                    return !$0.isFolder && !half.contains($0.id) && Self.fold($0.name) == Self.fold(entry.name)
                        && extra >= 0 && extra % 28 == 0 && extra <= 28 * (entry.size / 1_048_576 + 1)
                }
                if !again { return entry }
            case "reverted":
                if try await !c.core({ try $0.files().get(id: fileID).isTrashed }) {
                    var base = answer.previousVersionNumber
                    if base == nil { base = try await version(fileID) }
                    let name = url(waiting.path).lastPathComponent
                    entry.path = "v/\(UUID().uuidString).\(base ?? 1)/\(name)"
                    try FileManager.default.createDirectory(at: url(entry.path).deletingLastPathComponent(), withIntermediateDirectories: true)
                    try FileManager.default.moveItem(at: url(waiting.path), to: url(entry.path))
                    record(entry, for: waiting.path)
                    return entry
                }
            default: break
            }
        } catch let error as DriveError where error.kind == .notFound {}
        forget(waiting.path)
        return nil
    }

    private func record(_ entry: LiveDefaults.WaitingUpload, for path: String) {
        LiveDefaults.shared.update {
            for index in $0.waitingUploads.indices where $0.waitingUploads[index].path == path { $0.waitingUploads[index] = entry }
        }
    }

    /// After an app update or a restored backup every upload is taken out of core, for `open` to queue anew: core keeps
    /// absolute paths, and the app's folder moved.
    /// The answer: core's id of each, and whether it was paused.
    private func restart(_ uploads: UploadServiceHandle) async -> [Int64: Bool] {
        let marker = root.appending(path: "home")
        let moved = (try? String(contentsOf: marker, encoding: .utf8)).map { $0 != root.path } ?? false
        guard let list = try? await c.core({ _ in try uploads.list() }) else { return [:] }
        var restarted: [Int64: Bool] = [:]
        for upload in list where moved && ["queued", "running", "paused", "failed"].contains(upload.state) && upload.progress < 1 {
            guard let entry = LiveDefaults.shared.waitingUploads.first(where: { $0.uploadID == upload.id }),
                  FileManager.default.fileExists(atPath: url(entry.path).path) else { continue }
            do { try await c.core { _ in try uploads.cancel(id: upload.id) } } catch { continue }
            restarted[upload.id] = upload.state == "paused"
        }
        try? root.path.write(to: marker, atomically: true, encoding: .utf8)
        return restarted
    }

    /// Once per launch, before anything can be staged: the old app's paths follow the app's new folder, the open name
    /// questions come back, and copies nothing refers to go.
    private func sweep() {
        LiveDefaults.shared.update {
            for index in $0.waitingUploads.indices {
                let path = $0.waitingUploads[index].path
                guard path.hasPrefix("/"), !FileManager.default.fileExists(atPath: path),
                      let container = path.range(of: "^.*/Data/Application/[^/]+", options: .regularExpression) else { continue }
                $0.waitingUploads[index].path = NSHomeDirectory() + path[container.upperBound...]
            }
        }
        if let data = try? Data(contentsOf: root.appending(path: "held.json")),
           let saved = try? JSONDecoder().decode([String: Held].self, from: data) {
            held = saved.filter { FileManager.default.fileExists(atPath: url($0.key).path) }
        }
        func read<T: Decodable>(_ name: String) -> T? {
            (try? Data(contentsOf: root.appending(path: name))).flatMap { try? JSONDecoder().decode(T.self, from: $0) }
        }
        saves = read("saves.json") ?? [:]
        sentSaves = read("sent.json") ?? [:]
        // Picked photos an app that was killed did not get to. The old app's copies have such names too: one that still has to
        // be uploaded stays, and so do all while the old app's list is not taken over. By name: the same folder can be
        // written with and without "/private".
        let waiting = Set(LiveDefaults.shared.waitingUploads.map(\.path).filter { $0.hasPrefix("/") }.flatMap { URL(filePath: $0).pathComponents })
        for copy in (try? FileManager.default.contentsOfDirectory(at: .cachesDirectory, includingPropertiesForKeys: nil)) ?? []
        where LiveDefaults.shared.takenOver && copy.lastPathComponent.hasPrefix("upload-") && !waiting.contains(copy.lastPathComponent) {
            try? FileManager.default.removeItem(at: copy)
        }
        let used = LiveDefaults.shared.waitingUploads.map(\.path) + held.keys
        for kind in ["n", "v"] {
            for name in (try? FileManager.default.contentsOfDirectory(atPath: url(kind).path)) ?? []
            where !used.contains(where: { $0.hasPrefix("\(kind)/\(name)/") }) {
                try? FileManager.default.removeItem(at: url("\(kind)/\(name)"))
            }
        }
    }

    private func close() {
        closes += 1
        loops.forEach { $0.cancel() }
        loops = []
        handles = nil
        items = []
    }

    private func clear() throws {
        clears += 1
        close()
        transport.cancelAll()
        preparing = []; done = []; finished = []; conflicts = []; held = [:]; errors = [:]; clashed = []; coreIDs = [:]
        (saves, sentSaves, shown, askedSaves, pausedSources, preparingShared) = ([:], [:], [:], [:], [], [:])
        if FileManager.default.fileExists(atPath: root.path) { try FileManager.default.removeItem(at: root) }
    }

    // MARK: The loop

    private func send() async {
        var failures = 0, online = false
        while !Task.isCancelled, let handles {
            var sent: UInt32 = 0
            let path = network.currentPath
            // At the start, when the network is back and every half minute.
            if path.status == .satisfied, !online || savesAsked.timeIntervalSinceNow < -30 {
                // Keys that members of a shared folder still need for what was put there.
                try? await offMain { try handles.uploads.publishPending() }
                await queueSaves()
            }
            online = path.status == .satisfied
            if path.status == .satisfied, items.contains(where: { $0.state == .waiting || $0.state == .sending }) {
                let signal: NetworkSignal = path.usesInterfaceType(.cellular) ? .cellular : .wifi
                let transport = transport
                var background = UIBackgroundTaskIdentifier.invalid
                background = UIApplication.shared.beginBackgroundTask { UIApplication.shared.endBackgroundTask(background) }
                do {
                    sent = try await offMain { try handles.uploads.runNext(limit: 4, network: signal, transport: transport) }
                    failures = 0
                } catch { failures += 1 }
                UIApplication.shared.endBackgroundTask(background)
            }
            moving = sent > 0
            await refresh()
            while online, !Task.isCancelled, let upload = finished.first {
                // Locked meanwhile, or no connection: the rest is made later, from the same source.
                guard await thumbnails(upload.path, upload.fileID, queued: upload.queued) else {
                    failures += 1
                    break
                }
                finished.removeAll { $0.path == upload.path }
                failures = 0
                discard(upload.path)
                // Asked for before the new ones were there, a list can have kept the old ones.
                if upload.path.hasPrefix("v/") { FileCore.of(c).dropThumbnails(upload.fileID) }
            }
            // Core puts off what met no network or a busy server; after any other failure the wait is here.
            if sent == 0 { try? await Task.sleep(for: .seconds(min(1 << min(failures, 5), 30))) }
        }
    }

    /// Makes and sends the thumbnails of a file anew. Takes the readable `file` over.
    func draw(_ id: FileID, from file: URL) {
        guard handles != nil, c.vaultKey != nil else { return }
        let path = "v/\(UUID().uuidString).0/\(file.lastPathComponent)"
        do {
            try FileManager.default.createDirectory(at: url(path).deletingLastPathComponent(), withIntermediateDirectories: true)
            try FileManager.default.moveItem(at: file, to: url(path))
            finished.append((path, id, false))
        } catch { discard(path) }
    }

    /// Whether the server or the session is what failed, and not the file. nil = the server answers for the file now.
    private func passing(_ error: Error, _ fileID: String) async -> Bool? {
        func passes(_ error: DriveError) -> Bool {
            switch error.kind {
            case .offline, .unreachable, .waitSeconds, .signedOut, .locked: true
            default: false
            }
        }
        let error = DriveError(error)
        // Core has one error for a server that fails, a file that is gone and a picture that cannot be drawn.
        guard error.kind == .other, error.code.isEmpty else { return passes(error) }
        struct Record: Decodable {}
        do {
            let _: Record = try await c.json("GET", "/api/v1/files/\(fileID)")
            return nil
        } catch { return passes(DriveError(error)) }
    }

    /// False = locked, or no answer from the server, before all were made.
    private func thumbnails(_ path: String, _ fileID: String, queued: Bool) async -> Bool {
        let asked = closes
        var open: Bool { asked == closes && c.vaultKey != nil }
        guard let handles, open else { return false }
        let type = UTType(filenameExtension: url(path).pathExtension)
        guard let thumbnails = handles.thumbnails, type?.conforms(to: .image) == true || type?.conforms(to: .movie) == true else { return true }
        if !queued {
            let file: FileData
            do { file = try await c.core { try $0.files().get(id: fileID) } } catch {
                return await passing(error, fileID) ?? true ? false : open
            }
            guard open else { return false }
            let source = url(path).path, key = c.vaultKey
            do {
                try await offMain {
                    let placeholder = (try? key?.deriveFileKey(fileId: Data(fileID.utf8))).flatMap { key in
                        ThumbnailCodec.picture(source, 64).flatMap { PhotoPlaceholder.seal($0, fileKey: key, fileId: fileID) }
                    }
                    for variant in ["small", "medium", "large"] {
                        _ = try thumbnails.enqueue(data: ThumbnailEnqueueData(
                            fileId: fileID, nameEncrypted: file.nameEncrypted, sourcePath: source, variant: variant,
                            createdAtMs: Int64(Date().timeIntervalSince1970 * 1000),
                            previewSealed: variant == "medium" ? placeholder : nil))
                    }
                }
            } catch { return true }
            for index in finished.indices where finished[index].path == path { finished[index].queued = true }
        }
        // One that cannot be drawn does not hold up the rest: core gives each a few tries and then drops it.
        // Only those of our own uploads: what is still to be fetched for other files does not hold them up.
        var failures = 0
        while failures < 400 {
            guard open else { return false }
            do {
                guard let made = try await offMain({ try thumbnails.runNextOwn(network: .wifi) }) else { break }
                // Locked while it was made: it goes as the others did.
                if c.vaultKey == nil { try? FileManager.default.removeItem(atPath: made) }
            } catch {
                if await passing(error, fileID) == true { return false }
                failures += 1
            }
        }
        return true
    }

    /// Thumbnails that Files asked for and core did not have in that size: fetched one by one, next to the uploads.
    private func fetchThumbnails() async {
        while !Task.isCancelled, let thumbnails = handles?.thumbnails {
            let path = network.currentPath
            var made: String?
            // Core makes those of our own uploads first, and these belong to the other loop.
            if finished.isEmpty, path.status == .satisfied {
                let signal: NetworkSignal = path.usesInterfaceType(.cellular) ? .cellular : .wifi
                made = try? await c.core { _ in try thumbnails.runNext(network: signal) }
                // Locked while it was on its way: it goes as the others did.
                if c.vaultKey == nil, let made { try? FileManager.default.removeItem(atPath: made) }
            }
            if made == nil { try? await Task.sleep(for: .seconds(5)) }
        }
    }

    private func refresh() async {
        guard let uploads = handles?.uploads else { return }
        let before = revision
        guard let list = try? await c.core({ _ in try uploads.list() }), before == revision, handles != nil else { return }
        let byID = Dictionary(list.map { ($0.id, $0) }) { first, _ in first }
        // Several uploads can share a file id, so a row is matched by core's id of its own upload.
        let latest = Dictionary(list.map { ($0.fileId, $0) }) { $0.id > $1.id ? $0 : $1 }
        var rows: [UploadItem] = [], ids: [String: Int64] = [:], owned = Set<Int64>()
        for entry in LiveDefaults.shared.waitingUploads {
            guard let upload = entry.uploadID.flatMap({ byID[$0] }), upload.fileId == entry.fileID, upload.state != "cancelled" else {
                let error = errors[entry.path] ?? (FileManager.default.fileExists(atPath: url(entry.path).path) ? nil : Self.gone)
                rows.append(UploadItem(id: entry.path, name: entry.name, folder: entry.parent, state: error.map { .failed($0) } ?? .waiting,
                                       size: entry.size))
                continue
            }
            owned.insert(upload.id)
            switch upload.state {
            case "succeeded":
                if saves[upload.fileId] == entry.path { sentSaves[upload.fileId] = Self.base(entry.path) }
                forget(entry.path)
                done.append(UploadItem(id: entry.path, name: entry.name, folder: entry.parent, progress: 1, state: .done, size: entry.size))
                finished.append((entry.path, upload.fileId, false))
                c.filesChanged()
            default:
                ids[entry.path] = upload.id
                if upload.state == "failed", upload.lastError == "stale_base_version" { clashed.insert(entry.path) }
                var shown = row(entry.path, entry.name, entry.parent, upload)
                shown.size = entry.size
                rows.append(shown)
            }
        }
        // Queued by another service (a duplicate): its folder is not known here. A failed one stays until a newer one.
        for upload in list where !owned.contains(upload.id) && (["queued", "running", "paused"].contains(upload.state)
            || upload.state == "failed" && latest[upload.fileId]?.id == upload.id) {
            ids["core-\(upload.id)"] = upload.id
            rows.append(row("core-\(upload.id)", upload.name, nil, upload))
        }
        coreIDs = ids
        let next = preparing + rows + done
        if next != items { items = next }
    }

    private func row(_ id: String, _ name: String, _ folder: FileID?, _ upload: UploadData) -> UploadItem {
        // Core keeps the reason of the last try: it is about now only while the upload waits for the next one.
        let reason = upload.state == "queued" && !moving ? upload.lastError.flatMap(Self.waitsFor) : nil
        let state: UploadState = switch upload.state {
        case "paused": .paused
        case "failed": .failed(clashed.contains(id) ? DriveError(kind: .conflict, text: "Two versions, choose one") : Self.failure(upload.lastError ?? ""))
        default:
            network.currentPath.status == .satisfied && reason == nil && (upload.state == "running" || upload.progress > 0) ? .sending : .waiting
        }
        return UploadItem(id: id, name: name, folder: folder, progress: upload.progress, state: state, reason: reason)
    }

    /// The code at the end of core's `last_error`: "<what was tried>: <code>", or the code alone.
    private static func code(_ last: String) -> String { last.components(separatedBy: ": ").last ?? last }

    /// Why an upload that is tried again by itself has not gone yet, in a few words; nil when there is nothing to say.
    private static func waitsFor(_ last: String) -> String? {
        switch code(last) {
        case "no_answer": "Beebeeb isn't answering"
        case let code where code.hasPrefix("http_5"): "Beebeeb isn't answering"
        case "upload_in_progress": "This file is already being uploaded"
        case "quota_exceeded": "Your storage is full"
        case let code where planRefusal(code: code) != nil: "Uploads are paused on this account"
        default: nil
        }
    }

    private static func failure(_ last: String) -> DriveError {
        let code = code(last)
        if let ended = planRefusal(code: code) { return DriveError(kind: code == "plan_required" ? .needsPlan : .readOnly, code: code, text: ended) }
        return switch code {
        case "quota_exceeded": DriveError(kind: .storageFull, text: "Your storage is full.")
        case "billing_read_only", "billing_suspended", "account_frozen":
            DriveError(kind: .readOnly, code: code, text: "Uploads are paused on this account.")
        case "ended_elsewhere": DriveError(kind: .other, code: code, text: "This upload was stopped somewhere else. Try again to upload the file.")
        case "upload_in_progress": DriveError(kind: .other, code: code, text: "This file is already being uploaded. Try again in a moment.")
        case "no_answer": .offline
        case let code where code.hasPrefix("http_5"):
            DriveError(kind: .unreachable, code: code, text: "Beebeeb isn't answering. Try again in a moment.")
        case let code where code.contains("426"): DriveError(kind: .updateNeeded, text: "Update Beebeeb Drive to keep uploading.")
        default: DriveError(kind: .other, text: "This upload failed. Try again.")
        }
    }

    // MARK: Shared folders

    /// Something still waits here, or is being prepared.
    var holdsAny: Bool { !held.isEmpty || !preparing.isEmpty || !LiveDefaults.shared.waitingUploads.isEmpty }

    /// The person moved `ids`, with `inside` in them, or put them in Trash (`place` nil): what still waits to go there
    /// goes to the members of the folder it is in now. Core does the same for what it holds itself.
    func moved(_ ids: [FileID], inside: Set<FileID>, to place: (folder: FileID?, shared: FileID?)?) {
        let ids = Set(ids), within = ids.union(inside)
        func shared(_ now: FileID?, _ parent: FileID?) -> FileID? {
            guard let parent, within.contains(parent) else { return now }
            // A shared folder that moved along keeps its members.
            if place != nil, let now, within.contains(now) { return now }
            return place?.shared
        }
        LiveDefaults.shared.update {
            for index in $0.waitingUploads.indices {
                let entry = $0.waitingUploads[index]
                if let place, let file = entry.fileID, ids.contains(file) {
                    ($0.waitingUploads[index].parent, $0.waitingUploads[index].sharedFolderId) = (place.folder, place.shared)
                } else {
                    $0.waitingUploads[index].sharedFolderId = shared(entry.sharedFolderId, entry.parent)
                }
            }
        }
        let changed = held.mapValues { asked in
            var asked = asked
            asked.sharedFolderId = shared(asked.sharedFolderId, asked.folder)
            return asked
        }
        if !held.isEmpty { held = changed }
        for row in preparing { preparingShared[row.id] = shared(preparingShared[row.id], row.folder) }
    }

    func sendWaitingKeys() async -> Int {
        guard let uploads = handles?.uploads,
              let waiting = try? await c.core({ _ in try uploads.waitingKeyCount() }), waiting > 0 else { return 0 }
        let (answers, answer) = AsyncStream<UInt32>.makeStream()
        let sending = Task {
            // Core sends the key of what was just moved once it has read the move back.
            try? await FileCore.of(c).pull()
            let left = try? await c.core { _ in try uploads.publishAllKeys() }
            answer.yield(left ?? waiting)
        }
        let limit = Task {
            try? await Task.sleep(for: .seconds(5))
            answer.yield(waiting)
        }
        defer { sending.cancel(); limit.cancel() }
        for await left in answers { return Int(left) }
        return Int(waiting)
    }

    // MARK: Queue

    /// Queues a staged source and records it. `replacing` makes it a new version of that file. `shared`: the shared folder it
    /// goes into, whose members can then open it.
    @discardableResult
    private func enqueue(_ path: String, _ name: String, _ folder: FileID?, shared: FileID? = nil,
                         replacing: FileID? = nil) async throws -> Int64 {
        let uploads = try opened().uploads, account = clears
        queueing.insert(path)
        defer { queueing.remove(path) }
        let source = url(path)
        let sourcePath = source.path
        let mime = UTType(filenameExtension: (name as NSString).pathExtension)?.preferredMIMEType
        let base = Self.base(path)
        let (id, fileID) = try await c.core { client -> (Int64, String) in
            let id: Int64
            if let replacing {
                let file = try client.files().get(id: replacing)
                do {
                    id = try uploads.enqueueReplacement(data: UploadReplacementData(
                        sourcePath: sourcePath, name: file.name, mimeType: file.mimeType ?? mime, fileId: replacing,
                        baseVersionNumber: base ?? file.versionNumber ?? 1, currentNameEncrypted: file.nameEncrypted))
                } catch ServiceError.Crypto {
                    // Its content is under the key of who sent it: core makes no new version of it.
                    throw DriveError(kind: .refused, text: "Someone else added this file, so it can't be changed here. Save your text as a new file.")
                }
            } else {
                id = try uploads.enqueue(data: UploadEnqueueData(sourcePath: sourcePath, name: name, mimeType: mime, parentId: folder,
                                                                    sharedFolderId: shared))
            }
            guard let upload = try uploads.list().first(where: { $0.id == id }) else { throw ServiceError.Unavailable }
            return (id, upload.fileId)
        }
        try same(account)
        let size = (try? source.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0
        LiveDefaults.shared.update {
            $0.waitingUploads.removeAll { $0.path == path }
            $0.waitingUploads.append(.init(fileID: fileID, uploadID: id, name: name, parent: folder, sharedFolderId: shared, mimeType: mime, size: Int64(size),
                                           path: path))
        }
        errors[path] = nil
        revision += 1
        return id
    }

    /// Takes a row's upload out of core, with its staged chunks and what the server holds of an unfinished one.
    private func discardQueued(_ row: String, fileID: String?) async throws {
        let uploads = try opened().uploads
        revision += 1
        guard let id = coreIDs[row] else {
            // Nothing of it in core: the server may still hold the old app's half upload.
            if let fileID, !row.hasPrefix("v/") { await abandon(fileID) }
            return
        }
        try await c.core { _ in try uploads.cancel(id: id) }
        coreIDs[row] = nil
    }

    private func abandon(_ fileID: String) async {
        _ = try? await c.send(AuthHttpRequest(method: "POST", path: "/api/v1/files/\(fileID)/upload/abandon", bodyJson: nil,
                                              needsSession: true, confirmToken: nil))
    }

    private func forget(_ path: String) {
        LiveDefaults.shared.update { $0.waitingUploads.removeAll { $0.path == path } }
        errors[path] = nil
        revision += 1
    }

    private func opened() throws -> Handles {
        guard let handles else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive to upload.") }
        return handles
    }

    private func queued(_ row: String) throws -> (UploadServiceHandle, Int64) {
        guard let id = coreIDs[row] else { throw DriveError(kind: .other, text: "This upload has not started yet.") }
        return (try opened().uploads, id)
    }

    /// Core's plan answer. No usable answer lets the upload queue: the server decides again.
    func checkAllowed() async throws {
        func body(_ path: String) async -> String? {
            let request = AuthHttpRequest(method: "GET", path: path, bodyJson: nil, needsSession: true, confirmToken: nil)
            let answer = try? await c.send(request)
            return answer?.status == 200 ? answer?.bodyJson : nil
        }
        let document = await body("/api/v1/onboarding"), subscription = await body("/api/v1/billing/subscription")
        guard let answer = planAnswer(document: document, subscription: subscription), !answer.mayUpload else { return }
        throw DriveError(kind: answer.needsPlan ? .needsPlan : .readOnly, text: answer.reason ?? "Uploads are paused on this account.")
    }

    private func siblings(_ folder: FileID?) async throws -> [FileData] {
        guard let store = c.store else { return [] }
        return try await c.core { client in
            var all: [FileData] = []
            var after: String?
            repeat {
                let page = try client.files().childrenPage(store: store, parentId: folder, sort: .name, after: after, limit: 500)
                all += page.records()
                after = page.nextCursor()
            } while after != nil
            return all
        }
    }

    /// Every name in the folder, with what is on its way there.
    private func taken(_ folder: FileID?) async throws -> [String] {
        try await siblings(folder).map(\.name) + LiveDefaults.shared.waitingUploads.filter { $0.parent == folder }.map(\.name)
    }

    private static func fold(_ name: String) -> String { name.precomposedStringWithCanonicalMapping.lowercased() }

    // MARK: Sources

    private func url(_ path: String) -> URL { path.hasPrefix("/") ? URL(filePath: path) : sources.appending(path: path) }

    /// Removes our own copy, or the one the old app made (an absolute path inside this app).
    private func discard(_ path: String) {
        if !path.hasPrefix("/") {
            try? FileManager.default.removeItem(at: url(path).deletingLastPathComponent())
        } else if path.hasPrefix(NSHomeDirectory() + "/") {
            try? FileManager.default.removeItem(atPath: path)
        }
    }

    /// The version a queued new version was made from.
    private static func base(_ path: String) -> Int32? {
        let parts = path.split(separator: "/")
        guard parts.count == 3, parts[0] == "v" else { return nil }
        return parts[1].split(separator: ".").dropFirst().first.flatMap { Int32($0) }
    }

    private func version(_ id: FileID) async throws -> Int32 {
        try await c.core { try $0.files().get(id: id).versionNumber ?? 1 }
    }

    /// Moves a source of ours between "n/" and "v/" and answers its new path.
    private func move(_ path: String, to kind: String, base: Int32? = nil) throws -> String {
        let parts = path.split(separator: "/").map(String.init)
        let folder = "\(kind)/\(parts[1].prefix { $0 != "." })" + (base.map { ".\($0)" } ?? "")
        let target = sources.appending(path: folder, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
        try FileManager.default.moveItem(at: url(path).deletingLastPathComponent(), to: target)
        return "\(folder)/\(parts[2])"
    }

    /// `move` for a source that is already recorded.
    private func relocate(_ path: String, to kind: String, base: Int32? = nil) throws -> String {
        let new = try move(path, to: kind, base: base)
        LiveDefaults.shared.update {
            for index in $0.waitingUploads.indices where $0.waitingUploads[index].path == path { $0.waitingUploads[index].path = new }
        }
        coreIDs[path] = nil
        return new
    }

    private static func name(of source: UploadSource) -> String {
        switch source {
        case .file(let url): url.lastPathComponent
        case .data(_, let name): name
        case .photo: "Photo"
        case .picked(let name, _): name
        }
    }

    /// A readable copy in our own protected folder, under a directory of its own.
    private func stage(_ source: UploadSource) async throws -> (path: String, name: String) {
        let folder = "n/\(UUID().uuidString)", account = clears
        let directory = sources.appending(path: folder, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        do {
            var name = Self.name(of: source).replacingOccurrences(of: "/", with: "_")
            switch source {
            case .data(let data, _):
                try data.write(to: directory.appending(path: name))
            case .file(let file):
                let target = directory.appending(path: name)
                try await Task.detached {
                    let scoped = file.startAccessingSecurityScopedResource()
                    defer { if scoped { file.stopAccessingSecurityScopedResource() } }
                    var coordination: NSError?
                    var copy: Result<Void, Error> = .failure(CocoaError(.fileReadUnknown))
                    NSFileCoordinator().coordinate(readingItemAt: file, error: &coordination) { readable in
                        copy = Result { try FileManager.default.copyItem(at: readable, to: target) }
                    }
                    if let coordination { throw coordination }
                    try copy.get()
                }.value
            case .picked(_, let load):
                let file = try await load()
                defer { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
                try same(account)
                name = file.lastPathComponent
                let target = directory.appending(path: name)
                try await Task.detached { try FileManager.default.copyItem(at: file, to: target) }.value
            case .photo(let assetID):
                guard let asset = PHAsset.fetchAssets(withLocalIdentifiers: [assetID], options: nil).firstObject else { throw Self.gone }
                let all = PHAssetResource.assetResources(for: asset)
                let video = asset.mediaType == .video
                let wanted: [PHAssetResourceType] = video ? [.fullSizeVideo, .video] : [.fullSizePhoto, .photo]
                guard let resource = wanted.compactMap({ type in all.first { $0.type == type } }).first ?? all.first else { throw Self.gone }
                // An edited picture is called "FullSizeRender": the name stays the original's.
                let original = all.first { $0.type == (video ? .video : .photo) } ?? resource
                name = (original.originalFilename as NSString).deletingPathExtension + "."
                    + (resource.originalFilename as NSString).pathExtension
                let options = PHAssetResourceRequestOptions()
                options.isNetworkAccessAllowed = true
                try await PHAssetResourceManager.default().writeData(for: resource, toFile: directory.appending(path: name), options: options)
            }
            return ("\(folder)/\(name)", name)
        } catch {
            try? FileManager.default.removeItem(at: directory)
            throw error
        }
    }

    private func offMain<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            queue.async { continuation.resume(with: Result(catching: work)) }
        }
    }
}
