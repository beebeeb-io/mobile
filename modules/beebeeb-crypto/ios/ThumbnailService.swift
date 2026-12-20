import Foundation
import CoreGraphics
import os.log

public actor ThumbnailService {
  public static let shared = ThumbnailService()

  private var state: [FileId: FsmState] = [:]

  private var cache: [CacheKey: URL] = [:]

  private var inFlight: [String: Task<ResolvedThumbnail, Error>] = [:]

  /// Missing-small memory for this session (see `SmallVariantTracker`).
  private var smallTracker = SmallVariantTracker()

  private func inFlightKey(_ fileId: FileId, _ variant: String) -> String { "\(fileId)|\(variant)" }
  private func cancelInFlight(_ fileId: FileId) {
    for variant in ["medium", "small"] {
      let key = inFlightKey(fileId, variant)
      inFlight[key]?.cancel()
      inFlight.removeValue(forKey: key)
    }
  }

  internal var eventEmitter: ThumbnailEventEmitter?

  internal var localIdentifierLookup: ((FileId) -> String?)?

  internal var remoteThumbnailDecryptProvider: ((FileId, Data, Data) async throws -> Data?)?
  internal var apiCredentialsProvider: (() async -> (URL, String)?)?

  private let documentDirectory: URL = {
    FileManager.default.urls(for: .documentDirectory, in: .userDomainMask).first!
  }()

  private let logger = Logger(subsystem: "io.beebeeb.thumbnail", category: "service")

  internal func cacheHit(_ key: CacheKey) -> URL? {
    if let url = cache[key], FileManager.default.fileExists(atPath: url.path) {
      return url
    }
    cache.removeValue(forKey: key)
    return nil
  }

  @discardableResult
  internal func writeCache(_ key: CacheKey, url: URL) -> Bool {
    let current = state[key.fileId] ?? .unresolved
    switch (current, key.source) {
    case (.photoKitResolved, .remote):
      logger.debug("dropped remote cache write for \(key.fileId) — already photoKitResolved")
      return false
    case (.staleLocalId, .photoKit):
      logger.debug("dropped photoKit cache write for \(key.fileId) — staleLocalId")
      return false
    default:
      cache[key] = url
      return true
    }
  }

  internal func setState(_ next: FsmState, for fileId: FileId) {
    state[fileId] = next
  }

  internal func currentState(for fileId: FileId) -> FsmState {
    state[fileId] ?? .unresolved
  }

  internal func diskCacheURL(for fileId: FileId, variant: String = "medium") -> URL? {
    let dir = documentDirectory.appendingPathComponent("beebeeb-thumbnails-v3", isDirectory: true)
    let candidate = dir.appendingPathComponent("\(fileId).\(variant).webp")
    if FileManager.default.fileExists(atPath: candidate.path) {
      return candidate
    }
    let legacy = dir.appendingPathComponent("\(fileId).webp")
    return FileManager.default.fileExists(atPath: legacy.path) ? legacy : nil
  }
}

internal protocol ThumbnailEventEmitter: AnyObject, Sendable {
  func emit(_ name: String, body: [String: Any])
}

extension ThumbnailService {
  public func getThumbnail(
    for fileId: FileId,
    targetSize: CGSize,
    variant: String = "medium"
  ) async throws -> ResolvedThumbnail {
    let variant = variant == "small" ? "small" : "medium"
    let flightKey = inFlightKey(fileId, variant)
    RuntimeTrace.event("thumbnail.native.request", [
      "fileId": fileId,
      "targetWidth": Int(targetSize.width),
      "targetHeight": Int(targetSize.height),
      "state": String(describing: currentState(for: fileId))
    ])
    if let pending = inFlight[flightKey] {
      RuntimeTrace.event("thumbnail.native.join_inflight", ["fileId": fileId])
      return try await pending.value
    }

    let task: Task<ResolvedThumbnail, Error> = Task { [weak self] in
      guard let self else { throw ThumbnailServiceError.cancelled }
      try Task.checkCancellation()
      return try await self.resolve(fileId: fileId, targetSize: targetSize, variant: variant)
    }
    inFlight[flightKey] = task
    defer { inFlight[flightKey] = nil }

    do {
      let resolved = try await task.value
      RuntimeTrace.event("thumbnail.native.resolved", [
        "fileId": fileId,
        "source": resolved.source.rawValue
      ])
      return resolved
    } catch is CancellationError {
      RuntimeTrace.event("thumbnail.native.cancelled", ["fileId": fileId])
      throw ThumbnailServiceError.cancelled
    } catch {
      RuntimeTrace.event("thumbnail.native.failed", [
        "fileId": fileId,
        "error": error.localizedDescription
      ])
      throw error
    }
  }

  fileprivate func resolve(
    fileId: FileId,
    targetSize: CGSize,
    variant: String
  ) async throws -> ResolvedThumbnail {
    let localId = localIdentifierLookup?(fileId) ?? nil
    RuntimeTrace.event("thumbnail.native.resolve.start", [
      "fileId": fileId,
      "hasLocalIdentifier": localId != nil
    ])

    if let localId {
      let photoKitKey = CacheKey(fileId: fileId, source: .photoKit)
      if let hit = cacheHit(photoKitKey) {
        setState(.photoKitResolved(hit), for: fileId)
        RuntimeTrace.event("thumbnail.native.cache_hit", [
          "fileId": fileId,
          "source": "photoKitMemory"
        ])
        return ResolvedThumbnail(fileURL: hit, source: .photoKit)
      }

      setState(.photoKitPending, for: fileId)
      RuntimeTrace.event("thumbnail.native.photokit.request", [
        "fileId": fileId,
        "localIdentifier": localId
      ])
      let result = await PhotoKitResolver.shared.requestImage(
        fileId: fileId,
        localIdentifier: localId,
        targetSize: targetSize
      )
      try Task.checkCancellation()

      switch result {
      case .success(let url):
        writeCache(photoKitKey, url: url)
        setState(.photoKitResolved(url), for: fileId)
        RuntimeTrace.event("thumbnail.native.photokit.success", ["fileId": fileId])
        return ResolvedThumbnail(fileURL: url, source: .photoKit)

      case .notFound:
        RuntimeTrace.event("thumbnail.native.photokit.not_found", ["fileId": fileId])
        try await handleStaleLocalId(fileId: fileId)

      case .error(let message):
        RuntimeTrace.event("thumbnail.native.photokit.failed", [
          "fileId": fileId,
          "error": message
        ])
        logger.warning("PhotoKit transient failure for \(fileId): \(message)")
      }
    }

    RuntimeTrace.event("thumbnail.native.remote_fallback", ["fileId": fileId])
    return try await resolveRemote(fileId: fileId, variant: variant)
  }
}

extension ThumbnailService {
  fileprivate func handleStaleLocalId(fileId: FileId) async throws {
    setState(.staleLocalId, for: fileId)
    cache.removeValue(forKey: CacheKey(fileId: fileId, source: .photoKit))
    RuntimeTrace.event("thumbnail.native.stale_local_identifier", ["fileId": fileId])
    logger.notice("STALE_LOCALID for \(fileId) — emitting onAssociationCleared")
    eventEmitter?.emit("onAssociationCleared", body: [
      "fileId": fileId,
    ])
  }
}

extension ThumbnailService {
  /// Remote (encrypted) thumbnail for a file. A cached variant at least as large as
  /// the one requested is always preferred, so a cell that already has medium is
  /// never downgraded. Only a real download picks by `variant`; when the server has
  /// no small variant the request falls back to medium without surfacing an error.
  fileprivate func resolveRemote(
    fileId: FileId,
    variant: String
  ) async throws -> ResolvedThumbnail {
    let cachedOrder = variant == "small" ? ["medium", "small"] : ["medium"]
    for cachedVariant in cachedOrder {
      let remoteKey = CacheKey(fileId: fileId, source: .remote, variant: cachedVariant)
      if let memHit = cacheHit(remoteKey) {
        setState(.remoteResolved(memHit), for: fileId)
        RuntimeTrace.event("thumbnail.native.cache_hit", [
          "fileId": fileId,
          "source": "remoteMemory"
        ])
        return ResolvedThumbnail(fileURL: memHit, source: .remote)
      }
      if let diskHit = diskCacheURL(for: fileId, variant: cachedVariant) {
        writeCache(remoteKey, url: diskHit)
        setState(.remoteResolved(diskHit), for: fileId)
        RuntimeTrace.event("thumbnail.native.cache_hit", [
          "fileId": fileId,
          "source": "remoteDisk"
        ])
        return ResolvedThumbnail(fileURL: diskHit, source: .cache)
      }
    }

    if variant == "small", smallTracker.shouldTry(fileId) {
      do {
        if let small = try await fetchRemote(fileId: fileId, variant: "small") {
          smallTracker.record(.hit, fileId: fileId)
          return small
        }
        smallTracker.record(.missing, fileId: fileId)
        RuntimeTrace.event("thumbnail.native.remote.small_missing_fallback", ["fileId": fileId])
      } catch ThumbnailServiceError.cancelled {
        throw ThumbnailServiceError.cancelled
      } catch is CancellationError {
        throw ThumbnailServiceError.cancelled
      } catch {
        // 429, 5xx, network or decrypt trouble on small: medium may still work, and
        // this says nothing about whether small exists, so it is not counted as a miss.
        smallTracker.record(.transient, fileId: fileId)
        RuntimeTrace.event("thumbnail.native.remote.small_transient_fallback", ["fileId": fileId])
      }
    }
    guard let medium = try await fetchRemote(fileId: fileId, variant: "medium") else {
      throw ThumbnailServiceError.remoteUnavailable
    }
    return medium
  }

  /// Download, decrypt and store one variant. Returns nil only when a non-medium
  /// variant does not exist on the server (404) so the caller can fall back.
  fileprivate func fetchRemote(
    fileId: FileId,
    variant: String
  ) async throws -> ResolvedThumbnail? {
    let remoteKey = CacheKey(fileId: fileId, source: .remote, variant: variant)
    setState(.remotePending, for: fileId)
    RuntimeTrace.event("thumbnail.native.remote.request", ["fileId": fileId])
    try Task.checkCancellation()

    guard let credentialsProvider = apiCredentialsProvider,
          let credentials = await credentialsProvider() else {
      setState(.remoteFailed(category: .unknown), for: fileId)
      RuntimeTrace.event("thumbnail.native.remote.missing_credentials", ["fileId": fileId])
      throw ThumbnailServiceError.remoteUnavailable
    }
    let (baseURL, sessionToken) = credentials

    let thumbnailURL = baseURL.appendingPathComponent("api/v1/files/\(fileId)/thumbnail" + (variant == "medium" ? "" : "/\(variant)"))
    var request = URLRequest(url: thumbnailURL)
    ProvenanceHeaders.apply(to: &request)
    request.httpMethod = "GET"
    request.setValue("Bearer \(sessionToken)", forHTTPHeaderField: "Authorization")

    let (data, response): (Data, URLResponse)
    do {
      (data, response) = try await URLSession.shared.data(for: request)
    } catch is CancellationError {
      RuntimeTrace.event("thumbnail.native.remote.cancelled", ["fileId": fileId])
      throw ThumbnailServiceError.cancelled
    } catch {
      setState(.remoteFailed(category: .network5xx), for: fileId)
      RuntimeTrace.event("thumbnail.native.remote.network_failed", [
        "fileId": fileId,
        "error": error.localizedDescription
      ])
      throw ThumbnailServiceError.remoteUnavailable
    }
    try Task.checkCancellation()

    guard let http = response as? HTTPURLResponse else {
      setState(.remoteFailed(category: .network5xx), for: fileId)
      RuntimeTrace.event("thumbnail.native.remote.invalid_response", ["fileId": fileId])
      throw ThumbnailServiceError.remoteUnavailable
    }
    RuntimeTrace.event("thumbnail.native.remote.http", [
      "fileId": fileId,
      "status": http.statusCode,
      "bytes": data.count
    ])
    if http.statusCode == 404 {
      if variant != "medium" { return nil }
      setState(.remoteFailed(category: .unknown), for: fileId)
      throw ThumbnailServiceError.remoteUnavailable
    }
    if http.statusCode == 429 {
      setState(.remoteFailed(category: .network429), for: fileId)
      throw ThumbnailServiceError.remoteUnavailable
    }
    if !(200..<300).contains(http.statusCode) {
      setState(.remoteFailed(category: .network5xx), for: fileId)
      throw ThumbnailServiceError.remoteUnavailable
    }
    guard data.count >= 13 else {
      setState(.remoteFailed(category: .decryptFailed), for: fileId)
      RuntimeTrace.event("thumbnail.native.remote.too_small", [
        "fileId": fileId,
        "bytes": data.count
      ])
      throw ThumbnailServiceError.decryptFailed
    }
    if data.count >= 3, data[0] == 0xFF, data[1] == 0xD8, data[2] == 0xFF {
      setState(.remoteFailed(category: .decryptFailed), for: fileId)
      RuntimeTrace.event("thumbnail.native.remote.legacy_plain_jpeg", ["fileId": fileId])
      throw ThumbnailServiceError.decryptFailed
    }
    let nonce = data.prefix(12)
    let ciphertext = data.dropFirst(12)

    guard let decryptProvider = remoteThumbnailDecryptProvider else {
      setState(.remoteFailed(category: .decryptFailed), for: fileId)
      RuntimeTrace.event("thumbnail.native.remote.missing_file_key", ["fileId": fileId])
      throw ThumbnailServiceError.decryptFailed
    }
    let plaintext: Data
    do {
      guard let decrypted = try await decryptProvider(fileId, Data(nonce), Data(ciphertext)) else {
        setState(.remoteFailed(category: .decryptFailed), for: fileId)
        RuntimeTrace.event("thumbnail.native.remote.missing_file_key", ["fileId": fileId])
        throw ThumbnailServiceError.decryptFailed
      }
      plaintext = decrypted
    } catch {
      setState(.remoteFailed(category: .decryptFailed), for: fileId)
      RuntimeTrace.event("thumbnail.native.remote.decrypt_failed", [
        "fileId": fileId,
        "error": error.localizedDescription
      ])
      throw ThumbnailServiceError.decryptFailed
    }

    let outDir = documentDirectory.appendingPathComponent("beebeeb-thumbnails-v3", isDirectory: true)
    try? FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
    PlaintextStorageProtection.protect(outDir)
    let outURL = outDir.appendingPathComponent("\(fileId).\(variant).webp")
    do {
      try plaintext.write(to: outURL, options: .atomic)
    } catch {
      setState(.remoteFailed(category: .unknown), for: fileId)
      RuntimeTrace.event("thumbnail.native.remote.write_failed", [
        "fileId": fileId,
        "error": error.localizedDescription
      ])
      throw ThumbnailServiceError.ioFailure(error.localizedDescription)
    }

    writeCache(remoteKey, url: outURL)
    setState(.remoteResolved(outURL), for: fileId)
    eventEmitter?.emit("onThumbnailReady", body: [
      "fileId": fileId,
      "source": "remote",
      "uri": outURL.absoluteString,
    ])
    RuntimeTrace.event("thumbnail.native.remote.ready", [
      "fileId": fileId,
      "bytes": plaintext.count
    ])
    return ResolvedThumbnail(fileURL: outURL, source: .remote)
  }
}

extension ThumbnailService {
  public struct RegenResult: Sendable {
    public let fileId: FileId
    public let success: Bool
    public let category: ThumbnailErrorCategory?
    public let stageTimings: [String: Int]
    public let bytesUploaded: Int
  }

  /// Parse a quality preset string like "w768q082" into (width, quality).
  public static func parseQualityPreset(_ s: String) -> (width: Int, quality: Float) {
    let regex = try? NSRegularExpression(pattern: "^w(\\d{3,4})q(\\d{2,3})$")
    let range = NSRange(s.startIndex..., in: s)
    guard let m = regex?.firstMatch(in: s, options: [], range: range), m.numberOfRanges == 3,
          let wR = Range(m.range(at: 1), in: s), let qR = Range(m.range(at: 2), in: s),
          let w = Int(s[wR]), let q = Int(s[qR]) else {
      return (768, 0.35)
    }
    return (w, Float(q) / 100.0)
  }

  /// Full regeneration pipeline: PhotoKit fetch -> resize+WebP encode -> encrypt -> PUT upload.
  /// Called by ThumbnailWorkerPool for each queued file.
  public func regenerateThumbnail(fileId: String, qualityPreset: String) async throws -> RegenResult {
    var stages: [String: Int] = [:]

    // Stage 1: PhotoKit — resolve local identifier and fetch full image
    let stagePhotoKitStart = Date()
    guard let localId = localIdentifierLookup?(fileId) else {
      throw NSError(domain: "BeebeebPhotoKit", code: 404,
                    userInfo: [NSLocalizedDescriptionKey: "no local identifier mapping for fileId"])
    }
    // `qualityPreset` is retained on the queue/bridge signature, but the medium
    // policy is fixed (768px, ≤100 KB target / ≤128 KB cap — task 0552), so the
    // shared ladder below is authoritative rather than a free-floating quality.
    // Repair is a deliberate user action — allow PhotoKit to fetch iCloud-
    // offloaded originals over the network so optimized-storage photos don't
    // fail non-retriably (task 0883).
    let img = try await PhotoKitResolver.shared.requestFullImage(
      localIdentifier: localId, allowNetworkAccess: true)
    stages["photoKit"] = Int(Date().timeIntervalSince(stagePhotoKitStart) * 1000)

    // Stage 2: Resize + WebP encode via the SHARED ladder (the same path the
    // backup engine uses). The ladder degrades quality to fit the medium cap by
    // construction. The old single-quality encode produced ~80-120 KB thumbnails
    // that ALWAYS blew the stale 64 KB self-check below, so every "Improve
    // thumbnail quality" regeneration failed permanently (task 0553).
    let stageResizeStart = Date()
    guard let resized = ThumbnailGenerator.generate(from: img, config: .medium) else {
      throw NSError(domain: "BeebeebThumbnailGen", code: 422,
                    userInfo: [NSLocalizedDescriptionKey: "thumbnail encode produced no output"])
    }
    stages["resize"] = Int(Date().timeIntervalSince(stageResizeStart) * 1000)

    // Stage 3: Encrypt
    let stageEncryptStart = Date()
    let recordedPin = try await ThumbnailEncryptUpload.fetchRecordedPin(fileId: fileId)
    let encrypted = try await ThumbnailEncryptUpload.encryptThumbnail(
      fileId: fileId,
      plaintext: resized,
      recordedPin: recordedPin
    )
    stages["encrypt"] = Int(Date().timeIntervalSince(stageEncryptStart) * 1000)
    // Guard against the server's medium cap (MAX_ENCRYPTED_THUMBNAIL_BYTES = 128 KB).
    // The ladder already keeps us under this — it is no longer the gate that
    // silently killed every regen (was a hardcoded 64 KB, half the real limit).
    if encrypted.count > ThumbnailGenerator.Config.medium.maxBytes + 28 {
      throw NSError(domain: "BeebeebThumbnailGen", code: 413,
                    userInfo: [NSLocalizedDescriptionKey: "encrypted thumb exceeds medium cap"])
    }

    // Stage 4: Upload
    let stageUploadStart = Date()
    try await ThumbnailEncryptUpload.put(fileId: fileId, ciphertext: encrypted)
    stages["upload"] = Int(Date().timeIntervalSince(stageUploadStart) * 1000)

    // Invalidate cache so next getThumbnail fetches the new version
    invalidateCacheEntries(fileId: fileId)

    return RegenResult(
      fileId: fileId, success: true, category: nil,
      stageTimings: stages, bytesUploaded: encrypted.count
    )
  }

  /// Legacy overload kept for the existing Expo module bridge signature.
  public func regenerateThumbnail(
    for fileId: FileId,
    quality: ThumbnailQuality
  ) async throws -> RegenResult {
    let preset: String
    switch quality {
    case .continuous(let width, let jpegQuality):
      let q = Int(round(jpegQuality * 100))
      preset = "w\(width)q\(String(format: "%03d", q))"
    }
    return try await regenerateThumbnail(fileId: fileId, qualityPreset: preset)
  }

  func invalidateCacheEntries(fileId: String) {
    removeRemoteCache(fileId)
    smallTracker.forget(fileId)
  }

  private func removeRemoteCache(_ fileId: FileId) {
    for variant in ["medium", "small"] {
      cache.removeValue(forKey: CacheKey(fileId: fileId, source: .remote, variant: variant))
    }
  }
}

extension ThumbnailService {
  public func cancelPhotoKitRequest(for fileId: FileId) async {
    RuntimeTrace.event("thumbnail.native.cancel_request", ["fileId": fileId])
    cancelInFlight(fileId)
    await PhotoKitResolver.shared.cancelInFlight(for: fileId)
  }

  public func forgetFile(_ fileId: FileId) {
    state.removeValue(forKey: fileId)
    cache.removeValue(forKey: CacheKey(fileId: fileId, source: .photoKit))
    removeRemoteCache(fileId)
    smallTracker.forget(fileId)
    cancelInFlight(fileId)
  }

  /// 0817 — bulk-invalidate the in-memory cache + FSM state for files whose
  /// remote copy no longer exists (server reconcile). Mirrors `forgetFile` for a
  /// batch so a cache hit can't keep serving a stale thumbnail for a deleted
  /// file. The on-disk webp cache is pruned on the JS side.
  public func invalidateCacheEntries(_ fileIds: [FileId]) {
    for fileId in fileIds {
      forgetFile(fileId)
    }
  }
}
