import DriveCore
import Foundation
import Observation

@Observable @MainActor final class LivePhotos: PhotosService {
    private(set) var rebuildState = RebuildState()
    /// The grid comes from the list on this iPhone: nothing is left half listed.
    var listingNotice: PhotoListingNotice? { nil }

    @ObservationIgnored private let c: LiveContext
    private var core: FileCore { .of(c) }
    /// When the account's choice of sources was last asked for.
    @ObservationIgnored private var asked = Date.distantPast
    @ObservationIgnored private var listeners: [UUID: AsyncStream<Void>.Continuation] = [:]
    @ObservationIgnored private var run: Task<Void, Never>?

    private static let cache = URL.cachesDirectory.appending(path: "beebeeb-previews-v1", directoryHint: .isDirectory)

    /// The old app's unfinished preview run.
    private struct Unfinished: Codable {
        var format: String
        var px: Int
        var remaining: [String]
    }

    init(_ c: LiveContext) {
        self.c = c
        let moved = FileCore.of(c).changes()
        Task { [weak self] in for await _ in moved { self?.changed() } }
        c.onOpen { [weak self] in
            Task { @MainActor in
                // Changed elsewhere: reading it hands the engine the new copy.
                _ = try? await self?.previewSettings()
                await self?.resume()
            }
        }
        c.onClose { [weak self] in
            guard let self else { return }
            run?.cancel()
            (run, rebuildState, asked) = (nil, RebuildState(), .distantPast)
        }
        c.onSignOut("photo previews") { [weak self] in
            PhotoPreviewSettingStore.clear()
            LiveDefaults.shared.previewApply = nil
            try self?.trim(to: 0)
        }
    }

    var changes: AsyncStream<Void> {
        let (stream, continuation) = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let id = UUID()
        listeners[id] = continuation
        continuation.onTermination = { [weak self] _ in Task { @MainActor in self?.listeners[id] = nil } }
        return stream
    }

    /// Photos moved: a source changed or the list was read again.
    private func changed() {
        for continuation in listeners.values { continuation.yield() }
    }

    // MARK: Grid

    /// Core pages the grid out of the list on this iPhone, so it opens offline too.
    func sections(_ source: PhotoSource) async throws -> [PhotoSection] {
        var found = try await days(source)
        // Before the first sync has ended, an empty grid may only be one that was not read yet.
        if found.isEmpty, let first = core.first {
            try await first.value
            found = try await days(source)
        }
        return found.map {
            PhotoSection(day: Calendar.current.startOfDay(for: Date(timeIntervalSince1970: Double($0.newestMs) / 1000)),
                         count: Int(clamping: $0.count))
        }
    }

    private func days(_ source: PhotoSource) async throws -> [PhotoDayData] {
        let folders = try await folders(source)
        // To core, no folder at all means the whole Drive.
        guard !folders.isEmpty else { return [] }
        let store = try await core.handles().store
        return try await c.core { try $0.files().photoDays(store: store, folderIds: folders) }
    }

    func photos(_ section: PhotoSection, from source: PhotoSource, after: String?) async throws -> Page<FileItem> {
        let folders = try await folders(source)
        guard !folders.isEmpty, let next = Calendar.current.date(byAdding: .day, value: 1, to: section.day) else {
            return Page(items: [])
        }
        let from = Int64(section.day.timeIntervalSince1970 * 1000), until = Int64(next.timeIntervalSince1970 * 1000)
        return try await core.page {
            try $0.photosPage(store: $1, folderIds: folders, fromMs: from, untilMs: until, after: after, limit: 200)
        }
    }

    func totals(_ source: PhotoSource) async throws -> PhotoTotals {
        let folders = try await folders(source)
        guard !folders.isEmpty else { return PhotoTotals(photos: 0, videos: 0, bytes: 0) }
        let store = try await core.handles().store
        return try await c.core { client in
            var total = PhotoTotals(photos: 0, videos: 0, bytes: 0), after: String?
            repeat {
                let page = try client.files().photosPage(store: store, folderIds: folders, fromMs: nil, untilMs: nil,
                                                         after: after, limit: 500)
                for d in page.records() {
                    if previewKind(name: d.name, mime: d.mimeType) == .video { total.videos += 1 } else { total.photos += 1 }
                    total.bytes += Int64(clamping: d.sizeBytes)
                }
                after = page.nextCursor()
            } while after != nil
            return total
        }
    }

    // MARK: Sources

    /// The folders the grid reads for a source. A locked one is left out until it is unlocked.
    private func folders(_ source: PhotoSource) async throws -> [String] {
        var found: [String] = []
        let inside = await core.inLockedFolders()
        func open(_ id: FileID) -> Bool { core.isOpen(id) && !inside.contains(id) }
        switch source {
        case .folder(let id):
            if !open(id) { throw DriveError(kind: .locked, text: "This folder is locked.") }
            return [id]
        case .all: found = try await sources().filter(open)
        case .cameraRoll: break
        }
        let camera = await choice()["camera_roll"] as? [String: Any]
        if camera?["enabled"] as? Bool ?? true {
            let selected = camera?["devices"] as? [String]
            found += try await rolls().filter { selected?.contains($0.device) ?? true }.map(\.folder)
        }
        return found
    }

    /// Every device under Backups that has a camera roll folder.
    private func rolls() async throws -> [(device: String, name: String, folder: String)] {
        let store = try await core.handles().store
        return try await c.core { client in
            let files = client.files()
            guard let root = try files.backupsRoot(store: store) else { return [] }
            return try files.allChildren(of: root, store: store).filter(\.isFolder).compactMap { device in
                try files.allChildren(of: device.id, store: store).first { $0.isFolder && $0.name == "Camera Roll" }
                    .map { (device.id, device.name, $0.id) }
            }
        }
    }

    /// What shows in Photos, for the whole account: the last one read, asked again in the background.
    private func choice() async -> [String: Any] {
        guard let user = c.userID else { return [:] }
        guard let kept = Self.object(LiveDefaults.shared[account: user].photoSources) else { return await readChoice() }
        if Date.now.timeIntervalSince(asked) > 60 {
            asked = .now
            Task { _ = await readChoice() }
        }
        return kept
    }

    private func readChoice() async -> [String: Any] {
        guard let user = c.userID else { return [:] }
        asked = .now
        let kept = Self.object(LiveDefaults.shared[account: user].photoSources)
        let value: [String: Any]
        do { value = try await c.preference("photo_sources") ?? [:] } catch { return kept ?? [:] }
        guard c.userID == user else { return value }
        keep(value)
        if let kept, !(kept as NSDictionary).isEqual(to: value) { changed() }
        return value
    }

    private func keep(_ value: [String: Any]) {
        guard let user = c.userID, let data = try? JSONSerialization.data(withJSONObject: value) else { return }
        LiveDefaults.shared.update { $0.accounts[user, default: .init()].photoSources = String(decoding: data, as: UTF8.self) }
    }

    private static func object(_ text: String?) -> [String: Any]? {
        text.flatMap { try? JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any] }
    }

    /// Changed on the server's copy, never on the one kept here.
    private func choose(_ key: String, _ value: Any) async throws {
        var all = try await c.preference("photo_sources")
            ?? ["camera_roll": ["enabled": true, "devices": "all"], "folders": [String]()]
        all[key] = value
        try await c.setPreference("photo_sources", all)
        keep(all)
        changed()
    }

    func sources() async throws -> [FileID] { await choice()["folders"] as? [String] ?? [] }

    func setSources(_ folders: [FileID]) async throws { try await choose("folders", folders) }

    func cameraRoll() async throws -> CameraRoll {
        let saved = await choice()["camera_roll"] as? [String: Any]
        let found = try await rolls(), own = NativeBackupEngine.shared.parentFolderId
        let store = try await core.handles().store
        let folders = found.map(\.folder)
        let counts = try await c.core { client in
            try folders.map { folder in
                try client.files().photoDays(store: store, folderIds: [folder]).reduce(0) { $0 + Int(clamping: $1.count) }
            }
        }
        let devices = zip(found, counts).map { roll, count in
            var device = CameraRoll.Device(id: roll.device, name: roll.name)
            (device.count, device.thisDevice) = (count, roll.folder == own)
            return device
        }
        return CameraRoll(enabled: saved?["enabled"] as? Bool ?? true, devices: devices, selected: saved?["devices"] as? [String])
    }

    func setCameraRoll(_ cameraRoll: CameraRoll) async throws {
        try await choose("camera_roll", ["enabled": cameraRoll.enabled, "devices": cameraRoll.selected as Any? ?? "all"])
    }

    // MARK: Previews

    func previewSettings() async throws -> PreviewSettings {
        let saved = try await c.preference("photo_previews")
        let settings = PreviewSettings(enabled: saved?["enabled"] as? Bool ?? false,
                                       format: saved?["format"] as? String == "jpeg" ? .jpeg : .heic,
                                       pixels: saved?["px"] as? Int ?? 2560)
        mirror(settings)
        return settings
    }

    /// The backup engine reads this copy after each upload, only for this account.
    private func mirror(_ s: PreviewSettings) {
        guard let user = c.userID else { return }
        try? PhotoPreviewSettingStore.save(enabled: s.enabled, format: encoder(s.format).rawValue, px: s.pixels, accountId: user)
    }

    private func encoder(_ format: PreviewSettings.Format) -> PhotoPreviewFormat { format == .jpeg ? .jpeg : .heic }

    func apply(_ settings: PreviewSettings) async throws {
        try await c.setPreference("photo_previews", ["enabled": settings.enabled, "format": encoder(settings.format).rawValue,
                                                     "px": settings.pixels])
        mirror(settings)
        stopRebuild()
        if settings.enabled {
            try await start(settings)
        } else {
            let answer = try await c.send(AuthHttpRequest(method: "DELETE", path: "/api/v1/files/previews", bodyJson: nil,
                                                          needsSession: true, confirmToken: nil))
            guard answer.status < 300 else { throw DriveError(kind: .other, text: "The stored previews could not be removed.") }
            LiveDefaults.shared.previewApply = nil
            rebuildState = RebuildState()
            try trim(to: 0)
        }
    }

    func rebuild() async throws {
        let settings = try await previewSettings()
        if settings.enabled { try await start(settings, all: true) }
    }

    func stopRebuild() {
        guard let run else { return }
        run.cancel()
        self.run = nil
        LiveDefaults.shared.previewApply = nil
        rebuildState.phase = .stopped
    }

    private struct Index: Decodable {
        struct File: Decodable {
            let id: String
            let hasPreview: Bool?
            let previewFormat: String?
            let previewPx: Int?
        }
        let files: [File]?
    }

    /// Backed-up photos whose stored preview is missing or made with other settings.
    private func missing(_ settings: PreviewSettings) async throws -> [String] {
        let index: Index = try await c.json("GET", "/api/v1/files/index", nil)
        let made = Set((index.files ?? []).filter {
            $0.hasPreview == true && $0.previewFormat == encoder(settings.format).rawValue && $0.previewPx == settings.pixels
        }.map(\.id))
        return await uploadedPhotos().filter { !made.contains($0) }
    }

    /// A row for every photo of the library: never read on the main thread.
    private func uploadedPhotos() async -> [String] {
        await Task.detached {
            Manifest.rows("""
                SELECT remote_file_id FROM backup_assets
                WHERE status = 'uploaded' AND asset_type = 'photo' AND remote_file_id IS NOT NULL
                """).map { $0[0] }
        }.value
    }

    /// `all`: also the ones that have a preview with these settings (Rebuild).
    private func start(_ settings: PreviewSettings, all: Bool = false) async throws {
        run?.cancel()
        let ids = all ? await uploadedPhotos() : try await missing(settings)
        run = Task { await make(ids, settings) }
    }

    private func resume() async {
        guard run == nil, let saved = LiveDefaults.shared.previewApply,
              let left = try? JSONDecoder().decode(Unfinished.self, from: Data(saved.utf8)),
              let settings = try? await previewSettings(), settings.enabled, run == nil else { return }
        run = Task { await make(left.remaining, settings) }
    }

    private func make(_ ids: [String], _ settings: PreviewSettings) async {
        guard let user = c.userID, let key = c.vaultKey, let token = c.token else { return }
        let base = c.apiBase.absoluteString.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let format = encoder(settings.format), px = settings.pixels
        var left = ids, failed = 0
        rebuildState = RebuildState(phase: .running, total: ids.count)
        func save() {
            let saved = Unfinished(format: format.rawValue, px: px, remaining: left)
            LiveDefaults.shared.previewApply = left.isEmpty ? nil : (try? JSONEncoder().encode(saved)).map { String(decoding: $0, as: UTF8.self) }
        }
        save()
        let local = await Task.detached { Manifest.uploaded() }.value
        while !left.isEmpty, !Task.isCancelled {
            // Two at a time: a full-size original is large.
            let results = await withTaskGroup(of: Error?.self) { group in
                for id in left.prefix(2) {
                    let asset = local[id]?.asset
                    group.addTask {
                        do {
                            let source = try await photoPreviewImageSource(localIdentifier: asset ?? "")
                            let encoded = try PhotoPreviewEncoder.encodeFittingCap(source: source, format: format, longEdge: px,
                                                                                   maxBytes: photoPreviewMaxEncodedBytes)
                            try await photoPreviewEncryptAndPut(
                                fileKey: try key.deriveFileKey(fileId: Data(id.utf8)), apiUrl: base, token: token, fileId: id,
                                data: encoded.data, format: format, px: px, expectedUser: user)
                            return nil
                        } catch { return error }
                    }
                }
                return await group.reduce(into: [Error?]()) { $0.append($1) }
            }
            if Task.isCancelled { return }
            if results.contains(where: { if case .quota? = $0 as? PhotoPreviewRefusal { true } else { false } }) {
                LiveDefaults.shared.previewApply = nil
                rebuildState.phase = .partial
                run = nil
                return
            }
            failed += results.compactMap { $0 }.count
            left.removeFirst(results.count)
            save()
            rebuildState = RebuildState(phase: .running, done: ids.count - left.count, total: ids.count, failed: failed)
        }
        if Task.isCancelled { return }
        rebuildState.phase = failed > 0 ? .partial : .done
        run = nil
    }

    func clear() async throws { try trim(to: 0) }

    private func cacheBytes() -> Int64 {
        let files = FileManager.default.enumerator(at: Self.cache, includingPropertiesForKeys: [.fileSizeKey])
        return (files?.allObjects as? [URL] ?? []).reduce(0) {
            $0 + Int64((try? $1.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0)
        }
    }

    private func trim(to limit: Int64) throws {
        if cacheBytes() > limit, FileManager.default.fileExists(atPath: Self.cache.path) {
            try FileManager.default.removeItem(at: Self.cache)
        }
    }

    func compare(_ id: FileID, as settings: PreviewSettings?) async throws -> (original: Data, preview: Data) {
        var used = settings
        if used == nil { used = try await previewSettings() }
        let s = used!, format = encoder(s.format)
        let asset = await Task.detached { Manifest.uploaded()[id]?.asset }.value
        let source = try await photoPreviewImageSource(localIdentifier: asset ?? "")
        return try await Task.detached {
            (try PhotoPreviewEncoder.encode(source: source, format: .jpeg, longEdge: 3840, quality: 1).data,
             try PhotoPreviewEncoder.encode(source: source, format: format, longEdge: s.pixels).data)
        }.value
    }

    func usage(of settings: PreviewSettings) async throws -> PreviewUsage {
        let count = try await missing(settings).count
        // Typical size of one preview.
        let typical: [Int: Int64] = settings.format == .heic
            ? [1280: 220_000, 1920: 420_000, 2560: 700_000, 3840: 1_250_000]
            : [1280: 420_000, 1920: 760_000, 2560: 1_250_000, 3840: 2_200_000]
        let skipped = Manifest.rows("""
            SELECT COUNT(*) FROM backup_assets
            WHERE status IN ('orphaned', 'local_missing') AND asset_type = 'photo' AND remote_file_id IS NOT NULL
            """).first.flatMap { Int($0[0]) } ?? 0
        let volume = try? URL.cachesDirectory.resourceValues(forKeys: [.volumeTotalCapacityKey, .volumeAvailableCapacityKey])
        let gb: Int64 = 1 << 30
        let limit = LiveDefaults.shared.previewCacheLimit ?? min(20 * gb, Int64(volume?.volumeTotalCapacity ?? 0) / 10)
        struct Stored: Decodable { let count: Int?; let totalBytes: Int64? }
        let stored: Stored? = try? await c.json("GET", "/api/v1/files/previews/summary", nil)
        return PreviewUsage(photos: count, estimatedBytes: typical[settings.pixels].map { $0 * Int64(count) }, skipped: skipped,
                            cacheBytes: cacheBytes(), cacheLimit: limit,
                            cacheLimitRange: gb...max(2 * gb, Int64(volume?.volumeAvailableCapacity ?? 0) / 2),
                            storedPhotos: stored?.count, storedBytes: stored?.totalBytes)
    }

    func setCacheLimit(_ bytes: Int64) async throws {
        LiveDefaults.shared.previewCacheLimit = bytes
        try trim(to: bytes)
    }
}
