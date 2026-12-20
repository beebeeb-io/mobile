import ExpoModulesCore
import Foundation

// MARK: - Version-commitment bridge, iOS side (client-version-commitment epic 07)
//
// "Interfaces / Mobile bridge": seven calls, all by vault handle id. Native resolves the item key
// itself (`SharedKeyOps.fileKey`: owned and shared items alike); no key crosses the bridge.
// Every write goes through core's key-based writers; the name is sealed with the version the
// encryptor wrote into frame 0, the pin and previous counter come from the name the item has now.
// An unreadable current name rejects with ERR_VERSION_UNREADABLE and is never sealed plain.

/// JS-visible rejection (`code` = ERR_VERSION_UNREADABLE, the message carries it too).
final class VersionUnreadableException: Exception, @unchecked Sendable {
  static let errorCode = "ERR_VERSION_UNREADABLE"
  override var code: String { Self.errorCode }
  override var reason: String { "\(Self.errorCode): the current version of this file could not be read" }
}

enum VersionSealError: LocalizedError {
  case unknownEncryptor
  case wrongState(String)
  var errorDescription: String? {
    switch self {
    case .unknownEncryptor: return "ERR_VERSION_ENCRYPTOR: unknown or released upload encryptor"
    case .wrongState(let why): return "ERR_VERSION_ENCRYPTOR: \(why)"
    }
  }
}

/// What the current sealed name says about the item: the pin new frames must follow and the counter
/// the next version follows. Nil name = a new item (default pin, no previous counter).
struct CurrentVersion: Equatable {
  let pin: UInt8?
  let previousCounter: UInt64?
}

private func versionInputURL(_ uri: String) -> URL {
  if let url = URL(string: uri), url.isFileURL { return url }
  return URL(fileURLWithPath: uri)
}

enum VersionSealBridge {
  /// Core's mobile profile (the profile `NativeManualUploader` plans with).
  static let chunkProfile = "mobile"

  /// Reads the current name; any failure is the unreadable-name rejection, never a plain seal.
  static func readCurrent(key: FileKeyHandle, currentNameEncrypted: String?) throws -> CurrentVersion {
    guard let name = currentNameEncrypted else { return CurrentVersion(pin: nil, previousCounter: nil) }
    do {
      let meta = try key.decryptFileMetadata(nameEncrypted: name)
      return CurrentVersion(pin: meta.chunkFormat, previousCounter: meta.versionCounter)
    } catch {
      throw VersionUnreadableException()
    }
  }

  static func sealRenameName(master: MasterKeyHandle, fileId: String, currentNameEncrypted: String,
                             newName: String, mime: String?) throws -> String {
    let key = try SharedKeyOps.fileKey(master: master, fileId: fileId)
    _ = try readCurrent(key: key, currentNameEncrypted: currentNameEncrypted)
    return try key.encryptNameCarryingVersion(filename: newName, mimeType: mime, currentNameEncrypted: currentNameEncrypted)
  }

  /// Sealed for the pin the name records.
  static func sealThumbnail(master: MasterKeyHandle, fileId: String, nameEncrypted: String,
                            plaintext: Data) throws -> Data {
    let key = try SharedKeyOps.fileKey(master: master, fileId: fileId)
    let current = try readCurrent(key: key, currentNameEncrypted: nameEncrypted)
    return try key.encryptThumbnailFor(plaintext: plaintext, recordedPin: current.pin ?? 0)
  }

  static func open(master: MasterKeyHandle, args: [String: Any],
                   registry: VersionEncryptorRegistry = .shared) throws -> [String: Any] {
    func number(_ key: String) -> Double? {
      if let v = args[key] as? Double { return v }
      if let v = args[key] as? Int { return Double(v) }
      if let v = args[key] as? NSNumber { return v.doubleValue }
      return nil
    }
    guard let fileId = args["fileId"] as? String, !fileId.isEmpty, let size = number("fileSize"), size >= 0 else {
      throw VersionSealError.wrongState("openUploadEncryptor needs fileId and fileSize")
    }
    let currentName = args["currentNameEncrypted"] as? String
    let inputUri = args["inputUri"] as? String
    let key = try SharedKeyOps.fileKey(master: master, fileId: fileId)
    let current = try readCurrent(key: key, currentNameEncrypted: currentName)
    let encryptor: ChunkEncryptorHandle
    let plan: ChunkPlanResult
    var frameZero: EncryptedChunkDto?
    if let inputUri, !inputUri.isEmpty {
      let path = versionInputURL(inputUri).path
      let attrs = try FileManager.default.attributesOfItem(atPath: path)
      let actual = (attrs[.size] as? NSNumber)?.uint64Value ?? 0
      plan = try planChunks(fileSizeBytes: actual, profile: chunkProfile)
      encryptor = try ChunkEncryptorHandle.fromFileWithFileKey(
        fileKey: key, fileId: fileId, inputPath: path, chunkSizeBytes: plan.chunkSizeBytes)
    } else {
      plan = try planChunks(fileSizeBytes: UInt64(size), profile: chunkProfile)
      encryptor = try ChunkEncryptorHandle.forPushWithFileKey(
        fileKey: key, fileId: fileId, fileSize: UInt64(size), chunkSizeBytes: plan.chunkSizeBytes)
    }
    // A replacement follows the pin its current name records, before the first frame.
    if let pin = current.pin { try encryptor.applyRecordedPin(recordedPin: pin) }
    let isFile = inputUri?.isEmpty == false
    if isFile { frameZero = try encryptor.nextChunk() }   // kept until the uploader takes it
    let entry = VersionEncryptorEntry(
      encryptor: encryptor, key: key, currentNameEncrypted: currentName,
      previousCounter: current.previousCounter, chunkSizeBytes: plan.chunkSizeBytes,
      chunkCount: plan.chunkCount, readsFile: isFile, frameZero: frameZero)
    if frameZero != nil { try entry.recordCommitment() }
    let id = registry.add(entry)
    return ["encryptorId": id, "chunkSizeBytes": Double(plan.chunkSizeBytes), "chunkCount": Double(plan.chunkCount)]
  }

  static func pushChunk(encryptorId: String, plaintext: Data,
                        registry: VersionEncryptorRegistry = .shared) throws -> Data {
    let entry = try registry.entry(encryptorId)
    return try entry.push(plaintext)
  }

  static func sealName(encryptorId: String, newName: String, mime: String?, extrasJson: String? = nil,
                       registry: VersionEncryptorRegistry = .shared) throws -> String {
    try registry.entry(encryptorId).sealName(newName, mime: mime, extrasJson: extrasJson)
  }

  static func finish(encryptorId: String, registry: VersionEncryptorRegistry = .shared) throws {
    try registry.entry(encryptorId).finish()
  }

  static func release(encryptorId: String, registry: VersionEncryptorRegistry = .shared) {
    registry.release(encryptorId)
  }
}

/// One open upload encryptor. Frame 0 fixes the version id; the commitment is recorded then, so the
/// successor name can still be sealed after `finish` consumed the core encryptor.
final class VersionEncryptorEntry: @unchecked Sendable {
  let key: FileKeyHandle
  let currentNameEncrypted: String?
  let previousCounter: UInt64?
  let chunkSizeBytes: UInt64
  let chunkCount: UInt64
  let readsFile: Bool
  private let encryptor: ChunkEncryptorHandle
  private let lock = NSLock()
  private var frameZero: EncryptedChunkDto?
  private var commitment: VersionCommitmentDto?
  private var finished = false

  init(encryptor: ChunkEncryptorHandle, key: FileKeyHandle, currentNameEncrypted: String?, previousCounter: UInt64?,
       chunkSizeBytes: UInt64, chunkCount: UInt64, readsFile: Bool, frameZero: EncryptedChunkDto?) {
    self.encryptor = encryptor; self.key = key; self.currentNameEncrypted = currentNameEncrypted
    self.previousCounter = previousCounter; self.chunkSizeBytes = chunkSizeBytes; self.chunkCount = chunkCount
    self.readsFile = readsFile; self.frameZero = frameZero
  }

  /// Call right after frame 0 was emitted.
  func recordCommitment() throws {
    lock.lock(); defer { lock.unlock() }
    if commitment == nil { commitment = try encryptor.versionCommitment(previousCounter: previousCounter) }
  }

  /// JS path: one frame. The first one fixes the version.
  func push(_ plaintext: Data) throws -> Data {
    lock.lock(); defer { lock.unlock() }
    guard !readsFile else { throw VersionSealError.wrongState("this encryptor reads its own file") }
    guard !finished else { throw VersionSealError.wrongState("encryptor already finished") }
    let frame = try encryptor.pushChunk(plaintext: plaintext)
    if commitment == nil { commitment = try encryptor.versionCommitment(previousCounter: previousCounter) }
    return frame.data
  }

  /// File path: frame 0 is held from open until the uploader takes it, exactly once.
  func takeFrameZero() throws -> EncryptedChunkDto {
    lock.lock(); defer { lock.unlock() }
    guard readsFile, let frame = frameZero else { throw VersionSealError.wrongState("frame 0 is not available") }
    frameZero = nil
    return frame
  }

  func expectedTotalCiphertext() throws -> UInt64 {
    lock.lock(); defer { lock.unlock() }
    return try encryptor.expectedTotalCiphertext()
  }

  func nextChunk() throws -> EncryptedChunkDto? {
    lock.lock(); defer { lock.unlock() }
    guard readsFile, !finished else { throw VersionSealError.wrongState("encryptor is not readable") }
    return try encryptor.nextChunk()
  }

  func sealName(_ name: String, mime: String?, extrasJson: String? = nil) throws -> String {
    lock.lock(); defer { lock.unlock() }
    guard let commitment else { throw VersionSealError.wrongState("frame 0 has not been written yet") }
    return try key.encryptNameForNextVersion(
      filename: name, mimeType: mime, currentNameEncrypted: currentNameEncrypted,
      versionId: commitment.versionId, versionCounter: commitment.versionCounter,
      extrasJson: extrasJson)
  }

  /// Integrity guard; a second call is a no-op.
  func finish() throws {
    lock.lock(); defer { lock.unlock() }
    guard !finished else { return }
    _ = try encryptor.finish()
    finished = true
  }
}

/// `encryptorId` -> encryptor. Cleared on lock and sign-out.
final class VersionEncryptorRegistry: @unchecked Sendable {
  static let shared = VersionEncryptorRegistry()
  private let lock = NSLock()
  private var entries: [String: VersionEncryptorEntry] = [:]

  func add(_ entry: VersionEncryptorEntry) -> String {
    let id = UUID().uuidString.lowercased()
    lock.lock(); entries[id] = entry; lock.unlock()
    return id
  }
  func entry(_ id: String) throws -> VersionEncryptorEntry {
    lock.lock(); defer { lock.unlock() }
    guard let entry = entries[id] else { throw VersionSealError.unknownEncryptor }
    return entry
  }
  /// Idempotent.
  func release(_ id: String) { lock.lock(); entries.removeValue(forKey: id); lock.unlock() }
  func releaseAll() { lock.lock(); entries.removeAll(); lock.unlock() }
  var count: Int { lock.lock(); defer { lock.unlock() }; return entries.count }
}
