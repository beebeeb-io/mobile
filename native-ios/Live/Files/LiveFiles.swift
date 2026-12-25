import CoreGraphics
import DriveCore
import Foundation

/// Lists, search and trash from core's store; every write through core, then a catch-up so the store has it.
@MainActor @Observable final class LiveFiles: FilesService {
    @ObservationIgnored private let c: LiveContext
    @ObservationIgnored private let transfers: LiveTransfers
    private let core: FileCore
    private let gate = LoadGate(8)
    @ObservationIgnored private let placeholders: PhotoPlaceholders
    /// Photos the server has no small picture of.
    @ObservationIgnored private var noSmall: Set<FileID> = []
    private(set) var emptying: TrashProgress?
    /// The Trash as last added up. Read again after a change to it from here, when the Trash is opened, and after a minute.
    @ObservationIgnored private var summary: (read: Date, trash: TrashSummary)?
    @ObservationIgnored private var trashChanges = 0
    /// What was kept on this iPhone or pinned when it went to Trash, for when it comes back.
    @ObservationIgnored private var kept: Set<FileID> = []
    @ObservationIgnored private var pinned: Set<FileID> = []

    init(_ c: LiveContext, transfers: LiveTransfers) {
        self.c = c
        self.transfers = transfers
        core = .of(c)
        placeholders = PhotoPlaceholders(c)
        c.onClose { [weak self] in self?.noSmall = [] }
    }

    /// Core's first sync is one call that gives no count, so there is no progress to show.
    var firstLoad: FirstLoad? { nil }

    var changes: AsyncStream<FileID?> { core.changes() }
    var syncState: SyncState { core.syncState }

    // MARK: Reading

    func children(of folder: FileID?, sort: FileSort, reversed: Bool, after: String?) async throws -> Page<FileItem> {
        let sort: FileSortKind = switch sort {
        case .name: .name
        case .modified: .modified
        case .size: .size
        case .kind: .kind
        }
        try await open(folder)
        guard reversed else { return try await core.children(folder, sort, after) }
        // Core pages one way only: the whole folder, turned round, folders still first.
        var items: [FileItem] = [], next: String?
        repeat {
            try Task.checkCancellation()
            let page = try await core.children(folder, sort, next, limit: 500)
            items += page.items
            next = page.next
        } while next != nil
        return Page(items: items.filter(\.isFolder).reversed() + items.filter { !$0.isFolder }.reversed())
    }

    func children(of folder: FileID?, sort: FileSort, reversed: Bool, foldersFirst: Bool, after: String?) async throws -> Page<FileItem> {
        do {
            guard !foldersFirst else { return try await children(of: folder, sort: sort, reversed: reversed, after: after) }
            // Core lists folders first only: the whole folder, sorted as one list.
            try await open(folder)
            let items = try await core.all(folder)
            return Page(items: await Task.detached(priority: .userInitiated) { Self.sorted(items, sort, reversed) }.value)
        } catch let error as DriveError where [.offline, .unreachable, .signedOut].contains(error.kind) {
            // Somebody else's folder is not in the store: what is kept of it is listed.
            guard let folder, after == nil, case let kept = core.kept(inside: folder), !kept.isEmpty else { throw error }
            return Page(items: Self.sorted(kept, sort, reversed))
        }
    }

    private nonisolated static func sorted(_ items: [FileItem], _ sort: FileSort, _ reversed: Bool) -> [FileItem] {
        func name(_ a: FileItem, _ b: FileItem) -> Bool { a.name.localizedStandardCompare(b.name) == .orderedAscending }
        let items = items.sorted { a, b in
            switch sort {
            case .name: name(a, b)
            case .modified: (a.modified ?? .distantPast) > (b.modified ?? .distantPast)
            case .size: a.size == b.size ? name(a, b) : a.size > b.size
            case .kind: a.kind == b.kind ? name(a, b) : String(describing: a.kind) < String(describing: b.kind)
            }
        }
        return reversed ? items.reversed() : items
    }

    /// A locked folder, and every folder inside it, is not listed until it is unlocked. Every listing by a screen starts
    /// here.
    private func open(_ folder: FileID?) async throws {
        if let folder {
            let inside = await core.inLockedFolders()
            if !core.isOpen(folder) || inside.contains(folder) { throw DriveError(kind: .locked, text: "This folder is locked.") }
        }
        core.rememberOnce(folder)
    }

    func offlineItems() async throws -> [FileItem] {
        let defaults = LiveDefaults.shared
        let kept = defaults.offlineFiles, folders = defaults.offlineFolders
        var items: [FileItem] = []
        // Nothing from inside a locked folder, and what a kept folder holds at any depth is listed by its folder.
        let inside = await core.inLockedFolders()
        let folded = Set(folders.flatMap { core.members[$0] ?? [] })
        for id in folders.union(kept.keys) where !inside.contains(id) && !folded.contains(id) {
            if let data = try? await core.known(id) {
                // What is inside a kept folder is listed by its folder.
                if !data.isTrashed && !(data.parentId.map(folders.contains) ?? false) { items.append(core.item(data)) }
            } else if let item = core.keptItem(id) {
                items.append(item)
            }
        }
        return items.sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
    }

    func offline(_ id: FileID) -> OfflineState { core.offline(id) }

    func exportVersion(_ id: FileID, _ versionID: String) async throws -> URL { try await core.version(id, versionID) }

    func syncProblems() async throws -> [SyncProblem] { try await transfers.syncProblems() }
    func retrySync(_ id: String?) async throws { try await transfers.retrySync(id) }
    func resolveSync(_ id: String, _ choice: ConflictChoice) async throws { try await transfers.settle(id, choice) }

    func recent() async throws -> [FileItem] { try await core.newest(20) }

    func search(_ query: String, filter: SearchFilter, after: String?) async throws -> Page<FileItem> {
        let filter: SearchFilterKind = switch filter {
        case .all: .all
        case .folders: .folders
        case .photos: .photos
        case .videos: .videos
        case .documents: .documents
        }
        let inside = await core.inLockedFolders()
        var cursor = after
        while true {
            let from = cursor
            let page = try await core.page { try $0.searchPage(store: $1, query: query, filter: filter, after: from, limit: 200) }
            let items = page.items.filter { !inside.contains($0.id) }
            // A page may be empty and still have a next one.
            if !items.isEmpty || page.next == nil { return Page(items: items, next: page.next) }
            cursor = page.next
        }
    }

    /// Trash as the server has it: the local store holds nothing that was trashed before it was made.
    private func trashPage(after: String?, limit: UInt16) async throws -> Page<FileItem> {
        try await core.page(local: false) { files, _ in try files.listPage(parentId: nil, trashed: true, cursor: after, limit: limit) }
    }

    func trashed(after: String?) async throws -> Page<FileItem> {
        if after == nil { trashChanged() }
        let page = try await trashPage(after: after, limit: 200)
        return Page(items: await core.dated(page.items), next: page.next)
    }

    private func trashChanged() {
        summary = nil
        trashChanges += 1
    }

    func trashSummary() async throws -> TrashSummary {
        if let summary, summary.read > .now - 60 { return summary.trash }
        let asked = trashChanges
        var count = 0, bytes: Int64 = 0, next: String?
        repeat {
            try Task.checkCancellation()
            let after = next
            let page = try await trashPage(after: after, limit: 500)
            count += page.items.count
            bytes += page.items.reduce(0) { $0 + $1.size }
            next = page.next
        } while next != nil
        let trash = TrashSummary(count: count, bytes: bytes)
        if asked == trashChanges { summary = (.now, trash) }
        return trash
    }

    func item(_ id: FileID) async throws -> FileItem { core.item(try await core.current(id)) }

    func sharedWithMe(_ folder: FileID) -> SharedFolderNote? {
        core.sharedRoot(folder) == nil ? nil : core.isUnopened(folder) ? .unreadable : .readOnly
    }

    func path(_ id: FileID) async throws -> [FileItem] {
        // Somebody else's: from what they shared down.
        if let root = core.sharedRoot(id) {
            var folders: [FileItem] = [], next = id == root ? nil : try await core.known(id).parentId
            while let parent = next, folders.count < 64 {
                let folder = try await core.known(parent)
                folders.insert(core.item(folder), at: 0)
                next = parent == root ? nil : folder.parentId
            }
            return folders
        }
        if await core.inLockedFolders().contains(id) { throw DriveError(kind: .locked, text: "This folder is locked.") }
        var folders: [FileItem] = []
        var next = try await core.known(id).parentId
        while let parent = next, folders.count < 64 {
            let folder = try await core.known(parent)
            folders.insert(core.item(folder), at: 0)
            next = folder.parentId
        }
        return folders
    }

    func pins() async throws -> [FileItem] {
        var items: [FileItem] = []
        let inside = await core.inLockedFolders()
        for id in LiveDefaults.shared.pins where !inside.contains(id) {
            if let data = try? await core.known(id), !data.isTrashed { items.append(core.item(data)) }
        }
        return items
    }

    func refresh(folder: FileID?) async throws {
        trashChanged()
        core.forgetLatest()
        try await core.pull()
        await core.remember(folder)
        core.announce()
    }

    func details(_ id: FileID) async throws -> FileDetails {
        let data = try await core.current(id)
        // The history of somebody else's file is theirs.
        let versions = data.isFolder || data.sharedRootId != nil ? [] : try await c.core { try $0.files().versions(id: id) }
        let country = data.storageCountry.flatMap { Locale.current.localizedString(forRegionCode: $0) }
        let proof = ProofInfo(cipher: "AES-256-GCM", chunks: Int(data.chunkCount ?? 1), place: country ?? "Europe")
        return FileDetails(
            item: core.item(data), path: try await path(id),
            versions: versions.map {
                FileVersion(id: $0.id, number: Int($0.number),
                            date: Date(timeIntervalSince1970: Double($0.createdAtMs ?? 0) / 1000),
                            size: Int64(clamping: $0.sizeBytes), current: $0.current)
            },
            proof: proof)
    }

    func thumbnail(_ id: FileID, _ size: ThumbSize) async throws -> Data? {
        // The small pictures of somebody else's file are its owner's alone.
        guard core.isOpen(id), core.sharedRoot(id) == nil else { return nil }
        let data = try await core.known(id)
        guard data.hasThumbnail, let thumbnails = try await core.handles().thumbnails else { return nil }
        core.dropOldThumbnails(data)
        guard await gate.enter() else { throw CancellationError() }
        defer { gate.leave() }
        try Task.checkCancellation()
        let name = data.nameEncrypted
        func read(_ variant: String) async throws -> Data {
            try await c.core { _ in
                let path = try thumbnails.get(fileId: id, nameEncrypted: name, variant: variant)
                return try Data(contentsOf: URL(filePath: path))
            }
        }
        switch size {
        case .tile: return try await read("medium")
        case .screen: return try await read("large")
        case .row:
            if noSmall.contains(id) { return try await read("medium") }
            do { return try await read("small") } catch {
                // Core has one error for "not there"; no connection, a wait, a lock and a cancel have their own.
                let missed = DriveError(error)
                guard missed.kind == .other, missed.code.isEmpty else { throw error }
                let picture = try await read("medium")
                noSmall.insert(id)
                return picture
            }
        }
    }

    func placeholder(_ id: FileID) async -> CGImage? {
        guard core.isOpen(id), core.sharedRoot(id) == nil, let sealed = try? await core.known(id).previewSealed else { return nil }
        return await placeholders.picture(id, sealed)
    }

    // MARK: Writing

    /// Core's rule for a new name among the folder's other names.
    private func checked(_ name: String, in folder: FileID?, except: FileID? = nil) async throws -> String {
        let store = try await core.handles().store
        let check = try await c.core {
            try $0.files().checkNameIn(store: store, parentId: folder, except: except, name: name, extension: nil, kind: .named)
        }
        if let problem = check.problem { throw DriveError(kind: .refused, text: problem) }
        return check.name
    }

    /// Runs `write` for every id, goes on past a failure and throws the first one. `then` hears which ones were done.
    private func each(_ ids: [FileID], gone: Bool = false, back: Bool = false, then: (([FileID]) -> Void)? = nil,
                      _ write: @escaping @Sendable (FileServiceHandle, String) throws -> Void) async throws {
        var failure: Error?, done: [FileID] = []
        for id in ids {
            do {
                try await c.core { try write($0.files(), id) }
                done.append(id)
            } catch { failure = failure ?? error }
        }
        trashChanged()
        then?(done)
        if back, !done.isEmpty { await core.cameBack(done) } else { await core.wrote(done, gone: gone, arrived: !gone) }
        if let failure { throw failure }
    }

    func newFolder(_ name: String, in folder: FileID?, trail: [FileID]) async throws -> FileItem {
        let name = try await checked(name, in: folder), shared = await core.sharedFolder(in: trail)
        let data = try await c.core { try $0.files().createFolder(name: name, parentId: folder, sharedFolderId: shared) }
        await core.wrote([data.id], arrived: true)
        core.publishKeys()
        return core.item(data)
    }

    /// What is in each of these folders, at any depth: read before they move or go, and only for uploads that still wait.
    private func foldersWithin(_ ids: [FileID]) async -> [FileID: Set<FileID>] {
        guard transfers.holdsAny else { return [:] }
        var inside: [FileID: Set<FileID>] = [:]
        for id in ids { inside[id] = await core.inLockedFolders([id]) }
        return inside
    }

    func rename(_ id: FileID, to name: String) async throws {
        let name = try await checked(name, in: try await core.current(id).parentId, except: id)
        _ = try await c.core { try $0.files().rename(id: id, newName: name) }
        _ = try? await core.get(id)
        await core.wrote([id])
    }

    func move(_ ids: [FileID], to folder: FileID?, trail: [FileID]) async throws {
        let shared = await core.sharedFolder(in: trail)
        // Core gives the members the keys of what the store has in these folders: what just went into them counts too.
        // Only a folder has keys to give; moved files change nothing.
        var movesFolder = false
        if shared != nil {
            for id in ids {
                if (try? await core.current(id))?.isFolder == true {
                    movesFolder = true
                    break
                }
            }
        }
        if shared != nil && movesFolder { await core.pull(atMost: .seconds(5)) }
        let inside = await foldersWithin(ids)
        defer { core.publishKeys() }
        try await each(ids, then: { [transfers] done in
            transfers.moved(done, inside: done.reduce(into: []) { $0.formUnion(inside[$1] ?? []) }, to: (folder, shared))
        }) { _ = try $0.moveEntry(id: $1, parentId: folder, sharedFolderId: shared) }
        for id in ids { _ = try? await core.get(id) }
    }

    func duplicate(_ id: FileID, trail: [FileID]) async throws {
        // A copy of the uploads' own: core's readable one goes at a lock.
        let staged = FileCore.cache.appending(path: "export/staged", directoryHint: .isDirectory)
        let copy: URL
        do { copy = try await core.readable(id, in: staged, whole: true).url } catch let error as DriveError where error.kind == .tooLarge {
            throw DriveError(kind: .tooLarge, text: "This file is too large to duplicate on this iPhone.")
        }
        defer { try? FileManager.default.removeItem(at: copy.deletingLastPathComponent()) }
        let file = try await core.current(id)
        // The copy's own name can be a shortened one.
        _ = try await transfers.take(copy, into: file.parentId, trail: trail.last == file.parentId ? trail : [], named: file.name)
    }

    func setPinned(_ id: FileID, _ on: Bool) async throws {
        LiveDefaults.shared.update {
            $0.pins.removeAll { $0 == id }
            if on { $0.pins.append(id) }
        }
        core.announce()
    }

    func unlock(_ id: FileID) async throws -> Bool { await core.unlock(id) }

    func setLocked(_ id: FileID, _ on: Bool) async throws {
        if !on { try await core.gate(id) }
        LiveDefaults.shared.update { if on { $0.lockedFiles.insert(id) } else { $0.lockedFiles.remove(id) } }
        core.forgetUnlock(id)
        core.announce()
    }

    func setOffline(_ id: FileID, _ on: Bool) async throws {
        // Taking something off needs no server: what is kept is written down here.
        guard on else {
            var ids = [id] + (core.members[id] ?? [])
            if LiveDefaults.shared.offlineFolders.contains(id) { ids += (try? await core.files(under: id))?.map(\.id) ?? [] }
            core.unpinFolders(holding: id)
            return core.dropOffline(ids)
        }
        let data = try await core.current(id)
        guard data.isFolder else { return core.keepOffline([core.item(data)]) }
        core.keepOffline(try await core.files(under: id), folder: id)
        await core.reconcile()
    }

    func trash(_ ids: [FileID]) async throws {
        // An upload that has not arrived, or a new version waiting, stays: what is not there yet has nothing to put in Trash.
        let stays = Set(LiveDefaults.shared.waitingUploads.compactMap(\.fileID)).intersection(ids)
        let ids = ids.filter { !stays.contains($0) }
        // Before the write: the sync after it already lets go of what is in the Trash.
        let defaults = LiveDefaults.shared
        kept.formUnion(ids.filter { defaults.offlineFiles[$0] != nil || defaults.offlineFolders.contains($0) })
        pinned.formUnion(ids.filter(defaults.pins.contains))
        if !ids.isEmpty {
            let inside = await foldersWithin(ids)
            try await each(ids, gone: true, then: { [transfers] done in
                transfers.moved(done, inside: done.reduce(into: []) { $0.formUnion(inside[$1] ?? []) }, to: nil)
            }) { try $0.trash(id: $1) }
        }
        core.markTrashed(ids)
        core.dropOffline(ids)
        LiveDefaults.shared.update { $0.pins.removeAll(where: ids.contains) }
        guard stays.isEmpty else {
            throw DriveError(kind: .refused, text: stays.count == 1
                ? "One file is still uploading, so it stayed. Wait until it is sent, or discard the upload."
                : "\(stays.count) files are still uploading, so they stayed. Wait until they are sent, or discard the uploads.")
        }
    }

    func restore(_ ids: [FileID]) async throws {
        core.forgetTrashed(ids)
        try await each(ids, back: true) { try $0.restore(id: $1) }
        // As it was before it went to Trash.
        for id in ids {
            if pinned.remove(id) != nil { try? await setPinned(id, true) }
            guard kept.remove(id) != nil else { continue }
            if (try? await core.known(id))?.isFolder == true {
                // What is in it follows once the list is read.
                LiveDefaults.shared.update { _ = $0.offlineFolders.insert(id) }
                await core.reconcile()
            } else { try? await setOffline(id, true) }
        }
    }

    /// The token the server wants for a delete for good. It pays for one call: the one `stepUp` got first, then the
    /// password is asked again.
    private func confirmation() async throws -> String {
        if let token = c.takeConfirmation() { return token }
        if let token = try await c.confirmation("Confirm with your password to delete for good") { return token }
        throw DriveError(kind: .needsPassword, text: "Confirm with your password, then try again.")
    }

    /// What stopped a delete in parts, with how far it came: what is deleted stays deleted.
    private func partly(_ error: Error, done: Int, total: Int?) -> Error {
        guard done > 0 else { return error }
        let left = total.map { $0 - done } ?? 0
        let rest = left > 0 ? "\(left.formatted()) \(left == 1 ? "is" : "are") still in Trash" : "the rest is still in Trash"
        let text = "\(done.formatted()) \(done == 1 ? "item is" : "items are") deleted for good, \(rest). \(DriveError(error).text)"
        return DriveError(kind: .refused, text: text.trimmingCharacters(in: .whitespaces))
    }

    func deleteForever(_ ids: [FileID]) async throws {
        var refused = 0, done = 0, left = 0
        for start in stride(from: 0, to: ids.count, by: TrashProgress.part) {
            do {
                let token = try await confirmation()
                let batch = Array(ids[start..<min(start + TrashProgress.part, ids.count)])
                let result = try await c.core { try $0.files().deleteEntriesForever(ids: batch, confirmToken: token) }
                core.dropOffline(result.completed)
                done += result.completed.count
                refused += result.refused.count
                left += result.alreadyDone.count
                trashChanged()
                await core.wrote(result.completed, gone: true)
            } catch { throw partly(error, done: done, total: ids.count) }
        }
        var problems: [String] = []
        if refused > 0 { problems.append("\(refused) \(refused == 1 ? "item" : "items") couldn't be deleted.") }
        // Core names here what was no longer in Trash: restored on another device, and not deleted.
        if left > 0 { problems.append(left == 1 ? "1 item is no longer in Trash, so it wasn't deleted." : "\(left) items are no longer in Trash, so they weren't deleted.") }
        if !problems.isEmpty { throw DriveError(kind: .refused, text: problems.joined(separator: " ")) }
    }

    func emptyTrash() async throws {
        var more = true, refused = 0, done = 0
        trashChanged()
        let total = try? await trashSummary().count
        defer { emptying = nil }
        if let total { emptying = TrashProgress(done: 0, total: total) }
        while more {
            do {
                let token = try await confirmation()
                let result = try await c.core { try $0.files().emptyTrash(confirmToken: token) }
                core.dropOffline(result.completed)
                done += result.completed.count
                if let total { emptying = TrashProgress(done: min(done, total), total: total) }
                (more, refused) = (result.more && !result.completed.isEmpty, refused + result.refused.count)
                trashChanged()
                await core.wrote(result.completed, gone: true)
            } catch { throw partly(error, done: done, total: total) }
        }
        if refused > 0 { throw DriveError(kind: .refused, text: "\(refused) \(refused == 1 ? "item" : "items") couldn't be deleted.") }
    }

    func restoreVersion(_ id: FileID, _ versionID: String) async throws {
        try await core.checkRestorable(id, versionID)
        let h = try await core.handles()
        _ = try await c.core { try $0.files().restoreVersion(store: h.store, fileId: id, versionId: versionID) }
        let data = try? await core.get(id)
        await core.wrote([id])
        if let data, data.hasThumbnail, core.isOpen(id), data.sizeBytes <= UInt64(FileCore.downloadLimit) { Task { await redraw(id) } }
    }

    /// The server keeps the thumbnails of the version that was replaced: new ones are made from the present one.
    private func redraw(_ id: FileID) async {
        let staged = FileCore.cache.appending(path: "export/staged", directoryHint: .isDirectory)
        guard let copy = try? await core.readable(id, in: staged, whole: true).url else { return }
        defer { try? FileManager.default.removeItem(at: copy.deletingLastPathComponent()) }
        transfers.draw(id, from: copy)
    }

    // MARK: Copies

    /// The readable copies of an export or of an earlier version, once the share sheet or the preview is done with them.
    func discardCopies(_ urls: [URL]) {
        for url in urls {
            let folder = url.deletingLastPathComponent()
            if folder.deletingLastPathComponent().lastPathComponent == "export" { try? FileManager.default.removeItem(at: folder) }
        }
    }

    func exportCopy(_ ids: [FileID], zip: Bool) async throws -> [URL] {
        let folder = try FileCore.make(FileCore.cache.appending(path: "export/\(UUID().uuidString)", directoryHint: .isDirectory))
        var urls: [URL] = []
        do {
            for id in ids { urls.append(try await export(id, into: folder)) }
        } catch {
            // Nobody gets what was already written.
            try? FileManager.default.removeItem(at: folder)
            throw error
        }
        guard zip else { return urls }
        let source = urls.count == 1 && urls[0].hasDirectoryPath ? urls[0] : folder
        let target = FileCore.cache.appending(path: "export/\(UUID().uuidString)", directoryHint: .isDirectory)
        // Only the zip is handed out: what went into it goes.
        defer { try? FileManager.default.removeItem(at: folder) }
        let name = (source == folder ? "Beebeeb Drive" : source.lastPathComponent) + ".zip"
        return [try await Task.detached {
            let archive = try FileCore.make(target).appending(path: name)
            var coordination: NSError?, copy: Error?
            // Reading a folder "for uploading" is the system's zip.
            NSFileCoordinator().coordinate(readingItemAt: source, options: .forUploading, error: &coordination) {
                do { try FileManager.default.copyItem(at: $0, to: archive) } catch { copy = error }
            }
            if let error = coordination ?? copy {
                try? FileManager.default.removeItem(at: target)
                throw error
            }
            return archive
        }.value]
    }

    private func export(_ id: FileID, into folder: URL) async throws -> URL {
        try Task.checkCancellation()
        let data = try await core.current(id)
        // A copy that leaves the app keeps the extension it has, also one iOS does not know.
        var name = data.isFolder || !(data.name as NSString).pathExtension.isEmpty
            ? FileCore.safe(data.name) : FileCore.openable(data.name, data.mimeType)
        let taken = (try? FileManager.default.contentsOfDirectory(atPath: folder.path)) ?? []
        if taken.contains(name) { name = keepBothName(name: name, isFolder: data.isFolder, taken: taken) }
        if data.isFolder {
            try await core.gate(id)
            let inner = try FileCore.make(folder.appending(path: name, directoryHint: .isDirectory))
            for child in try await core.all(id) { _ = try await export(child.id, into: inner) }
            return inner
        }
        let url = folder.appending(path: name)
        // Text saved here that still waits to be sent is what the screen shows.
        if let saved = transfers.waitingSave(id) {
            try await core.gate(id)
            try FileManager.default.copyItem(at: saved.url, to: url)
            return url
        }
        let staged = FileCore.cache.appending(path: "export/staged", directoryHint: .isDirectory)
        let source = try await core.readable(id, in: staged, whole: true).url
        try FileManager.default.moveItem(at: source, to: url)
        return url
    }
}

@MainActor final class LoadGate {
    private var free: Int
    private var waiting: [(id: UUID, go: CheckedContinuation<Bool, Never>)] = []
    init(_ limit: Int) { free = limit }
    func enter() async -> Bool {
        if Task.isCancelled { return false }
        if free > 0 { free -= 1; return true }
        let id = UUID()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { go in
                if Task.isCancelled { go.resume(returning: false) } else { waiting.append((id, go)) }
            }
        } onCancel: { Task { @MainActor in self.drop(id) } }
    }
    private func drop(_ id: UUID) {
        guard let i = waiting.firstIndex(where: { $0.id == id }) else { return }
        waiting.remove(at: i).go.resume(returning: false)
    }
    func leave() { if let next = waiting.popLast() { next.go.resume(returning: true) } else { free += 1 } }
}
