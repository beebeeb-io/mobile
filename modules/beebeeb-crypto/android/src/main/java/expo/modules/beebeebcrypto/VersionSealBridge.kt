package expo.modules.beebeebcrypto

import expo.modules.kotlin.exception.CodedException
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import uniffi.beebeeb_uniffi.ChunkEncryptorHandle
import uniffi.beebeeb_uniffi.EncryptedChunkDto
import uniffi.beebeeb_uniffi.FileKeyHandle
import uniffi.beebeeb_uniffi.MasterKeyHandle
import uniffi.beebeeb_uniffi.VersionCommitmentDto
import uniffi.beebeeb_uniffi.planChunks

// Version-commitment bridge, Android side (client-version-commitment epic 28; iOS twin: VersionSealBridge.swift).
//
// "Interfaces / Mobile bridge": seven calls, all by vault handle id. Native resolves the item key itself
// (SharedKeyOps.fileKey: owned and shared items alike); no key crosses the bridge. Every write goes through
// core's key-based writers; the name is sealed with the version the encryptor wrote into frame 0, the pin and
// previous counter come from the name the item has now. An unreadable current name rejects with
// ERR_VERSION_UNREADABLE and is never sealed plain.

internal class VersionUnreadableException : CodedException(
  code = ERROR_CODE,
  message = "$ERROR_CODE: the current version of this file could not be read",
  cause = null,
) {
  companion object { const val ERROR_CODE = "ERR_VERSION_UNREADABLE" }
}

internal class VersionSealException(why: String) :
  CodedException("ERR_VERSION_ENCRYPTOR", "ERR_VERSION_ENCRYPTOR: $why", null) {
  companion object {
    fun unknownEncryptor() = VersionSealException("unknown or released upload encryptor")
  }
}

/** What the current sealed name says: the pin new frames follow and the counter the next version follows. */
internal data class CurrentVersion(val pin: UByte?, val previousCounter: ULong?)

internal object VersionSealBridge {
  /** Core's mobile profile (the profile NativeManualUploader plans with). */
  const val CHUNK_PROFILE = "mobile"

  private fun inputPath(uri: String): String =
    try { android.net.Uri.parse(uri).path ?: uri.removePrefix("file://") } catch (_: Exception) { uri.removePrefix("file://") }

  /** Reads the current name; any failure is the unreadable-name rejection, never a plain seal. */
  fun readCurrent(key: FileKeyHandle, currentNameEncrypted: String?): CurrentVersion {
    if (currentNameEncrypted == null) return CurrentVersion(null, null)
    return try {
      val meta = key.decryptFileMetadata(currentNameEncrypted)
      CurrentVersion(meta.chunkFormat, meta.versionCounter)
    } catch (e: Exception) {
      throw VersionUnreadableException()
    }
  }

  fun sealRenameName(master: MasterKeyHandle, fileId: String, currentNameEncrypted: String,
                     newName: String, mime: String?): String {
    val key = SharedKeyOps.fileKey(master, fileId)
    readCurrent(key, currentNameEncrypted)
    return key.encryptNameCarryingVersion(newName, mime, currentNameEncrypted)
  }

  /** Sealed for the pin the name records. */
  fun sealThumbnail(master: MasterKeyHandle, fileId: String, nameEncrypted: String, plaintext: ByteArray): ByteArray {
    val key = SharedKeyOps.fileKey(master, fileId)
    val current = readCurrent(key, nameEncrypted)
    return key.encryptThumbnailFor(plaintext, current.pin ?: 0u)
  }

  fun open(master: MasterKeyHandle, args: Map<String, Any?>,
           registry: VersionEncryptorRegistry = VersionEncryptorRegistry.shared): Map<String, Any?> {
    val fileId = (args["fileId"] as? String)?.takeIf { it.isNotEmpty() }
    val size = (args["fileSize"] as? Number)?.toDouble()?.takeIf { it >= 0 }
    if (fileId == null || size == null) throw VersionSealException("openUploadEncryptor needs fileId and fileSize")
    val currentName = args["currentNameEncrypted"] as? String
    val inputUri = (args["inputUri"] as? String)?.takeIf { it.isNotEmpty() }
    val key = SharedKeyOps.fileKey(master, fileId)
    val current = readCurrent(key, currentName)
    val plan: uniffi.beebeeb_uniffi.ChunkPlanResult
    val encryptor: ChunkEncryptorHandle
    if (inputUri != null) {
      val path = inputPath(inputUri)
      plan = planChunks(File(path).length().toULong(), CHUNK_PROFILE)
      encryptor = ChunkEncryptorHandle.fromFileWithFileKey(key, fileId, path, plan.chunkSizeBytes)
    } else {
      plan = planChunks(size.toLong().toULong(), CHUNK_PROFILE)
      encryptor = ChunkEncryptorHandle.forPushWithFileKey(key, fileId, size.toLong().toULong(), plan.chunkSizeBytes)
    }
    val entry = try {
      // A replacement follows the pin its current name records, before the first frame.
      current.pin?.let { encryptor.applyRecordedPin(it) }
      val isFile = inputUri != null
      val frameZero: EncryptedChunkDto? = if (isFile) encryptor.nextChunk() else null // kept until the uploader takes it
      VersionEncryptorEntry(encryptor, key, currentName, current.previousCounter,
        plan.chunkSizeBytes, plan.chunkCount, isFile, frameZero).also { if (frameZero != null) it.recordCommitment() }
    } catch (t: Throwable) {
      runCatching { encryptor.close() }
      throw t
    }
    val id = registry.add(entry)
    return mapOf(
      "encryptorId" to id,
      "chunkSizeBytes" to plan.chunkSizeBytes.toLong().toDouble(),
      "chunkCount" to plan.chunkCount.toLong().toDouble(),
    )
  }

  fun pushChunk(encryptorId: String, plaintext: ByteArray,
                registry: VersionEncryptorRegistry = VersionEncryptorRegistry.shared): ByteArray =
    registry.entry(encryptorId).push(plaintext)

  fun sealName(encryptorId: String, newName: String, mime: String?, extrasJson: String? = null,
               registry: VersionEncryptorRegistry = VersionEncryptorRegistry.shared): String =
    registry.entry(encryptorId).sealName(newName, mime, extrasJson)

  fun finish(encryptorId: String, registry: VersionEncryptorRegistry = VersionEncryptorRegistry.shared) {
    registry.entry(encryptorId).finish()
  }

  fun release(encryptorId: String, registry: VersionEncryptorRegistry = VersionEncryptorRegistry.shared) {
    registry.release(encryptorId)
  }
}

/**
 * One open upload encryptor. Frame 0 fixes the version id; the commitment is recorded then, so the
 * successor name can still be sealed after finish consumed the core encryptor.
 */
internal class VersionEncryptorEntry(
  private val encryptor: ChunkEncryptorHandle,
  private val key: FileKeyHandle,
  val currentNameEncrypted: String?,
  val previousCounter: ULong?,
  val chunkSizeBytes: ULong,
  val chunkCount: ULong,
  val readsFile: Boolean,
  private var frameZero: EncryptedChunkDto?,
) {
  private val lock = Any()
  private var commitment: VersionCommitmentDto? = null
  private var finished = false

  /** Call right after frame 0 was emitted. */
  fun recordCommitment() = synchronized(lock) {
    if (commitment == null) commitment = encryptor.versionCommitment(previousCounter)
  }

  /** JS path: one frame. The first one fixes the version. */
  fun push(plaintext: ByteArray): ByteArray = synchronized(lock) {
    if (readsFile) throw VersionSealException("this encryptor reads its own file")
    if (finished) throw VersionSealException("encryptor already finished")
    val frame = encryptor.pushChunk(plaintext)
    if (commitment == null) commitment = encryptor.versionCommitment(previousCounter)
    frame.data
  }

  /** File path: frame 0 is held from open until the uploader takes it, exactly once. */
  fun takeFrameZero(): EncryptedChunkDto = synchronized(lock) {
    val frame = frameZero
    if (!readsFile || frame == null) throw VersionSealException("frame 0 is not available")
    frameZero = null
    frame
  }

  fun expectedTotalCiphertext(): ULong = synchronized(lock) { encryptor.expectedTotalCiphertext() }

  fun nextChunk(): EncryptedChunkDto? = synchronized(lock) {
    if (!readsFile || finished) throw VersionSealException("encryptor is not readable")
    encryptor.nextChunk()
  }

  // extrasJson is accepted (the JS call sends 4 args) but NOT yet sealed: the vendored Android uniffi binding still has the
  // 5-argument encryptNameForNextVersion. Pass it once the Android binding is re-vendored from core 7c629f05.
  @Suppress("UNUSED_PARAMETER")
  fun sealName(name: String, mime: String?, extrasJson: String? = null): String = synchronized(lock) {
    val c = commitment ?: throw VersionSealException("frame 0 has not been written yet")
    key.encryptNameForNextVersion(name, mime, currentNameEncrypted, c.versionId, c.versionCounter)
  }

  /** Integrity guard; a second call is a no-op. */
  fun finish() = synchronized(lock) {
    if (!finished) {
      encryptor.finish()
      finished = true
    }
  }

  fun close() = synchronized(lock) { runCatching { encryptor.close() } }
}

/** encryptorId -> encryptor. Cleared on lock and sign-out. */
internal class VersionEncryptorRegistry {
  companion object { val shared = VersionEncryptorRegistry() }

  private val entries = ConcurrentHashMap<String, VersionEncryptorEntry>()

  fun add(entry: VersionEncryptorEntry): String {
    val id = UUID.randomUUID().toString().lowercase()
    entries[id] = entry
    return id
  }

  fun entry(id: String): VersionEncryptorEntry = entries[id] ?: throw VersionSealException.unknownEncryptor()

  /** Idempotent. */
  fun release(id: String) { entries.remove(id)?.close() }

  fun releaseAll() {
    val ids = entries.keys.toList()
    ids.forEach { release(it) }
  }

  val count: Int get() = entries.size
}
