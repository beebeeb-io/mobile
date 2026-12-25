import AVFoundation
import DriveCore
import Foundation
import LocalAuthentication
import Observation
import UniformTypeIdentifiers

/// What Files and previews share: core's handles while the vault is open, the sync loop, rows, locks, offline copies
/// and the readable copies on disk, which last only while a file is open.
@MainActor @Observable final class FileCore {
    struct Handles: Sendable {
        let store: StoreHandle
        let downloads: DownloadServiceHandle
        let uploads: UploadServiceHandle
        let thumbnails: ThumbnailServiceHandle?
        let sync: SyncServiceHandle
        let events: EventStreamHandle
    }

    private static var shared: FileCore?
    static func of(_ c: LiveContext) -> FileCore {
        if let shared, shared.c === c { return shared }
        let core = FileCore(c)
        shared = core
        return core
    }

    /// Core's preview cache and every readable copy; sign-out removes it, a lock removes the copies.
    nonisolated static let cache = URL.cachesDirectory.appending(path: "DriveLive/files", directoryHint: .isDirectory)
    /// Core's readable thumbnails: the ones Files fetched and the ones made for an upload.
    private nonisolated static let thumbs = [
        cache.appending(path: "thumbs"), URL.applicationSupportDirectory.appending(path: "DriveLive/uploads/thumbs"),
    ]

    let c: LiveContext
    private(set) var syncState = SyncState.idle(updated: nil)
    private(set) var progress: [FileID: Double] = [:]
    /// Offline copies being fetched, and the ones that failed.
    private(set) var queue: [FileID] = []
    private(set) var failed: Set<FileID> = []

    /// Every item read, by id: names, sealed names and parents without another call.
    @ObservationIgnored private var seen: [FileID: FileData] = [:]
    /// Folders whose share marks and services were asked for since the unlock.
    @ObservationIgnored private var remembered: Set<FileID?> = []
    @ObservationIgnored private var unlocked: Set<FileID> = []
    /// What the server last said of each file, while core's cache of opened files lasts.
    @ObservationIgnored private var served: [FileID: (name: String, version: Int)] = [:]
    /// The version each thumbnail was asked for, while core's thumbnails last.
    @ObservationIgnored private var pictured: [FileID: Int] = [:]
    /// Writes core confirmed while the whole list was still being read: the store has them only after that.
    @ObservationIgnored private var ahead: [FileID: Ahead] = [:]
    @ObservationIgnored private var aheadCount = 0
    /// Folders' item counts, videos' lengths and when items went to Trash: each only once it is known.
    @ObservationIgnored private var itemCounts: [FileID: Int] = [:]
    @ObservationIgnored private var durations: [FileID: TimeInterval] = [:]
    @ObservationIgnored private var trashedAt: [FileID: Date] = [:]
    /// The files under each kept folder, as the store last had them.
    @ObservationIgnored private(set) var members: [FileID: [FileID]] = [:]
    @ObservationIgnored private var snapshotFailed = false
    @ObservationIgnored private var opening: Task<Handles, Error>?
    @ObservationIgnored private(set) var first: Task<Void, Error>?
    @ObservationIgnored private var tasks: [Task<Void, Never>] = []
    @ObservationIgnored private var fetching: Task<Void, Never>?
    @ObservationIgnored private var listeners: [UUID: AsyncStream<FileID?>.Continuation] = [:]
    @ObservationIgnored private var listed: Set<FileID?> = [nil]
    @ObservationIgnored private var told: Set<String> = []
    @ObservationIgnored private var telling: Task<Void, Never>?
    @ObservationIgnored private var tellAgain = false
    @ObservationIgnored private var latest: (read: Date, count: Int, inside: Set<FileID>, files: [FileData])?
    @ObservationIgnored private var sequence: Int64?
    /// What others share with this account, by id: the shared item it came through. Only With me and the pages of a
    /// shared folder add to it, never a list of the account's own files.
    @ObservationIgnored private var sharedIn: [FileID: FileID] = [:]
    /// Pages of shared folders just read, by folder and cursor: a change elsewhere in the app asks for them again.
    @ObservationIgnored private var sharedPages: [String: SharedPage] = [:]
    /// Shared folders whose key does not open.
    @ObservationIgnored private var unopened: Set<FileID> = []
    /// What is kept of others' was compared with the server since the unlock.
    @ObservationIgnored private var sharedRead = false

    /// `foldersShared` as just read.
    @ObservationIgnored private var sharedOut: (read: Date, folders: Set<FileID>)?
    @ObservationIgnored private var sharesAsked = 0

    private struct SharedPage {
        let read: Date
        let files: [FileData]
        let next: String?
    }

    private struct Ahead {
        let order: Int
        /// The item as the server has it now; nil = no longer listed.
        let data: FileData?
        /// It was not in its folder before.
        let arrived: Bool
    }

    private init(_ c: LiveContext) {
        self.c = c
        c.onOpen { [weak self] in self?.start() }
        c.onClose { [weak self] in
            guard let self else { return }
            let open = opening
            stop()
            // Locked: what core kept readable goes too. An app that stays open without a session keeps it.
            if c.vaultKey == nil {
                (served, pictured) = ([:], [:])
                if let open { await Self.emptyCache(open) }
            }
        }
        c.onFilesChanged { [weak self] in
            guard let self else { return }
            latest = nil
            try? await pull()
            announce()
        }
        c.onSignOut("offline files") { [weak self] in try self?.clear() }
        // The app starts locked. Copies left behind by an app that was killed, core's too, and the readable offline
        // copies of an earlier build.
        Self.sweep()
        Self.remove(Self.inside(Self.cache.appending(path: "core")))
        // There can be thousands of these, and the launch does not wait for them.
        let left = Self.thumbs.flatMap(Self.inside)
        Task.detached { Self.remove(left) }
        try? FileManager.default.removeItem(at: URL.applicationSupportDirectory.appending(path: "DriveLive/files"))
    }

    private nonisolated static func emptyCache(_ open: Task<Handles, Error>) async {
        let handles = try? await open.value
        await Task.detached {
            try? handles?.downloads.clearCache()
            try? handles?.thumbnails?.clear()
            remove(inside(cache.appending(path: "core")) + thumbs.flatMap(inside))
        }.value
    }

    /// Core fetches again what its index names and the disk no longer has. The folders stay: core writes into them.
    private nonisolated static func inside(_ folder: URL) -> [URL] {
        (try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)) ?? []
    }

    private nonisolated static func remove(_ files: [URL]) {
        for url in files { try? FileManager.default.removeItem(at: url) }
    }

    private nonisolated static func sweep() {
        for name in ["open", "export", "save"] { try? FileManager.default.removeItem(at: cache.appending(path: name)) }
    }

    nonisolated static func make(_ folder: URL) throws -> URL {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        PlaintextStorageProtection.protect(folder)
        return folder
    }

    /// A name that is safe as one path component.
    nonisolated static func safe(_ name: String) -> String {
        let name = name.replacingOccurrences(of: "/", with: ":")
        return ["", ".", ".."].contains(name) ? "file" : String(name.suffix(120))
    }

    /// The name of a readable copy: with the extension of its stored type when the name has none iOS knows.
    nonisolated static func openable(_ name: String, _ mime: String?) -> String {
        let name = safe(name), ext = (name as NSString).pathExtension
        if !ext.isEmpty, let type = UTType(filenameExtension: ext), !type.isDynamic { return name }
        guard let mime, let known = UTType(mimeType: mime)?.preferredFilenameExtension else { return name }
        return "\(name).\(known)"
    }

    // MARK: Core

    func handles() async throws -> Handles {
        if let opening { return try await opening.value }
        guard let store = c.store else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        let path = c.storePath
        let cache = Self.cache.appending(path: "core").path
        let thumbs = Self.thumbs[0].path
        // The upload queue's settings and staging, as Transfers writes them: its loop sends what is queued here.
        let staged = URL.applicationSupportDirectory.appending(path: "DriveLive/uploads/staged").path
        let queueDevice = "00000000-0000-4000-8000-000000000043"
        let limit = UInt64(Self.downloadLimit)
        let device = LiveDefaults.shared.syncDeviceID ?? LiveDefaults.oldBackupDeviceID ?? UUID().uuidString.lowercased()
        LiveDefaults.shared.syncDeviceID = device
        _ = try Self.make(Self.cache)
        let task = Task {
            try await c.core { client in
                Handles(
                    store: store,
                    downloads: try client.downloads(store: store, cacheRoot: cache, cacheLimitBytes: limit, memoryClass: "mobile_app"),
                    uploads: try client.uploads(store: store, stagingRoot: staged, deviceId: queueDevice, product: "mobile-ios"),
                    thumbnails: try? client.thumbnails(store: store, codec: NoCodec(), cacheRoot: thumbs, cacheLimitBytes: 200 << 20,
                                                       platformName: "ios", deviceId: queueDevice, product: "mobile-ios"),
                    sync: try client.sync(storePath: path, deviceId: device),
                    events: client.events())
            }
        }
        opening = task
        do { return try await task.value } catch {
            opening = nil
            throw error
        }
    }

    /// The person's limit on downloaded files; until one is set, what the old loading profile allowed.
    static var downloadLimit: Int64 {
        LiveDefaults.shared.downloadLimit
            ?? (LiveDefaults.shared.photoLoading == "light" ? 150 << 20 : LiveDefaults.shared.photoLoading == "smooth" ? 1500 << 20 : 500 << 20)
    }

    /// Core's cache takes its limit when it opens. One that holds more than a lowered limit is emptied now.
    func limitDownloads(used: Int64) async throws {
        guard used > Self.downloadLimit else { return }
        let h = try await handles()
        try await c.core { _ in try h.downloads.clearCache() }
    }

    // MARK: Open and close

    private func start() {
        guard tasks.isEmpty else { return }
        syncState = .reading
        _ = snapshot()
        tasks = [
            Task { [weak self] in
                do { try await self?.pull() } catch {
                    if Task.isCancelled { return }
                    self?.syncState = .reconnecting
                    await self?.remember(nil)
                    await self?.reconcile()
                    self?.announce()
                }
                while !Task.isCancelled {
                    try? await Task.sleep(for: .seconds(15))
                    if !Task.isCancelled { try? await self?.pull() }
                }
            },
            Task { [weak self] in await self?.watchDownloads() },
        ]
        // What was still being fetched when the app went away.
        fetch(LiveDefaults.shared.offlineFiles.keys.filter { !hasCopy($0) })
    }

    /// The whole tree from the server. Until one has worked, every pull asks for it again.
    private func snapshot() -> Task<Void, Error> {
        snapshotFailed = false
        let task = Task { [weak self] in
            guard let self else { return }
            do {
                let h = try await handles()
                try await c.core { _ in try h.sync.refreshSnapshot() }
            } catch {
                snapshotFailed = true
                throw error
            }
        }
        first = task
        return task
    }

    private func stop() {
        tasks.forEach { $0.cancel() }
        fetching?.cancel()
        first?.cancel()
        (tasks, fetching, first, opening) = ([], nil, nil, nil)
        (seen, remembered, unlocked, progress, queue, failed, sequence) = ([:], [], [], [:], [], [], nil)
        told = []
        (itemCounts, durations, trashedAt, members, ahead) = ([:], [:], [:], [:], [:])
        (sharedPages, sharedRead, sharedOut) = ([:], false, nil)
        opens = [:]
        latest = nil
        syncState = .idle(updated: nil)
        Self.sweep()
    }

    private func clear() throws {
        stop()
        (served, pictured, sharedIn, unopened) = ([:], [:], [:], [])
        var blobs = [Self.cache]
        blobs += LiveDefaults.shared.offlineFiles.keys.map(Self.blob)
        for url in blobs where FileManager.default.fileExists(atPath: url.path) { try FileManager.default.removeItem(at: url) }
    }

    // MARK: Sync

    func changes() -> AsyncStream<FileID?> {
        let (stream, continuation) = AsyncStream<FileID?>.makeStream(bufferingPolicy: .unbounded)
        let id = UUID()
        listeners[id] = continuation
        continuation.onTermination = { [weak self] _ in Task { @MainActor in self?.listeners[id] = nil } }
        return stream
    }

    /// Core does not say which folder moved, so every folder that was read is named.
    /// The first change is told at once; those within a second after it together.
    func announce() {
        guard telling == nil else { tellAgain = true; return }
        tell()
        telling = Task { [weak self] in
            while true {
                try? await Task.sleep(for: .seconds(1))
                guard let self else { return }
                guard self.tellAgain else { self.telling = nil; return }
                self.tellAgain = false
                self.tell()
            }
        }
    }
    private func tell() { for continuation in listeners.values { for folder in listed { continuation.yield(folder) } } }

    /// A write from here shows in Recent at once.
    func forgetLatest() { latest = nil }

    /// Brings the store up to the server and tells the screens when something moved.
    func pull() async throws {
        let h = try await handles()
        let away = syncState == .reconnecting
        let walk = first.map { snapshotFailed ? snapshot() : $0 }
        let initial = walk != nil
        let covered: Int
        let last = sequence
        let caught: Int64?
        do {
            try await walk?.value
            // The walk stands at the moment it began: what changed since then comes after it.
            covered = aheadCount
            caught = try await c.core { _ in
                var at = last, rounds = 0
                while true {
                    do { try h.sync.catchUp(limit: 500) } catch let error as ServiceError {
                        switch error {
                        case .Network, .RetryAfter, .SessionExpired, .SessionRequired, .Authentication, .VaultClosed, .ScreenLocked, .Cancelled, .Storage: throw error
                        // A gap in the numbers arrives as `.Unavailable`: only the whole list closes it.
                        default: try h.sync.recoverGap(catchUpLimit: 500)
                        }
                    }
                    var newest = at
                    while let event = try? h.events.next(timeoutMs: 0) {
                        if event.kind == "sync_caught_up" { newest = event.sequenceId }
                    }
                    rounds += 1
                    // The server does not say that there is more: a round that moved nothing is the end.
                    if newest == at || rounds == 12 { return newest }
                    at = newest
                    // So much is quicker as a whole list than one by one.
                    if rounds == 4 { try h.sync.refreshSnapshot() }
                }
            }
        } catch {
            syncState = .reconnecting
            throw error
        }
        // A newer walk is under way: what it was started for is not in the store before its end.
        if first == walk { ahead = ahead.filter { $0.value.order > covered } }
        synced(walk)
        // The connection is back: so are the downloads it broke off.
        if away { fetch(Array(failed)) }
        if initial { await remember(nil) }
        var moved = initial
        // Another pull may have taken this one's events; then that one tells the screens.
        if caught != last, caught != sequence { (sequence, moved) = (caught, true) }
        if moved {
            FilesLocation.filesChanged()
            await reconcile()
            announce()
        }
    }

    /// Waits for a pull for as long as `limit`. One that takes longer, or fails, holds nothing up and goes on by itself.
    func pull(atMost limit: Duration) async {
        let (ended, end) = AsyncStream<Void>.makeStream()
        Task { try? await pull(); end.finish() }
        let clock = Task { try? await Task.sleep(for: limit); end.finish() }
        for await _ in ended {}
        clock.cancel()
    }

    private func synced(_ walk: Task<Void, Error>?) {
        syncState = .idle(updated: .now)
        // A newer walk is waited for on its own.
        guard let walk, walk == first else { return }
        // What was asked for before the list was there marked nothing.
        remembered = []
        first = nil
    }

    /// A write is done once core answered; a catch-up that fails here is repeated by the sync loop. While the whole list
    /// is being read nothing waits for it: the lists show the write from here until the store has it.
    func wrote(_ ids: [FileID], gone: Bool = false, arrived: Bool = false) async {
        latest = nil
        guard first != nil else {
            try? await pull()
            return announce()
        }
        for id in ids {
            let data = gone ? nil : try? await get(id)
            if data == nil && !gone { continue }
            aheadCount += 1
            ahead[id] = Ahead(order: aheadCount, data: data, arrived: arrived || ahead[id]?.arrived == true)
        }
        FilesLocation.filesChanged()
        announce()
    }

    /// Back from Trash. The store may no longer have the item or what is in it, and a catch-up brings neither: the whole
    /// list is read again, and until then the lists show the item from here.
    func cameBack(_ ids: [FileID]) async {
        _ = snapshot()
        await wrote(ids, arrived: true)
        Task { try? await pull() }
    }

    /// What keeps the store up to date says nothing of share marks and services: a listing does, and core keeps it.
    /// True when the folder has something to mark.
    @discardableResult
    func remember(_ folder: FileID?) async -> Bool {
        // Of others: the store holds none of it.
        if let folder, sharedRoot(folder) != nil {
            sharedPages = [:]
            return false
        }
        guard let h = try? await handles() else {
            remembered.remove(folder)
            return false
        }
        remembered.insert(folder)
        do {
            return try await c.core { client in
                let files = client.files()
                var marked = false, cursor: String?
                repeat {
                    let page = try files.listPage(parentId: folder, trashed: false, cursor: cursor, limit: 500)
                    try files.remember(store: h.store, page: page)
                    marked = marked || page.records().contains { $0.shareCount > 0 || $0.managedBy != nil }
                    cursor = page.nextCursor()
                } while cursor != nil
                return marked
            }
        } catch {
            remembered.remove(folder)
            return false
        }
    }

    /// The first time a screen lists a folder; its marks follow the list.
    func rememberOnce(_ folder: FileID?) {
        if let folder, sharedRoot(folder) != nil { return }
        guard remembered.insert(folder).inserted else { return }
        Task { if await remember(folder) { announce() } }
    }

    /// Shared or unshared just now.
    func sharesChanged(_ id: FileID) async {
        sharedOut = nil
        guard let data = try? await known(id) else { return }
        await remember(data.parentId)
        announce()
    }

    /// The nearest folder of `trail` that this account shares: core gives its members the keys of what goes into it.
    /// `trail` is what the person tapped their way through, never where the server says a folder is.
    func sharedFolder(in trail: [FileID]) async -> FileID? {
        guard !trail.isEmpty else { return nil }
        let shared = await foldersShared()
        return trail.last(where: shared.contains)
    }

    /// The account's own folders with a link or a person on them. Without an answer, the ones known last.
    private func foldersShared() async -> Set<FileID> {
        if let sharedOut, sharedOut.read > .now - 15 { return sharedOut.folders }
        let app = c.webApp, account = c.userID, defaults = LiveDefaults.shared
        sharesAsked += 1
        let asked = sharesAsked
        let invited = try? await c.shares { try $0.sentInvites() }
        let linked = try? await c.shares { try $0.folderLinks(appUrl: app, folderId: nil) }
        var folders = Set((invited ?? []).filter { $0.isFolder && ![.revoked, .expired, .denied].contains($0.state) }.map(\.itemId))
        folders.formUnion((linked ?? []).filter { $0.state != .revoked }.map(\.itemId))
        // Signed out meanwhile, or another account.
        guard account == c.userID else { return [] }
        guard invited != nil, linked != nil else { return folders.union(defaults.sharedFolders) }
        if folders != defaults.sharedFolders { defaults.sharedFolders = folders }
        if asked == sharesAsked { sharedOut = (.now, folders) }
        return folders
    }

    /// Sends members of shared folders the keys of what was just put there; what does not get through waits in core.
    func publishKeys() {
        Task {
            guard let uploads = try? await handles().uploads else { return }
            try? await c.core { _ in try uploads.publishPending() }
        }
    }

    // MARK: Reading

    /// Core's list leaves a name the path rule refuses empty; the app's own screens show it as it was given.
    private nonisolated static func named(_ d: FileData, _ key: MasterKeyHandle?) -> FileData {
        guard d.name.isEmpty, !d.nameEncrypted.isEmpty, d.sharedRootId == nil, let key,
              let sealed = try? key.decryptNameMetadata(fileId: d.id, nameEncrypted: d.nameEncrypted), !sealed.name.isEmpty else { return d }
        var d = d
        d.name = sealed.name
        d.mimeType = sealed.mimeType ?? d.mimeType
        return d
    }

    /// `local`: from the store, not from the server.
    func page(local: Bool = true,
              _ read: @escaping @Sendable (FileServiceHandle, StoreHandle) throws -> FilePageHandle) async throws -> Page<FileItem> {
        let h = try await handles()
        // A folder is only counted from a list that was read whole.
        let whole = if case .idle(.some) = syncState { true } else { false }
        let key = c.vaultKey
        let (raw, next, counts) = try await c.core { client in
            let page = try read(client.files(), h.store)
            let records = page.records().map { Self.named($0, key) }
            var counts: [FileID: Int] = [:]
            for folder in records where whole && folder.isFolder && !folder.isTrashed {
                if let inner = try? client.files().childrenPage(store: h.store, parentId: folder.id, sort: .name, after: nil, limit: 500),
                   inner.nextCursor() == nil {
                    counts[folder.id] = inner.records().filter { $0.isFolder || $0.name != ".device.json" }.count
                }
            }
            return (records, page.nextCursor(), counts)
        }
        let records = local ? raw.compactMap(newer) : raw
        records.forEach { (seen[$0.id], sharedIn[$0.id]) = ($0, nil) }
        itemCounts.merge(counts) { $1 }
        return Page(items: records.filter { !isManifest($0) }.map(item), next: next)
    }

    /// A folder from the local store. An empty one waits for the first sync.
    func children(_ folder: FileID?, _ sort: FileSortKind, _ after: String?, limit: UInt16 = 200) async throws -> Page<FileItem> {
        listed.insert(folder)
        if let folder, let root = sharedRoot(folder) { return try await sharedChildren(folder, root, sort, after) }
        let read: @Sendable (FileServiceHandle, StoreHandle) throws -> FilePageHandle = {
            try $0.childrenPage(store: $1, parentId: folder, sort: sort, after: after, limit: limit)
        }
        let found = try await page(read)
        let written = ahead.values.contains { $0.arrived && $0.data.map { $0.parentId == folder } ?? false }
        guard found.items.isEmpty, !written, after == nil, let first else { return withWrites(found, folder, start: after == nil) }
        try await first.value
        return withWrites(try await page(read), folder, start: after == nil)
    }

    /// The record as a write left it that the store does not have yet.
    private func newer(_ d: FileData) -> FileData? {
        if let change = ahead[d.id] { return change.data }
        return d
    }

    /// A folder's page with what was moved out of it, and at its `start` what came into it.
    private func withWrites(_ page: Page<FileItem>, _ folder: FileID?, start: Bool) -> Page<FileItem> {
        guard !ahead.isEmpty else { return page }
        var items = page.items.filter { item in ahead[item.id].map { !$0.arrived && item.parent == folder } ?? true }
        if start {
            let new = ahead.values.filter(\.arrived).compactMap(\.data).filter { $0.parentId == folder }.map(item)
            items.insert(contentsOf: new.filter { !$0.isFolder }, at: items.firstIndex { !$0.isFolder } ?? items.count)
            items.insert(contentsOf: new.filter(\.isFolder), at: 0)
        }
        return Page(items: items, next: page.next)
    }

    /// The newest files of the whole drive outside locked folders. Reads every page and keeps only the newest.
    func newest(_ count: Int) async throws -> [FileItem] {
        let h = try await handles(), inside = await inLockedFolders(), key = c.vaultKey
        if let latest, latest.read > .now - 60, latest.count == count, latest.inside == inside { return latest.files.compactMap(newer).map(item) }
        var newest: [FileData] = [], next: String?
        repeat {
            try Task.checkCancellation()
            let after = next, before = newest
            (newest, next) = try await c.core { client in
                let page = try client.files().searchPage(store: h.store, query: "", filter: .all, after: after, limit: 500)
                let files = page.records().map { Self.named($0, key) }.filter { !$0.isFolder && $0.name != ".device.json" && !inside.contains($0.id) }
                return (Array((before + files).sorted { ($0.modifiedAtMs ?? 0) > ($1.modifiedAtMs ?? 0) }.prefix(count)), page.nextCursor())
            }
        } while next != nil
        newest = newest.compactMap(newer)
        newest.forEach { seen[$0.id] = $0 }
        latest = (.now, count, inside, newest)
        return newest.map(item)
    }

    func all(_ folder: FileID?) async throws -> [FileItem] {
        var items: [FileItem] = [], next: String?
        repeat {
            try Task.checkCancellation()
            let page = try await children(folder, .name, next, limit: 500)
            items += page.items
            next = page.next
        } while next != nil
        return items
    }

    /// Every file under a folder.
    func files(under folder: FileID) async throws -> [FileItem] {
        var found: [FileItem] = []
        for item in try await all(folder) {
            found += item.isFolder ? try await files(under: item.id) : [item]
        }
        return found
    }

    // MARK: Shared with me

    /// The shared item through which somebody else's file or folder came; nil for the account's own.
    func sharedRoot(_ id: FileID) -> FileID? { sharedIn[id] ?? LiveDefaults.shared.offlineShared[id] }

    func isUnopened(_ folder: FileID) -> Bool { sharedRoot(folder).map(unopened.contains) ?? false }

    /// What others share now, as With me lists it. What is kept here of a share that ended goes.
    func sharedNow(_ items: [FileID]) {
        // An own file stays one, whatever the list says.
        for id in items where seen[id].map({ $0.sharedRootId != nil }) ?? true { sharedIn[id] = id }
        endShares(Set(sharedIn.values).union(LiveDefaults.shared.offlineShared.values).subtracting(items))
    }

    private func endShares(_ roots: Set<FileID>) {
        guard !roots.isEmpty else { return }
        let ended = sharedIn.merging(LiveDefaults.shared.offlineShared) { a, _ in a }.filter { roots.contains($0.value) }.keys
        sharedPages = [:]
        // They stay known as somebody else's: a page that is still open asks again and says so.
        for id in ended { seen[id] = nil }
        let defaults = LiveDefaults.shared
        let kept = ended.filter { defaults.offlineFiles[$0] != nil || defaults.offlineFolders.contains($0) }
        if !kept.isEmpty { dropOffline(Array(kept)) }
    }

    /// Core gives folders first, then the newest; another order needs all of the folder.
    private func sharedChildren(_ folder: FileID, _ root: FileID, _ sort: FileSortKind, _ after: String?) async throws -> Page<FileItem> {
        if sort == .modified { return try await sharedPage(folder, root, after) }
        var items: [FileItem] = [], next: String?
        repeat {
            try Task.checkCancellation()
            let page = try await sharedPage(folder, root, next)
            items += page.items
            next = page.next
        } while next != nil
        return Page(items: items.sorted { a, b in
            if a.isFolder != b.isFolder { return a.isFolder }
            if sort == .size, a.size != b.size { return a.size > b.size }
            if sort == .kind, a.kind != b.kind { return String(describing: a.kind) < String(describing: b.kind) }
            return a.name.localizedStandardCompare(b.name) == .orderedAscending
        })
    }

    private func sharedPage(_ folder: FileID, _ root: FileID, _ cursor: String?) async throws -> Page<FileItem> {
        let key = "\(folder) \(cursor ?? "")"
        if let page = sharedPages[key], page.read > .now - 30 { return Page(items: page.files.map(item), next: page.next) }
        // Core has no session to ask with, and does not say so.
        guard c.token != nil else { throw DriveError.sessionOver }
        let h = try await handles(), custody = FolderCustody.shared.memory()
        do {
            let page = try await c.core {
                try $0.files().sharedFolderPage(store: h.store, sharedFolderId: root, folderId: folder == root ? nil : folder,
                                                cursor: cursor, limit: 200, custodySeen: custody.seen,
                                                custodyUnreadable: custody.unreadable, custody: FolderCustody.shared)
            }
            for file in page.files where seen[file.id].map({ $0.sharedRootId != nil }) ?? true {
                (seen[file.id], sharedIn[file.id]) = (file, root)
            }
            if page.key == .opened { unopened.remove(root) } else { unopened.insert(root) }
            sharedPages[key] = SharedPage(read: .now, files: page.files, next: page.nextCursor)
            return Page(items: page.files.map(item), next: page.nextCursor)
        } catch let error as DriveError where error.code == "share_ended" {
            // Nothing readable of it stays.
            try? await c.core { _ in try h.downloads.clearCache() }
            endShares([root])
            throw sharedError(error)
        } catch { throw sharedError(error) }
    }

    /// The files kept here of a folder somebody else shares, for when the server cannot be asked. It has no list of what
    /// is in which folder, so they come at any depth.
    func kept(inside folder: FileID) -> [FileItem] {
        guard let root = sharedRoot(folder) else { return [] }
        let ids = members[folder] ?? LiveDefaults.shared.offlineShared.filter {
            $0.value == root && (folder == root || seen[$0.key]?.parentId == folder)
        }.map(\.key)
        return ids.filter(hasCopy).compactMap { id in seen[id].map(item) ?? keptItem(id) }
    }

    /// Core's codes for what others share, in words.
    private func sharedError(_ error: Error) -> Error {
        guard let error = error as? DriveError else { return error }
        return switch error.code {
        case "share_ended": DriveError(kind: .notFound, code: error.code, text: "This folder isn't shared with you anymore.")
        case "folder_gone": DriveError(kind: .notFound, code: error.code, text: "This folder isn't there anymore.")
        case "peer_key_changed":
            DriveError(kind: .refused, code: error.code, text: "The key of who shares this has changed. Open it from Shared to go on.")
        default: error
        }
    }

    /// The store holds nothing of others, so once after an unlock the server says what is still there and what is new of
    /// what is kept.
    private func reconcileShared() async {
        let defaults = LiveDefaults.shared
        guard !sharedRead, !defaults.offlineShared.isEmpty, let h = try? await handles(),
              let invites = try? await c.core({ try $0.shares().incomingInvites(store: h.store) }) else { return }
        sharedRead = true
        let live = Set(invites.filter { [.approved, .active].contains($0.state) }.map(\.itemId))
        endShares(Set(defaults.offlineShared.values).subtracting(live))
        var read: Set<FileID> = [], changed: [FileID] = []
        for folder in defaults.offlineFolders where defaults.offlineShared[folder] != nil {
            guard let files = try? await files(under: folder) else { continue }
            read.formUnion(files.map(\.id))
            keepOffline(files, folder: folder)
        }
        for id in defaults.offlineShared.keys where defaults.offlineFiles[id] != nil {
            if Task.isCancelled { return }
            do {
                let file = read.contains(id) ? try await known(id) : try await get(id)
                if let kept = defaults.offlineFiles[id], !isCurrent(kept, file) { changed.append(id) }
            } catch let error as DriveError where error.kind == .notFound { dropOffline([id]) } catch {}
        }
        fetch(changed)
        announce()
    }

    /// The server's record, with the chunk facts a download needs.
    func get(_ id: FileID) async throws -> FileData {
        let data: FileData
        if sharedRoot(id) != nil {
            let h = try await handles()
            do { data = try await c.core { try $0.files().getShared(store: h.store, id: id) } } catch {
                // Core does not say that the item is gone.
                if let error = error as? DriveError, error.kind == .other, error.code.isEmpty, await isGone(id) {
                    throw DriveError(kind: .notFound, code: "share_ended", text: "This isn't shared with you anymore.")
                }
                throw sharedError(error)
            }
        } else {
            data = try await c.core { try $0.files().get(id: id) }
        }
        // Core knows an opened file of the first format by its sealed name, which another version of it can share.
        if let last = served[id], last.name == data.nameEncrypted, last.version != number(data) {
            let h = try await handles()
            try await c.core { _ in try h.downloads.clearCache() }
        }
        let previous = seen[id]
        served[id] = (data.nameEncrypted, number(data))
        seen[id] = data
        // Only a name the list could not read. Two files of one name have another name in core's list than on the server for good, and that is nothing to announce.
        if let previous, previous.name.isEmpty,
           shownName(previous) != shownName(data) || shownKind(previous) != shownKind(data),
           told.insert("\(id) \(data.nameEncrypted)").inserted {
            FilesLocation.filesChanged()
            announce()
            // A folder that was not listed still has the viewer listening for it.
            for continuation in listeners.values { continuation.yield(data.parentId) }
        }
        return data
    }

    private func number(_ d: FileData) -> Int { Int(d.versionNumber ?? 1) }

    /// The copy on this iPhone holds the version of `d`.
    private func isCurrent(_ kept: LiveDefaults.OfflineFile, _ d: FileData) -> Bool {
        if let version = kept.version { return version == number(d) }
        return kept.nameEncrypted == d.nameEncrypted && kept.size == Int64(clamping: d.sizeBytes)
    }

    /// Core finds a thumbnail by its file alone: before a new version is asked for, the picture of the one before it goes.
    func dropOldThumbnails(_ d: FileData) {
        guard let last = pictured.updateValue(number(d), forKey: d.id), last != number(d) else { return }
        dropThumbnails(d.id)
    }

    func dropThumbnails(_ id: FileID) {
        Self.remove(Self.thumbs.flatMap { folder in
            ["small", "medium", "large"].map { folder.appending(path: "\(id).\($0).thumb") }
        })
    }

    /// The record already read, else the server's.
    func known(_ id: FileID) async throws -> FileData {
        if let data = seen[id] { return data }
        return try await get(id)
    }

    /// The server's record; offline, the last one read.
    func current(_ id: FileID) async throws -> FileData {
        do { return try await get(id) } catch let error as DriveError where [.offline, .unreachable, .signedOut].contains(error.kind) {
            guard let data = seen[id] else { throw error }
            return data
        }
    }

    /// The backup's own `.device.json`, two levels under the Backups folder, is never listed.
    private func isManifest(_ d: FileData) -> Bool {
        guard !d.isFolder, d.name == ".device.json" else { return false }
        guard let parent = d.parentId, let above = seen[parent]?.parentId, let root = seen[above] else { return true }
        return root.systemRole == "backups_root" || root.parentId == nil && root.name == "Backups"
    }

    func item(_ d: FileData) -> FileItem {
        let defaults = LiveDefaults.shared
        // A new version on its way ("v/") leaves the file that is there usable.
        let waiting = defaults.waitingUploads.first { $0.fileID == d.id && !$0.path.hasPrefix("v/") }
        return FileItem(
            id: d.id, name: shownName(d), isFolder: d.isFolder, parent: d.parentId, size: Int64(clamping: d.sizeBytes),
            created: d.createdAtMs.map { Date(timeIntervalSince1970: Double($0) / 1000) },
            modified: d.modifiedAtMs.map { Date(timeIntervalSince1970: Double($0) / 1000) },
            kind: shownKind(d), versionID: d.versionNumber.map(String.init),
            pinned: defaults.pins.contains(d.id), locked: defaults.lockedFiles.contains(d.id), shared: d.shareCount > 0,
            readOnly: d.sharedRootId != nil || !mayTouchFolder(managedBy: d.managedBy), offline: offline(d.id),
            waitingUpload: waiting != nil, itemCount: itemCounts[d.id],
            trashed: d.isTrashed ? trashedAt[d.id] : nil, managedBy: d.managedBy, duration: durations[d.id],
            isBackupsRoot: d.systemRole == "backups_root", uploadID: waiting?.path, sharedWithMe: d.sharedRootId != nil,
            hasThumbnail: d.hasThumbnail)
    }

    /// A file without a readable name that has a thumbnail or a preview is a photo, with its date behind it when known.
    private func photoName(_ d: FileData) -> String? {
        guard !d.isFolder, d.name.isEmpty, d.hasThumbnail || d.hasPreview else { return nil }
        let date = (d.modifiedAtMs ?? d.createdAtMs).map { Date(timeIntervalSince1970: Double($0) / 1000) }
        guard let date else { return "Photo" }
        return "Photo, " + date.formatted(Date.FormatStyle(locale: Locale(identifier: "en_GB")).day().month(.wide).year())
    }

    /// The name a screen shows for `d`.
    private func shownName(_ d: FileData) -> String {
        photoName(d) ?? (d.name.isEmpty ? "Encrypted \(d.isFolder ? "folder" : "file")" : d.name)
    }

    /// The kind a screen shows for `d`: an unnamed file with a thumbnail is a picture.
    private func shownKind(_ d: FileData) -> FileKind {
        if d.isFolder { return .folder }
        let k = self.kind(d.name, d.mimeType)
        if k == .other, d.name.isEmpty, d.hasThumbnail || d.hasPreview { return .image }
        return k
    }

    /// Name and type of a kept file without the server. The sealed name it was kept with has both, also for the old app's copies.
    private func keptNaming(_ id: FileID, _ entry: LiveDefaults.OfflineFile) -> (name: String, mime: String?) {
        var name = entry.name, mime = entry.mime
        if name.isEmpty || mime == nil, sharedRoot(id) == nil, let sealed = entry.nameEncrypted, let key = c.vaultKey,
           let read = try? key.decryptFileMetadata(fileId: id, nameEncrypted: sealed) {
            if name.isEmpty { name = read.name }
            mime = mime ?? read.mimeType
        }
        return (name, mime)
    }

    /// A kept file as this iPhone has it written down, for when the server cannot be asked and the list was not read.
    func keptItem(_ id: FileID) -> FileItem? {
        guard let entry = LiveDefaults.shared.offlineFiles[id] else { return nil }
        let theirs = sharedRoot(id) != nil, (name, mime) = keptNaming(id, entry)
        return FileItem(id: id, name: name.isEmpty ? "Encrypted file" : name, size: entry.size ?? 0, kind: kind(name, mime),
                        locked: LiveDefaults.shared.lockedFiles.contains(id), readOnly: theirs, offline: offline(id), sharedWithMe: theirs)
    }

    private func measure(_ id: FileID, _ url: URL) async {
        guard let time = try? await AVURLAsset(url: url).load(.duration),
              time.seconds.isFinite else { return }
        durations[id] = time.seconds
    }

    private struct Trashed: Decodable { let trashedAt: String? }

    /// The list in the store does not carry when an item was trashed; the server's record does.
    func dated(_ items: [FileItem]) async -> [FileItem] {
        let unknown = items.map(\.id).filter { trashedAt[$0] == nil }
        for start in stride(from: 0, to: unknown.count, by: 8) {
            await withTaskGroup(of: Void.self) { group in
                for id in unknown[start..<min(start + 8, unknown.count)] {
                    group.addTask { @MainActor in
                        guard let record: Trashed = try? await self.c.json("GET", "/api/v1/files/\(id)", nil),
                              let text = record.trashedAt else { return }
                        self.trashedAt[id] = (try? Date(text, strategy: Date.ISO8601FormatStyle(includingFractionalSeconds: true)))
                            ?? (try? Date(text, strategy: .iso8601))
                    }
                }
            }
        }
        return items.map { item in
            var item = item
            item.trashed = trashedAt[item.id]
            return item
        }
    }

    /// Trashed here just now: known before the server is asked when.
    func markTrashed(_ ids: [FileID]) { ids.forEach { trashedAt[$0] = .now } }

    func forgetTrashed(_ ids: [FileID]) { ids.forEach { trashedAt[$0] = nil } }

    private func kind(_ name: String, _ mime: String?) -> FileKind {
        switch previewKind(name: name, mime: mime) {
        case .image: .image
        case .raw: .raw
        case .svg: .svg
        case .video: .video
        case .audio: .audio
        case .pdf: .pdf
        case .word: .word
        case .excel: .excel
        case .powerpoint: .powerpoint
        case .markdown: .markdown
        case .code: .code
        case .text: .text
        case .html: .html
        case .zip: .zip
        case .archive: .archive
        case .other: .other
        }
    }

    func downloadData(_ d: FileData) throws -> DownloadData {
        guard let chunk = d.chunkSizeBytes, let count = d.chunkCount, let version = d.objectVersionId else {
            throw DriveError(kind: .unreadable, text: "This file cannot be read.")
        }
        return DownloadData(fileId: d.id, nameEncrypted: d.nameEncrypted, sizeBytes: d.sizeBytes, chunkSizeBytes: chunk,
                            chunkCount: count, objectVersionId: version, sharedWithMe: d.sharedRootId != nil)
    }

    // MARK: Locks

    /// Face ID or the passcode for a locked file, once per unlock of the app. False = cancelled.
    private func ask(_ locked: Set<FileID>) async -> Bool {
        if locked.isEmpty { return true }
        guard (try? await LAContext().evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "Open a locked file")) == true else {
            return false
        }
        unlocked.formUnion(locked)
        return true
    }

    /// Opens the item and every locked folder it stands in, with one question.
    func unlock(_ id: FileID) async -> Bool {
        var locked: Set<FileID> = isOpen(id) ? [] : [id]
        for folder in LiveDefaults.shared.lockedFiles.subtracting(unlocked) where folder != id {
            if await inLockedFolders([folder]).contains(id) { locked.insert(folder) }
        }
        return await ask(locked)
    }

    func gate(_ id: FileID) async throws {
        if !(await ask(isOpen(id) ? [] : [id])) { throw DriveError(kind: .locked, text: "This file is locked.") }
    }

    func isOpen(_ id: FileID) -> Bool { !LiveDefaults.shared.lockedFiles.contains(id) || unlocked.contains(id) }

    /// Everything under a folder that is locked and not opened (`folders`: under those), at any depth, from the store: it
    /// is not listed or found.
    func inLockedFolders(_ folders: Set<FileID>? = nil) async -> Set<FileID> {
        let closed = folders ?? LiveDefaults.shared.lockedFiles.subtracting(unlocked)
        guard !closed.isEmpty, let h = try? await handles() else { return [] }
        let found = try? await c.core { client in
            var queue = Array(closed), inside = Set<FileID>()
            while let folder = queue.popLast() {
                var after: String?
                repeat {
                    let page = try client.files().childrenPage(store: h.store, parentId: folder, sort: .name, after: after, limit: 500)
                    for d in page.records() where inside.insert(d.id).inserted && d.isFolder { queue.append(d.id) }
                    after = page.nextCursor()
                } while after != nil
            }
            return inside
        }
        return found ?? []
    }
    func forgetUnlock(_ id: FileID) { unlocked.remove(id) }

    // MARK: Readable copies

    /// A readable copy under the file's own name, in a folder of its own inside `folder`: from the offline copy while
    /// that is the current version or there is no connection, else from core's download. `whole` (an export) and files
    /// over the download limit go past core's cache, which holds nothing that large. `data` is nil offline.
    func readable(_ id: FileID, in folder: URL, whole: Bool = false) async throws -> (url: URL, data: FileData?) {
        try await gate(id)
        var remote: FileData?
        var unreachable: Error?
        do { remote = try await get(id) } catch let error as DriveError where [.offline, .unreachable, .signedOut].contains(error.kind) {
            unreachable = error
        }
        if let kept = LiveDefaults.shared.offlineFiles[id], remote.map({ isCurrent(kept, $0) }) ?? true {
            let naming = remote.map { Self.openable($0.name, $0.mimeType) }
                ?? { let k = keptNaming(id, kept); return Self.openable(k.name, k.mime) }()
            if let url = await unsealed(id, in: folder, as: naming) {
                return (url, remote)
            }
        }
        // Closed meanwhile: that is why the copy did not open, and the whole file is not fetched for it.
        try Task.checkCancellation()
        guard let remote else { throw unreachable ?? DriveError(kind: .offline, text: "Not available offline.") }
        if let kept = LiveDefaults.shared.offlineFiles[id], !isCurrent(kept, remote) { fetch([id]) }
        let h = try await handles()
        let data = try downloadData(remote)
        let tooLarge = DriveError(kind: .tooLarge, text: "This file is too large to open here.")
        defer { progress[id] = nil }
        if whole || data.sizeBytes > UInt64(Self.downloadLimit) {
            let own = try Self.make(folder.appending(path: UUID().uuidString, directoryHint: .isDirectory))
            let saved = keptName(remote.name)
            saving[id, default: 0] += 1
            defer { if let n = saving[id], n > 1 { saving[id] = n - 1 } else { saving[id] = nil } }
            let out = try await c.core { _ in try h.downloads.saveTo(file: data, directory: own.path, name: saved) }
            if out.kind == "hand_off" { throw tooLarge }
            let url = own.appending(path: Self.openable(remote.name, remote.mimeType))
            if url.lastPathComponent != saved { try FileManager.default.moveItem(at: own.appending(path: saved), to: url) }
            return (url, remote)
        }
        guard let path = try await cached(data, h) else { throw tooLarge }
        // Locked while it was on its way: nothing readable is left behind.
        guard c.vaultKey != nil else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        return (try Self.link(URL(filePath: path), as: Self.openable(remote.name, remote.mimeType), in: folder), remote)
    }

    /// Core's downloads into its cache that run now, by version, and how many wait for each.
    @ObservationIgnored private var opens: [String: (task: Task<String?, Error>, users: Int)] = [:]
    /// Files being written whole for an export: core's cancel goes by file, so those are left alone.
    @ObservationIgnored private var saving: [FileID: Int] = [:]

    /// Core's cached copy. A second caller waits for the same download; when the last one leaves, core stops it.
    func cached(_ data: DownloadData, _ h: Handles) async throws -> String? {
        let key = "\(data.fileId) \(data.objectVersionId)", c = c
        let task: Task<String?, Error>
        if let running = opens[key] {
            task = running.task
            opens[key] = (task, running.users + 1)
        } else {
            task = Task { try await c.core { _ in try h.downloads.open(file: data) }.path }
            opens[key] = (task, 1)
        }
        let result = await withTaskCancellationHandler { await task.result } onCancel: {
            Task { @MainActor [weak self] in self?.leave(key, task, data.fileId, h) }
        }
        if let running = opens[key], running.task == task { opens[key] = nil }
        try Task.checkCancellation()
        return try result.get()
    }
    private func leave(_ key: String, _ task: Task<String?, Error>, _ id: FileID, _ h: Handles) {
        guard let running = opens[key], running.task == task else { return }
        if running.users > 1 { opens[key] = (task, running.users - 1); return }
        opens[key] = nil            // whoever comes next starts anew and never joins one that is being stopped
        if saving[id] == nil { try? h.downloads.cancel(fileId: id) }
    }

    /// A second name for the same bytes, in a folder of its own.
    static func link(_ source: URL, as name: String, in folder: URL) throws -> URL {
        let url = try make(folder.appending(path: UUID().uuidString, directoryHint: .isDirectory)).appending(path: safe(name))
        try FileManager.default.linkItem(at: source, to: url)
        return url
    }

    // MARK: Offline

    /// An offline copy is the chunks as the server keeps them, under the old app's name.
    private static func blob(_ id: FileID) -> URL { URL.documentsDirectory.appending(path: "offline/\(id)") }
    func hasCopy(_ id: FileID) -> Bool {
        LiveDefaults.shared.offlineFiles[id] != nil && FileManager.default.fileExists(atPath: Self.blob(id).path)
    }
    private func keptName(_ name: String) -> String {
        let ext = (name as NSString).pathExtension
        return ext.isEmpty ? "content" : "content.\(ext)"
    }

    /// The offline copy opened into a readable file of its own; nil when there is none or it does not open.
    private func unsealed(_ id: FileID, in folder: URL, as name: String) async -> URL? {
        let blob = Self.blob(id)
        guard hasCopy(id), let entry = LiveDefaults.shared.offlineFiles[id],
              let own = try? Self.make(folder.appending(path: UUID().uuidString, directoryHint: .isDirectory)) else { return nil }
        // An entry of the old app's without a chunk size was written in its chunks of 4 MiB.
        let chunk = entry.chunkSize.map(Int64.init) ?? 4 << 20
        let url = own.appending(path: Self.safe(name))
        do {
            try await decrypt(id, sealed: entry.nameEncrypted, chunkSize: UInt64(max(chunk, 1)), size: entry.size, from: blob, to: url)
        } catch { return nil }
        return url
    }

    /// Opens chunks as the server keeps them, with the key the file has. The readable file appears only when the whole file
    /// checked out; without `url` they are only checked. `size` is that of the opened file: a copy that was cut off does not
    /// open. An old entry has no sealed name: it opens as the first format only.
    private func decrypt(_ id: FileID, sealed: String?, chunkSize: UInt64, size: Int64?, from source: URL, to url: URL?) async throws {
        let size = Self.opened(size, chunkSize: chunkSize, of: source)
        if c.token == nil, let key = c.vaultKey, sharedRoot(id) == nil {
            return try await decryptOwn(id, key: key, sealed: sealed, chunkSize: chunkSize, size: size, from: source, to: url)
        }
        let h = try await handles(), theirs = sharedRoot(id) != nil
        try await c.core { _ in
            try h.downloads.openSealedFile(fileId: id, nameEncrypted: sealed, chunkSizeBytes: chunkSize, sealedPath: source.path,
                                           outputPath: url?.path, expectedSize: size.map { UInt64(max($0, 0)) }, sharedWithMe: theirs)
        }
    }

    /// The server has the sealed size of some old files: a copy of exactly that length opens to 28 bytes less for each chunk.
    private static func opened(_ size: Int64?, chunkSize: UInt64, of source: URL) -> Int64? {
        guard let size, size > 0, (try? source.resourceValues(forKeys: [.fileSizeKey]))?.fileSize == Int(size) else { return size }
        let sealed = Int64(min(chunkSize, 1 << 40)) + 28
        return max(size - ((size - 1) / sealed + 1) * 28, 0)
    }

    /// The same for the account's own files after the session ended: core let go of the key then, the open app did not.
    private func decryptOwn(_ id: FileID, key: MasterKeyHandle, sealed: String?, chunkSize: UInt64, size: Int64?, from source: URL,
                            to url: URL?) async throws {
        let cutOff = DriveError(kind: .unreadable, text: "This file cannot be read.")
        try await c.core { _ in
            if let size {
                let plain = UInt64(max(size, 0)), chunks = max((plain + chunkSize - 1) / chunkSize, 1)
                guard try source.resourceValues(forKeys: [.fileSizeKey]).fileSize == Int(plain + chunks * 28) else { throw cutOff }
            }
            let metadata = try sealed.map { try key.decryptFileMetadata(fileId: id, nameEncrypted: $0) }
                ?? NameMetadataDto(name: "", mimeType: nil, chunkFormat: 0, versionId: nil, versionCounter: nil)
            let chunks = try ChunkDecryptorHandle.fromFile(masterKey: key, fileId: id, metadata: metadata,
                                                           chunkSizeBytes: chunkSize, inputPath: source.path)
            guard let url else {
                while try chunks.nextChunk() != nil {}
                _ = try chunks.finish()
                return
            }
            let partial = url.deletingLastPathComponent().appending(path: ".partial")
            defer { try? FileManager.default.removeItem(at: partial) }
            FileManager.default.createFile(atPath: partial.path, contents: nil)
            let out = try FileHandle(forWritingTo: partial)
            defer { try? out.close() }
            while let next = try chunks.nextChunk() { try out.write(contentsOf: next.data) }
            _ = try chunks.finish()
            try FileManager.default.moveItem(at: partial, to: url)
        }
    }

    /// Chunks as the server keeps them, in a temporary file the caller removes.
    private func sealedDownload(_ path: String, delegate: URLSessionTaskDelegate? = nil) async throws -> URL {
        guard let token = c.token else { throw DriveError.sessionOver }
        var request = URLRequest(url: c.apiBase.appending(path: path))
        ProvenanceHeaders.apply(to: &request)
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        let (file, response) = try await URLSession.shared.download(for: request, delegate: delegate)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else {
            try? FileManager.default.removeItem(at: file)
            throw DriveError(kind: .unreachable, text: "This file couldn't be fetched. Try again.")
        }
        return file
    }

    private struct Versions: Decodable {
        struct Version: Decodable {
            let id: String
            let sizeBytes: Int64
            let chunkCount: Int
            let chunkSizeBytes: Int64?
            /// The name sealed as that version was; absent from a server that does not send it.
            let versionMetadataEncrypted: String?
        }
        let versions: [Version]
    }

    /// One version as the server lists it. `old`: from before the file had numbered versions, and it has them now; core
    /// does not bring such a one back.
    private func find(_ versionID: String, of data: FileData) async throws -> (version: Versions.Version, old: Bool) {
        let list: Versions = try await c.json("GET", "/api/v1/files/\(data.id)/versions", nil)
        guard let version = list.versions.first(where: { $0.id == versionID }) else {
            throw DriveError(kind: .notFound, text: "This version is no longer there.")
        }
        guard let key = c.vaultKey else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        let old = try? await c.core { _ in
            func numbered(_ sealed: String) throws -> Bool {
                try key.decryptFileMetadata(fileId: data.id, nameEncrypted: sealed).versionId != nil
            }
            guard try numbered(data.nameEncrypted) else { return false }
            return try version.versionMetadataEncrypted.map { try !numbered($0) } ?? true
        }
        return (version, old ?? false)
    }

    /// Without a chunk size on the server the file would not open any more once that version is the present one.
    func checkRestorable(_ id: FileID, _ versionID: String) async throws {
        let (version, old) = try await find(versionID, of: try await get(id))
        if old || version.chunkSizeBytes == nil {
            throw DriveError(kind: .refused, text: "This version is too old to be restored.")
        }
    }

    /// A readable copy of an earlier version, under `FileCore.cache`.
    func version(_ id: FileID, _ versionID: String) async throws -> URL {
        try await gate(id)
        let data = try await get(id)
        let (version, old) = try await find(versionID, of: data)
        let sealed = try await sealedDownload("api/v1/files/\(id)/versions/\(versionID)/download")
        defer { try? FileManager.default.removeItem(at: sealed) }
        // Locked while it was on its way: nothing readable is written then.
        try Task.checkCancellation()
        guard c.vaultKey != nil else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        // One chunk needs no chunk size: any size that holds the whole of it will do.
        let bytes = Int64((try? sealed.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0)
        guard let chunk = version.chunkSizeBytes ?? (version.chunkCount <= 1 ? max(bytes, version.sizeBytes, 1) : nil) else {
            throw DriveError(kind: .unreadable, text: "This version is too old to be opened or restored.")
        }
        // The server counts a version's sealed bytes, 28 more for each chunk; some rows have the size of the opened file.
        let sealing = Int64(version.chunkCount) * 28
        let size = version.chunkSizeBytes == nil ? nil
            : bytes == version.sizeBytes + sealing ? version.sizeBytes : max(version.sizeBytes - sealing, 0)
        let folder = try Self.make(Self.cache.appending(path: "export/\(UUID().uuidString)", directoryHint: .isDirectory))
        let url = folder.appending(path: Self.openable(data.name, data.mimeType))
        do {
            try await decrypt(id, sealed: version.versionMetadataEncrypted ?? (old ? nil : data.nameEncrypted),
                              chunkSize: UInt64(chunk), size: size, from: sealed, to: url)
        } catch {
            try? FileManager.default.removeItem(at: folder)
            throw error
        }
        return url
    }

    /// A copy of the old app's that opens, and still has to be compared with the server: nothing to wait for.
    private func isUnchecked(_ id: FileID) -> Bool {
        guard let kept = LiveDefaults.shared.offlineFiles[id], kept.version == nil, kept.nameEncrypted != nil else { return false }
        return hasCopy(id)
    }

    func offline(_ id: FileID) -> OfflineState {
        if isUnchecked(id) { return .ready }
        if failed.contains(id) { return .failed }
        if queue.first == id { return .loading(progress[id] ?? 0) }
        if queue.contains(id) { return .queued }
        if LiveDefaults.shared.offlineFolders.contains(id) {
            guard let files = members[id]?.filter({ !isUnchecked($0) }) else { return .queued }
            if files.contains(where: failed.contains) { return .failed }
            // Asked after every file that came in: a big folder's files are never each looked up in the whole queue.
            let waiting = Set(queue)
            return !files.contains(where: waiting.contains) && files.allSatisfy(hasCopy) ? .ready : .queued
        }
        return LiveDefaults.shared.offlineFiles[id] == nil ? .no : .ready
    }

    /// `folder`: the one that is kept with all these files in it.
    func keepOffline(_ files: [FileItem], folder: FileID? = nil) {
        let ids = files.map(\.id)
        let theirs = Dictionary((ids + [folder].compactMap { $0 }).compactMap { id in sharedRoot(id).map { (id, $0) } }) { a, _ in a }
        if let folder, theirs[folder] != nil { members[folder] = ids }
        LiveDefaults.shared.update {
            if let folder { $0.offlineFolders.insert(folder) }
            $0.offlineShared.merge(theirs) { $1 }
            for file in files where $0.offlineFiles[file.id] == nil {
                let known = seen[file.id], name = known?.name ?? ""
                // The name as it is sealed, not the one a screen made up; that one only while there is no other.
                $0.offlineFiles[file.id] = .init(name: name.isEmpty ? file.name : name, mime: known?.mimeType)
            }
        }
        fetch(files.map(\.id).filter { !hasCopy($0) || failed.contains($0) })
        announce()
    }

    func dropOffline(_ ids: [FileID]) {
        // Still known as somebody else's while the app is open.
        for id in ids where sharedIn[id] == nil { sharedIn[id] = LiveDefaults.shared.offlineShared[id] }
        LiveDefaults.shared.update { for id in ids { $0.offlineFiles[id] = nil; $0.offlineFolders.remove(id); $0.offlineShared[id] = nil } }
        queue.removeAll(where: Set(ids).contains)
        failed.subtract(ids)
        for id in ids {
            members[id] = nil
            try? FileManager.default.removeItem(at: Self.blob(id))
        }
        announce()
    }

    /// A kept folder that one of its files is taken out of is no longer kept as a whole.
    func unpinFolders(holding id: FileID) {
        let holding = members.filter { $0.value.contains(id) }.map(\.key)
        if holding.isEmpty { return }
        LiveDefaults.shared.update { $0.offlineFolders.subtract(holding) }
        for folder in holding { members[folder] = nil }
    }

    private struct Standing: Decodable {
        let isTrashed: Bool?
        let parentId: String?
    }

    /// The server says the item, or a folder above it, is in the Trash, or the item is no longer there.
    func isGone(_ id: FileID) async -> Bool {
        var next: FileID? = id
        for _ in 0..<64 {
            guard let current = next else { return false }
            do {
                let standing: Standing = try await c.json("GET", "/api/v1/files/\(current)", nil)
                if standing.isTrashed == true { return true }
                next = standing.parentId
            } catch {
                return current == id && (error as? DriveError)?.kind == .notFound
            }
        }
        return false
    }

    /// Every item that is not in Trash and not under a folder that is.
    private func everything(_ h: Handles) async throws -> [FileData] {
        try await c.core { client in
            var records: [FileData] = [], next: String?
            repeat {
                let page = try client.files().searchPage(store: h.store, query: "", filter: .all, after: next, limit: 500)
                records += page.records()
                next = page.nextCursor()
            } while next != nil
            return records
        }
    }

    /// The id of every item the account has outside Trash, from a walk of the whole tree (the one of this unlock while
    /// it runs, else a new one; a row missing here is sent again by the backup). Page by page, so an account of any
    /// size answers; throws when the walk did not reach its end.
    func liveIDs() async throws -> Set<FileID> {
        let h = try await handles()
        if let first, !snapshotFailed {
            try await first.value
        } else {
            _ = snapshot()
            try await pull()
        }
        return Set(try await everything(h).map(\.id))
    }

    /// After the store moved: what was trashed or deleted, here or elsewhere, is no longer kept, a kept folder takes
    /// what is new in it, and what is missing is fetched.
    func reconcile() async {
        let defaults = LiveDefaults.shared
        let entries = Set(defaults.offlineFiles.keys).union(defaults.offlineFolders)
        guard !entries.isEmpty, let h = try? await handles() else { return }
        await reconcileShared()
        guard let live = try? await everything(h) else { return }
        let parents = Dictionary(live.map { ($0.id, $0.parentId) }) { a, _ in a }
        // The store does not hold everything that can be kept, so the server has the last word.
        var gone: [FileID] = []
        for id in entries where parents.index(forKey: id) == nil && sharedRoot(id) == nil {
            if await isGone(id) { gone.append(id) }
        }
        if Task.isCancelled { return }
        if !gone.isEmpty { dropOffline(gone) }

        let folders = defaults.offlineFolders
        var inside: [FileID: [FileData]] = [:]
        for record in live where !record.isFolder && record.name != ".device.json" {
            var next = record.parentId
            for _ in 0..<64 {
                guard let parent = next else { break }
                if folders.contains(parent) { inside[parent, default: []].append(record) }
                next = parents[parent] ?? nil
            }
        }
        let before = members
        var new: [FileID: FileData] = [:]
        for folder in folders where sharedRoot(folder) == nil {
            let files = inside[folder] ?? []
            // Before the first sync, an empty folder may only be one that was not read yet.
            if files.isEmpty && first != nil { continue }
            members[folder] = files.map(\.id)
            for file in files where defaults.offlineFiles[file.id] == nil { new[file.id] = file }
        }
        if !new.isEmpty { keepOffline(new.values.map(item)) }
        // A new version of a kept file is fetched over the old copy.
        let kept = defaults.offlineFiles
        // The store takes over a version's number at once, its sealed name only with the next whole list.
        let changed = live.filter { record in kept[record.id].map { $0.version != number(record) } ?? false }.map(\.id)
        let renamed = live.filter { record in !record.name.isEmpty && (kept[record.id].map { $0.name != record.name } ?? false) }
        if !renamed.isEmpty { defaults.update { for record in renamed { $0.offlineFiles[record.id]?.name = record.name } } }
        fetch(changed + kept.keys.filter { !hasCopy($0) })
        if members != before { announce() }
    }

    private func fetch(_ ids: [FileID]) {
        failed.subtract(ids)
        let waiting = Set(queue)
        queue += ids.filter { !waiting.contains($0) }
        guard fetching == nil, !queue.isEmpty else { return }
        fetching = Task { [weak self] in await self?.drain() }
    }

    private func drain() async {
        while !Task.isCancelled, let id = queue.first {
            do { try await download(id) } catch { if !Task.isCancelled, queue.contains(id) { failed.insert(id) } }
            queue.removeAll { $0 == id }
            progress[id] = nil
            announce()
        }
        // A cancelled run has already been forgotten by `stop`.
        if !Task.isCancelled { fetching = nil }
    }

    private func download(_ id: FileID) async throws {
        guard LiveDefaults.shared.offlineFiles[id] != nil else { return }
        let remote = try await get(id)
        let version = number(remote)
        // A copy of the old app's that is the present version only gets its number.
        if let kept = LiveDefaults.shared.offlineFiles[id], hasCopy(id), isCurrent(kept, remote) {
            LiveDefaults.shared.update {
                $0.offlineFiles[id]?.version = version
                $0.offlineFiles[id]?.mime = remote.mimeType
            }
            return
        }
        let data = try downloadData(remote)
        let watched = Watched { [weak self] done in
            Task { @MainActor in
                if let self, self.queue.first == id, done - (self.progress[id] ?? 0) >= 0.01 { self.progress[id] = done }
            }
        }
        let sealed = try await sealedDownload("api/v1/files/\(id)/download", delegate: watched)
        defer { try? FileManager.default.removeItem(at: sealed) }
        // Kept only if it opens. A video is opened into a file for a moment, to read its length.
        let check = Self.cache.appending(path: "open/check-\(id)", directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: check) }
        let copy = kind(remote.name, remote.mimeType) == .video ? try Self.make(check).appending(path: Self.openable(remote.name, remote.mimeType)) : nil
        try await decrypt(id, sealed: remote.nameEncrypted, chunkSize: data.chunkSizeBytes, size: Int64(clamping: data.sizeBytes),
                          from: sealed, to: copy)
        if let copy { await measure(id, copy) }
        // Removed, locked or signed out while it was on its way.
        guard !Task.isCancelled, LiveDefaults.shared.offlineFiles[id] != nil else { return }
        let blob = Self.blob(id)
        try FileManager.default.createDirectory(at: blob.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? FileManager.default.removeItem(at: blob)
        try FileManager.default.moveItem(at: sealed, to: blob)
        LiveDefaults.shared.update {
            guard $0.offlineFiles[id] != nil else { return }
            $0.offlineFiles[id] = .init(name: remote.name, savedAt: Date().ISO8601Format(), size: Int64(clamping: data.sizeBytes),
                                        chunkCount: Int(data.chunkCount), chunkSize: Int(data.chunkSizeBytes),
                                        nameEncrypted: remote.nameEncrypted, version: version, mime: remote.mimeType)
        }
    }

    private func watchDownloads() async {
        guard let h = try? await handles() else { return }
        let events = h.downloads.events()
        while !Task.isCancelled {
            let event = await Task.detached { try? events.next(timeoutMs: 500) }.value
            if let event, event.kind == "progress", event.chunkCount > 0, !Task.isCancelled {
                progress[event.fileId] = Double(event.chunksDone) / Double(event.chunkCount)
            }
        }
    }
}

/// A download's progress, as the system counts it.
private final class Watched: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let report: @Sendable (Double) -> Void
    private var observation: NSKeyValueObservation?

    init(_ report: @escaping @Sendable (Double) -> Void) { self.report = report }

    func urlSession(_ session: URLSession, didCreateTask task: URLSessionTask) {
        observation = task.progress.observe(\.fractionCompleted) { [report] progress, _ in report(progress.fractionCompleted) }
    }
}

/// Files never makes thumbnails; it only reads them.
private final class NoCodec: ImageCodecCallback {
    func encode(sourcePath: String, maxDimension: UInt32, quality: Float, format: String) -> Data? { nil }
}
