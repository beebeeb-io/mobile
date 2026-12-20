import { accountEpoch, isCurrentAccountEpoch } from './account-epoch'
import { onOwnerUpload } from './shared-folder-publish'
import { markOwnerUploadComplete } from './shared-folder-keys'
/**
 * Streaming encrypted upload for the Beebeeb mobile client.
 *
 * Reads the file one negotiated chunk at a time via expo-file-system to avoid
 * loading the whole file into memory (which would OOM on large videos).
 * Each chunk is AES-256-GCM encrypted and sent immediately after reading —
 * at most one plaintext + one ciphertext chunk live in memory at once.
 *
 * Wire format matches beebeeb-core:
 *   name_encrypted → JSON { cipher_suite, nonce: byte[], ciphertext: byte[] }
 *   each chunk     → raw binary: nonce (12 bytes) || ciphertext
 *
 * The caller must supply a client-generated `fileId` (UUID v4). The same ID
 * is used to derive the file-encryption key AND is sent to the server so the
 * server stores it — download and decryption later use that same file_id.
 *
 * AES-256-GCM overhead per chunk = 12 (nonce) + 16 (auth tag) = 28 bytes,
 * so total ciphertext size is deterministically: plaintextSize + chunkCount × 28.
 * This lets us compute size_bytes before reading any file data.
 */

import * as FileSystem from 'expo-file-system/legacy'
import { generateRandomBytes } from '../../modules/beebeeb-crypto'
import type { EncryptedData } from '../../modules/beebeeb-crypto'
import {
  uploadEncryptedChunked,
  uploadEncryptedFileNative,
  registerUploadAbort,
  settleUploadSignal,
  clearUploadResumeState,
} from './api'
import type { FileEntry, UploadProgress } from './api'
import type { FileMetadataExtras } from './encrypted-metadata'
import { isMedia } from './media'

export interface EncryptedUploadOptions {
  /** Client-generated UUID v4 — used for key derivation AND stored by server. */
  fileId: string
  /** Local file URI (expo DocumentPicker / ImagePicker asset.uri). */
  uri: string
  /** Plaintext filename — will be encrypted before upload. */
  name: string
  parentId?: string
  mimeType?: string
  /** Existing encrypted name to let v2 replacement uploads bind to the current file row. */
  v2InitNameEncrypted?: string
  /**
   * Original creation date of the file (ISO 8601 string).
   * Used for camera roll backups so the server stores the photo's real date
   * instead of the upload timestamp.
   */
  createdAt?: string
  /**
   * Optional additive metadata stored inside the E2E-encrypted blob alongside
   * name/mime_type (task 0802): on-device OCR note + local AI summary. Fully
   * client-side; never sent in plaintext.
   */
  metadataExtras?: FileMetadataExtras
  encryptChunkFn: (fileId: string, plaintext: Uint8Array) => Promise<EncryptedData>
  encryptMetadataFn: (fileId: string, metadata: string) => Promise<EncryptedData>
  /**
   * Opaque master-key handle (task 1310). When present on iOS the file is
   * encrypted and sent by the native streaming engine — plaintext never enters
   * the JS heap and progress is byte-level. Omit to force the JS chunk loop.
   */
  masterKeyHandleId?: number | null
  onProgress?: (p: UploadProgress) => void
  /**
   * Task 1683f — trash-cancels-in-flight: when this signal aborts, the active
   * engine (native bridge or JS loop) is cancelled at once, the persisted
   * resume state for this upload is cleared, and the promise rejects with an
   * AbortError. FilesScreen registers the signal per fileId at trash time via
   * api.abortUploadForFile; the signal must be created per upload.
   */
  signal?: AbortSignal
}

// ─── Helpers ──────────────────────────────────────────────────────────────────

/**
 * Local preparation should normally finish in milliseconds. This is an
 * inactivity bound for file inspection, persisted-resume lookup and native
 * bridge startup; it is deliberately not a total-transfer timeout.
 */
export const UPLOAD_STARTUP_INACTIVITY_TIMEOUT_MS = 30_000

export class UploadPreparationTimeoutError extends Error {
  constructor(stage: 'selected file' | 'encryption engine') {
    super(stage === 'selected file'
      ? 'Reading the selected file took too long. Choose it again and retry.'
      : 'Starting the encrypted upload took too long. Try again.')
    this.name = 'UploadPreparationTimeoutError'
  }
}

async function withUploadPreparationDeadline<T>(
  work: () => Promise<T>,
  stage: 'selected file' | 'encryption engine',
  abort: () => void,
): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | null = null
  const deadline = new Promise<never>((_resolve, reject) => {
    timer = setTimeout(() => {
      abort()
      reject(new UploadPreparationTimeoutError(stage))
    }, UPLOAD_STARTUP_INACTIVITY_TIMEOUT_MS)
  })
  try {
    return await Promise.race([Promise.resolve().then(work), deadline])
  } finally {
    if (timer !== null) clearTimeout(timer)
  }
}

/**
 * Both engines emit one synthetic `preparing` event after resume/session
 * setup. That proves the JS engine is alive; the native path waits for one
 * additional bridge event. From that point the timer is removed so a
 * legitimate large transfer stays unbounded.
 */
async function withUploadEngineStartupDeadline<T>(
  work: (reportProgress: (progress: UploadProgress) => void) => Promise<T>,
  onProgress: ((progress: UploadProgress) => void) | undefined,
  abort: () => void,
  waitForBridgeProgress: boolean,
): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | null = null
  let rejectDeadline: ((error: UploadPreparationTimeoutError) => void) | null = null
  let sawPreparing = false
  let startupConfirmed = false

  const clear = () => {
    if (timer !== null) clearTimeout(timer)
    timer = null
  }
  const arm = () => {
    clear()
    timer = setTimeout(() => {
      abort()
      rejectDeadline?.(new UploadPreparationTimeoutError('encryption engine'))
    }, UPLOAD_STARTUP_INACTIVITY_TIMEOUT_MS)
  }
  const deadline = new Promise<never>((_resolve, reject) => {
    rejectDeadline = reject
    arm()
  })
  const reportProgress = (progress: UploadProgress) => {
    onProgress?.(progress)
    if (startupConfirmed) return
    if (!sawPreparing && progress.phase === 'preparing') {
      sawPreparing = true
      if (!waitForBridgeProgress) {
        startupConfirmed = true
        clear()
        return
      }
      // Resume/session preparation is complete; give the bridge its own full
      // startup window rather than sharing what remains of the first one.
      arm()
      return
    }
    startupConfirmed = true
    clear()
  }

  try {
    return await Promise.race([
      Promise.resolve().then(() => work(reportProgress)),
      deadline,
    ])
  } finally {
    clear()
    rejectDeadline = null
  }
}

/** Decode a base64 string (as returned by expo-file-system) to Uint8Array. */
function b64ToUint8Array(b64: string): Uint8Array {
  const binaryStr = atob(b64)
  const bytes = new Uint8Array(binaryStr.length)
  for (let i = 0; i < binaryStr.length; i++) bytes[i] = binaryStr.charCodeAt(i)
  return bytes
}

/** Produce the wire-format binary for a chunk: nonce || ciphertext. */
function combineNonceCiphertext(enc: EncryptedData): Uint8Array {
  const out = new Uint8Array(enc.nonce.length + enc.ciphertext.length)
  out.set(enc.nonce, 0)
  out.set(enc.ciphertext, enc.nonce.length)
  return out
}

function hashResumeKey(input: string): string {
  let hash = 5381
  for (let i = 0; i < input.length; i++) {
    hash = ((hash << 5) + hash) ^ input.charCodeAt(i)
  }
  return (hash >>> 0).toString(36)
}

function uuidV4FromBytes(bytes: Uint8Array): string {
  if (bytes.length < 16) throw new Error('UUID generation requires 16 random bytes')
  const b = bytes.slice(0, 16)
  b[6] = (b[6] & 0x0f) | 0x40
  b[8] = (b[8] & 0x3f) | 0x80
  const hex = Array.from(b, (value) => value.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

/**
 * Generate a UUID v4 for the file_id.
 * React Native/Hermes does not consistently expose the web `crypto` global, so
 * fall back to the native Beebeeb crypto module instead of using Math.random().
 */
export async function generateFileId(): Promise<string> {
  const runtimeCrypto = (globalThis as {
    crypto?: {
      randomUUID?: () => string
      getRandomValues?: (bytes: Uint8Array) => Uint8Array
    }
  }).crypto
  if (typeof runtimeCrypto?.randomUUID === 'function') return runtimeCrypto.randomUUID()
  if (typeof runtimeCrypto?.getRandomValues === 'function') {
    const bytes = new Uint8Array(16)
    runtimeCrypto.getRandomValues(bytes)
    return uuidV4FromBytes(bytes)
  }
  return uuidV4FromBytes(await generateRandomBytes(16))
}

// ─── Main function ────────────────────────────────────────────────────────────

/**
 * Perform an end-to-end encrypted upload of a file identified by its local URI.
 *
 * Streaming: reads and encrypts one chunk at a time — memory footprint is
 * O(chunk_size_bytes) regardless of file size.
 */
export async function encryptedUpload(opts: EncryptedUploadOptions): Promise<FileEntry> {
  const uploadEpoch = accountEpoch()
  const {
    fileId, uri, name, parentId, mimeType, createdAt,
    v2InitNameEncrypted, masterKeyHandleId, onProgress, signal,
  } = opts

  // Own an abortable signal for this attempt so a startup deadline can stop
  // the native bridge even when the caller did not supply a signal. Caller
  // aborts still forward through the same controller.
  const attemptController = new AbortController()
  const forwardCallerAbort = () => attemptController.abort()
  if (signal?.aborted) forwardCallerAbort()
  else signal?.addEventListener('abort', forwardCallerAbort, { once: true })

  // Task 1683f: if trash fires while this upload is in flight, clear the
  // persisted resume state (the upload must not resume for a trashed file)
  // and reject with an AbortError. `registerUploadAbort` also registers the
  // controller so `abortUploadForFile(fileId)` can reach it from the trash
  // action even when the trash starts on a different JS task.
  const abortSignal = registerUploadAbort(fileId, attemptController.signal)
  let resumeKey: string | undefined
  const onAborted = () => {
    void clearUploadResumeState(resumeKey)
  }
  if (abortSignal.aborted) onAborted()
  abortSignal.addEventListener('abort', onAborted, { once: true })
  const settleAttempt = () => {
    signal?.removeEventListener('abort', forwardCallerAbort)
    abortSignal.removeEventListener('abort', onAborted)
    settleUploadSignal(fileId, abortSignal)
  }

  // ── 1. Get file size ────────────────────────────────────────────────────
  let info: FileSystem.FileInfo
  try {
    info = await withUploadPreparationDeadline(
      () => FileSystem.getInfoAsync(uri),
      'selected file',
      () => attemptController.abort(),
    )
    if (!info.exists) throw new Error(`File not found: ${uri}`)
  } catch (error) {
    settleAttempt()
    throw error
  }
  // Expo types: size is on FileInfo when { size: true } is passed
  const plaintextSize: number = (info as FileSystem.FileInfo & { size?: number }).size ?? 0

  // The name (and mime) is sealed by the versioned encryptor (task 12). NOTE: `metadataExtras` (the scanner's OCR
  // note) has no place in `sealName(encryptorId, name, mime)` yet, so it is not written; see the task report.

  // ── 2. Stream: read one negotiated chunk, encrypt it, hand back to uploader
  //
  // `readEncryptedChunk` is called by `uploadEncryptedChunked` per-chunk in
  // sequence. Each call reads chunk_size_bytes from the file at the correct
  // position, encrypts them, and returns the nonce||ciphertext wire bytes.
  // At most one plaintext chunk + one ciphertext chunk are in memory at once.
  // Live on-device encryption throughput (task 1301): accumulate bytes and
  // wall time across the per-chunk encrypt calls. Surfaced via UploadProgress
  // so the upload card can show an honest, measured AES rate — not the
  // calibrated benchmark. Only reported once >50ms has been spent encrypting
  // (a single tiny chunk gives a meaningless rate).
  let cryptoPlainBytes = 0
  let cryptoElapsedMs = 0
  const measuredCryptoRate = (): number | undefined =>
    cryptoElapsedMs > 50 ? (cryptoPlainBytes / cryptoElapsedMs) * 1000 : undefined

  const readPlainChunk = async (index: number, chunkSizeBytes: number): Promise<Uint8Array> => {
    const position = index * chunkSizeBytes
    const length = Math.min(chunkSizeBytes, plaintextSize - position)
    // Empty chunk (e.g. empty file — at least one chunk required by server)
    if (length <= 0) return new Uint8Array(0)
    const b64 = await FileSystem.readAsStringAsync(uri, {
      encoding: FileSystem.EncodingType.Base64,
      position,
      length,
    })
    return b64ToUint8Array(b64)
  }

  // ── 3. Init → upload chunks → complete ──────────────────────────────────
  resumeKey = hashResumeKey([
    parentId ?? 'root',
    uri,
    name,
    mimeType ?? '',
    plaintextSize,
  ].join('\n'))

  // Client-version-commitment (task 12): the name this upload seals, and the current sealed name it succeeds.
  const version = { name, mime: mimeType ?? null, currentNameEncrypted: v2InitNameEncrypted ?? null }

  // MIME type is now encrypted inside name_encrypted — never sent in plaintext.
  // Only `is_media` (a boolean) is sent so the server can index media files.
  const mediaFlag = isMedia(mimeType)

  // Task 1683f: the registry entry settles when the engine settles (success,
  // failure, or abort) — without this, a finished upload would stay registered
  // and a later trash call would abort nothing (harmless) but leak the entry.
  try {
    if (masterKeyHandleId != null) {
      const native = await withUploadEngineStartupDeadline(
        (reportProgress) => uploadEncryptedFileNative({
          masterKeyHandleId,
          fileId,
          inputUri: uri,
          version,
          parentId,
          isMedia: mediaFlag,
          createdAt,
          plaintextSizeBytes: plaintextSize,
          resumeKey,
          resumeMeta: { sourceUri: uri, name, mimeType: mimeType ?? null },
          onProgress: reportProgress,
          signal: abortSignal,
        }),
        onProgress,
        () => attemptController.abort(),
        true,
      )
      if (native) {
        // Task SF-0001 (2275 L13/A7): the owner row is written under the id
        // this client chose and the parent it chose — never under an echoed
        // id or a server-reported parent. The finished file opens with this
        // account's key; pending-row failures can never override that proof.
        if (isCurrentAccountEpoch(uploadEpoch)) markOwnerUploadComplete(fileId)
        if (isCurrentAccountEpoch(uploadEpoch)) onOwnerUpload({ id: fileId, parent_id: parentId ?? null })
        return native
      }
    }

    const entry = await withUploadEngineStartupDeadline(
      (reportProgress) => uploadEncryptedChunked({
        fileId,
        version,
        parentId,
        isMedia: mediaFlag,
        createdAt,
        plaintextSizeBytes: plaintextSize,
        resumeKey,
        resumeMeta: { sourceUri: uri, name, mimeType: mimeType ?? null },
        onProgress: (progress) => reportProgress({
          ...progress,
          cryptoBytesPerSec: measuredCryptoRate(),
        }),
        readPlainChunk,
        signal: abortSignal,
      }),
      onProgress,
      () => attemptController.abort(),
      false,
    )
    if (isCurrentAccountEpoch(uploadEpoch)) markOwnerUploadComplete(fileId)
    if (isCurrentAccountEpoch(uploadEpoch)) onOwnerUpload({ id: fileId, parent_id: parentId ?? null })
    return entry
  } finally {
    settleAttempt()
  }
}