import FileProvider
import Foundation
import UniformTypeIdentifiers

/// `NSFileProviderReplicatedExtension` (iOS 16+) that backs the Beebeeb entry
/// in the iOS Files app.
///
/// Architecture:
/// - Metadata lives in a shared SQLite cache (`CacheManager`) inside the App
///   Group container. Lookups and listings hit it directly for instant UI.
/// - File contents are materialized on demand: `fetchContents` downloads the
///   ciphertext from the API and decrypts via the Rust `BeebeebCore` handles.
/// - Uploads stream through the v2 chunked-upload endpoints: encrypt one
///   chunk at a time, PUT it, finalize, then update the cache. Per-chunk
///   I/O keeps memory under the extension's 50 MB jetsam budget.
/// - Deletes hit the trash endpoint; modify supports rename + reparent.
///
/// All crypto is byte-oriented at the Swift boundary but flows through opaque
/// `MasterKeyHandle` / `FileKeyHandle` objects in Rust, so raw key material
/// never sits in the Swift heap.
final class FileProviderExtension: NSObject, NSFileProviderReplicatedExtension {
  /// Cached master key handle — loaded once per extension lifecycle to avoid
  /// repeated Secure Enclave access (which can trigger Face ID).
  private var cachedMasterKey: MasterKeyHandle?
  /// Task 1594 round 2 (F3): the owner record value that was current when
  /// `cachedMasterKey` was loaded — checked on every access so a handle
  /// cached under one account is dropped the moment the shared owner record
  /// changes (a sign-out, a leftover-key purge, or a different account
  /// signing in), rather than surviving for this extension process's entire
  /// lifetime, which is not bounded to one sign-in.
  private var cachedForOwner: String?
  /// Task 1594 round 3 (Codex T4): the signed-in user value that was current
  /// at the same moment. `mirrorSessionToAppGroup` (main app) clears+rewrites
  /// this the INSTANT the session token changes — ahead of the owner record,
  /// which only updates once the main app's ownership precheck/verify
  /// round-trip finishes. Comparing the owner alone left a window where a
  /// session already changed (A → B) but the (still-A) owner record hadn't
  /// been purged yet: this fast path matched on owner and returned A's
  /// cached handle for a request Files.app was now making on B's behalf.
  /// Keying the cache on BOTH values closes that window — either changing
  /// invalidates it and forces a fresh `ownershipVerified()` round-trip.
  private var cachedForSignedInUser: String?

  required init(domain: NSFileProviderDomain) {
    // Task 1962 round 4 (Bug 6c) — this extension process has its OWN
    // `URLCache.shared` and container, which a sign-out in the app cannot
    // reach. Before the first request: a zero-capacity shared cache rooted at
    // an explicit extension directory, then an off-main clear of whatever an
    // older build left in this process's default cache directory.
    URLCache.shared = LegacyURLCacheCleanup.zeroCapacityURLCache(directoryName: "bb-no-http-cache-file-provider")
    LegacyURLCacheCleanup.clearLegacyDefaultStoreOffMainThread()
    super.init()
    _ = domain
    _ = CacheManager.shared
    _ = Self.leftoverContentSweep
    _ = Self.materializedSetBootstrap
  }


  /// Task 1722 round 4 (review round 2, minor 6): once per extension process, read the system's
  /// materialized set. A phone upgraded from a build that did not track it (TestFlight 236) has
  /// folders Files already listed that the working set must now cover, and the system calls
  /// `materializedItemsDidChange` only when that set changes.
  private static let materializedSetBootstrap: Bool = {
    MaterializedSetTracker.shared.scheduleSync(after: 2)
    return true
  }()

  /// Task 1722 round 4: Apple's contract for a replicated extension ("The file provider extension
  /// should therefore keep a list of the identifiers of the materialized directories"). The work
  /// is scheduled, the callback returns at once.
  func materializedItemsDidChange(completionHandler: @escaping () -> Void) {
    MaterializedSetTracker.shared.scheduleSync()
    completionHandler()
  }

  /// Task 1722 review I1: deletes plaintext a previous extension process left
  /// in the App Group `temp/` directory, once per process, at its first
  /// instance.
  ///
  /// `fetchContents` streams plaintext into `temp/`, and the system "clones
  /// and unlinks the received fileContents". A file is left behind only when
  /// a process dies first: jetsam or a crash part-way through a decrypt (a
  /// partial file), or before the system unlinked a finished one. Apple: such
  /// a file "may unexpectedly still be on disk the next time an instance of
  /// the extension is created. The extension is then responsible for deleting
  /// that file" (NSFileProviderReplicatedExtension.h, fetchContents). The
  /// sign-out purge deletes `temp/` as well; this closes the window until
  /// then. Only the first instance of a process sweeps: before it existed,
  /// nothing in this process could be writing there, while a later instance
  /// could otherwise delete another instance's in-flight output. `pinned/` is
  /// kept on purpose.
  private static let leftoverContentSweep: Int = {
    let directory = AppGroupContainer.temporaryContentDirectory
    let names = (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []
    var removed = 0
    for name in names {
      do {
        try FileManager.default.removeItem(at: directory.appendingPathComponent(name))
        removed += 1
      } catch {
        // Left for the next process start and the sign-out purge.
      }
    }
    if removed > 0 {
      NSLog("[Beebeeb] Files removed %ld leftover content file(s) from an earlier process", removed)
    }
    return removed
  }()

  /// Task 1594 round 4 (Codex P1, FileProviderExtension.swift:73): `masterKey()`
  /// carries the owner ALONGSIDE the handle, so every caller that goes on to
  /// make a mutating API request has it in hand to attach as
  /// `X-Beebeeb-Expected-User` — the point of caching a handle at all is to
  /// avoid re-deriving ownership per call, so the owner it was validated
  /// against must travel with it, not be re-read (and potentially
  /// out-of-date by then) at the call site.
  struct OwnedMasterKey {
    let handle: MasterKeyHandle
    let owner: String
  }

  /// Returns the cached master key + its proven owner, loading (and
  /// re-verifying ownership) only when nothing is cached yet or the owner
  /// record OR the signed-in user has changed since the cached handle was
  /// loaded.
  private func masterKey() throws -> OwnedMasterKey {
    let owner = CryptoBridge.currentKeyOwner()
    let signedInUser = CryptoBridge.currentSignedInUser()
    if let key = cachedMasterKey, let cachedOwner = cachedForOwner, CachedHandleIdentity.isStillValid(
      cachedOwner: cachedForOwner,
      cachedSignedInUser: cachedForSignedInUser,
      currentOwner: owner,
      currentSignedInUser: signedInUser
    ) {
      return OwnedMasterKey(handle: key, owner: cachedOwner)
    }
    cachedMasterKey = nil
    cachedForOwner = nil
    cachedForSignedInUser = nil
    // Re-verifies ownership internally (throws `.ownerUnverified` on
    // mismatch/missing) — never trust `owner`/`signedInUser` alone, either
    // could itself be nil.
    let key = try CryptoBridge.loadMasterKeyHandle()
    guard let owner, !owner.isEmpty else {
      // Unreachable in practice — `loadMasterKeyHandle()` only succeeds when
      // `ownershipVerified()` already required a non-nil, matching owner —
      // but a value this fix attaches to every server mutation is never
      // trusted on an internal invariant alone.
      throw CryptoBridge.CryptoBridgeError.ownerUnverified
    }
    cachedMasterKey = key
    cachedForOwner = owner
    cachedForSignedInUser = signedInUser
    return OwnedMasterKey(handle: key, owner: owner)
  }

  func invalidate() {
    cachedMasterKey = nil
    cachedForOwner = nil
    cachedForSignedInUser = nil
  }

  /// Task 1594 round 4: on a 409 `account_mismatch` (the server refusing this
  /// exact request because its `X-Beebeeb-Expected-User` didn't match the
  /// session), drop the cached handle immediately rather than waiting for the
  /// next owner/signed-in-user comparison in `masterKey()` — the mismatch was
  /// just independently confirmed server-side, so the next call re-verifies
  /// from scratch instead of risking one more request on what is now known to
  /// be a stale handle.
  private func invalidateCacheOnAccountMismatch(_ error: Error) {
    if case ApiError.accountMismatch = error {
      invalidate()
    }
  }

  // MARK: - Item lookup

  func item(
    for identifier: NSFileProviderItemIdentifier,
    request: NSFileProviderRequest,
    completionHandler: @escaping (NSFileProviderItem?, Error?) -> Void
  ) -> Progress {
    let progress = Progress(totalUnitCount: 1)

    if identifier == .rootContainer {
      completionHandler(FileProviderItem(cached: .rootContainer()), nil)
      progress.completedUnitCount = 1
      return progress
    }

    if identifier == .trashContainer {
      // Task 1722 (e): Beebeeb has no Files trash (a delete goes to the
      // server's trash). This used to answer with the ROOT item, so
      // fileproviderd's trash create-item failed with
      // itemMismatch(expected: nil, received: .root) and retried with
      // backoff (7 times in ~3.5 min on the simulator). Unsupported is the
      // documented answer for a provider without trash.
      completionHandler(nil, Self.trashUnsupported)
      progress.completedUnitCount = 1
      return progress
    }

    if identifier.rawValue == FilesTrash.containerId {
      // The read-only Trash folder at the top of the location (not a server row).
      completionHandler(FileProviderItem(cached: .trashContainer()), nil)
      progress.completedUnitCount = 1
      return progress
    }

    if identifier == .workingSet {
      // The working set is not a real container; keep answering with the
      // root so a lookup of it does not error out.
      completionHandler(FileProviderItem(cached: .rootContainer()), nil)
      progress.completedUnitCount = 1
      return progress
    }

    if let cached = CacheManager.shared.item(id: identifier.rawValue) {
      completionHandler(FileProviderItem(cached: cached), nil)
    } else {
      completionHandler(nil, NSFileProviderError(.noSuchItem))
    }
    progress.completedUnitCount = 1
    return progress
  }

  // MARK: - Materialization (download + decrypt)

  func fetchContents(
    for itemIdentifier: NSFileProviderItemIdentifier,
    version requestedVersion: NSFileProviderItemVersion?,
    request: NSFileProviderRequest,
    completionHandler: @escaping (URL?, NSFileProviderItem?, Error?) -> Void
  ) -> Progress {
    let progress = Progress(totalUnitCount: 100)

    guard let cached = CacheManager.shared.item(id: itemIdentifier.rawValue), !cached.isFolder else {
      completionHandler(nil, nil, NSFileProviderError(.noSuchItem))
      return progress
    }

    // Task 1593 round 11 (Codex thread PRRT_kwDOSLX6T86miVoN, P1) — captured
    // synchronously, before `Task.detached` spawns, same capture-at-entry
    // discipline round 10 applied to createItem/modifyItem/deleteItem.
    // Removing the File Provider domain during a forced sign-out does NOT
    // cancel this already-running detached task — `progress
    // .cancellationHandler` only fires if the SYSTEM explicitly cancels this
    // `Progress`, which a sign-out purge never does — so an in-flight
    // download+decrypt could otherwise still land its plaintext writes into
    // `temp`/`pinned` well after `PlaintextStorageProtection.purgeAll()` has
    // already deleted those very directories for this sign-out.
    let epochAtStart = CacheManager.shared.currentPurgeEpoch()

    let task = Task.detached {
      // Task 1722 (G4/G5): the plaintext is streamed into this file chunk by
      // chunk; every abort path below deletes whatever part of it exists,
      // including a chunk that fails to decode part-way (review I1).
      var destination: URL?
      do {
        let masterKey = try self.masterKey().handle
        progress.completedUnitCount = 20

        // A trashed item is cached as `trash:<server id>`; the server and the key derivation know
        // it by the server id.
        let serverId = FilesTrash.serverId(cached.id)
        let encrypted = try await ApiClient.shared.downloadEncrypted(
          fileId: serverId, maxChunkSize: cached.sizeBytes > Self.downloadChunkSizeCapBytes ? Self.downloadChunkSizeCapBytes : .max)
        // Ciphertext only, but it is ours to delete once decrypted.
        defer { try? FileManager.default.removeItem(at: encrypted.url) }
        progress.completedUnitCount = 70

        // Task 1593 round 11 — re-check right after the (slow, unbounded)
        // network span and BEFORE the first plaintext byte is written. A
        // purge landing anywhere during that span must not let a decrypted
        // temp copy reach disk at all.
        guard CacheManager.shared.purgeEpochUnchanged(since: epochAtStart) else {
          NSLog("[Beebeeb] fetchContents(\(cached.id)) aborted: purge epoch changed before write")
          completionHandler(nil, nil, NSFileProviderError(.noSuchItem))
          return
        }

        // Task 1722 review I1: plaintext goes only into the registered App
        // Group temp directory: excluded from backup and protected
        // (`AppGroupContainer.temporaryContentDirectory` protects it before
        // returning, and files created in it inherit both), deleted by every
        // sign-out purge and its resweep, and swept at the next process start
        // if this process dies part-way (`leftoverContentSweep`). Not the
        // File Provider manager's own temporary directory: on a simulator that
        // was <device>/data/tmp, outside every app container, which the purge
        // cannot reach. Apple asks for "a regular file on the same volume as
        // the user-visible URL"; the App Group container is on the same APFS
        // data volume on iOS, and the framework hands fileproviderd a
        // read-write sandbox extension for the URL we return, so it can still
        // clone and unlink the file.
        let output = AppGroupContainer.temporaryContentDirectory
          .appendingPathComponent("\(serverId)-\(UUID().uuidString)")
        destination = output
        // Task 1722 (G5): decrypt and write one chunk at a time. The purge
        // epoch (and cancellation) is re-checked before every chunk, so a
        // purge that lands mid-stream stops the write within one chunk.
        try CryptoBridge.decryptDownloadedFile(
          masterKeyHandle: masterKey,
          fileId: serverId,
          nameEncrypted: cached.nameEncrypted,
          encryptedFile: encrypted,
          plaintextSize: cached.sizeBytes,
          to: output,
          shouldContinue: { !Task.isCancelled && CacheManager.shared.purgeEpochUnchanged(since: epochAtStart) }
        )
        progress.completedUnitCount = 90

        // Task 1593 round 11 — re-check again immediately after the write:
        // a purge landing during its last chunk would otherwise leave this
        // fresh temp copy on disk even though the per-chunk checks passed.
        // Delete the output rather than hand it back to the system.
        guard CacheManager.shared.purgeEpochUnchanged(since: epochAtStart) else {
          try? FileManager.default.removeItem(at: output)
          NSLog("[Beebeeb] fetchContents(\(cached.id)) aborted: purge epoch changed during write")
          completionHandler(nil, nil, NSFileProviderError(.noSuchItem))
          return
        }

        if cached.isPinned {
          let pinned = AppGroupContainer.pinnedContentDirectory.appendingPathComponent(cached.id)
          // Replace any prior pinned copy. A copy (an APFS clone) rather than
          // a second decrypt: the system takes ownership of `output`.
          try? FileManager.default.removeItem(at: pinned)
          try FileManager.default.copyItem(at: output, to: pinned)
          PlaintextStorageProtection.protect(pinned)

          // Task 1593 round 11 — this is a SECOND, later copy of the same
          // plaintext bytes into a second, independently-purged directory;
          // the checks above only cover the `temp` write, not this one.
          guard CacheManager.shared.purgeEpochUnchanged(since: epochAtStart) else {
            try? FileManager.default.removeItem(at: output)
            try? FileManager.default.removeItem(at: pinned)
            NSLog("[Beebeeb] fetchContents(\(cached.id)) aborted: purge epoch changed during pinned write")
            completionHandler(nil, nil, NSFileProviderError(.noSuchItem))
            return
          }
          CacheManager.shared.setMaterialized(id: cached.id, value: true)
        }

        progress.completedUnitCount = 100
        completionHandler(output, FileProviderItem(cached: cached), nil)
      } catch {
        if let destination { try? FileManager.default.removeItem(at: destination) }
        if error is CancellationError {
          // Stopped between chunks: a purge (the item is gone for this
          // account) or the system cancelled the progress.
          let purged = !CacheManager.shared.purgeEpochUnchanged(since: epochAtStart)
          NSLog("[Beebeeb] fetchContents(\(cached.id)) stopped: \(purged ? "purge epoch changed during write" : "cancelled")")
          completionHandler(nil, nil, purged ? NSFileProviderError(.noSuchItem) : CocoaError(.userCancelled))
          return
        }
        NSLog("[Beebeeb] fetchContents(\(cached.id)) failed: \(error)")
        // A trashed file the server will not serve: say what to do, not a generic failure.
        if FilesTrash.isTrashNamespace(cached.id), case ApiError.statusCode(let code) = error, [403, 404, 409, 410].contains(code) {
          completionHandler(nil, nil, Self.trashedFileUnavailable)
          return
        }
        completionHandler(nil, nil, Self.mapError(error))
      }
    }
    progress.cancellationHandler = { task.cancel() }
    return progress
  }

  // MARK: - Create (upload from another app)

  func createItem(
    basedOn itemTemplate: NSFileProviderItem,
    fields: NSFileProviderItemFields,
    contents url: URL?,
    options: NSFileProviderCreateItemOptions = [],
    request: NSFileProviderRequest,
    completionHandler: @escaping (NSFileProviderItem?, NSFileProviderItemFields, Bool, Error?) -> Void
  ) -> Progress {
    let progress = Progress(totalUnitCount: 100)

    // Task 1593 round 10 (Codex thread PRRT_kwDOSLX6T86mhDqK) — captured
    // synchronously, before `Task.detached` spawns at all, for the same
    // uniform capture-at-entry discipline as `modifyItem`/`deleteItem`
    // below. This path creates a brand-new row rather than restoring a
    // previously-read one, so it is not the exact stale-metadata
    // restoration Codex's finding described, but judging every operation
    // against the epoch that was current at the moment the Files app
    // handed it to us — not whatever epoch happens to be current whenever
    // the scheduler gets around to running the detached task body — is the
    // same discipline applied uniformly, and closes the window between
    // task-spawn and the previous (later, in-task) capture point.
    let epochAtStart = CacheManager.shared.currentPurgeEpoch()

    // Until the server has it, the only copy is the one in Files. A folder counts too: what is in
    // it is offered only after the folder itself was made.
    let unsentId = itemTemplate.itemIdentifier.rawValue
    if url != nil || itemTemplate.contentType == .folder {
      let attributes = url.flatMap { try? FileManager.default.attributesOfItem(atPath: $0.path) }
      let size = (attributes?[.size] as? NSNumber)?.int64Value ?? 0
      FilesAppNotes.noteUnsent(unsentId, bytes: itemTemplate.contentType == .folder ? -1 : size)
    }

    // Trash is read-only: nothing is created in it (or in a trashed folder).
    if FilesTrash.isTrashNamespace(itemTemplate.parentItemIdentifier.rawValue) {
      NSLog("[Beebeeb] createItem refused: parent is read-only Trash")
      completionHandler(nil, [], false, Self.readOnlyTrashError)
      return progress
    }

    let task = Task.detached {
      do {
        // Folder creation isn't supported by the v2 upload endpoint — the
        // Files app exposes folder creation through a separate path that
        // we'll implement once the /folder endpoint is wired in.
        if itemTemplate.contentType == .folder {
          // A folder made in Files. This used to end noSuchItem, a permanent error left on the
          // new folder. The id is minted lowercase once: the name is sealed under a key derived
          // from it and the server stores that same string.
          let owned = try self.masterKey()
          let parentRaw = itemTemplate.parentItemIdentifier.rawValue
          let parentId: String? = (parentRaw == NSFileProviderItemIdentifier.rootContainer.rawValue) ? nil : parentRaw
          if let existing = try await Self.existingFolder(
            named: itemTemplate.filename,
            parentId: parentId,
            masterKey: owned.handle,
            expectedUser: owned.owner,
            expectedEpoch: epochAtStart
          ) {
            FilesAppNotes.forgetUnsent(unsentId)
            completionHandler(FileProviderItem(cached: existing), [], false, nil)
            return
          }
          let folderId = UUID().uuidString.lowercased()
          let nameEncrypted = try CryptoBridge.encryptFilename(
            masterKeyHandle: owned.handle,
            fileId: folderId,
            filename: itemTemplate.filename
          )
          let response = try await ApiClient.shared.createFolder(
            folderId: folderId, nameEncrypted: nameEncrypted, parentId: parentId, expectedUser: owned.owner
          )
          try UploadItemIdEcho.assertEchoedId(chosen: folderId, echoed: response.id)
          let cached = CachedItem(
            id: response.id,
            parentId: parentId,
            nameEncrypted: response.name_encrypted,
            nameDecrypted: itemTemplate.filename,
            mimeType: nil,
            sizeBytes: 0,
            isFolder: true,
            isPinned: false,
            hasThumbnail: false,
            thumbnailData: nil,
            thumbnailNonce: nil,
            createdAt: response.created_at,
            updatedAt: response.created_at,
            syncAnchor: Int64(Date().timeIntervalSince1970 * 1000),
            isMaterialized: false
          )
          let cacheWritten = CacheManager.shared.upsert(cached, expectedEpoch: epochAtStart)
          if !cacheWritten {
            NSLog("[Beebeeb] createItem cache write discarded — purge epoch changed during folder create")
          }
          let delivered = cacheWritten ? (CacheManager.shared.item(id: cached.id) ?? cached) : cached
          FilesAppNotes.forgetUnsent(unsentId)
          completionHandler(FileProviderItem(cached: delivered), [], false, nil)
          return
        }

        guard let url else {
          completionHandler(nil, [], false, NSFileProviderError(.noSuchItem))
          return
        }

        let owned = try self.masterKey()
        let masterKey = owned.handle
        // SF-0002 part 1: Swift's uuidString is uppercase, and the same id
        // string is the bytes of every key derivation below. ApiClient sends
        // `fileId.lowercased()` as `file_id`, and every reader derives from
        // that stored lowercase id, so mint it lowercase ONCE here.
        let fileId = UUID().uuidString.lowercased()
        progress.completedUnitCount = 10

        let parentRaw = itemTemplate.parentItemIdentifier.rawValue
        let parentId: String? = (parentRaw == NSFileProviderItemIdentifier.rootContainer.rawValue)
          ? nil
          : parentRaw
        let mimeType = itemTemplate.contentType?.preferredMIMEType

        // Task 1593 round 8 (R3) — `epochAtStart` (captured synchronously
        // above, before this task ever spawned — round 10) gates the cache
        // write below against the unbounded-duration network upload that
        // follows: if a sign-out purge lands while this upload is in
        // flight, the epoch gate refuses to insert this file's decrypted
        // name for an account that has (or is about to have) signed out.

        let response = try await Self.streamUpload(
          sourceUrl: url,
          fileId: fileId,
          fileName: itemTemplate.filename,
          currentNameEncrypted: nil,
          mimeType: mimeType,
          parentId: parentId,
            isMedia: Self.isMediaContent(itemTemplate.contentType),
            isReplacement: false,
            masterKey: masterKey,
          expectedUser: owned.owner,
          progress: progress,
          progressBase: 10,
          progressSpan: 80
        )
        progress.completedUnitCount = 90

        let cached = CachedItem(
          id: fileId,
          parentId: parentId,
          nameEncrypted: response.name_encrypted,
          nameDecrypted: itemTemplate.filename,
          mimeType: mimeType,
          sizeBytes: response.size_bytes,
          isFolder: false,
          isPinned: false,
          hasThumbnail: false,
          thumbnailData: nil,
          thumbnailNonce: nil,
          createdAt: response.created_at,
          updatedAt: response.created_at,
          syncAnchor: Int64(Date().timeIntervalSince1970 * 1000),
          isMaterialized: false
        )
        let cacheWritten = CacheManager.shared.upsert(cached, expectedEpoch: epochAtStart)
        if !cacheWritten {
          // Task 1593 round 8 (R3) — the upload itself already succeeded
          // server-side; only the LOCAL cache write is skipped when a
          // sign-out purge raced it. Still hand back the in-memory item —
          // it never touches the DB — so the Files app sees a consistent
          // result for the operation it actually asked for.
          NSLog("[Beebeeb] createItem cache write discarded — purge epoch changed during upload")
        }

        progress.completedUnitCount = 100
        let delivered = cacheWritten ? (CacheManager.shared.item(id: cached.id) ?? cached) : cached
        FilesAppNotes.forgetUnsent(unsentId)
        completionHandler(FileProviderItem(cached: delivered), [], false, nil)
      } catch {
        NSLog("[Beebeeb] createItem failed: \(error)")
        self.invalidateCacheOnAccountMismatch(error)
        completionHandler(nil, [], false, Self.mapError(error))
      }
    }
    progress.cancellationHandler = { task.cancel() }
    return progress
  }

  /// A folder create can have committed even when its response was lost. Match
  /// the live sibling by its decrypted name before minting another id. Files
  /// are intentionally excluded: replacing or coalescing same-name files would
  /// discard distinct user content.
  private static func existingFolder(
    named name: String,
    parentId: String?,
    masterKey: MasterKeyHandle,
    expectedUser: String?,
    expectedEpoch: Int
  ) async throws -> CachedItem? {
    // A same-name cache row may have been trashed or deleted remotely. Only
    // the live server listing can authorize reusing its id for new children.
    let entries: [ApiClient.FileEntryDto]
    do {
      entries = try await ApiClient.shared.listFiles(parentId: parentId, expectedUser: expectedUser)
    } catch ApiError.statusCode(404) where parentId != nil {
      throw ApiError.parentUnavailable(parentId)
    }
    guard let dto = entries.first(where: { entry in
      guard entry.is_folder else { return false }
      return SyncEngine.decryptName(dto: entry, masterKeyHandle: masterKey, fallback: nil).name == name
    }) else { return nil }

    let decrypted = SyncEngine.decryptName(dto: dto, masterKeyHandle: masterKey, fallback: nil)
    let item = CachedItem(
      id: dto.id,
      parentId: dto.parent_id ?? parentId,
      nameEncrypted: dto.name_encrypted,
      nameDecrypted: decrypted.name,
      mimeType: nil,
      sizeBytes: 0,
      isFolder: true,
      isPinned: false,
      hasThumbnail: false,
      thumbnailData: nil,
      thumbnailNonce: nil,
      createdAt: dto.created_at,
      updatedAt: dto.updated_at,
      syncAnchor: Int64(Date().timeIntervalSince1970 * 1000),
      isMaterialized: false
    )
    let cacheWritten = CacheManager.shared.upsert(item, expectedEpoch: expectedEpoch)
    if !cacheWritten {
      NSLog("[Beebeeb] createItem cache write discarded — purge epoch changed while matching a folder retry")
    }
    return cacheWritten ? (CacheManager.shared.item(id: item.id) ?? item) : item
  }

  // MARK: - Modify (rename / move / content update)

  /// Task 1722 review round 2 (item 6): the changed fields modifyItem does not
  /// apply, returned as `stillPendingFields`. modifyItem applies the content
  /// (uploaded), the name (sent, or for an undecrypted name deliberately kept,
  /// so our label goes back on disk) and the parent. Beebeeb stores none of
  /// the rest (lastUsedDate, tags, favorite rank, dates, flags, xattrs). The
  /// NSFileProviderReplicatedExtension header: "If a field in the returned item
  /// does not match the itemTemplate, and is not in the list of
  /// stillPendingFields, the value from the item will be propagated to the
  /// disk." Returning [] put our nil lastUsedDate on disk after every open
  /// (Files builds Recents from it). The same header: a pending set identical
  /// to the fields passed in makes the system treat them as unsupported and
  /// "not send these fields to the provider again, until the item is
  /// modified" (documented "starting in macOS 12.0"; on iOS this is a
  /// simulator/device rung). A rename that carries lastUsedDate leaves it
  /// pending, and the follow-up call with lastUsedDate alone is declined whole.
  static func declinedFields(_ changedFields: NSFileProviderItemFields) -> NSFileProviderItemFields {
    changedFields.subtracting([.contents, .filename, .parentItemIdentifier])
  }

  func modifyItem(
    _ item: NSFileProviderItem,
    baseVersion version: NSFileProviderItemVersion,
    changedFields: NSFileProviderItemFields,
    contents newContents: URL?,
    options: NSFileProviderModifyItemOptions = [],
    request: NSFileProviderRequest,
    completionHandler: @escaping (NSFileProviderItem?, NSFileProviderItemFields, Bool, Error?) -> Void
  ) -> Progress {
    let progress = Progress(totalUnitCount: 100)

    // Task 1593 round 10 (Codex thread PRRT_kwDOSLX6T86mhDqK, P1) —
    // captured synchronously, in the same synchronous scope as (and
    // immediately before) the `cached` read below, before `Task.detached`
    // ever spawns. The previous capture point was INSIDE the detached
    // task — on the cooperative pool, at some later, unpredictable time —
    // so if a sign-out purge landed in the gap between reading `cached`
    // (with its still-current, pre-purge `nameDecrypted`) and the task
    // actually running, that later capture observed the FRESH, post-purge
    // epoch, matched it to itself, and the gated `upsert` below happily
    // "succeeded" at reinserting the stale `cached.nameDecrypted` after the
    // sweep had already run. Capturing here means an operation accepted
    // before the purge is judged against the epoch that was current when
    // ITS stale metadata was read, not against whatever epoch happens to
    // be current whenever the scheduler gets around to it.
    let epochAtStart = CacheManager.shared.currentPurgeEpoch()

    guard var cached = CacheManager.shared.item(id: item.itemIdentifier.rawValue) else {
      completionHandler(nil, [], false, NSFileProviderError(.noSuchItem))
      return progress
    }

    // Trash is read-only: nothing in it is renamed, moved or changed, and nothing is moved into it.
    if FilesTrash.isTrashNamespace(cached.id) || FilesTrash.isTrashNamespace(item.parentItemIdentifier.rawValue) {
      NSLog("[Beebeeb] modifyItem(\(cached.id)) refused: read-only Trash")
      if changedFields.contains(.contents) {
        // iOS needs allowsWriting to materialize these files, so a direct writer can still hand
        // us edited bytes. Refuse the propagation definitively without requesting a refetch:
        // Files retains the local bytes so the user can copy them out.
        completionHandler(nil, [], false, Self.readOnlyTrashContentError)
        return progress
      }
      // Metadata-only edits are reverted by returning the current provider item.
      completionHandler(
        FileProviderItem(cached: cached),
        [],
        false,
        nil
      )
      return progress
    }

    // The root Backups folder cannot be renamed or moved, whatever Files sends.
    if cached.isProtectedBackupsRoot,
       changedFields.contains(.filename) || changedFields.contains(.parentItemIdentifier) {
      NSLog("[Beebeeb] modifyItem(\(cached.id)) refused: protected system folder")
      completionHandler(nil, [], false, Self.refusal("The Backups folder can't be renamed or moved."))
      return progress
    }

    // Note: contentPolicy (downloadEagerlyAndKeepDownloaded) is macOS-only.
    // On iOS, pinning is managed through our app's UI, not the Files app.

    let task = Task.detached {
      do {
        // Task 1722 (d): this row's real name could not be decrypted, so the
        // filename Files reports is our "Encrypted item · …" label (or a
        // bounce of it). Writing that to the server would replace the real
        // name. Keep the server name; returning the item unchanged makes the
        // system put the label back on disk. A move still works: it carries
        // the existing ciphertext name.
        let nameIsUnresolved = cached.hasUnresolvedName
        let renamesOnServer = changedFields.contains(.filename) && !nameIsUnresolved
        if changedFields.contains(.filename), nameIsUnresolved {
          NSLog("[Beebeeb] modifyItem(\(cached.id)) kept the server name: the current name could not be decrypted")
        }

        // Task 1722 (review round 1, simulator log 2026-10-14): Files sends
        // modifyItem(changedFields: lastUsedDate) after every open. Beebeeb
        // stores none of lastUsedDate, tags, favorite rank, dates, flags or
        // xattrs, so such a change has nothing to send and nothing to cache.
        // It used to stamp updatedAt = now (and the system's content type)
        // into the row: the returned item had a new content version, so
        // fileproviderd downloaded, decrypted and wrote the same file again,
        // and the listing snapshot changed. Return the item as it is, with
        // those fields still pending (`declinedFields`).
        let uploadsContent = changedFields.contains(.contents) && newContents != nil
        let movesOnServer = changedFields.contains(.parentItemIdentifier)
        guard uploadsContent || renamesOnServer || movesOnServer else {
          progress.completedUnitCount = 100
          completionHandler(FileProviderItem(cached: cached), Self.declinedFields(changedFields), false, nil)
          return
        }

        // `epochAtStart` (see above) gates the cache write below against
        // both network calls that can follow (`streamUpload` for a content
        // change, `patchFile` for a rename/move), each of unbounded
        // duration. See `CacheManager.upsert(_:expectedEpoch:)`'s doc
        // comment.
        let owned = try self.masterKey()
        let masterKey = owned.handle
        progress.completedUnitCount = 15

        var nextName = cached.nameDecrypted
        var nextNameEncrypted = cached.nameEncrypted
        var nextParentId = cached.parentId
        var nextSizeBytes = cached.sizeBytes
        var nextUpdatedAt = ISO8601DateFormatter().string(from: Date())

        if renamesOnServer {
          nextName = item.filename
          if cached.isFolder {
            // A folder has no content version to carry.
            nextNameEncrypted = try CryptoBridge.encryptFilename(
              masterKeyHandle: masterKey,
              fileId: cached.id,
              filename: item.filename
            )
          } else {
            // The new name carries the version of the one the file has now; an unreadable
            // current name stops here, before any request.
            nextNameEncrypted = try CryptoBridge.encryptRenamedFilename(
              masterKeyHandle: masterKey,
              fileId: cached.id,
              filename: item.filename,
              currentNameEncrypted: cached.nameEncrypted
            )
          }
        }
        if movesOnServer && !renamesOnServer {
          // A move re-sends the name: read it now, never the cached copy (cvc 41).
          nextNameEncrypted = try await MoveName.nameEncryptedForMove(
            isFolder: cached.isFolder,
            cachedNameEncrypted: cached.nameEncrypted,
            readCurrent: {
              let row = try await ApiClient.shared.getFile(fileId: cached.id, expectedUser: owned.owner)
              guard let name = row.name_encrypted, name.hasPrefix("\u{7B}") else { // U+007B: a version-sealed name; written as an escape so brace-counting source guards stay balanced
                throw CryptoBridge.CryptoBridgeError.versionUnreadable
              }
              return name
            }
          )
        }
        if changedFields.contains(.parentItemIdentifier) {
          let parentRaw = item.parentItemIdentifier.rawValue
          nextParentId = (parentRaw == NSFileProviderItemIdentifier.rootContainer.rawValue)
            ? nil
            : parentRaw
        }
        progress.completedUnitCount = 30

        if changedFields.contains(.contents), let newContents {
          let mimeType = item.contentType?.preferredMIMEType ?? cached.mimeType
          // Always derive upload metadata from the authoritative server name, never the
          // File Provider-only display alias (for example "report (2).txt"). This also upgrades
          // a legacy name envelope to the canonical write format on the next content update.
          guard !nameIsUnresolved else { throw CryptoBridge.CryptoBridgeError.versionUnreadable }
          let realName = nextName
            ?? cached.nameEncrypted.flatMap { $0.utf8.first == 123 ? nil : $0 }
          guard let realName, !realName.isEmpty else { throw CryptoBridge.CryptoBridgeError.versionUnreadable }
          let response = try await Self.streamUpload(
            sourceUrl: newContents,
            fileId: cached.id,
            fileName: realName,
            currentNameEncrypted: cached.nameEncrypted,
            mimeType: mimeType,
            parentId: nextParentId,
            isMedia: Self.isMediaContent(item.contentType),
            isReplacement: true,
            masterKey: masterKey,
            expectedUser: owned.owner,
            progress: progress,
            progressBase: 30,
            progressSpan: 50
          )
          nextSizeBytes = response.size_bytes
          nextNameEncrypted = response.name_encrypted ?? nextNameEncrypted
          nextUpdatedAt = response.updated_at ?? response.created_at ?? nextUpdatedAt
          progress.completedUnitCount = 80
        }

        if renamesOnServer || changedFields.contains(.parentItemIdentifier) {
          let patched = try await ApiClient.shared.patchFile(
            fileId: cached.id,
            nameEncrypted: nextNameEncrypted,
            parentId: nextParentId,
            expectedUser: owned.owner
          )
          nextNameEncrypted = patched.name_encrypted ?? nextNameEncrypted
          nextParentId = patched.parent_id
          nextUpdatedAt = patched.updated_at ?? nextUpdatedAt
        }

        let resetsDisplayName = renamesOnServer || movesOnServer
        let updated = CachedItem(
          id: cached.id,
          parentId: nextParentId,
          nameEncrypted: nextNameEncrypted,
          nameDecrypted: nextName,
          mimeType: item.contentType?.preferredMIMEType ?? cached.mimeType,
          sizeBytes: nextSizeBytes,
          isFolder: cached.isFolder,
          isPinned: cached.isPinned,
          hasThumbnail: cached.hasThumbnail,
          thumbnailData: cached.thumbnailData,
          thumbnailNonce: cached.thumbnailNonce,
          createdAt: cached.createdAt,
          updatedAt: nextUpdatedAt,
          syncAnchor: Int64(Date().timeIntervalSince1970 * 1000),
          isMaterialized: changedFields.contains(.contents) ? false : cached.isMaterialized,
          displayName: resetsDisplayName ? nil : cached.displayName,
          displayNameSourceName: resetsDisplayName ? nil : cached.displayNameSourceName,
          displayNameSourceParent: resetsDisplayName ? nil : cached.displayNameSourceParent
        )
        let cacheWritten = CacheManager.shared.upsert(updated, expectedEpoch: epochAtStart)
        if !cacheWritten {
          // Task 1593 round 8 (R3) — see the matching note in createItem
          // above: the server-side change already succeeded, only the
          // local cache write is skipped.
          NSLog("[Beebeeb] modifyItem cache write discarded — purge epoch changed during the operation")
        }
        let delivered = cacheWritten ? (CacheManager.shared.item(id: updated.id) ?? updated) : updated
        progress.completedUnitCount = 100
        completionHandler(FileProviderItem(cached: delivered), Self.declinedFields(changedFields), false, nil)
      } catch {
        NSLog("[Beebeeb] modifyItem failed: \(error)")
        self.invalidateCacheOnAccountMismatch(error)
        completionHandler(nil, [], false, Self.mapError(error))
      }
    }
    progress.cancellationHandler = { task.cancel() }
    return progress
  }

  // MARK: - Delete

  func deleteItem(
    identifier: NSFileProviderItemIdentifier,
    baseVersion version: NSFileProviderItemVersion,
    options: NSFileProviderDeleteItemOptions = [],
    request: NSFileProviderRequest,
    completionHandler: @escaping (Error?) -> Void
  ) -> Progress {
    let progress = Progress(totalUnitCount: 1)

    // Task 1593 round 10 — captured synchronously before `Task.detached`
    // spawns, for the same uniform capture-at-entry discipline as
    // createItem/modifyItem above. This path never reads a `cached` row
    // (only `identifier.rawValue`), and deleting an id the purge has
    // already removed is a harmless no-op either way, but keeping the
    // capture point identical across all three writers makes "every
    // extension write path captures its epoch before Task.detached" one
    // single, uniformly-testable invariant instead of an exception here.
    let epochAtStart = CacheManager.shared.currentPurgeEpoch()

    // Task 1594 round 4: delete performs no crypto (no key load needed), but
    // still carries whatever owner the shared keychain currently records —
    // the same value `masterKey()` would validate against — so the server
    // can catch a mid-flight account switch here too. `nil` (no owner
    // recorded yet) simply omits the header, unchanged pre-1594 behaviour.
    let expectedUser = CryptoBridge.currentKeyOwner()

    // Trash and everything in it is read-only; restoring and deleting forever stay in the app.
    if FilesTrash.isTrashNamespace(identifier.rawValue) {
      NSLog("[Beebeeb] deleteItem(\(identifier.rawValue)) refused: read-only Trash")
      let current: FileProviderItem
      if identifier.rawValue == FilesTrash.containerId {
        current = FileProviderItem(cached: .trashContainer())
      } else if let cached = CacheManager.shared.item(id: identifier.rawValue) {
        current = FileProviderItem(cached: cached)
      } else {
        completionHandler(nil)
        return progress
      }
      completionHandler(NSError.fileProviderErrorForRejectedDeletion(of: current))
      return progress
    }

    // The root Backups folder cannot be deleted, whatever Files sends.
    if let cached = CacheManager.shared.item(id: identifier.rawValue), cached.isProtectedBackupsRoot {
      NSLog("[Beebeeb] deleteItem(\(identifier.rawValue)) refused: protected system folder")
      completionHandler(NSError.fileProviderErrorForRejectedDeletion(of: FileProviderItem(cached: cached)))
      return progress
    }

    let task = Task.detached {
      do {
        // Task 1593 round 8 (R3) — `epochAtStart` (captured above) gates
        // the cache row removal below against the network delete that
        // follows. See `CacheManager.upsert(_:expectedEpoch:)`'s doc
        // comment for the full epoch-gate rationale.
        try await ApiClient.shared.deleteFile(fileId: identifier.rawValue, expectedUser: expectedUser)
        if !CacheManager.shared.delete(id: identifier.rawValue, expectedEpoch: epochAtStart) {
          // The remote delete already succeeded; only the local cache row
          // removal is skipped when a sign-out purge raced it — harmless,
          // the purge's own reset (or the next sign-in's fresh fetch)
          // clears this row anyway.
          NSLog("[Beebeeb] deleteItem cache removal discarded — purge epoch changed during the operation")
        }
        progress.completedUnitCount = 1
        completionHandler(nil)
      } catch {
        if let api = error as? ApiError, case .statusCode(404) = api {
          // File Provider's delete contract says an item already removed
          // remotely is a successful deletion, not a noSuchItem failure.
          if !CacheManager.shared.delete(id: identifier.rawValue, expectedEpoch: epochAtStart) {
            NSLog("[Beebeeb] deleteItem cache removal discarded — purge epoch changed after remote item was already gone")
          }
          progress.completedUnitCount = 1
          completionHandler(nil)
          return
        }
        NSLog("[Beebeeb] deleteItem(\(identifier.rawValue)) failed: \(error)")
        self.invalidateCacheOnAccountMismatch(error)
        completionHandler(Self.mapError(error))
      }
    }
    progress.cancellationHandler = { task.cancel() }
    return progress
  }

  // MARK: - Enumeration

  func enumerator(
    for containerItemIdentifier: NSFileProviderItemIdentifier,
    request: NSFileProviderRequest
  ) throws -> NSFileProviderEnumerator {
    // Task 1722 (e): "If containerItemIdentifier is NSFileProviderTrash-
    // ContainerItemIdentifier and the extension does not support trashing
    // items, then it should fail the call with the NSFeatureUnsupportedError
    // error code from the NSCocoaErrorDomain domain" (NSFileProviderReplicatedExtension.h).
    if containerItemIdentifier == .trashContainer {
      throw Self.trashUnsupported
    }
    return FileProviderEnumerator(containerIdentifier: containerItemIdentifier)
  }

  /// The answer when the server refuses the contents of a trashed file.
  static let trashedFileUnavailable = NSError(
    domain: NSCocoaErrorDomain,
    code: NSFileReadNoPermissionError,
    userInfo: [NSLocalizedDescriptionKey: "Restore it in the Beebeeb app to open it."]
  )

  static let readOnlyTrashError = NSFileProviderError(
    .cannotSynchronize,
    userInfo: [NSLocalizedDescriptionKey: "Trash is read-only in Files. Restore the item in Beebeeb to change it."]
  )

  static let readOnlyTrashContentError = NSFileProviderError(
    .cannotSynchronize,
    userInfo: [NSLocalizedDescriptionKey: "Trash is read-only in Files. Copy the edited file elsewhere to keep your changes."]
  )

  /// Task 1722 (e): the answer for every trash-container request.
  private static var trashUnsupported: NSError {
    NSError(domain: NSCocoaErrorDomain, code: NSFeatureUnsupportedError)
  }

  // MARK: - Streaming upload

  /// Ceiling on the core-planned plaintext chunk size. iOS gives File Provider
  /// extensions ~50 MB of resident memory; each chunk lives as plaintext,
  /// ciphertext and a URLSession copy, so 4 MiB (the core ladder's minimum)
  /// stays well under that. The download side takes the chunks as they were
  /// uploaded, up to `downloadChunkSizeCapBytes`. Chunks go up one at a time:
  /// concurrent PUTs to one upload session were seen to go unanswered by the
  /// server.
  private static let uploadChunkSizeCapBytes = 4 * 1024 * 1024

  /// Largest plaintext chunk opened here: it is in memory four to five times
  /// meanwhile. Over it (a file over 256 MB) iOS ends the process, and Files
  /// starts the same download again, without end.
  private static let downloadChunkSizeCapBytes = 8 * 1024 * 1024

  /// Attempts per chunk PUT, as in the app's own uploader. Without a retry one
  /// dropped request threw away the whole upload and Files restarted it from
  /// the first byte.
  private static let maxAttemptsPerChunk = 4

  /// One chunk PUT's own deadline. `ApiClient`'s session is configured for
  /// whole-file work (60 s per request, 600 s per resource); a single 4 MiB
  /// chunk that black-holes must not be allowed to spend that, four times over
  /// (~247 s) — iOS kills a File Provider extension long before then, so the
  /// upload would die with no retry at all instead of failing over quickly.
  /// Every attempt sets this as its own request timeout.
  static let chunkAttemptTimeout: TimeInterval = 15

  /// Everything ONE chunk may spend, its attempts and their backoff included.
  /// Each attempt's timeout is clamped to what is left of this budget, so a
  /// black-holed host costs at most this much before the chunk fails for real
  /// (the caller then reports the upload as unreachable).
  static let chunkRetryBudget: TimeInterval = 20

  /// Streams a plaintext file to the v2 chunked-upload endpoints. Reads one
  /// chunk at a time via `FileHandle`, encrypts via `CryptoBridge`, and PUTs
  /// it to the server. No full-file `Data` buffer ever exists in the
  /// extension's heap — the only steady-state allocation is the per-chunk
  /// plaintext/ciphertext pair.
  ///
  /// `progressBase` + `progressSpan` are written into `progress` as upload
  /// advances; callers pick the slice so init/finalize remain visible in the
  /// Files app progress indicator.
  private static func streamUpload(
    sourceUrl: URL,
    fileId: String,
    fileName: String,
    currentNameEncrypted: String?,
    mimeType: String?,
    parentId: String?,
    isMedia: Bool,
    isReplacement: Bool,
    masterKey: MasterKeyHandle,
    expectedUser: String?,
    progress: Progress,
    progressBase: Int64,
    progressSpan: Int64
  ) async throws -> ApiClient.UploadResponseDto {
    for attempt in 0..<2 {
      do {
        return try await streamUploadOneSession(
          sourceUrl: sourceUrl,
          fileId: fileId,
          fileName: fileName,
          currentNameEncrypted: currentNameEncrypted,
          mimeType: mimeType,
          parentId: parentId,
          isMedia: isMedia,
          isReplacement: isReplacement,
          masterKey: masterKey,
          expectedUser: expectedUser,
          progress: progress,
          progressBase: progressBase,
          progressSpan: progressSpan
        )
      } catch ApiError.uploadSessionUnavailable {
        // A lost session can leave a live lease and an uploading placeholder.
        // End that version before re-init so the server can reuse this file id.
        try await ApiClient.shared.abandonUploadForRestart(fileId: fileId, expectedUser: expectedUser)
        if attempt == 0 {
          NSLog("[Beebeeb] upload session disappeared; abandoned it and restarting from init")
          continue
        }
        throw ApiError.uploadSessionUnavailable
      }
    }
    throw ApiError.uploadSessionUnavailable
  }

  /// Performs one complete init/chunk/finalize attempt. A caller restarts this
  /// whole method when the server says the session or its lease is gone.
  private static func streamUploadOneSession(
    sourceUrl: URL,
    fileId: String,
    fileName: String,
    currentNameEncrypted: String?,
    mimeType: String?,
    parentId: String?,
    isMedia: Bool,
    isReplacement: Bool,
    masterKey: MasterKeyHandle,
    expectedUser: String?,
    progress: Progress,
    progressBase: Int64,
    progressSpan: Int64
  ) async throws -> ApiClient.UploadResponseDto {
    let attrs = try FileManager.default.attributesOfItem(atPath: sourceUrl.path)
    let fileSize = (attrs[.size] as? NSNumber)?.int64Value ?? 0
    guard fileSize > 0 else {
      throw NSFileProviderError(.noSuchItem)
    }

    let plan = try planChunks(fileSizeBytes: UInt64(fileSize), profile: "mobile")
    let chunkSize = min(Int(plan.chunkSizeBytes), Self.uploadChunkSizeCapBytes)
    let chunkCount = max(1, Int((fileSize + Int64(chunkSize) - 1) / Int64(chunkSize)))

    // Core's encryptor reads the file itself, one chunk at a time. Frame 0 fixes the version id, so it
    // is produced (and the name sealed with it) BEFORE init. A replaced file follows the pin and counter
    // of its current name; an unreadable one throws here, before any request. Every attempt starts a
    // new encryptor from chunk 0 (a v2 session cannot resume).
    let upload = try CryptoBridge.VersionedUpload(
      masterKeyHandle: masterKey,
      fileId: fileId,
      filename: fileName,
      currentNameEncrypted: currentNameEncrypted,
      isNew: !isReplacement,
      inputPath: sourceUrl.path,
      chunkSizeBytes: UInt64(chunkSize)
    )
    let sealedName = upload.sealedName

    let session = try await ApiClient.shared.initUploadV2(
      fileId: fileId,
      nameEncrypted: sealedName,
      fileSizeBytes: fileSize,
      mimeType: mimeType,
      parentId: parentId,
      isMedia: isMedia,
      chunkSizeBytes: chunkSize,
      chunkCount: chunkCount,
      isReplacement: isReplacement,
      versionMetadataEncrypted: sealedName,
      expectedUser: expectedUser
    )
    // Task SF-0001 (2275 L13/A7): the id this extension minted must be the id
    // the init answer names — checked before a single chunk is sent. On a
    // mismatch the session for the REQUESTED id is abandoned (mobile#259
    // review M5); nothing is ever sent to the echoed one.
    do {
      try UploadItemIdEcho.assertEchoedId(chosen: fileId, echoed: session.file_id)
    } catch {
      await ApiClient.shared.abandonUploadBestEffort(fileId: fileId, expectedUser: expectedUser)
      throw error
    }

    var uploaded = 0
    var frame: EncryptedChunkDto? = upload.frameZero
    while let current = frame {
      try Task.checkCancellation()
      // The file grew under us after init declared its chunk count: stop rather than send extra chunks.
      guard uploaded < chunkCount else { throw NSFileProviderError(.serverUnreachable) }

      try await uploadChunkWithRetry(
        uploadSessionId: session.upload_session_id,
        index: Int(current.index),
        encryptedChunk: current.data,
        expectedUser: expectedUser
      )

      uploaded += 1
      let advance = progressSpan * Int64(uploaded) / Int64(chunkCount)
      progress.completedUnitCount = progressBase + min(progressSpan, advance)
      // Read + encrypt the next chunk; the pool releases the previous frame between iterations.
      frame = try autoreleasepool { try upload.nextChunk() }
    }

    // File shrank under us between attributesOfItem and read — abort
    // rather than complete a short version that won't decrypt.
    guard uploaded == chunkCount else {
      throw NSFileProviderError(.serverUnreachable)
    }
    // Integrity guard: throws when the source ended before its last chunk.
    try upload.finish()

    try Task.checkCancellation()
    let completed = try await ApiClient.shared.completeUploadV2(
      uploadSessionId: session.upload_session_id,
      nameEncrypted: sealedName,
      versionMetadataEncrypted: sealedName,
      expectedUser: expectedUser
    )
    // Task SF-0001 (2275 L13/A7): the completion answer must name the same id
    // — nothing is cached, listed or written under anything else.
    try UploadItemIdEcho.assertEchoedId(chosen: fileId, echoed: completed.id, stage: .completion)
    return ApiClient.UploadResponseDto(
      id: completed.id,
      name_encrypted: completed.name_encrypted ?? sealedName,
      size_bytes: completed.size_bytes ?? Int(fileSize),
      chunk_count: completed.chunk_count ?? chunkCount,
      created_at: completed.created_at,
      updated_at: completed.updated_at
    )
  }

  /// PUTs one chunk, retrying a timeout, a dropped connection, 429 or 5xx with
  /// exponential backoff (1, 2, 4 s). Anything else — auth, account mismatch,
  /// another 4xx, cancellation — fails at once.
  ///
  /// Each attempt carries `chunkAttemptTimeout` as its own request timeout and
  /// the whole chunk is bounded by `chunkRetryBudget`, so a host that never
  /// answers costs ~20 s here instead of the shared 60 s resource timeout per
  /// attempt.
  private static func uploadChunkWithRetry(
    uploadSessionId: String,
    index: Int,
    encryptedChunk: Data,
    expectedUser: String?
  ) async throws {
    let deadline = Date().addingTimeInterval(Self.chunkRetryBudget)
    var attempt = 0
    var lastError: Error?
    while true {
      attempt += 1
      let remaining = deadline.timeIntervalSinceNow
      // Out of budget (a slow attempt plus its backoff used it all): report the
      // chunk's real failure rather than starting an attempt with no time left.
      guard remaining > 0 else {
        throw lastError ?? NSFileProviderError(.serverUnreachable)
      }
      do {
        try await ApiClient.shared.uploadChunkV2(
          uploadSessionId: uploadSessionId,
          index: index,
          encryptedChunk: encryptedChunk,
          expectedUser: expectedUser,
          timeout: min(Self.chunkAttemptTimeout, remaining)
        )
        return
      } catch {
        lastError = error
        guard attempt < Self.maxAttemptsPerChunk, isRetryableChunkError(error) else { throw error }
        // A fast refusal (an RST, a dropped connection) retries right away in
        // practice; the backoff is only capped so that sleeping past the
        // deadline cannot make the chunk outlive its budget.
        let backoff = TimeInterval(1 << (attempt - 1))
        guard deadline.timeIntervalSinceNow > backoff else { throw error }
        NSLog("[Beebeeb] chunk \(index) attempt \(attempt) failed, retrying: \(error)")
        try await Task.sleep(nanoseconds: UInt64(backoff * 1_000_000_000))
      }
    }
  }

  private static func isRetryableChunkError(_ error: Error) -> Bool {
    if case ApiError.statusCode(let status) = error {
      return status == 408 || status == 425 || status == 429 || status >= 500
    }
    if let urlError = error as? URLError {
      return urlError.code != .cancelled
    }
    return false
  }

  /// True when iOS would classify `type` as photo/video content. Used to set
  /// the v2 `is_media` flag so server-side photo grids include the upload.
  private static func isMediaContent(_ type: UTType?) -> Bool {
    guard let type else { return false }
    return type.conforms(to: .image) || type.conforms(to: .audiovisualContent)
  }

  // MARK: - Errors

  /// `errSecInteractionNotAllowed`: a keychain item read while the device is
  /// locked. Spelled out so this file needs no `import Security`.
  private static let errSecInteractionNotAllowedStatus = -25308

  /// Map our internal errors into something `NSFileProviderError`-shaped so
  /// the Files app shows an actionable message.
  ///
  /// Task 1722 (c): every way the vault key can be unavailable to this
  /// extension (no Files key provisioned yet, the device locked, an unwrap
  /// the Secure Enclave refused, key bytes that do not form a key, an owner
  /// that is not proven) is `.notAuthenticated` (-1000): Files shows
  /// "Authentication Required" with "Open Beebeeb" and retries once the app
  /// calls `signalErrorResolved`. These used to fall through to
  /// `.cannotSynchronize` (-2005), a dead end Files never retries for
  /// create/modify until the extension is updated.
  static func mapError(_ error: Error) -> Error {
    let mapped = mappedError(error)
    let nsMapped = mapped as NSError
    if nsMapped.domain == NSFileProviderErrorDomain, nsMapped.code == NSFileProviderError.notAuthenticated.rawValue {
      // Files is about to show "Authentication Required": remember it for the app's next unlock.
      FileProviderAuthRequirement.record()
    }
    return mapped
  }

  /// A dead-end refusal that carries its reason, so Files shows text next to the Error badge.
  static func refusal(_ message: String) -> Error {
    NSFileProviderError(.cannotSynchronize, userInfo: [NSLocalizedDescriptionKey: message])
  }

  static let clientUpgradeMessage = "This file was changed by a newer Beebeeb app. This version can't change it yet. Open the Beebeeb app to update, or use the web app."

  private static func mappedError(_ error: Error) -> Error {
    // A stopped task or request is not a failure: reporting it as a sync error left an error
    // state on the item after the user (or the system) cancelled the transfer.
    if error is CancellationError {
      return CocoaError(.userCancelled)
    }
    if error is BeebeebKeychainCore.LoadError {
      return NSFileProviderError(.notAuthenticated)
    }
    // Task SF-0001: a server that answered with another item.
    // mobile#259 review M3 mapped this to `.notAuthenticated`, on the premise
    // that `.cannotSynchronize` is retried. That premise was WRONG (round 3):
    // Apple's `signalErrorResolved` retries only `notAuthenticated`,
    // `insufficientQuota` and `serverUnreachable` (task 1722 above), the app
    // signals `.notAuthenticated` on every key provisioning, and Files shows
    // it as an "Authentication Required" alert — a false message, and a
    // re-upload on the next app open. `.cannotSynchronize` is the dead end,
    // carrying the honest sentence.
    if let mismatch = error as? UploadItemIdEcho.Mismatch {
      return NSFileProviderError(
        .cannotSynchronize,
        userInfo: [NSLocalizedDescriptionKey: mismatch.errorDescription ?? UploadItemIdEcho.message]
      )
    }
    if error is ChunkTooLarge {
      return Self.refusal("This file is too large to open in Files. Open it in the Beebeeb app instead.")
    }
    if error is ClientUpgradeRequired {
      // Dead end on purpose: retrying cannot succeed until the app is updated.
      return NSFileProviderError(
        .cannotSynchronize,
        userInfo: [NSLocalizedDescriptionKey: Self.clientUpgradeMessage]
      )
    }
    if let api = error as? ApiError {
      switch api {
      case .notAuthenticated: return NSFileProviderError(.notAuthenticated)
      case .invalidResponse: return NSFileProviderError(.serverUnreachable)
      case .quotaExceeded: return NSFileProviderError(.insufficientQuota)
      case .uploadSessionUnavailable, .retryableConflict:
        return NSFileProviderError(.serverUnreachable)
      case .parentUnavailable(let identifier):
        guard let identifier else { return NSFileProviderError(.noSuchItem) }
        return NSError.fileProviderErrorForNonExistentItem(withIdentifier: NSFileProviderItemIdentifier(identifier))
      case .itemUnavailable:
        return NSFileProviderError(.noSuchItem)
      case .statusCode(let status):
        if status == 404 { return NSFileProviderError(.noSuchItem) }
        if status == 408 || status == 425 || status == 429 || (500...599).contains(status) {
          return NSFileProviderError(.serverUnreachable)
        }
        let message: String
        switch status {
        case 403:
          message = "You do not have permission to sync this change."
        case 409:
          message = "This item changed on the server. Refresh and try again."
        case 413:
          message = "This item is too large to sync."
        case 422:
          message = "The server could not accept this item."
        default:
          message = "The server refused this change (HTTP \(status))."
        }
        return NSFileProviderError(
          .cannotSynchronize,
          userInfo: [NSLocalizedDescriptionKey: message]
        )
      // Task 1594 round 4 (Codex P1, FileProviderExtension.swift:73): the
      // server rejected this exact request because its account didn't match
      // `X-Beebeeb-Expected-User` — the extension's cached key belongs to a
      // DIFFERENT account than the session actually authenticated as, the
      // same failure class `.ownerUnverified` guards locally. A clean,
      // non-retryable "not authenticated" — never a generic sync error that
      // would invite Files.app to silently retry with the same stale key.
      case .accountMismatch: return NSFileProviderError(.notAuthenticated)
      }
    }
    if let bridge = error as? CryptoBridge.CryptoBridgeError {
      switch bridge {
      case .keyUnavailable: return NSFileProviderError(.notAuthenticated)
      // Content that fails to decode is not a key problem; retrying the same
      // bytes cannot succeed.
      case .decodeFailed: return NSFileProviderError(.cannotSynchronize)
      // The current name cannot be read here: nothing was sent, the file is unchanged.
      case .versionUnreadable: return Self.refusal(CryptoBridge.versionUnreadableMessage)
      // Task 1594 round 2 (F3): the key exists but is not (yet, or no
      // longer) provably this account's — surface the same error Files.app
      // shows for "not authenticated", since using it would be exactly the
      // wrong-key bug this task exists to close.
      case .ownerUnverified: return NSFileProviderError(.notAuthenticated)
      }
    }
    let nsError = error as NSError
    if nsError.domain == NSFileProviderErrorDomain {
      return error
    }
    if nsError.domain == NSOSStatusErrorDomain, nsError.code == errSecInteractionNotAllowedStatus {
      return NSFileProviderError(.notAuthenticated)
    }
    if nsError.domain == NSURLErrorDomain {
      // Offline, a timeout, a dropped connection: Files retries `serverUnreachable` on its own
      // once the network is back. `cannotSynchronize` is a dead end it never retries, which left
      // the error badge on the item until the user removed it.
      if nsError.code == NSURLErrorCancelled { return CocoaError(.userCancelled) }
      // Only conditions that pass on their own are retryable; a bad URL or a refused TLS
      // handshake would be retried forever.
      let transient: Set<Int> = [
        NSURLErrorTimedOut, NSURLErrorNotConnectedToInternet, NSURLErrorNetworkConnectionLost,
        NSURLErrorCannotConnectToHost, NSURLErrorCannotFindHost, NSURLErrorDNSLookupFailed,
        NSURLErrorInternationalRoamingOff, NSURLErrorDataNotAllowed,
      ]
      return transient.contains(nsError.code) ? NSFileProviderError(.serverUnreachable) : NSFileProviderError(.cannotSynchronize)
    }
    return NSFileProviderError(.cannotSynchronize)
  }
}

/// Task SF-0001 (contract 2275 L13): this extension mints the item id it
/// proposes and requires every init/create/completion answer to echo it back.
/// A difference aborts before anything is sealed, renamed or cached.
///
/// Lives here (not in the pod) because the File Provider target does not link
/// the pod. The enum body is a VERBATIM copy of
/// modules/beebeeb-crypto/ios/UploadItemIdEcho.swift (its Swift test covers this
/// copy too); src/lib/sf-0001-r2-wiring.test.ts (M11) fails on any drift.
enum UploadItemIdEcho {
  /// The plain sentence shown when the init or create answer names another item.
  static let message = "The server answered with a different item. Nothing was uploaded under it."
  /// After a completion "nothing was uploaded" is not true: the bytes went up
  /// under our id, but the answer named another item, so this client does not
  /// count it as uploaded (mobile#259 review M6).
  static let completionMessage = "The server finished this upload under a different item. Beebeeb did not count it as uploaded."
  /// The typed code callers and tests assert on.
  static let errorCode = "server_changed_item_id"

  enum Stage: Equatable {
    case create
    case completion
  }

  /// A `LocalizedError`: `localizedDescription` on an `Error` existential
  /// reaches `errorDescription`, never a plain property (mobile#259 review M4).
  struct Mismatch: LocalizedError, Equatable {
    let code = UploadItemIdEcho.errorCode
    let stage: Stage

    init(stage: Stage = .create) {
      self.stage = stage
    }

    var errorDescription: String? {
      stage == .completion ? UploadItemIdEcho.completionMessage : UploadItemIdEcho.message
    }
  }

  /// Aborts unless `echoed` is exactly the id `chosen` (this client's own).
  static func assertEchoedId(chosen: String, echoed: String?, stage: Stage = .create) throws {
    guard let echoed, echoed == chosen else { throw Mismatch(stage: stage) }
  }
}
