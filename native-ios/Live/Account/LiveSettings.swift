import DriveCore
import Foundation
import LocalAuthentication
import Network
import Observation

/// Preferences in `LiveDefaults` (and where today's engine reads them), thumbnails, storage location, caches, speed.
@MainActor @Observable final class LiveSettings: SettingsService {
    private let c: LiveContext
    /// `LiveDefaults` is not observable: a change here is what redraws a view.
    private var changed = 0
    private(set) var thumbnailJob = ThumbnailJob(phase: .done)
    private var server = Preferences()
    @ObservationIgnored private var watching: Task<Void, Never>?
    /// When the notification choices were last asked for or sent.
    @ObservationIgnored private var asked = Date.distantPast
    @ObservationIgnored private var unread = true
    /// Saves on their way, and all there were: an answer from before a save is older than what the switches show.
    @ObservationIgnored private var saving = 0
    @ObservationIgnored private var saves = 0
    @ObservationIgnored private let path = NWPathMonitor()

    init(_ c: LiveContext) {
        self.c = c
        path.pathUpdateHandler = { [weak self] update in
            guard update.status == .satisfied else { return }
            Task { @MainActor in
                // Not read for want of a connection: again now there is one.
                guard let self, self.unread, self.c.userID != nil, self.c.token != nil else { return }
                await self.loadPreferences()
            }
        }
        path.start(queue: .global(qos: .utility))
        c.onOpen { [weak self] in
            self?.changed += 1
            self?.watchThumbnails()
            await self?.loadPreferences()
        }
        c.onClose { [weak self] in
            self?.watching?.cancel()
            self?.server = Preferences()
            self?.asked = .distantPast
            self?.unread = true
            self?.thumbnailJob = ThumbnailJob(phase: .done)
        }
    }

    private var defaults: LiveDefaults { LiveDefaults.shared }

    private func stored<T>(_ value: (LiveDefaults) -> T) -> T {
        _ = changed
        return value(defaults)
    }

    private func store(_ change: (inout LiveDefaults.Values) -> Void) {
        defaults.update(change)
        changed += 1
    }

    private func setAccount(_ change: (inout LiveDefaults.Account) -> Void) {
        guard let user = c.userID else { return }
        store { change(&$0.accounts[user, default: .init()]) }
    }

    // MARK: Preferences

    var theme: AppTheme {
        get { switch stored({ $0.theme }) { case "light": .light; case "dark": .dark; default: .system } }
        set { store { $0.theme = switch newValue { case .light: "light"; case .dark: "dark"; case .system: "system" } } }
    }

    var viewMode: ViewMode {
        get { stored { $0.viewMode } == "grid" ? .grid : .list }
        set { store { $0.viewMode = newValue == .grid ? "grid" : "list" } }
    }

    var canLock: Bool { LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) }

    var lockOn: Bool {
        get { stored { $0.lockOn } ?? true }
        set { store { $0.lockOn = newValue } }
    }

    var lockDelay: Int {
        get { stored { $0.lockDelay } ?? 300 }
        set { store { $0.lockDelay = newValue } }
    }

    var photoLoading: PhotoLoading {
        get { switch stored({ $0.photoLoading }) { case "light": .dataSaver; case "smooth": .smooth; default: .balanced } }
        set { store { $0.photoLoading = switch newValue { case .dataSaver: "light"; case .balanced: "balanced"; case .smooth: "smooth" } } }
    }

    private static let setupNames: [SetupItem: String] = [.appLock: "app-lock", .photoBackup: "photo-backup", .contacts: "contacts",
                                                          .calendar: "calendar", .notifications: "notifications"]

    var firstRun: FirstRunState {
        get {
            let saved = c.userID.map { user in stored { $0[account: user] } }
            let remaining = saved?.firstRunRemaining ?? []
            return FirstRunState(done: saved?.firstRunDone ?? false,
                                 remaining: Set(Self.setupNames.filter { remaining.contains($0.value) }.keys),
                                 cardDismissed: saved?.firstRunCardDismissed ?? false)
        }
        set {
            setAccount {
                $0.firstRunDone = newValue.done
                $0.firstRunRemaining = newValue.remaining.compactMap { Self.setupNames[$0] }
                $0.firstRunCardDismissed = newValue.cardDismissed
            }
        }
    }

    var photoColumns: Int {
        get { stored { $0.photoColumns } ?? 3 }
        set { store { $0.photoColumns = newValue } }
    }

    var recentSearches: [String] {
        get { stored { $0.recentSearches } }
        set { store { $0.recentSearches = Array(newValue.prefix(10)) } }
    }

    private static let sorts: [String: FileSort] = ["name": .name, "modified": .modified, "size": .size, "kind": .kind]

    func folderView(_ folder: FileID?) -> FolderView? {
        stored { $0.folderViews[folder ?? ""] }.map {
            FolderView(mode: $0.grid ? .grid : .list, sort: Self.sorts[$0.sort] ?? .name, reversed: $0.reversed, foldersFirst: $0.foldersFirst)
        }
    }

    func setFolderView(_ folder: FileID?, _ view: FolderView) {
        let sort = Self.sorts.first { $0.value == view.sort }?.key ?? "name"
        store { $0.folderViews[folder ?? ""] = .init(grid: view.mode == .grid, sort: sort, reversed: view.reversed, foldersFirst: view.foldersFirst) }
    }

    // MARK: Downloaded files

    private nonisolated static var downloads: URL { FileCore.cache.appending(path: "core") }

    func downloadLimit() async throws -> DownloadLimit {
        let used = await Task.detached { Self.size(Self.downloads) }.value
        let limit = FileCore.downloadLimit
        let free = (try? URL.cachesDirectory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]))?
            .volumeAvailableCapacityForImportantUsage ?? 0
        let least: Int64 = 150 << 20
        return DownloadLimit(limit: limit, range: least...max(limit, free / 2, 5 << 30), used: used)
    }

    func setDownloadLimit(_ bytes: Int64) async throws {
        store { $0.downloadLimit = bytes }
        let used = await Task.detached { Self.size(Self.downloads) }.value
        try await FileCore.of(c).limitDownloads(used: used)
    }

    // MARK: Notifications

    private struct Preferences: Codable {
        var fileUpdated: Bool? = false
        var shareReceived: Bool? = true
        var storageWarning: Bool? = true
        var newDeviceLogin: Bool? = true
        var backupComplete: Bool? = false
    }
    private struct Answer: Decodable {
        var preferences: Preferences?
        var fileUpdated: Bool?, shareReceived: Bool?, storageWarning: Bool?, newDeviceLogin: Bool?, backupComplete: Bool?
    }
    private struct Nothing: Decodable {}

    private func loadPreferences() async {
        guard saving == 0 else { return }
        asked = .now
        let before = saves
        guard let answer: Answer = try? await c.json("GET", "/api/v1/notifications/preferences"), c.userID != nil, before == saves else { return }
        unread = false
        let sent = answer.preferences ?? Preferences(fileUpdated: answer.fileUpdated, shareReceived: answer.shareReceived,
                                                     storageWarning: answer.storageWarning, newDeviceLogin: answer.newDeviceLogin,
                                                     backupComplete: answer.backupComplete)
        let unset = Preferences()
        server = Preferences(fileUpdated: sent.fileUpdated ?? unset.fileUpdated, shareReceived: sent.shareReceived ?? unset.shareReceived,
                             storageWarning: sent.storageWarning ?? unset.storageWarning,
                             newDeviceLogin: sent.newDeviceLogin ?? unset.newDeviceLogin,
                             backupComplete: sent.backupComplete ?? unset.backupComplete)
    }

    var notifications: NotificationSettings {
        // A page that opens shows what the server has now, also after a start without a connection.
        if c.userID != nil, Date.now.timeIntervalSince(asked) > 30 {
            asked = .now
            Task { await loadPreferences() }
        }
        let notices = stored { $0.backupNotices }
        return NotificationSettings(
            fileUpdated: server.fileUpdated == true, shareReceived: server.shareReceived == true,
            storageWarning: server.storageWarning == true, newDeviceLogin: server.newDeviceLogin == true,
            backupComplete: server.backupComplete == true, push: !stored { $0.notificationsOff },
            dailySummary: notices["backupSummaries"] ?? true, weeklyCheckIn: notices["noChangeCheckins"] ?? true,
            needsAttention: notices["actionNeeded"] ?? true)
    }

    /// The switch moves at once and goes back when the server does not take it.
    func saveNotifications(_ new: NotificationSettings) async throws {
        let old = notifications
        saving += 1
        saves += 1
        defer {
            saving -= 1
            // The first read may be the one this save overtook.
            if unread, c.userID != nil { Task { await loadPreferences() } }
        }
        show(new)
        // Only what was switched: the others may never have been read, and the server keeps them.
        func switched(_ key: KeyPath<NotificationSettings, Bool>) -> Bool? {
            new[keyPath: key] == old[keyPath: key] ? nil : new[keyPath: key]
        }
        let next = Preferences(fileUpdated: switched(\.fileUpdated), shareReceived: switched(\.shareReceived),
                               storageWarning: switched(\.storageWarning), newDeviceLogin: switched(\.newDeviceLogin),
                               backupComplete: switched(\.backupComplete))
        do {
            // The app registers under the first; the old app may have left a registration under the second.
            for device in Set(stored { [$0.syncDeviceID, $0.pushDeviceID] }.compactMap { $0 }) where old.push && !new.push {
                do {
                    let _: Nothing = try await c.json("DELETE", "/api/v1/notifications/unregister-device", ["device_id": device])
                } catch let error as DriveError where error.kind == .notFound {}  // It was not registered.
            }
            guard [next.fileUpdated, next.shareReceived, next.storageWarning, next.newDeviceLogin, next.backupComplete]
                .contains(where: { $0 != nil }) else { return }
            let _: Nothing = try await c.json("PUT", "/api/v1/notifications/preferences", next)
        } catch {
            if c.userID != nil { show(old) }
            throw error
        }
    }

    private func show(_ new: NotificationSettings) {
        let notices = ["backupSummaries": new.dailySummary, "noChangeCheckins": new.weeklyCheckIn, "actionNeeded": new.needsAttention]
        store {
            $0.notificationsOff = !new.push
            $0.backupNotices = notices
        }
        // Where today's backup engine reads them.
        for (name, on) in notices { UserDefaults.standard.set(on, forKey: "io.beebeeb.backupNotifications.\(name)") }
        asked = .now
        server = Preferences(fileUpdated: new.fileUpdated, shareReceived: new.shareReceived, storageWarning: new.storageWarning,
                             newDeviceLogin: new.newDeviceLogin, backupComplete: new.backupComplete)
    }

    // MARK: Thumbnails (today's worker pool)

    func startThumbnailJob() async throws {
        for id in ThumbnailQueueDB.shared.failedPermFileIds() { ThumbnailQueueDB.shared.retry(fileId: id) }
        ThumbnailWorkerPool.shared.bindAccount()
        ThumbnailWorkerPool.shared.resume()
        ThumbnailWorkerPool.shared.pump()
        watchThumbnails()
    }

    func pauseThumbnailJob() async throws {
        ThumbnailWorkerPool.shared.pause()
        watchThumbnails()
    }

    private func watchThumbnails() {
        watching?.cancel()
        watching = Task { [weak self] in
            while !Task.isCancelled {
                let queue = ThumbnailQueueDB.shared.stats()
                let left = queue.pending + queue.running + queue.failedRetry
                let paused = ThumbnailWorkerPool.shared.snapshot().isPaused
                let phase: ThumbnailJob.Phase = left == 0 ? (queue.failedPerm > 0 ? .failed : .done)
                    : paused ? .paused : queue.running > 0 ? .running : .waiting
                self?.thumbnailJob = ThumbnailJob(phase: phase, done: queue.succeeded, total: left + queue.succeeded + queue.failedPerm,
                                                  failed: queue.failedPerm)
                if left == 0 { return }
                try? await Task.sleep(for: .seconds(2))
            }
        }
    }

    // MARK: Storage location

    private struct Choice: Decodable {
        let id: String, kind: String, name: String, status: String
        let selectable: Bool?, isDefault: Bool?
    }
    private struct Region: Decodable { let preferredRegion: String?; let regionStrict: Bool?; let choices: [Choice]? }

    func locations() async throws -> [StorageLocation] {
        let mine: Region = try await c.json("GET", "/api/v1/me/region")
        var choices = mine.choices ?? []
        if choices.isEmpty { choices = try await c.json("GET", "/api/v1/storage-regions") }
        let selected = mine.preferredRegion?.lowercased() ?? choices.first { $0.isDefault == true }?.id.lowercased()
        return choices.filter { $0.kind == "region" || $0.kind == "country" }.map {
            let on = $0.id.lowercased() == selected
            return StorageLocation(
                id: $0.id, name: $0.name, selected: on, isDefault: $0.isDefault == true,
                comingSoon: $0.status != "live" || $0.selectable != true, isCountry: $0.kind == "country",
                note: on && mine.regionStrict == true ? "\"Only store in \($0.name)\" is on." : nil)
        }
    }

    // MARK: Caches and usage

    private static let temporaryName =
        #"^(preview$|zip-extract$|beebeeb-export$|beebeeb-photo-cache$|shared_|thumb_|beebeeb-(photos|data-export|proof)-)|\.beebeeb\.enc$"#

    private nonisolated static func inside(_ folder: URL) -> [URL] {
        (try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)) ?? []
    }

    /// What clearing removes. The folders stay: core's caches cannot write into one that is gone.
    private nonisolated static func paths(_ kind: CacheKind) -> [URL] {
        let documents = URL.documentsDirectory, caches = URL.cachesDirectory
        switch kind {
        case .thumbnails:
            return (["beebeeb-thumbnails-v3", "beebeeb-thumbnails-v2", "beebeeb-thumbnails"].map { documents.appending(path: $0) }
                    + [caches.appending(path: "DriveLive/files/thumbs")]).flatMap(inside)
        case .previews:
            return inside(caches.appending(path: "beebeeb-previews-v1"))
        case .offline:
            return inside(documents.appending(path: "offline"))
        case .temporary:
            // Shown as "Downloaded files": core's copies of opened files, and what was left in the temporary places.
            // A file written just now there may belong to work that is still running.
            let recent = Date.now.addingTimeInterval(-600)
            let named = inside(caches).filter { $0.lastPathComponent.range(of: temporaryName, options: .regularExpression) != nil }
            // The old app's copies of picked files. One that still has to be uploaded stays, wherever it is.
            let picked = ["DocumentPicker", "ImagePicker"].flatMap { inside(caches.appending(path: $0)) }
            let waiting = LiveDefaults.shared.waitingUploads.map { URL(filePath: $0.path).standardizedFileURL.path }
            return inside(downloads) + (named + picked + inside(.temporaryDirectory)).filter { file in
                let path = file.standardizedFileURL.path
                return ((try? file.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate ?? .distantPast) < recent
                    && !waiting.contains { $0 == path || $0.hasPrefix(path + "/") }
            }
        }
    }

    private nonisolated static func size(_ url: URL) -> Int64 {
        let keys: Set<URLResourceKey> = [.isRegularFileKey, .fileSizeKey]
        if let own = try? url.resourceValues(forKeys: keys), own.isRegularFile == true { return Int64(own.fileSize ?? 0) }
        var total: Int64 = 0
        for case let file as URL in FileManager.default.enumerator(at: url, includingPropertiesForKeys: Array(keys)) ?? .init() {
            total += Int64((try? file.resourceValues(forKeys: keys))?.fileSize ?? 0)
        }
        return total
    }

    func cacheUse() async throws -> [CacheUse] {
        await Task.detached {
            CacheKind.allCases.map { kind in CacheUse(kind: kind, bytes: Self.paths(kind).reduce(0) { $0 + Self.size($1) }) }
        }.value
    }

    func clear(_ kind: CacheKind) async throws {
        do {
            try await Task.detached {
                for url in Self.paths(kind) where FileManager.default.fileExists(atPath: url.path) {
                    try FileManager.default.removeItem(at: url)
                }
            }.value
        } catch { throw DriveError(kind: .other, text: "Couldn't clear everything on this iPhone.") }
        // Also what waits to be fetched, and what the lists show as kept.
        if kind == .offline { FileCore.of(c).dropOffline(Array(defaults.offlineFiles.keys) + Array(defaults.offlineFolders)) }
    }

    /// By kind as this iPhone's list has it, and Trash as the server lists it. What the server counts beyond that (what
    /// is in a trashed folder, older versions, unfinished uploads) is other storage.
    func usage() async throws -> [UsageSlice] {
        let store = try c.openStore()
        let (used, kinds, trashed) = try await c.core { client in
            let files = client.files()
            var trashed: Int64 = 0, next: String?
            repeat {
                let page = try files.listPage(parentId: nil, trashed: true, cursor: next, limit: 500)
                trashed += page.records().reduce(0) { $0 + Int64(clamping: $1.sizeBytes) }
                next = page.nextCursor()
            } while next != nil
            return (try files.storageUsage().usedBytes, try files.storageByKind(store: store), trashed)
        }
        let media = Int64(clamping: kinds.photos.bytes + kinds.videos.bytes)
        let files = Int64(clamping: kinds.documents.bytes + kinds.other.bytes)
        let backups = Int64(clamping: kinds.backups.bytes)
        let rest = max(used - media - files - backups, 0), trash = min(trashed, rest)
        // The storage page opens Trash from the row with this name.
        return [("Photos and videos", media), ("Files", files), ("Backups", backups), ("Trash", trash), ("Other storage", rest - trash)]
            .filter { $0.1 > 0 }.map { UsageSlice(name: $0.0, bytes: $0.1) }
    }

    // MARK: Speed test

    func lastSpeedTest() async throws -> SpeedSummary? {
        stored { $0.speedTest }.map {
            SpeedSummary(date: $0.date, onWifi: $0.onWifi, latency: $0.latency, latencyMin: $0.latencyMin, latencyMax: $0.latencyMax,
                         jitter: $0.jitter, download: $0.download, upload: $0.upload, encryption: $0.encryption)
        }
    }

    /// On mobile data the upload is left out unless it is asked for.
    func speedTest() async throws -> AsyncStream<SpeedResult> { try await speedTest(includeUpload: false) }

    func speedTest(includeUpload: Bool) async throws -> AsyncStream<SpeedResult> {
        guard let key = c.vaultKey else { throw DriveError(kind: .locked, text: "Unlock Beebeeb Drive first.") }
        guard let token = c.token else { throw DriveError.sessionOver }
        let base = c.apiBase
        let mobile = path.currentPath.usesInterfaceType(.cellular)
        return AsyncStream { out in
            let run = Task.detached { [weak self] in
                do {
                    let done = try await Self.measure(base: base, token: token, key: key, onWifi: !mobile,
                                                      upload: includeUpload || !mobile, report: { out.yield($0) })
                    await self?.store { $0.speedTest = done }
                    out.yield(SpeedResult(phase: .done, progress: 1))
                } catch {
                    // The screen adds that nothing was saved and what to do.
                    let why = switch (error as? URLError)?.code {
                    case .badServerResponse: "Beebeeb didn't take the test."
                    case nil: "The test stopped before it finished."
                    default: "Beebeeb couldn't be reached."
                    }
                    out.yield(SpeedResult(phase: .connecting, error: why))
                }
                out.finish()
            }
            out.onTermination = { _ in run.cancel() }
        }
    }

    private nonisolated static func measure(base: URL, token: String, key: MasterKeyHandle, onWifi: Bool, upload: Bool,
                                            report: @Sendable (SpeedResult) -> Void) async throws -> LiveDefaults.SpeedTest {
        func call(_ path: String, upload: Int? = nil) async throws -> (bytes: Int, seconds: Double) {
            var request = URLRequest(url: URL(string: path, relativeTo: base)!, cachePolicy: .reloadIgnoringLocalCacheData)
            request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            let start = ContinuousClock.now
            let data: Data, response: URLResponse
            if let upload {
                request.httpMethod = "POST"
                request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
                (data, response) = try await URLSession.shared.upload(for: request, from: Data(count: upload))
            } else {
                (data, response) = try await URLSession.shared.data(for: request)
            }
            guard let status = (response as? HTTPURLResponse)?.statusCode, (200..<300).contains(status) else { throw URLError(.badServerResponse) }
            return (upload ?? data.count, max((ContinuousClock.now - start) / .seconds(1), 0.001))
        }
        report(SpeedResult(phase: .connecting))
        var pings: [Double] = []
        for ping in 1...5 {
            pings.append(try await call("/health").seconds * 1000)
            report(SpeedResult(phase: .latency, value: pings.reduce(0, +) / Double(ping), progress: Double(ping) / 25,
                               detail: "Ping \(ping)/5"))
        }
        var speeds: [SpeedResult.Phase: Double] = [:]
        for (phase, offset) in [(SpeedResult.Phase.download, 0.2), (.upload, 0.5)] where phase == .download || upload {
            var bytes = 0, seconds = 0.0
            for (index, size) in [1_000_000, 5_000_000, 20_000_000].enumerated() {
                // The large sample only on a line of 25 Mbps or more.
                if index == 2 && Double(bytes) * 8 / seconds < 25_000_000 { break }
                let text = "\(phase == .download ? "Downloading" : "Uploading") \(size / 1_000_000) MB sample (\(index + 1)/3)"
                report(SpeedResult(phase: phase, value: bytes == 0 ? nil : Double(bytes) / seconds, progress: offset + Double(index) / 10,
                                   detail: text))
                let sample = phase == .download ? try await call("/api/v1/speedtest?size=\(size)")
                    : try await call("/api/v1/speedtest", upload: size)
                bytes += sample.bytes
                seconds += sample.seconds
                report(SpeedResult(phase: phase, value: Double(bytes) / seconds, progress: offset + Double(index + 1) / 10, detail: text))
            }
            speeds[phase] = Double(bytes) / seconds
        }
        report(SpeedResult(phase: .encryption, progress: 0.8))
        let file = try key.deriveFileKey(fileId: Data((0..<16).map { _ in UInt8.random(in: 0...255) }))
        let chunk = Data(count: 1 << 20)
        let start = ContinuousClock.now
        for _ in 0..<8 {
            let sealed = try file.encryptChunk(plaintext: chunk)
            _ = try file.decryptChunk(nonce: sealed.nonce, ciphertext: sealed.ciphertext)
        }
        let speed = Double(8 << 20) / max((ContinuousClock.now - start) / .seconds(1), 0.001)
        report(SpeedResult(phase: .encryption, value: speed, progress: 1))
        let jitter = zip(pings, pings.dropFirst()).reduce(0) { $0 + abs($1.0 - $1.1) } / Double(pings.count - 1)
        return LiveDefaults.SpeedTest(date: .now, onWifi: onWifi, latency: pings.reduce(0, +) / Double(pings.count),
                                      latencyMin: pings.min() ?? 0, latencyMax: pings.max() ?? 0, jitter: jitter,
                                      download: speeds[.download] ?? 0, upload: speeds[.upload], encryption: speed)
    }
}
