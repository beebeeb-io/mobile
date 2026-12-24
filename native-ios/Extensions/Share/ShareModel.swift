import ImageIO
import LocalAuthentication
import Observation
import UIKit
import UniformTypeIdentifiers

/// One thing the other app shared: a file staged in this extension's container, or a small text or link.
struct SharedItem {
    let name: String
    let size: Int64
    var url: URL?
    var data: Data?
    var thumbnail: UIImage?
}

/// Why nothing (or not everything) was saved.
struct ShareProblem: Equatable {
    let symbol: String
    let title: String
    let text: String
    var retry = false

    static let locked = ShareProblem(symbol: "lock.fill", title: "Unlock Beebeeb Drive to save files",
                                     text: "Open Beebeeb Drive and unlock your files on this iPhone first.")
    static let signedOut = ShareProblem(symbol: "person.2.fill", title: "Sign in to Beebeeb Drive first",
                                        text: "Open Beebeeb Drive and sign in, then share this again.")
    static let unreadable = ShareProblem(symbol: "doc.text.fill", title: "Couldn't read this item",
                                         text: "The other app didn't give Beebeeb Drive a file it could open.")
}

/// Flow: session, app lock (Face ID), key, the shared items, the folder, the upload.
@MainActor @Observable
final class ShareModel {
    enum Phase: Equatable {
        case loading
        case picking
        case saving(step: String, fraction: Double)
        case saved
        case failed(ShareProblem)
    }

    /// The row that was tapped; a recent folder also stands under Folders.
    struct Choice: Equatable {
        var id: String?
        var recent = false
    }

    private(set) var phase = Phase.loading
    private(set) var items: [SharedItem] = []
    private(set) var folders: [FolderFetcher.Folder] = []
    private(set) var recents: [ShareRecentFolders.Resolved] = []
    var choice = Choice()

    // App Group defaults hold recent folder IDS ONLY, never names (names are E2EE plaintext once
    // decrypted; see `ShareRecentFolders`). The session token and server address are in the shared Keychain.
    private static let appGroup = "group.io.beebeeb.shared"
    private static let recentFoldersKey = "beebeeb_share_recent_folders"
    private static let lastWasRootKey = "beebeeb_share_last_root"
    /// true once the app lock is switched off in the app. Absent means on, as in the app.
    private static let lockOffKey = "beebeeb_app_lock_off"
    static let rootName = "Files"

    @ObservationIgnored private weak var context: NSExtensionContext?
    @ObservationIgnored private var masterKeyHandle: MasterKeyHandle?
    /// Task 1594 round 5: the SAME owner value `keyOwnershipVerified()` checked, captured once and sent
    /// as `X-Beebeeb-Expected-User`. nil whenever the check failed; the two must always agree.
    @ObservationIgnored private var verifiedKeyOwnerId: String?
    @ObservationIgnored private var sessionToken = ""
    @ObservationIgnored private var apiUrl = "https://api.beebeeb.io"
    @ObservationIgnored private var storedRecentIds: [String] = []
    /// Ids of the folders from the last SUCCESSFUL fetch; nil until then.
    @ObservationIgnored private var knownFolderIds: Set<String>?
    @ObservationIgnored private var saved = 0
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var started = false

    init(context: NSExtensionContext?) { self.context = context }

    var folderName: String {
        guard let id = choice.id else { return Self.rootName }
        return folders.first { $0.id == id }?.displayName ?? Self.rootName
    }

    var summary: (title: String, size: String) {
        let size = items.reduce(0) { $0 + $1.size }.formatted(.byteCount(style: .file))
        return (items.count == 1 ? items[0].name : "\(items.count) items", size)
    }

    var savedText: String {
        saved == 1 ? "\(items.first?.name ?? "The file") is in \(folderName)." : "\(saved) items are in \(folderName)."
    }

    // MARK: - Setup

    /// Task 1594 round 2 (F3/F6): true only when the vault key's proven owner matches the signed-in user,
    /// both in the shared keychain and both written by the MAIN APP ONLY. Either absent, or the two
    /// disagreeing, refuses: this extension is single-shot per invocation.
    private static func keyOwnershipVerified() -> Bool {
        guard let owner = BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.masterKeyOwnerKey),
              !owner.isEmpty else { return false }
        guard let signedInUser = BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.sessionUserIdKey),
              !signedInUser.isEmpty else { return false }
        return owner == signedInUser
    }

    func start() {
        guard !started else { return }
        started = true
        Self.removeLeftovers()
        task = Task { await setUp() }
    }

    private func setUp() async {
        // Task 1671: session token and API base URL live in the shared Keychain, written by the main app.
        // No plaintext UserDefaults fallback: task 0447 removed that path on purpose.
        sessionToken = BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.sessionTokenKey) ?? ""
        if let url = BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.apiBaseUrlKey), !url.isEmpty {
            apiUrl = url
        }
        loadRecentFolders()
        guard !sessionToken.isEmpty else { return show(.signedOut) }

        // Task 1594 round 2 (F3): the key is only touched once its ownership is confirmed.
        guard Self.keyOwnershipVerified() else { return show(.locked) }
        // With the app lock on, Face ID comes first: folder names are not shown without it.
        let auth = LAContext()
        guard await Self.passesAppLock(auth) else { return show(.locked) }
        guard !Task.isCancelled else { return }

        // The primary SE key is the fallback when the extension SE key is unavailable
        // (`.extensionThenPrimary`, task 0436); it reuses `auth`, so Face ID is asked once. The raw bytes are
        // wrapped in an opaque handle at once and zeroed (task 0673).
        if var keyBytes = BeebeebKeychainCore.loadMasterKey(
            label: "io.beebeeb.master-key",
            mode: .extensionThenPrimary,
            authContext: auth
        ) {
            defer { keyBytes.resetBytes(in: 0..<keyBytes.count) }
            masterKeyHandle = try? MasterKeyHandle.fromKeychainBytes(bytes: keyBytes)
            verifiedKeyOwnerId = BeebeebKeychainCore.loadString(key: BeebeebKeychainCore.masterKeyOwnerKey)
        }
        guard masterKeyHandle != nil else { return show(.locked) }

        guard let shared = await readSharedItems() else { return show(.unreadable) }
        // Closed while the items were read: `stop()` has already run, so the copies go here.
        guard !Task.isCancelled else { return shared.forEach(Self.remove) }
        items = shared

        // Task 1671 (Issue 2a): the verified handle goes along, so folder names are decrypted.
        // A failed fetch leaves only the root row: stored ids have no names of their own.
        let fetcher = FolderFetcher(sessionToken: sessionToken, apiUrl: apiUrl, masterKey: masterKeyHandle)
        if let fetched = try? await fetcher.fetchTopLevelFolders() {
            folders = fetched
            knownFolderIds = Set(fetched.map { $0.id })
            recents = ShareRecentFolders.resolve(storedRecentIds, against: fetched.map { (id: $0.id, name: $0.displayName) })
        }
        // The folder used last, else the root.
        let lastWasRoot = UserDefaults(suiteName: Self.appGroup)?.bool(forKey: Self.lastWasRootKey) ?? false
        if !lastWasRoot, let id = ShareRecentFolders.defaultSelection(recents: recents) {
            choice = Choice(id: id, recent: true)
        }
        phase = .picking
    }

    private func show(_ problem: ShareProblem) {
        phase = .failed(problem)
    }

    /// false when Face ID (or the passcode) was cancelled or failed.
    private static func passesAppLock(_ auth: LAContext) async -> Bool {
        if UserDefaults(suiteName: appGroup)?.bool(forKey: lockOffKey) == true { return true }
        // No passcode on this iPhone: the app cannot lock either.
        guard auth.canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) else { return true }
        return (try? await auth.evaluatePolicy(.deviceOwnerAuthentication,
                                               localizedReason: "Unlock Beebeeb Drive to save files")) == true
    }

    // MARK: - Shared items

    /// Every file that was shared; a link or a text only when there is no file. nil if any can't be read.
    private func readSharedItems() async -> [SharedItem]? {
        let providers = (context?.inputItems as? [NSExtensionItem] ?? []).flatMap { $0.attachments ?? [] }
        let fileTypes: [UTType] = [.image, .movie, .pdf, .data]
        func fileType(_ provider: NSItemProvider) -> UTType? {
            // A link and a text also conform to `public.data`.
            if let type = fileTypes.dropLast().first(where: { provider.hasItemConformingToTypeIdentifier($0.identifier) }) { return type }
            if provider.hasItemConformingToTypeIdentifier(UTType.url.identifier),
               !provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) { return nil }
            if provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier),
               provider.suggestedName == nil { return nil }
            return provider.hasItemConformingToTypeIdentifier(UTType.data.identifier) ? .data : nil
        }

        let files = providers.compactMap { provider in fileType(provider).map { (provider, $0) } }
        var result: [SharedItem] = []
        if files.isEmpty {
            guard let first = providers.first, let item = await Self.readText(first) else { return nil }
            result = [item]
        } else {
            for (provider, type) in files {
                // The sheet only pictures a single item, so several are not decoded.
                guard let item = await Self.readFile(provider, type: type, pictured: files.count == 1) else {
                    result.forEach(Self.remove)
                    return nil
                }
                result.append(item)
            }
        }
        return result
    }

    private nonisolated static func readText(_ provider: NSItemProvider) async -> SharedItem? {
        let isLink = provider.hasItemConformingToTypeIdentifier(UTType.url.identifier)
        let type = isLink ? UTType.url : UTType.plainText
        guard provider.hasItemConformingToTypeIdentifier(type.identifier) else { return nil }
        return await withCheckedContinuation { done in
            provider.loadItem(forTypeIdentifier: type.identifier, options: nil) { value, _ in
                let name: String
                let text: String
                if isLink, let url = value as? URL {
                    name = (url.host ?? "bookmark") + ".url"
                    text = url.absoluteString
                } else if !isLink, let string = value as? String {
                    name = "shared-\(Int(Date().timeIntervalSince1970)).txt"
                    text = string
                } else {
                    return done.resume(returning: nil)
                }
                let data = Data(text.utf8)
                done.resume(returning: SharedItem(name: name, size: Int64(data.count), data: data))
            }
        }
    }

    private nonisolated static func readFile(_ provider: NSItemProvider, type: UTType, pictured: Bool) async -> SharedItem? {
        await withCheckedContinuation { done in
            provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { url, _ in
                // The URL is valid only inside this callback: copy it disk to disk, so the upload can
                // stream-encrypt it later without reading the whole file into memory (task 0673).
                guard let url else { return done.resume(returning: nil) }
                let stable = FileManager.default.temporaryDirectory
                    .appendingPathComponent("share-\(UUID().uuidString)")
                    .appendingPathExtension(url.pathExtension)
                do {
                    try FileManager.default.copyItem(at: url, to: stable)
                } catch {
                    return done.resume(returning: nil)
                }
                let size = (try? stable.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
                guard size > 0 else {
                    try? FileManager.default.removeItem(at: stable)
                    return done.resume(returning: nil)
                }
                done.resume(returning: SharedItem(name: url.lastPathComponent, size: Int64(size), url: stable,
                                                  thumbnail: pictured ? thumbnail(of: stable) : nil))
            }
        }
    }

    private nonisolated static func thumbnail(of url: URL) -> UIImage? {
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                        kCGImageSourceCreateThumbnailWithTransform: true,
                                        kCGImageSourceThumbnailMaxPixelSize: 160]
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        return UIImage(cgImage: image)
    }

    private nonisolated static func remove(_ item: SharedItem) {
        if let url = item.url { try? FileManager.default.removeItem(at: url) }
    }

    /// Copies of a sheet that iOS ended halfway. A recent one can belong to another sheet that is still open.
    private static func removeLeftovers() {
        let files = FileManager.default
        for url in (try? files.contentsOfDirectory(at: files.temporaryDirectory, includingPropertiesForKeys: [.attributeModificationDateKey])) ?? []
        where url.lastPathComponent.hasPrefix("share-") {
            // Not the modification date: a copy has that of its original.
            let made = (try? url.resourceValues(forKeys: [.attributeModificationDateKey]))?.attributeModificationDate
            if let made, made.timeIntervalSinceNow < -3600 { try? files.removeItem(at: url) }
        }
    }

    // MARK: - Saving

    func save() {
        task?.cancel()
        phase = .saving(step: "Encrypting", fraction: 0)
        task = Task { await upload() }
    }

    private struct Usage: Decodable { let used_bytes: Int64; let plan_limit_bytes: Int64 }

    /// What is left of the plan, as the server says. nil when it can't say; the upload then finds out.
    private func spaceLeft() async -> Int64? {
        guard let url = URL(string: "\(apiUrl)/api/v1/files/usage") else { return nil }
        var request = URLRequest(url: url)
        ProvenanceHeaders.apply(to: &request)
        request.timeoutInterval = 10
        request.setValue("Bearer \(sessionToken)", forHTTPHeaderField: "Authorization")
        if ShareUploadRequestPolicy.shouldAttachExpectedUserHeader(verifiedKeyOwnerId) {
            request.setValue(verifiedKeyOwnerId, forHTTPHeaderField: "X-Beebeeb-Expected-User")
        }
        guard let (data, response) = try? await URLSession.shared.data(for: request),
              (response as? HTTPURLResponse)?.statusCode == 200,
              let usage = try? JSONDecoder().decode(Usage.self, from: data), usage.plan_limit_bytes > 0 else { return nil }
        return usage.plan_limit_bytes - usage.used_bytes
    }

    private func upload() async {
        guard let handle = masterKeyHandle else { return show(.locked) }
        // What is not saved yet: a retry does not upload anything twice.
        let pending = Array(items.dropFirst(saved))
        if let left = await spaceLeft(), pending.reduce(0, { $0 + $1.size }) > left { return showStorageFull() }
        guard !Task.isCancelled else { return }

        let uploader = ShareUploader(apiUrl: apiUrl, sessionToken: sessionToken, masterKey: handle, expectedUser: verifiedKeyOwnerId)
        let total = Double(items.count)
        do {
            for item in pending {
                let done = Double(saved)
                let progress: @Sendable (Float, String) -> Void = { [weak self] fraction, message in
                    let overall = (done + Double(fraction)) / total
                    let step = message.hasPrefix("Encrypting") ? "Encrypting" : "Uploading, \(Int(overall * 100))%"
                    Task { @MainActor in
                        guard let self, case .saving = self.phase else { return }
                        self.phase = .saving(step: step, fraction: overall)
                    }
                }
                if let url = item.url {
                    _ = try await uploader.uploadFile(at: url, fileName: item.name, parentId: choice.id, onProgress: progress)
                } else {
                    _ = try await uploader.uploadData(item.data ?? Data(), fileName: item.name, parentId: choice.id, onProgress: progress)
                }
                saved += 1
                try Task.checkCancellation()
            }
        } catch {
            if !Task.isCancelled { fail(error) }
            return
        }
        saveRecentFolder()
        cleanUp()
        phase = .saved
        try? await Task.sleep(for: .seconds(1.2))
        context?.completeRequest(returningItems: nil)
    }

    private func showStorageFull() {
        show(ShareProblem(symbol: "exclamationmark.triangle", title: "Your storage is full",
                          text: "\(savedSoFar) Free up space or add storage in Beebeeb Drive, then share this again."))
    }

    private var savedSoFar: String {
        saved == 0 ? "Nothing was saved." : "\(saved) of \(items.count) items were saved."
    }

    private func fail(_ error: Error) {
        let title = items.count == 1 ? "Couldn't save the file" : "Couldn't save the files"
        func problem(_ text: String, retry: Bool = false) {
            show(ShareProblem(symbol: "exclamationmark.triangle", title: title, text: text, retry: retry))
        }
        switch error {
        case ShareUploader.UploadError.uploadFailed(413): showStorageFull()
        case ShareUploader.UploadError.uploadFailed(401): show(.signedOut)
        case ShareUploader.UploadError.uploadFailed(403), ShareUploader.UploadError.uploadFailed(409):
            problem("\(savedSoFar) Your account can't upload now. Open Beebeeb Drive to see why.")
        case ShareUploader.UploadError.uploadFailed(404):
            problem("\(savedSoFar) That folder is gone. Share this again and choose another one.")
        case ShareUploader.UploadError.uploadFailed(426):
            problem("\(savedSoFar) Update Beebeeb Drive, then share this again.")
        case let ShareUploader.UploadError.uploadFailed(status) where (400..<500).contains(status) && status != 408 && status != 429:
            problem("\(savedSoFar) \(items.count == 1 ? "The file" : "A file") may be larger than your plan allows.")
        case ShareUploader.UploadError.fileReadFailed: show(.unreadable)
        case ShareUploader.UploadError.accountMismatch:
            problem((error as? LocalizedError)?.errorDescription ?? "\(savedSoFar) Open Beebeeb Drive and sign in again.")
        case ShareUploader.UploadError.cryptoUnavailable:
            problem("\(savedSoFar) Open Beebeeb Drive once, then share this again.")
        case let mismatch as UploadItemIdEcho.Mismatch:
            // Task SF-0001 (mobile#259 review M4): the server answered with another item; say so.
            problem(mismatch.errorDescription ?? UploadItemIdEcho.message)
        default:
            problem("\(savedSoFar) Check your connection and try again.", retry: true)
        }
    }

    // MARK: - Leaving

    func cancel() {
        stop()
        context?.cancelRequest(withError: NSError(domain: "io.beebeeb.share", code: 0,
                                                  userInfo: [NSLocalizedDescriptionKey: "User cancelled"]))
    }

    func stop() {
        task?.cancel()
        cleanUp()
    }

    /// The staged copies are readable files: they go on every way out.
    private func cleanUp() {
        items.forEach(Self.remove)
    }

    // MARK: - Recents

    /// Reads the recent folder IDS. A legacy payload (builds <= 230) also carries plaintext names: they
    /// are ignored and the store is rewritten id-only right here.
    private func loadRecentFolders() {
        let defaults = UserDefaults(suiteName: Self.appGroup)
        let loaded = ShareRecentFolders.load(from: defaults?.data(forKey: Self.recentFoldersKey))
        storedRecentIds = loaded.ids
        if let scrubbed = loaded.scrubbedPayload {
            defaults?.set(scrubbed, forKey: Self.recentFoldersKey)
        }
    }

    private func saveRecentFolder() {
        let defaults = UserDefaults(suiteName: Self.appGroup)
        defaults?.set(choice.id == nil, forKey: Self.lastWasRootKey)
        guard let folderId = choice.id else { return }
        storedRecentIds = ShareRecentFolders.recording(folderId, in: storedRecentIds, knownFolderIds: knownFolderIds)
        if let encoded = ShareRecentFolders.encode(storedRecentIds) {
            defaults?.set(encoded, forKey: Self.recentFoldersKey)
        }
    }
}
