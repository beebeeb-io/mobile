import FileProvider
import Foundation
import UniformTypeIdentifiers

/// Result of refreshing a File Provider container. Initial empty-cache
/// enumeration uses this to distinguish a genuinely empty folder from a
/// provider that cannot authenticate or reach the server.
enum FileProviderRefreshOutcome: Equatable {
  case success
  case notAuthenticated
  case serverUnreachable
  case insufficientQuota
  case noSuchItem
  case cannotSynchronize

  var fileProviderError: Error {
    switch self {
    case .success:
      return NSFileProviderError(.cannotSynchronize)
    case .notAuthenticated:
      return NSFileProviderError(.notAuthenticated)
    case .serverUnreachable:
      return NSFileProviderError(.serverUnreachable)
    case .insufficientQuota:
      return NSFileProviderError(.insufficientQuota)
    case .noSuchItem:
      return NSFileProviderError(.noSuchItem)
    case .cannotSynchronize:
      return NSFileProviderError(.cannotSynchronize)
    }
  }
}

/// Remembers, in the shared cache, that the extension told Files "Authentication Required".
/// The app reads it at its next unlock: a recent timestamp means Files is waiting for the user,
/// so the app says when Files is ready again. The app clears it; the extension never does, or
/// the recovery itself would erase the reason before the app looked.
enum FileProviderAuthRequirement {
  /// The app (`BeebeebCryptoModule.swift`) reads the same literal; a guard test keeps them equal.
  static let authRequiredAtKey = "files.authRequiredAt"

  static func record(now: Date = Date()) {
    CacheManager.shared.setSyncState(key: authRequiredAtKey, value: String(now.timeIntervalSince1970))
  }
}

/// What the app and the extension tell each other in the App Group's defaults. The app
/// (`native-ios/Live/System/FilesLocation.swift`) uses the same literals.
enum FilesAppNotes {
  /// When the app last saw a change on the server: every listing asked for before that is stale.
  static let changedAtKey = "io.beebeeb.fileProvider.changedAt"
  /// One key per item made in Files that has not reached the server, with its size, or -1 for a
  /// folder: what is in it is offered later, so its size is not known yet. The system's
  /// pending set leaves such an item out, and removing the location would drop its only copy.
  static let unsentPrefix = "io.beebeeb.fileProvider.unsent."
  private static var group: UserDefaults? { UserDefaults(suiteName: BeebeebConstants.appGroup) }

  static func changedAt() -> TimeInterval { group?.double(forKey: changedAtKey) ?? 0 }

  /// The template's id stays the same when the system tries again.
  static func noteUnsent(_ id: String, bytes: Int64) { group?.set(NSNumber(value: bytes), forKey: unsentPrefix + id) }
  static func forgetUnsent(_ id: String) { group?.removeObject(forKey: unsentPrefix + id) }
}

/// Synchronizes the local SQLite cache with the server.
///
/// Calls that already have cached rows can treat failures as best-effort.
/// Initial empty-cache enumeration must inspect the returned outcome so Files
/// does not cache an empty provider when auth or network refresh failed.
enum SyncEngine {
  private static let refreshGenerationLock = NSLock()
  private static var refreshGenerations: [String: UInt64] = [:]
  private static var publishedRefreshGenerations: [String: UInt64] = [:]
  private static let supersededRefreshPassLimit = 3

  private enum RefreshPassResult {
    case finished(FileProviderRefreshOutcome)
    case superseded(UInt64)
  }

  private static func beginRefresh(containerId: String) -> UInt64 {
    refreshGenerationLock.lock()
    defer { refreshGenerationLock.unlock() }
    let generation = (refreshGenerations[containerId] ?? 0) &+ 1
    refreshGenerations[containerId] = generation
    return generation
  }

  /// Commits while holding the generation lock. A newer refresh therefore either starts before
  /// this check (and makes this response stale), or starts after this commit and supersedes it.
  private static func commitLatestRefresh(
    containerId: String,
    generation: UInt64,
    _ commit: () -> Bool
  ) -> Bool? {
    refreshGenerationLock.lock()
    defer { refreshGenerationLock.unlock() }
    let isLatest = refreshGenerations[containerId] == generation
    let hasPublishedListing = CacheManager.shared.syncState(key: "container.\(containerId).anchor") != nil
    // A first successful response is a provisional fallback even when a newer request has
    // started. If that newer request fails, Files still receives a real first listing; if it
    // succeeds, its later generation replaces this one. Once any listing has been published,
    // only the newest response may commit.
    guard isLatest || !hasPublishedListing else { return nil }
    let committed = commit()
    if committed {
      publishedRefreshGenerations[containerId] = max(
        publishedRefreshGenerations[containerId] ?? 0,
        generation
      )
    }
    return committed
  }

  private static func newerRefreshPublished(containerId: String, than generation: UInt64) -> Bool {
    refreshGenerationLock.lock()
    defer { refreshGenerationLock.unlock() }
    return (publishedRefreshGenerations[containerId] ?? 0) > generation
  }

  /// Refresh the children of `containerId` from the API and signal the system
  /// when changes land.
  @discardableResult
  static func refreshContainer(
    containerId: String,
    signalSystem: Bool = true,
    retryWhenSuperseded: Bool = false
  ) async -> FileProviderRefreshOutcome {
    let passLimit = retryWhenSuperseded ? supersededRefreshPassLimit : 1
    for pass in 1...passLimit {
      switch await refreshContainerPass(containerId: containerId, signalSystem: signalSystem) {
      case .finished(let outcome):
        return outcome
      case .superseded(let generation):
        guard retryWhenSuperseded else { return .success }
        // A change observer can safely compare its anchor with a snapshot committed by the newer
        // pass. If nothing newer published, retry only within the fixed budget and then let iOS
        // ask again later instead of holding the observer open indefinitely.
        if newerRefreshPublished(containerId: containerId, than: generation) {
          return .success
        }
        if pass == passLimit {
          NSLog("[Beebeeb] refreshContainer(\(containerId)) stopped after \(passLimit) superseded passes")
          return .serverUnreachable
        }
      }
    }
    return .serverUnreachable
  }

  private static func refreshContainerPass(
    containerId: String,
    signalSystem: Bool
  ) async -> RefreshPassResult {
    let refreshGeneration = beginRefresh(containerId: containerId)
    // A normal folder, Trash's flat top level, or a trashed folder: where to ask, where to cache.
    let listing = FilesTrash.listing(forContainer: containerId)
    let parentId = listing.serverParent

    // Read this before the network fetch, which can take an arbitrary amount of time. If a
    // sign-out purge starts while the call is in flight, the main app process bumps this same
    // cache database's `PRAGMA user_version`. The write below rechecks it under a cross-process
    // lock immediately before committing, so an outgoing account cannot reinsert decrypted names.
    let epochAtStart = CacheManager.shared.currentPurgeEpoch()
    // A listing is as old as the moment it was asked for: a change made while it was on its way
    // may not be in it.
    let askedAt = Date().timeIntervalSince1970
    // Its rows are stamped with this, so that what was written since can be told apart.
    let listedAt = Int64(askedAt * 1000)

    var entries: [ApiClient.FileEntryDto]
    do {
      entries = try await ApiClient.shared.listFiles(
        parentId: parentId,
        trashed: listing.trashed,
        maxEntries: listing.isTrashRoot ? FilesTrash.rootListingLimit : nil
      )
    } catch {
      NSLog("[Beebeeb] refreshContainer(\(containerId)) failed: \(error)")
      return .finished(mapRefreshError(error))
    }

    // Prefer extension-local decryption so iOS Files can open any folder even
    // when the main app has not pre-warmed that directory's shared cache. This
    // uses the extension Secure Enclave key only, so it does not trigger Face ID
    // from the extension process.
    let masterKeyHandle: MasterKeyHandle?
    do {
      masterKeyHandle = try CryptoBridge.loadMasterKeyHandle()
    } catch {
      // Task 1722 (G3): `error` is a sanitised reason (a step and a status).
      masterKeyHandle = nil
      NSLog("[Beebeeb] refreshContainer(\(containerId)) key unavailable: \(error)")
    }
    if listing.isTrashRoot {
      entries = topLevelTrashed(entries)
    }
    // One stable parent per trashed id: a row already cached under another parent (a trashed
    // folder, learned from a folder listing) is never written under this one, so it cannot move
    // between Trash and a folder from one refresh to the next.
    if listing.namespaced {
      entries = entries.filter { dto in
        guard let existing = CacheManager.shared.item(id: FilesTrash.cacheId(forServerId: dto.id)) else { return true }
        return existing.parentId == listing.cacheParent
      }
    }
    // Trashed items are cached under their own ids, so they never overwrite or prune a live row.
    func rowId(_ dto: ApiClient.FileEntryDto) -> String {
      listing.namespaced ? FilesTrash.cacheId(forServerId: dto.id) : dto.id
    }
    let cached = CacheManager.shared.children(parent: listing.cacheParent)
    let cachedById = Dictionary(uniqueKeysWithValues: cached.map { ($0.id, $0) })

    // Task 1722 (d): without the key, a listing with names only the key can
    // read is refused rather than written with placeholder names. Files then
    // shows "Authentication Required" with "Open Beebeeb" and retries once
    // the app resolves the error; nothing is cached for this folder until
    // then. Names the app already decrypted, and legacy plaintext names,
    // still refresh without the key.
    if masterKeyHandle == nil,
       entries.contains(where: { needsKeyForName($0, prior: cachedById[rowId($0)]) }) {
      NSLog("[Beebeeb] refreshContainer(\(containerId)) refused: names need the vault key")
      return .finished(.notAuthenticated)
    }

    var rowsToUpsert: [CachedItem] = []

    // The internal backup manifest is never listed: the shared hide rule for it applies to
    // `entries` here (and wherever else rows are built from a server listing).
    for dto in entries {
      let prior = cachedById[rowId(dto)]
      let effectiveParentId = listing.namespaced ? listing.cacheParent : (dto.parent_id ?? parentId)
      let decrypted = decryptName(
        dto: dto,
        masterKeyHandle: masterKeyHandle,
        fallback: prior?.nameDecrypted
      )

      let item = CachedItem(
        id: rowId(dto),
        parentId: effectiveParentId,
        nameEncrypted: dto.name_encrypted,
        nameDecrypted: decrypted.name,
        mimeType: dto.mime_type ?? decrypted.mimeType,
        sizeBytes: dto.size_bytes,
        isFolder: dto.is_folder,
        isPinned: prior?.isPinned ?? false,
        hasThumbnail: false,
        thumbnailData: prior?.thumbnailData,
        thumbnailNonce: prior?.thumbnailNonce,
        createdAt: dto.created_at,
        updatedAt: dto.updated_at,
        syncAnchor: listedAt,
        isMaterialized: prior?.isMaterialized ?? false,
        displayName: prior?.displayName,
        displayNameSourceName: prior?.displayNameSourceName,
        displayNameSourceParent: prior?.displayNameSourceParent
      )
      rowsToUpsert.append(item)
    }
    rowsToUpsert = FileProviderDisplayNames.assign(rowsToUpsert)

    let latestCommit = commitLatestRefresh(
      containerId: containerId,
      generation: refreshGeneration
    ) {
      let replaced = CacheManager.shared.replaceChildren(
        parent: listing.cacheParent,
        with: rowsToUpsert,
        expectedEpoch: epochAtStart,
        listedAt: listedAt,
        pruningNamespacePrefix: listing.isTrashRoot ? FilesTrash.itemPrefix : nil
      )
      if replaced {
        CacheManager.shared.setSyncState(
          key: "container.\(containerId).anchor",
          value: String(askedAt)
        )
      }
      return replaced
    }
    guard let committed = latestCommit else {
      NSLog("[Beebeeb] refreshContainer(\(containerId)) discarded — a newer refresh started")
      return .superseded(refreshGeneration)
    }
    guard committed else {
      // A sign-out purge ran while this fetch was in flight. Discard the response instead of
      // writing names for the outgoing account; a fresh sign-in re-fetches the container.
      NSLog("[Beebeeb] refreshContainer(\(containerId)) discarded — purge epoch changed during fetch")
      return .finished(.serverUnreachable)
    }
    // enumerateChanges has an observer waiting for this snapshot. Re-signaling the same
    // enumerator here would recursively start another server refresh.
    guard signalSystem else { return .finished(.success) }
    // Tell the system both the opened container and the working set changed.
    // Signaling only .workingSet leaves newly opened subfolders stuck on the
    // empty cached listing even after the API refresh has inserted children.
    let itemIdentifier: NSFileProviderItemIdentifier = (containerId == BeebeebConstants.rootContainerIdentifier)
      ? .rootContainer
      : NSFileProviderItemIdentifier(containerId)
    guard let manager = NSFileProviderManager(for: BeebeebConstants.fileProviderDomain) else {
      NSLog("[Beebeeb] signalEnumerator(\(containerId)) failed: File Provider manager unavailable")
      return .finished(.success)
    }
    manager.signalEnumerator(for: itemIdentifier) { error in
      if let error { NSLog("[Beebeeb] signalEnumerator(\(containerId)) failed: \(error)") }
    }
    // Trash is not part of the working set: nothing in it is ever signalled there.
    if !listing.namespaced {
      manager.signalEnumerator(for: .workingSet) { error in
        if let error { NSLog("[Beebeeb] signalEnumerator workingSet failed: \(error)") }
      }
    }
    return .finished(.success)
  }

  /// What the app's Trash shows: the server's flat trashed listing holds every trashed row, the
  /// contents of a trashed folder included. When rows carry `parent_id`, Files shows the ones
  /// trashed on their own (no parent, or a parent that is not itself trashed), newest first (the
  /// app's order); a trashed folder lists its own contents when it is opened. A listing with no
  /// `parent_id` at all cannot be told apart, so it is shown flat as it is.
  static func topLevelTrashed(_ entries: [ApiClient.FileEntryDto]) -> [ApiClient.FileEntryDto] {
    let ordered = entries.sorted { ($0.updated_at ?? "") > ($1.updated_at ?? "") }
    guard entries.contains(where: { $0.parent_id != nil }) else { return ordered }
    let ids = Set(entries.map(\.id))
    return ordered.filter { entry in entry.parent_id.map { !ids.contains($0) } ?? true }
  }

  // MARK: - Materialized folders (task 1722 round 4, review round 2 minor 6)

  /// A materialized folder whose cached listing is older than this is refreshed when the working
  /// set is enumerated. Five minutes: often enough that a web-side change shows up on the next
  /// app foreground, rarely enough that a working set signal cannot loop the server. A change the
  /// app itself saw (`FilesAppNotes.changedAtKey`) does not wait for it.
  static let materializedRefreshInterval: TimeInterval = 300
  /// At most this many folders per pass (the most stale first), one at a time.
  static let materializedRefreshLimit = 8

  private static let materializedRefreshLock = NSLock()
  private static var materializedRefreshRunning = false
  /// A trigger that arrived while a pass was running: one more pass runs after it, so no
  /// working set signal is lost.
  private static var materializedRefreshRequested = false
  /// Per extension process: when each folder was last tried, so a folder that keeps failing
  /// (no key yet, offline) is not retried on every working set signal.
  private static var materializedRefreshAttempts: [String: TimeInterval] = [:]

  /// Refreshes materialized folders whose listing is stale, oldest first. Each refresh that
  /// lands writes the cache and signals the working set, so Files gets the change (the system
  /// never lists a materialized folder again). One pass at a time; returns the folders it
  /// refreshed.
  @discardableResult
  static func refreshMaterializedContainers(now: Date = Date()) async -> [String] {
    guard var attempts = beginMaterializedRefreshPass() else { return [] }
    var refreshed: [String] = []
    var roundStart = now
    while true {
      refreshed += await refreshDueMaterializedContainers(now: roundStart, attempts: attempts)
      guard let next = endMaterializedRefreshPassOrContinue() else { break }
      attempts = next
      roundStart = Date()
    }
    return refreshed
  }

  private static func refreshDueMaterializedContainers(now: Date, attempts: [String: TimeInterval]) async -> [String] {
    let nowSeconds = now.timeIntervalSince1970
    func lastSeen(_ id: String) -> TimeInterval {
      let listed = CacheManager.shared.syncState(key: "container.\(id).anchor").flatMap(Double.init) ?? 0
      return max(listed, attempts[id] ?? 0)
    }
    var refreshCandidates = Set(CacheManager.shared.materializedContainerIds())
    // Trash changes in the app without Files opening it again. Refresh its flat listing on the
    // same bounded cadence as materialized folders, while keeping it out of the working set.
    refreshCandidates.insert(BeebeebConstants.trashContainerIdentifier)
    // The top level is an opened folder like any other once it has been listed.
    if CacheManager.shared.syncState(key: "container.\(BeebeebConstants.rootContainerIdentifier).anchor") != nil {
      refreshCandidates.insert(BeebeebConstants.rootContainerIdentifier)
    }
    // A change the app saw does not wait for the interval. A time ahead of the clock counts for
    // nothing: it would make every folder stale for ever.
    var changedAt = FilesAppNotes.changedAt()
    if changedAt > nowSeconds { changedAt = 0 }
    let due = refreshCandidates
      .filter { $0 == BeebeebConstants.trashContainerIdentifier || !FilesTrash.isTrashNamespace($0) }
      .map { (id: $0, seen: lastSeen($0)) }
      .filter { nowSeconds - $0.seen >= materializedRefreshInterval || $0.seen < changedAt }
      .sorted { $0.seen < $1.seen }
      .prefix(materializedRefreshLimit)

    var refreshed: [String] = []
    for folder in due {
      if Task.isCancelled { break }
      recordMaterializedRefreshAttempt(folder.id, at: nowSeconds)
      let outcome = await refreshContainer(containerId: folder.id)
      NSLog("[Beebeeb] Files materialized folder refresh \(folder.id): \(outcome)")
      refreshed.append(folder.id)
    }
    return refreshed
  }

  /// nil when a pass is already running (it then runs once more when done); otherwise the
  /// attempt times, and the pass is marked running.
  private static func beginMaterializedRefreshPass() -> [String: TimeInterval]? {
    materializedRefreshLock.lock()
    defer { materializedRefreshLock.unlock() }
    guard !materializedRefreshRunning else {
      materializedRefreshRequested = true
      return nil
    }
    materializedRefreshRunning = true
    return materializedRefreshAttempts
  }

  /// Ends the pass, or, when a trigger arrived meanwhile, keeps it running for one more round
  /// and returns the attempt times for it.
  private static func endMaterializedRefreshPassOrContinue() -> [String: TimeInterval]? {
    materializedRefreshLock.lock()
    defer { materializedRefreshLock.unlock() }
    if materializedRefreshRequested {
      materializedRefreshRequested = false
      return materializedRefreshAttempts
    }
    materializedRefreshRunning = false
    return nil
  }

  private static func recordMaterializedRefreshAttempt(_ id: String, at seconds: TimeInterval) {
    materializedRefreshLock.lock()
    materializedRefreshAttempts[id] = seconds
    materializedRefreshLock.unlock()
  }

  private static func mapRefreshError(_ error: Error) -> FileProviderRefreshOutcome {
    if let apiError = error as? ApiError {
      switch apiError {
      case .notAuthenticated, .accountMismatch:
        return .notAuthenticated
      case .invalidResponse:
        return .serverUnreachable
      case .quotaExceeded:
        return .insufficientQuota
      case .uploadSessionUnavailable, .retryableConflict:
        return .serverUnreachable
      case .parentUnavailable, .itemUnavailable:
        return .noSuchItem
      case .statusCode(let status):
        if status == 404 { return .noSuchItem }
        if status == 408 || status == 425 || status == 429 || (500...599).contains(status) {
          return .serverUnreachable
        }
        return .cannotSynchronize
      }
    }
    let nsError = error as NSError
    if nsError.domain == NSURLErrorDomain {
      return .serverUnreachable
    }
    if nsError.domain == NSFileProviderErrorDomain, nsError.code == NSFileProviderError.notAuthenticated.rawValue {
      return .notAuthenticated
    }
    return .serverUnreachable
  }

  /// True when this entry's name is an encrypted envelope and no decrypted
  /// name for it is cached yet, so only the vault key can produce a name.
  private static func needsKeyForName(_ dto: ApiClient.FileEntryDto, prior: CachedItem?) -> Bool {
    guard let raw = dto.name_encrypted, raw.hasPrefix("{") else { return false }
    return (prior?.nameDecrypted ?? "").isEmpty
  }

  static func decryptName(
    dto: ApiClient.FileEntryDto,
    masterKeyHandle: MasterKeyHandle?,
    fallback: String?
  ) -> (name: String?, mimeType: String?) {
    guard let raw = dto.name_encrypted, !raw.isEmpty else {
      return (fallback, nil)
    }
    if !raw.hasPrefix("{") {
      return (raw, nil)
    }
    guard let masterKeyHandle else {
      return (fallback, nil)
    }
    do {
      let decrypted = try CryptoBridge.decryptNameWithMime(
        masterKeyHandle: masterKeyHandle,
        fileId: dto.id,
        nameEncrypted: raw
      )
      return (decrypted.name, decrypted.mimeType)
    } catch {
      NSLog("[Beebeeb] decrypt filename failed for item \(dto.id): \(error)")
      return (fallback, nil)
    }
  }
}

/// Task 1722 round 4 (review round 2, minor 6): keeps the cache's list of materialized folders
/// (`CacheManager.materializedContainerIds`) equal to the system's own materialized set, as
/// Apple asks of a replicated extension: on materializedItemsDidChange, "call
/// -enumeratorForMaterializedItems ... Use the identifiers of items or changes you receive to
/// note the materialization status in your database" (NSFileProviderReplicatedExtension.h).
/// Also run once per extension process, so a phone upgraded from a build without it (TestFlight
/// 236 left folders materialized that no list here knows about) learns them on the first launch.
/// Work is scheduled, not done in the callback ("set a flag and perform any resulting work as a
/// timed task").
final class MaterializedSetTracker {
  static let shared = MaterializedSetTracker()

  private let lock = NSLock()
  private var scheduled = false

  func scheduleSync(after delay: TimeInterval = 1) {
    lock.lock()
    if scheduled {
      lock.unlock()
      return
    }
    scheduled = true
    lock.unlock()
    Task.detached(priority: .utility) {
      if delay > 0 { try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000)) }
      self.clearScheduled()
      await self.syncNow()
    }
  }

  private func clearScheduled() {
    lock.lock()
    scheduled = false
    lock.unlock()
  }

  /// Reads the system's materialized set and stores its folders. Signals the working set when
  /// the stored set changed (a newly materialized folder's children join it). Returns whether
  /// it changed; a failed enumeration, or a purge that ran meanwhile, changes nothing.
  @discardableResult
  func syncNow() async -> Bool {
    guard let manager = NSFileProviderManager(for: BeebeebConstants.fileProviderDomain) else { return false }
    let epoch = CacheManager.shared.currentPurgeEpoch()
    let enumerator = manager.enumeratorForMaterializedItems()
    let items = await MaterializedItemsCollector.collect(from: enumerator)
    enumerator.invalidate()
    guard let items else {
      NSLog("[Beebeeb] Files materialized set: enumeration failed, kept the stored set")
      return false
    }
    var folders = Set<String>()
    for item in items {
      let identifier = item.itemIdentifier
      if identifier == .rootContainer || identifier == .workingSet || identifier == .trashContainer { continue }
      // Our own read-only Trash is not part of the working set.
      if FilesTrash.isTrashNamespace(identifier.rawValue) { continue }
      let isFolder = (item.contentType?.conforms(to: .folder) ?? false)
        || (CacheManager.shared.item(id: identifier.rawValue)?.isFolder ?? false)
      if isFolder { folders.insert(identifier.rawValue) }
    }
    guard let changed = CacheManager.shared.replaceMaterializedContainers(folders, expectedEpoch: epoch) else { return false }
    NSLog("[Beebeeb] Files materialized set: %ld folder(s), changed=%d", folders.count, changed ? 1 : 0)
    if changed {
      manager.signalEnumerator(for: .workingSet) { error in
        if let error { NSLog("[Beebeeb] signalEnumerator workingSet failed: \(error)") }
      }
    }
    return changed
  }
}

/// Collects every item of an enumerator, page by page. nil when the enumeration fails or the
/// whole collection takes longer than `timeout`.
final class MaterializedItemsCollector: NSObject, NSFileProviderEnumerationObserver {
  private let lock = NSLock()
  private var items: [NSFileProviderItem] = []
  private var continuation: CheckedContinuation<NSFileProviderPage?, Error>?
  private var timedOut = false

  static func collect(from enumerator: NSFileProviderEnumerator, timeout: TimeInterval = 30) async -> [NSFileProviderItem]? {
    let collector = MaterializedItemsCollector()
    // One deadline for the whole collection: it fails the page in flight, if any, and every
    // page after it. A late timer after a finished collection finds nothing to resume.
    let deadline = Task.detached {
      try? await Task.sleep(nanoseconds: UInt64(timeout * 1_000_000_000))
      collector.expire()
    }
    defer { deadline.cancel() }
    // Apple: "pass the result of [NSData new] as the starting page".
    var page = NSFileProviderPage(Data())
    for _ in 0..<1_000 {
      do {
        let next: NSFileProviderPage? = try await withCheckedThrowingContinuation { continuation in
          guard collector.begin(continuation) else { return }
          enumerator.enumerateItems(for: collector, startingAt: page)
        }
        guard let next else { return collector.collected }
        page = next
      } catch {
        return nil
      }
    }
    return collector.collected
  }

  private var collected: [NSFileProviderItem] {
    lock.lock()
    defer { lock.unlock() }
    return items
  }

  /// false (and the continuation already failed) once the deadline has passed.
  private func begin(_ continuation: CheckedContinuation<NSFileProviderPage?, Error>) -> Bool {
    lock.lock()
    if timedOut {
      lock.unlock()
      continuation.resume(throwing: CocoaError(.userCancelled))
      return false
    }
    self.continuation = continuation
    lock.unlock()
    return true
  }

  private func expire() {
    lock.lock()
    timedOut = true
    lock.unlock()
    finish(.failure(CocoaError(.userCancelled)))
  }

  /// Resumes the current page's continuation once; a late callback or the timeout after that is ignored.
  private func finish(_ result: Result<NSFileProviderPage?, Error>) {
    lock.lock()
    let pending = continuation
    continuation = nil
    lock.unlock()
    pending?.resume(with: result)
  }

  func didEnumerate(_ updatedItems: [NSFileProviderItem]) {
    lock.lock()
    items += updatedItems
    lock.unlock()
  }

  func finishEnumerating(upTo nextPage: NSFileProviderPage?) {
    finish(.success(nextPage))
  }

  func finishEnumeratingWithError(_ error: Error) {
    finish(.failure(error))
  }
}
