/**
 * TypeScript API surface for beebeeb-crypto.
 *
 * All functions delegate to the native module via JSI. The native implementations
 * are stubs until BeebeebCore.xcframework / .so files are linked — they throw
 * "NOT_LINKED" errors at runtime until then.
 *
 * Most binary data is exchanged as Uint8Array. OPAQUE messages use base64 at
 * the native boundary so auth bytes are preserved exactly across the bridge.
 */

import BeebeebCryptoModule, { isNativeAvailable as nativeFlag } from './BeebeebCryptoModule'
// Task 1746: onboarding (password policy, breach check, signup ceremony) over UniFFI.
export * from './BeebeebOnboarding'
import { requireOptionalNativeModule } from 'expo-modules-core'

// ─── Thumbnail worker pool types (declared early for use in module type below) ─

export interface QueueStats {
  pending: number;
  running: number;
  succeeded: number;
  failedRetry: number;
  failedPerm: number;
  filesPerSec: number;
  etaSec: number;
  isPaused: boolean;
  isThermalThrottled: boolean;
}

export interface RegenResult {
  fileId: string;
  success: boolean;
  category: string | null;
  stageTimings: Record<string, number>;
  bytesUploaded: number;
}

const BeebeebThumbnailsModule = requireOptionalNativeModule<{
  getThumbnail(fileId: string, width: number, height: number): Promise<{ uri: string; source: string }>
  regenerateThumbnail(fileId: string, qualityPreset: string): Promise<RegenResult>
  pauseWorkers(): Promise<void>
  resumeWorkers(): Promise<void>
  retryFile(fileId: string): Promise<void>
  cancelAllWorkers(): Promise<void>
  getQueueStats(): Promise<QueueStats>
  listFailedPermanentFiles(): Promise<string[]>
  clearQueueOnSignOut(): Promise<void>
}>('ThumbnailService')
import type {
  SharedKeyEntry,
  FolderLinkMint,
  ConstellationFrame,
  ConstellationSessionInit,
  EncryptedData,
  FileProviderDomainInfo,
  FileProviderDomainRegistrationResult,
  FileProviderPrivacyState,
  MasterKeyResult,
  OcrResult,
  OpaqueLoginFinishResult,
  OpaqueRegistrationFinishResult,
  OpaqueStartResult,
  RecoveryPhraseResult,
} from './BeebeebCrypto.types'

interface BackupNotificationSettings {
  backupSummaries: boolean;
  noChangeCheckins: boolean;
  actionNeeded: boolean;
}

/**
 * True when the native BeebeebCrypto module is linked. False in Expo Go (or any
 * build that didn't include the xcframework / .so), where every method on the
 * module would throw. Check this before invoking crypto and fall back to the
 * plain-auth / preview-disabled paths instead of catching the throw.
 */
export const isNativeAvailable: boolean = nativeFlag

export function logDiagnostic(marker: string, payload?: Record<string, unknown>): void {
  if (typeof BeebeebCryptoModule.logDiagnostic !== 'function') return
  try {
    void BeebeebCryptoModule.logDiagnostic(marker, payload ? JSON.stringify(payload) : null)
  } catch {
    // Diagnostics must never affect app behavior.
  }
}

export interface PlaintextStorageAuditRow {
  name: string
  kind: 'directory' | 'file'
  contains: string
  exists: boolean
  excludedFromBackup: boolean
  protection: string
}

/**
 * Task 2237c L7d: the "a shared-folder custody set was stored here" marker, in no-backup storage the cache
 * clear and the sign-out sweep never touch (iOS Application Support excluded from backup; Android
 * noBackupFilesDir). Both throw when this build lacks the native function: the custody memory fails closed.
 */
export async function custodyMarkerExists(): Promise<boolean> {
  if (typeof BeebeebCryptoModule.custodyMarkerExists !== 'function') throw new Error('The custody marker is not available in this build')
  return (await BeebeebCryptoModule.custodyMarkerExists()) as boolean
}

export async function writeCustodyMarker(): Promise<void> {
  if (typeof BeebeebCryptoModule.writeCustodyMarker !== 'function') throw new Error('The custody marker is not available in this build')
  await BeebeebCryptoModule.writeCustodyMarker()
}

/**
 * Apply exclude-from-backup + file protection to every registered path.
 * Idempotent and cheap (~15 stat calls). No-op off iOS.
 */
export async function hardenPlaintextStorage(): Promise<Record<string, boolean>> {
  if (typeof BeebeebCryptoModule.hardenPlaintextStorage !== 'function') return {}
  try {
    return (await BeebeebCryptoModule.hardenPlaintextStorage()) as Record<string, boolean>
  } catch {
    return {}
  }
}

/** Read the protection state back and write the QA evidence JSON. */
export async function auditPlaintextStorage(): Promise<PlaintextStorageAuditRow[]> {
  if (typeof BeebeebCryptoModule.auditPlaintextStorage !== 'function') return []
  try {
    return (await BeebeebCryptoModule.auditPlaintextStorage()) as PlaintextStorageAuditRow[]
  } catch {
    return []
  }
}

export interface PlaintextStoragePurgeResult {
  removed: number
  failed: number
  /**
   * Task 1667 round 2 (iOS): 1 when the camera-roll backup manifest could not
   * be emptied in place. The file was KEPT (the JS handle is still open on
   * it); the caller closes that handle and calls `finishBackupManifestPurge`.
   */
  backupManifestResetFailed?: number
}

/**
 * Permanently delete every registered plaintext path (task 1399 follow-up,
 * Codex P1 "Purge plaintext caches after deleting the account"). Called on
 * every sign-out — not just account deletion — because a zero-knowledge app
 * must not leave one user's decrypted thumbnails/names/caches on disk for
 * whoever signs in next on the same device (the exact gap 0300's own audit
 * registry exists to close). Never throws; a purge failure must not block
 * sign-out.
 *
 * PLATFORM CONTRACT (task 1683d, ora-2 ruling): this drives the NATIVE
 * registry purge, which is iOS-only work — on Android it reports
 * `{removed: 0, failed: 0}` **by design**: `allowBackup="false"` keeps the
 * whole internal subtree out of backups (there is no protection-class to
 * apply), and the JS sweep (`account-cleanup.ts` → `purgeCachesPlaintext` +
 * `clearPersistedOfflineState`) IS the Android purge surface. The two
 * platforms' counts compose additively in `purgeAllPlaintextCaches`.
 */
/**
 * Task 1667 round 9 (Codex P1 "Delete retained marks during permanent account
 * deletion"): what the purge is for. `'sign-out'` keeps the outgoing account's
 * not-yet-marked camera-roll uploads as pending marks for its next sign-in on
 * this device; `'account-deleted'` keeps nothing of the deleted account and
 * deletes its pending marks (native `ManifestPurgeMode`).
 */
export type StoragePurgeMode = 'sign-out' | 'account-deleted'

export interface PlaintextStoragePurgeOptions {
  mode?: StoragePurgeMode
  /** Accounts deleted permanently (added to the native engine's outgoing account). */
  deletedAccountIds?: string[]
}

/**
 * Task 1667 round 11 (review finding 4): a native purge that REJECTS
 * propagates. This wrapper used to turn any rejection into
 * `{removed: 0, failed: 0}`, so `account-cleanup.ts`'s failed path (a throwing
 * native purge counts as `failed: 1`, round 7) never ran in production and a
 * sign-out whose registry sweep and manifest reset never ran reported a clean
 * purge. Only a native module WITHOUT the function (Android, see the platform
 * contract above) answers `{removed: 0, failed: 0}`.
 */
export async function purgePlaintextStorage(
  options: PlaintextStoragePurgeOptions = {},
): Promise<PlaintextStoragePurgeResult> {
  if (typeof BeebeebCryptoModule.purgePlaintextStorage !== 'function') return { removed: 0, failed: 0 }
  return (await BeebeebCryptoModule.purgePlaintextStorage(
    options.mode ?? 'sign-out',
    options.deletedAccountIds ?? [],
  )) as PlaintextStoragePurgeResult
}

function bytesToBase64(bytes: Uint8Array): string {
  let binary = ''
  for (let i = 0; i < bytes.length; i++) {
    binary += String.fromCharCode(bytes[i])
  }
  return btoa(binary)
}

function base64ToBytes(value: string): Uint8Array {
  const binary = atob(value)
  const bytes = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i)
  }
  return bytes
}

function coerceBytes(value: Uint8Array | string): Uint8Array {
  return typeof value === 'string' ? base64ToBytes(value) : value
}

function abortError(): Error {
  const error = new Error('Preview load cancelled.')
  error.name = 'AbortError'
  return error
}

// ─── Key generation & recovery ──────────────────────────────────────────────

/**
 * Generate a new 12-word BIP-39 recovery phrase and derive the master key from it.
 * The phrase must be shown to the user exactly once and never stored on-device.
 */
export async function generateRecoveryPhrase(): Promise<RecoveryPhraseResult> {
  const result = await BeebeebCryptoModule.generateRecoveryPhrase()
  return {
    phrase: result.phrase,
    masterKey: coerceBytes(result.masterKey),
  }
}

export async function generateRandomBytes(length: number): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.generateRandomBytes(length))
}

/**
 * Derive the master key from an existing recovery phrase.
 * Use this during onboarding when restoring from a backup.
 */
export async function recoverFromPhrase(phrase: string): Promise<MasterKeyResult> {
  const result = await BeebeebCryptoModule.recoverFromPhrase(phrase)
  return { masterKey: coerceBytes(result.masterKey) }
}

/**
 * Compute the server-verifiable recovery check for a master key.
 * Sent during account setup so server-side phrase recovery can verify the
 * mnemonic without learning the master key or phrase.
 */
export async function computeRecoveryCheck(masterKey: Uint8Array): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.computeRecoveryCheck(masterKey))
}

/**
 * Derive the Curve25519 public key associated with the vault master key.
 * Used by the server for sharing identity metadata.
 */
export async function deriveX25519PublicKey(masterKey: Uint8Array): Promise<Uint8Array> {
  const privateKey = coerceBytes(await BeebeebCryptoModule.deriveX25519Private(masterKey))
  return coerceBytes(await BeebeebCryptoModule.deriveX25519Public(privateKey))
}

export async function deriveX25519Private(masterKey: Uint8Array): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.deriveX25519Private(masterKey))
}

export async function x25519SharedSecret(
  myPrivate: Uint8Array,
  theirPublic: Uint8Array,
): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.x25519SharedSecret(myPrivate, theirPublic))
}

export async function deriveShareKey(
  sharedSecret: Uint8Array,
  fileId: Uint8Array,
): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.deriveShareKey(sharedSecret, fileId))
}

// ─── File requests (0643) ─────────────────────────────────────────────────────
//
// Per-request sealed-keypair (ECIES) crypto. The master key never crosses to JS
// (task 0556): wrap/unwrap take the opaque master-key handle id and export the
// raw key transiently inside native. The HKDF context is EMPTY on the native
// side (the ratified cross-client contract, decision 0651) — JS never passes a
// request/file id here.

/** Result of creating a per-request keypair: the public key (for the link
 *  fragment) plus R_priv wrapped under the master key (for the server). */
export interface RequestKeypairResult {
  /** R_pub — X25519 public key, goes in the link fragment `#<R_pub>`. */
  publicKey: Uint8Array
  /** R_priv wrapped under the master key (AES-256-GCM ciphertext). */
  wrapped: Uint8Array
  /** GCM nonce used to wrap R_priv. */
  nonce: Uint8Array
}

/**
 * Generate a fresh per-request X25519 keypair and wrap R_priv under the master
 * key, given the opaque master-key handle id. R_priv is generated with
 * SecRandomCopyBytes and never leaves native.
 */
export async function createRequestKeypairWithHandle(handleId: number): Promise<RequestKeypairResult> {
  const result = await BeebeebCryptoModule.createRequestKeypairWithHandle(handleId)
  return {
    publicKey: coerceBytes(result.publicKey),
    wrapped: coerceBytes(result.wrapped),
    nonce: coerceBytes(result.nonce),
  }
}

/**
 * Unwrap a request's R_priv using the master-key handle. Returns the raw 32-byte
 * private key — the caller MUST zeroize it (and clear any cache) on vault lock.
 */
export async function unwrapRequestPrivateWithHandle(
  handleId: number,
  wrapped: Uint8Array,
  nonce: Uint8Array,
): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.unwrapRequestPrivateWithHandle(handleId, wrapped, nonce))
}

// ─── Owner-recoverable share wrap (0805) ──────────────────────────────────────
//
// Wrap/unwrap arbitrary bytes DIRECTLY under the master key with AES-256-GCM —
// the SAME operation as web's `wrapKeyForShare(masterKey, …)` (the master key is
// used as the AES key as-is; NO HKDF), so an owner-wrapped blob is byte-for-byte
// compatible across web and mobile. The master key is exported transiently
// inside native from the opaque handle (task 0556) and zeroed; only the
// ciphertext + GCM nonce ever cross to JS. Used for `owner_wrapped_key` (wraps
// the share's client key K_c) and `owner_wrapped_token` (wraps the raw token) so
// the OWNER can later re-copy a working public-share link.

export interface OwnerWrapResult {
  /** AES-256-GCM ciphertext, with the 16-byte tag appended. */
  wrapped: Uint8Array
  /** 12-byte GCM nonce. */
  nonce: Uint8Array
}

/**
 * Wrap `bytes` under the master key (handle) with AES-256-GCM. Returns the
 * ciphertext + nonce; concatenate `nonce || wrapped` and base64-encode to get
 * the on-wire `owner_wrapped_*` blob (matches web's `wrapKeyForShare` layout).
 */
export async function wrapForOwnerWithHandle(
  handleId: number,
  bytes: Uint8Array,
): Promise<OwnerWrapResult> {
  const result = await BeebeebCryptoModule.wrapForOwnerWithHandle(handleId, bytes)
  return {
    wrapped: coerceBytes(result.wrapped),
    nonce: coerceBytes(result.nonce),
  }
}

/**
 * Unwrap a blob previously produced by `wrapForOwnerWithHandle` (or web's
 * `wrapKeyForShare(masterKey, …)`). Split the stored blob into `nonce` (first 12
 * bytes) and `wrapped` (the rest) before calling. Returns the plaintext bytes;
 * the caller MUST zeroize them when done.
 */
export async function unwrapForOwnerWithHandle(
  handleId: number,
  wrapped: Uint8Array,
  nonce: Uint8Array,
): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.unwrapForOwnerWithHandle(handleId, wrapped, nonce))
}

/**
 * Recover the content key C for a request-uploaded file (owner decrypt path).
 * Takes the unwrapped R_priv, the uploader's ephemeral public key, and the
 * wrapped content key. C can then be used as a normal 32-byte file key.
 */
export async function openRequestUpload(
  rPriv: Uint8Array,
  ePub: Uint8Array,
  wrappedKey: Uint8Array,
): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.openRequestUpload(rPriv, ePub, wrappedKey))
}

/**
 * Derive the X25519 public key from a raw private key. Used to rebuild a
 * request's link fragment (`#<R_pub>`) from an unwrapped R_priv.
 */
export async function deriveX25519PublicFromPrivate(privateKey: Uint8Array): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.deriveX25519Public(privateKey))
}

// ─── File encryption ─────────────────────────────────────────────────────────

/**
 * Encrypt a file chunk with a per-file key (AES-256-GCM).
 * Returns the nonce and ciphertext; both must be stored alongside the file.
 */
export async function encryptChunk(key: Uint8Array, plaintext: Uint8Array): Promise<EncryptedData> {
  const result = await BeebeebCryptoModule.encryptChunk(key, plaintext)
  return {
    cipherSuite: result.cipherSuite,
    nonce: coerceBytes(result.nonce),
    ciphertext: coerceBytes(result.ciphertext),
  }
}

/**
 * Decrypt a file chunk.
 */
export async function decryptChunk(
  key: Uint8Array,
  nonce: Uint8Array,
  ciphertext: Uint8Array,
): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.decryptChunk(key, nonce, ciphertext))
}

// ─── Metadata encryption ─────────────────────────────────────────────────────

/**
 * Encrypt file metadata (name, size, MIME type) as a JSON string.
 */
export async function encryptMetadata(key: Uint8Array, metadata: string): Promise<EncryptedData> {
  const result = await BeebeebCryptoModule.encryptMetadata(key, metadata)
  return {
    cipherSuite: result.cipherSuite,
    nonce: coerceBytes(result.nonce),
    ciphertext: coerceBytes(result.ciphertext),
  }
}

/**
 * Decrypt file metadata, returning the original JSON string.
 */
export async function decryptMetadata(
  key: Uint8Array,
  nonce: Uint8Array,
  ciphertext: Uint8Array,
): Promise<string> {
  return BeebeebCryptoModule.decryptMetadata(key, nonce, ciphertext)
}

export async function renderPdfFirstPage(
  inputUri: string,
  outputUri: string,
  maxDimension = 1600,
): Promise<string | null> {
  if (typeof BeebeebCryptoModule.renderPdfFirstPage !== 'function') return null
  return BeebeebCryptoModule.renderPdfFirstPage(inputUri, outputUri, maxDimension)
}

// ─── On-device document OCR (0802) ──────────────────────────────────────────

/**
 * Recognize text in a local image entirely on-device via Apple Vision
 * (`VNRecognizeTextRequest`). Makes ZERO network calls — pixels and text never
 * leave the device (privacy-aligned, no US/cloud dependency). Used by the
 * document scanner to extract a searchable note from scanned pages.
 *
 * Returns `null` when the native binding is unavailable (Expo Go / JS-only
 * environments / Android), so callers degrade gracefully instead of throwing.
 *
 * @param uri        Local image URI (file://) — e.g. a normalized scanner capture.
 * @param languages  Optional BCP-47 recognition-language hints (e.g.
 *                   ["en-US", "nl-NL"]). On iOS 16+ language is auto-detected
 *                   when omitted.
 */
export async function recognizeDocumentText(
  uri: string,
  languages?: string[],
): Promise<OcrResult | null> {
  if (typeof BeebeebCryptoModule.recognizeDocumentText !== 'function') return null
  const result = await BeebeebCryptoModule.recognizeDocumentText(
    uri,
    languages && languages.length > 0 ? { languages } : null,
  )
  return {
    text: typeof result?.text === 'string' ? result.text : '',
    lines: Array.isArray(result?.lines)
      ? result.lines.map((line: { text?: unknown; confidence?: unknown }) => ({
          text: typeof line?.text === 'string' ? line.text : '',
          confidence: typeof line?.confidence === 'number' ? line.confidence : 0,
        }))
      : [],
    confidence: typeof result?.confidence === 'number' ? result.confidence : 0,
    language: typeof result?.language === 'string' ? result.language : null,
    onDevice: result?.onDevice !== false,
  }
}

// ─── OPAQUE authentication ───────────────────────────────────────────────────

/**
 * Start OPAQUE registration (client side).
 * Send `message` to POST /auth/opaque/register/start, then call registrationFinish.
 */
export async function opaqueRegistrationStart(
  username: string,
  password: string,
): Promise<OpaqueStartResult> {
  const result = await BeebeebCryptoModule.opaqueRegistrationStart(username, password)
  return {
    state: coerceBytes(result.state),
    message: coerceBytes(result.message),
  }
}

/**
 * Finish OPAQUE registration (client side).
 * `serverMessage` comes from the server's response. Upload `record` to complete.
 * `password` must be the same password passed to opaqueRegistrationStart.
 */
export async function opaqueRegistrationFinish(
  state: Uint8Array,
  serverMessage: Uint8Array,
  password: string,
): Promise<OpaqueRegistrationFinishResult> {
  const result = await BeebeebCryptoModule.opaqueRegistrationFinish(
    bytesToBase64(state),
    bytesToBase64(serverMessage),
    password,
  )
  return { record: coerceBytes(result.record) }
}

/**
 * Start OPAQUE login (client side).
 * Send `message` to POST /auth/opaque/login/start, then call loginFinish.
 * `password` is required by the OPAQUE OPRF — it must be forwarded to loginFinish too.
 */
export async function opaqueLoginStart(username: string, password: string): Promise<OpaqueStartResult> {
  const result = await BeebeebCryptoModule.opaqueLoginStart(username, password)
  return {
    state: coerceBytes(result.state),
    message: coerceBytes(result.message),
  }
}

/**
 * Finish OPAQUE login (client side).
 * `sessionKey` is the shared secret — use it to derive/decrypt the master key.
 * `password` must be the same password passed to opaqueLoginStart.
 * `ksfVersion` is the account's OPAQUE KSF version (from /opaque/login-start):
 * 0 = legacy Identity KSF, 1 = Argon2id. The native finish dispatches on it so
 * a legacy (v0) account stretches with the matching KSF and its login succeeds.
 */
export async function opaqueLoginFinish(
  state: Uint8Array,
  serverMessage: Uint8Array,
  password: string,
  ksfVersion: number,
): Promise<OpaqueLoginFinishResult> {
  const result = await BeebeebCryptoModule.opaqueLoginFinish(
    bytesToBase64(state),
    bytesToBase64(serverMessage),
    password,
    ksfVersion,
  )
  return {
    message: coerceBytes(result.message),
    sessionKey: coerceBytes(result.sessionKey),
    exportKey: coerceBytes(result.exportKey),
  }
}

// ─── Key derivation ──────────────────────────────────────────────────────────

/**
 * Derive a per-file encryption key from the master key and a file ID.
 * Uses HKDF-SHA256. The same master key + fileId always yields the same file key.
 */
export async function deriveFileKey(masterKey: Uint8Array, fileId: string): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.deriveFileKey(masterKey, fileId))
}

// ─── Opaque handle-based crypto ─────────────────────────────────────────────
//
// These functions accept a numeric handle ID instead of raw key bytes.
// The handle resolves to a MasterKeyHandle in native memory. Raw key
// material never crosses the JS bridge.

/**
 * Load a key from the keychain and return an opaque numeric handle ID.
 * The real key bytes stay in native memory; JS only sees the handle.
 * Returns null if no key is stored.
 */
export async function loadKeyFromKeychainAsHandle(label: string): Promise<number | null> {
  if (typeof BeebeebCryptoModule.loadKeyFromKeychainAsHandle !== 'function') return null
  return BeebeebCryptoModule.loadKeyFromKeychainAsHandle(label)
}

/**
 * Create an opaque native handle from transient master-key bytes. This is used
 * only on recovery/software-fallback paths where JS already had to receive the
 * key material, and callers are responsible for zeroing their Uint8Array.
 */
export async function createMasterKeyHandle(masterKey: Uint8Array): Promise<number> {
  if (typeof BeebeebCryptoModule.createMasterKeyHandle !== 'function') {
    throw new Error('createMasterKeyHandle is not available in this native build')
  }
  return BeebeebCryptoModule.createMasterKeyHandle(masterKey)
}

/**
 * Encrypt a file chunk using the master key handle. Derives the file key
 * internally in native code — no raw key bytes cross the bridge.
 */
export async function handleEncryptChunk(
  handleId: number,
  fileId: string,
  plaintext: Uint8Array,
): Promise<EncryptedData> {
  const result = await BeebeebCryptoModule.handleEncryptChunk(handleId, fileId, plaintext)
  return {
    cipherSuite: result.cipherSuite,
    nonce: coerceBytes(result.nonce),
    ciphertext: coerceBytes(result.ciphertext),
  }
}

/**
 * Read a name that was encrypted under a file key the app already holds but did
 * NOT derive from its own master key — a received share's key, unwrapped from
 * the sender's wrap (task 2263). Delegates to core's
 * `FileKeyHandle::decrypt_name_metadata`: the name subkey first, then the legacy
 * raw key, a plaintext legacy name read as itself. The same reader web uses for
 * the shared-with-me list.
 *
 * Throws on a wrong key or a build without the binding; callers show the honest
 * "Can't show this name" state instead of a placeholder or ciphertext.
 */
export async function decryptNameWithKey(
  fileKey: Uint8Array,
  nameEncrypted: string,
): Promise<{ name: string | null; mimeType: string | null }> {
  if (typeof BeebeebCryptoModule.decryptNameWithKey !== 'function') {
    throw new Error('decryptNameWithKey is not available in this native build')
  }
  const result = await BeebeebCryptoModule.decryptNameWithKey(fileKey, nameEncrypted)
  return {
    name: typeof result?.name === 'string' ? result.name : null,
    mimeType: typeof result?.mimeType === 'string' ? result.mimeType : null,
  }
}

/**
 * Decrypt a file chunk using the master key handle.
 */
export async function handleDecryptChunk(
  handleId: number,
  fileId: string,
  nonce: Uint8Array,
  ciphertext: Uint8Array,
): Promise<Uint8Array> {
  return coerceBytes(
    await BeebeebCryptoModule.handleDecryptChunk(handleId, fileId, nonce, ciphertext),
  )
}

/**
 * Encrypt file metadata using the master key handle.
 */
export async function handleEncryptMetadata(
  handleId: number,
  fileId: string,
  metadata: string,
): Promise<EncryptedData> {
  const result = await BeebeebCryptoModule.handleEncryptMetadata(handleId, fileId, metadata)
  return {
    cipherSuite: result.cipherSuite,
    nonce: coerceBytes(result.nonce),
    ciphertext: coerceBytes(result.ciphertext),
  }
}

/**
 * Decrypt file metadata using the master key handle.
 */
export async function handleDecryptMetadata(
  handleId: number,
  fileId: string,
  nonce: Uint8Array,
  ciphertext: Uint8Array,
): Promise<string> {
  return BeebeebCryptoModule.handleDecryptMetadata(handleId, fileId, nonce, ciphertext)
}

/** One (fileId, name_encrypted) input to the batch name decrypt (task 0807). */
export interface BatchNameItem {
  fileId: string
  /** The `name_encrypted` JSON envelope as stored on the file row. */
  nameEncrypted: string
}

/**
 * One result of the batch name decrypt. On success `name` is set (mime optional)
 * and `error` is null; on failure `error` is set and the others null. A single
 * failed item never fails the whole batch.
 */
export interface BatchNameResult {
  name: string | null
  mimeType: string | null
  error: string | null
}

/**
 * Batch-decrypt many file names in ONE bridge crossing (task 0807 — folder-load
 * perf). Delegates to core's `MasterKeyHandle.decryptNames` (0806): the master
 * key is derived natively from the handle and never crosses to JS (0556).
 * Order + length of the result match `items`.
 *
 * Falls back to a per-item "unavailable" error array when the native binding is
 * missing (Expo Go / a build before the regenerated UniFFI binding) so callers
 * can degrade to the legacy per-name path.
 */
export async function decryptNames(
  handleId: number,
  items: BatchNameItem[],
): Promise<BatchNameResult[]> {
  if (typeof BeebeebCryptoModule.decryptNames !== 'function') {
    return items.map(() => ({ name: null, mimeType: null, error: 'decryptNames unavailable' }))
  }
  const results = await BeebeebCryptoModule.decryptNames(handleId, items)
  if (!Array.isArray(results)) return []
  return results.map((r: { name?: unknown; mimeType?: unknown; error?: unknown }) => ({
    name: typeof r?.name === 'string' ? r.name : null,
    mimeType: typeof r?.mimeType === 'string' ? r.mimeType : null,
    error: typeof r?.error === 'string' ? r.error : null,
  }))
}

/**
 * Derive the X25519 secret scalar from the master key handle. Used for
 * key-agreement during share creation. Returns raw bytes because the
 * caller needs them for the X25519 shared secret computation.
 */
export async function handleDeriveX25519Private(handleId: number): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.handleDeriveX25519Private(handleId))
}

/**
 * Derive a per-file key from the already-unlocked master key handle.
 * This avoids re-reading the master key from Keychain after the vault is open,
 * which would otherwise trigger repeated Face ID prompts on iOS.
 */
export async function handleDeriveFileKey(handleId: number, fileId: string): Promise<Uint8Array> {
  if (typeof BeebeebCryptoModule.handleDeriveFileKey !== 'function') {
    throw new Error('handleDeriveFileKey is not available in this native build')
  }
  return coerceBytes(await BeebeebCryptoModule.handleDeriveFileKey(handleId, fileId))
}

/**
 * Compute the recovery check value from a master key handle.
 * Used to verify the handle matches the expected key.
 */
export async function handleComputeRecoveryCheck(handleId: number): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.handleComputeRecoveryCheck(handleId))
}

/** Clear the app-wide key cache independently of handle reference counts. */
export async function clearCachedMasterKey(): Promise<void> {
  if (typeof BeebeebCryptoModule.clearCachedMasterKey !== 'function') return
  return BeebeebCryptoModule.clearCachedMasterKey()
}

/**
 * Release a master key handle from native memory. Call this when
 * locking the vault to ensure key material is freed.
 */
export async function releaseHandle(handleId: number): Promise<void> {
  if (typeof BeebeebCryptoModule.releaseHandle !== 'function') return
  return BeebeebCryptoModule.releaseHandle(handleId)
}

/**
 * Task 1594 round 4 (F4): confirm that `handleId` — already loaded via
 * `loadKeyFromKeychainAsHandle`/`createMasterKeyHandle` — is safe to use for
 * this account. Populates the native, app-wide `BeebeebCryptoBridge` cache
 * that `NativeBackupEngine` (a background task can run at any time),
 * `NativeEncryptedBackupUploader`, and `ThumbnailServiceModule` all read
 * DIRECTLY, bypassing this JS handle entirely — the two `AsyncFunction`s that
 * load a handle deliberately no longer populate that cache themselves.
 * Call this ONLY once `crypto-context.tsx`'s own ownership verdict has
 * accepted the key for the signed-in account — never speculatively at load
 * time, or those native readers could use a key the verdict is still in the
 * middle of rejecting. A build with no native implementation (or a mocked
 * test environment) no-ops to `true`, matching every other optional bridge
 * call in this file.
 *
 * Task 1599 followup 3: `ownerId` is the SAME account id the caller's own
 * ownership verdict just accepted this handle for (`null` for a
 * session-less signup with nothing to verify against yet). Native records
 * it alongside the cached handle so a reader with no ownership context of
 * its own (`NativeBackupEngine`'s background-task cache adoption) can
 * refuse to adopt a handle whose recorded owner doesn't match its own
 * `currentAccountId`, instead of trusting "a handle is cached" as proof.
 */
export async function confirmMasterKeyHandle(handleId: number, ownerId: string | null): Promise<boolean> {
  if (typeof BeebeebCryptoModule.confirmMasterKeyHandle !== 'function') return true
  return BeebeebCryptoModule.confirmMasterKeyHandle(handleId, ownerId)
}

// ─── Keychain ────────────────────────────────────────────────────────────────

/**
 * Store a key in the platform secure enclave (iOS Keychain / Android Keystore).
 */
export async function storeKeyInKeychain(key: Uint8Array, label: string): Promise<void> {
  return BeebeebCryptoModule.storeKeyInKeychain(key, label)
}

/**
 * Ask iOS Keychain whether an Expo SecureStore item exists without returning
 * its value over the bridge. A build without the native probe fails closed.
 */
export async function secureStoreItemExistsWithoutReadingData(label: string): Promise<boolean> {
  if (typeof BeebeebCryptoModule.secureStoreItemExistsWithoutReadingData !== 'function') {
    throw new Error('The SecureStore metadata probe is not available in this build')
  }
  return Boolean(await BeebeebCryptoModule.secureStoreItemExistsWithoutReadingData(label))
}

/**
 * Load a key from the platform secure enclave. Returns null if not found.
 * Triggers a biometric or passcode prompt if the SE access control requires it.
 */
export async function loadKeyFromKeychain(label: string): Promise<Uint8Array | null> {
  const key = await BeebeebCryptoModule.loadKeyFromKeychain(label)
  return key ? coerceBytes(key) : null
}

/**
 * Delete the Secure Enclave wrapping key and all wrapped key blobs. Irreversible.
 * Use during sign-out or account deletion.
 */
export async function deleteKeyFromKeychain(): Promise<boolean> {
  return BeebeebCryptoModule.deleteKeyFromKeychain()
}

/**
 * Switch the SE wrapping key between .devicePasscode (background OK) and
 * .biometryAny (foreground only). Re-wraps the stored master key under a new SE key
 * with the updated access control. Requires the user to authenticate with the current
 * policy before the switch takes effect.
 */
export async function setRequireBiometric(require: boolean): Promise<boolean> {
  return BeebeebCryptoModule.setRequireBiometric(require)
}

/**
 * Switch the SE wrapping key using the already-unlocked master key.
 * This avoids prompting under the old access policy during Settings changes.
 */
export async function replaceKeychainAccessControl(
  require: boolean,
  key: Uint8Array,
  label: string,
): Promise<boolean> {
  return BeebeebCryptoModule.replaceKeychainAccessControl(require, key, label)
}

/**
 * Handle-based variant of `replaceKeychainAccessControl`. The cached
 * `MasterKeyHandle` is used to materialize the bytes natively and re-wrap
 * the SE blob, without re-reading the existing Keychain blob (which would
 * trigger Face ID under the old policy). Raw bytes never enter the JS heap.
 *
 * Returns `false` if the native function is unavailable (older builds);
 * callers should fall back to `replaceKeychainAccessControl` in that case.
 */
export async function replaceKeychainAccessControlFromHandle(
  handleId: number,
  require: boolean,
  label: string,
): Promise<boolean> {
  if (typeof BeebeebCryptoModule.replaceKeychainAccessControlFromHandle !== 'function') return false
  return BeebeebCryptoModule.replaceKeychainAccessControlFromHandle(handleId, require, label)
}

/**
 * Mirror auth state into the iOS App Group so the File Provider can upload,
 * download, and update encrypted files from the system Files app.
 */
export async function mirrorSessionToAppGroup(
  token: string | null,
  baseUrl: string | null,
): Promise<boolean> {
  if (typeof BeebeebCryptoModule.mirrorSessionToAppGroup !== 'function') return false
  return BeebeebCryptoModule.mirrorSessionToAppGroup(token, baseUrl)
}

/** Mirror the server client-session id used by native iOS backup heartbeats. */
export async function mirrorBackupClientSession(sessionId: string | null): Promise<boolean> {
  if (typeof BeebeebCryptoModule.mirrorBackupClientSession !== 'function') return false
  return BeebeebCryptoModule.mirrorBackupClientSession(sessionId)
}

/**
 * Task 1594 round 2 (F3/F6). Mirror the vault key's proven owner into the
 * SHARED keychain so the File Provider / Share Extension can refuse to use a
 * key that has not been proven to belong to the currently signed-in account.
 * Called only from `src/lib/key-ownership.ts` (`writeKeyOwner`/`clearKeyOwner`).
 */
export async function mirrorKeyOwner(userId: string | null): Promise<boolean> {
  if (typeof BeebeebCryptoModule.mirrorKeyOwner !== 'function') return false
  return BeebeebCryptoModule.mirrorKeyOwner(userId)
}

/**
 * Task 1594 round 2 (F3/F6). Mirror who is CURRENTLY signed in into the
 * SHARED keychain, alongside `mirrorKeyOwner`'s value. Called only from
 * `src/lib/key-ownership.ts` (`mirrorSignedInUserId`).
 */
export async function mirrorSessionUserId(userId: string | null): Promise<boolean> {
  if (typeof BeebeebCryptoModule.mirrorSessionUserId !== 'function') return false
  return BeebeebCryptoModule.mirrorSessionUserId(userId)
}

/**
 * Legacy cleanup shim. Older debug simulator builds mirrored the raw master key
 * into App Group defaults for File Provider QA. Current builds never persist
 * raw vault keys in App Group storage; native iOS removes any stale value and
 * returns false.
 */
export async function mirrorSimulatorFileProviderMasterKey(masterKeyBase64: string | null): Promise<boolean> {
  if (typeof BeebeebCryptoModule.mirrorSimulatorFileProviderMasterKey !== 'function') return false
  return BeebeebCryptoModule.mirrorSimulatorFileProviderMasterKey(masterKeyBase64)
}

/**
 * Register the app's iOS File Provider domain so Beebeeb appears under
 * Files.app Locations. The native implementation is idempotent.
 */
export async function registerFileProviderDomain(): Promise<FileProviderDomainRegistrationResult> {
  if (typeof BeebeebCryptoModule.registerFileProviderDomain !== 'function') {
    return {
      supported: false,
      identifier: 'io.beebeeb.files',
      displayName: 'Beebeeb',
      registered: false,
      added: false,
      removedBeforeAdd: false,
      domainCount: 0,
      rootEnumerationSignaled: false,
      workingSetEnumerationSignaled: false,
    }
  }
  return BeebeebCryptoModule.registerFileProviderDomain()
}

/** List registered File Provider domains. Intended for QA/debug tooling. */
export async function listFileProviderDomains(): Promise<FileProviderDomainInfo[]> {
  if (typeof BeebeebCryptoModule.listFileProviderDomains !== 'function') return []
  return BeebeebCryptoModule.listFileProviderDomains()
}

/** Remove the Beebeeb File Provider domain and revoke any active Files access window. */
export async function unregisterFileProviderDomain(): Promise<FileProviderDomainRegistrationResult> {
  if (typeof BeebeebCryptoModule.unregisterFileProviderDomain !== 'function') {
    return {
      supported: false,
      identifier: 'io.beebeeb.files',
      displayName: 'Beebeeb',
      registered: false,
      added: false,
      removedBeforeAdd: false,
      domainCount: 0,
      rootEnumerationSignaled: false,
      workingSetEnumerationSignaled: false,
    }
  }
  return BeebeebCryptoModule.unregisterFileProviderDomain()
}

/** Show or hide Beebeeb under iOS Files.app Locations. */
export async function setFileProviderEnabled(enabled: boolean): Promise<FileProviderDomainRegistrationResult> {
  if (typeof BeebeebCryptoModule.setFileProviderEnabled !== 'function') {
    return {
      supported: false,
      identifier: 'io.beebeeb.files',
      displayName: 'Beebeeb',
      registered: false,
      added: false,
      removedBeforeAdd: false,
      domainCount: 0,
      rootEnumerationSignaled: false,
      workingSetEnumerationSignaled: false,
    }
  }
  return BeebeebCryptoModule.setFileProviderEnabled(enabled)
}

export async function getFileProviderPrivacyState(): Promise<FileProviderPrivacyState> {
  if (typeof BeebeebCryptoModule.getFileProviderPrivacyState !== 'function') {
    return {
      supported: false,
      showInFiles: false,
      trustedMountEnabled: false,
      mounted: false,
      cacheDatabaseReady: false,
      requireDeviceAuth: true,
      unlockedUntilMs: 0,
      unlockWindowSeconds: 0,
      locked: true,
    }
  }
  return BeebeebCryptoModule.getFileProviderPrivacyState()
}

/** Mount Beebeeb as a trusted iOS Files location. Device-owner auth happens before this call. */
export async function mountFileProviderAccess(): Promise<FileProviderDomainRegistrationResult> {
  if (typeof BeebeebCryptoModule.mountFileProviderAccess !== 'function') {
    return {
      supported: false,
      identifier: 'io.beebeeb.files',
      displayName: 'Beebeeb',
      registered: false,
      added: false,
      removedBeforeAdd: false,
      domainCount: 0,
      rootEnumerationSignaled: false,
      workingSetEnumerationSignaled: false,
    }
  }
  return BeebeebCryptoModule.mountFileProviderAccess()
}

/** Remove the trusted iOS Files mount and revoke all File Provider shared state. */
export async function removeFileProviderAccess(): Promise<FileProviderDomainRegistrationResult> {
  if (typeof BeebeebCryptoModule.removeFileProviderAccess !== 'function') {
    return unregisterFileProviderDomain()
  }
  return BeebeebCryptoModule.removeFileProviderAccess()
}

export async function setFileProviderAuthRequired(required: boolean): Promise<FileProviderPrivacyState> {
  if (typeof BeebeebCryptoModule.setFileProviderAuthRequired !== 'function') {
    return getFileProviderPrivacyState()
  }
  return BeebeebCryptoModule.setFileProviderAuthRequired(required)
}

export async function unlockFileProviderAccess(): Promise<FileProviderPrivacyState> {
  if (typeof BeebeebCryptoModule.unlockFileProviderAccess !== 'function') {
    return getFileProviderPrivacyState()
  }
  return BeebeebCryptoModule.unlockFileProviderAccess()
}

export async function lockFileProviderAccess(): Promise<FileProviderPrivacyState> {
  if (typeof BeebeebCryptoModule.lockFileProviderAccess !== 'function') {
    return getFileProviderPrivacyState()
  }
  return BeebeebCryptoModule.lockFileProviderAccess()
}

/**
 * Remove and re-add the Beebeeb File Provider domain. Intended for QA/debug
 * resets when Files.app state is stale.
 */
export async function resetFileProviderDomain(): Promise<FileProviderDomainRegistrationResult> {
  if (typeof BeebeebCryptoModule.resetFileProviderDomain !== 'function') {
    return {
      supported: false,
      identifier: 'io.beebeeb.files',
      displayName: 'Beebeeb',
      registered: false,
      added: false,
      removedBeforeAdd: false,
      domainCount: 0,
      rootEnumerationSignaled: false,
      workingSetEnumerationSignaled: false,
    }
  }
  return BeebeebCryptoModule.resetFileProviderDomain()
}

// ─── File Provider cache pre-population ─────────────────────────────────────

/**
 * Entry shape accepted by `syncFileProviderCache`. The main app decrypts
 * filenames on the JS side and pushes them into the shared SQLite cache so
 * the File Provider extension can display real names without needing the
 * BeebeebCore xcframework.
 */
export interface FileProviderCacheEntry {
  id: string
  parent_id?: string | null
  name_encrypted?: string | null
  name_decrypted?: string | null
  mime_type?: string | null
  size_bytes?: number
  is_folder?: boolean
  created_at?: string | null
  updated_at?: string | null
}

/**
 * What a write to the shared File Provider cache answers (LD-0002 round 2,
 * `0xdead10cc`). iOS kills an app that holds a lock on an app-group file when
 * it suspends it, so the native side opens no connection once background time
 * has ended: `not_now` means NOTHING was written and the caller must retry when
 * the app is foreground again (`file-provider-cache-write.ts` queues that).
 * `count` is the rows written or removed (for `setFileProviderProtectedFolder`
 * 1 = published, 0 = could not be).
 */
export type FileProviderCacheWriteResult =
  | { status: 'ok'; count: number }
  | { status: 'not_now' }
  /** The write FAILED with background time left (busy past the timeout, a full disk): rolled back, nothing written, not a refusal to retry blindly. */
  | { status: 'failed' }

/** An older native build answers a bare number (or boolean): that is an `ok`. */
export function toFileProviderCacheWriteResult(raw: unknown): FileProviderCacheWriteResult {
  if (raw && typeof raw === 'object' && (raw as { status?: unknown }).status === 'not_now') {
    return { status: 'not_now' }
  }
  if (raw && typeof raw === 'object' && (raw as { status?: unknown }).status === 'failed') {
    return { status: 'failed' }
  }
  if (raw && typeof raw === 'object') {
    const count = (raw as { count?: unknown }).count
    return { status: 'ok', count: typeof count === 'number' ? count : 0 }
  }
  if (typeof raw === 'number') return { status: 'ok', count: raw }
  if (typeof raw === 'boolean') return { status: 'ok', count: raw ? 1 : 0 }
  return { status: 'ok', count: 0 }
}

/**
 * Write pre-decrypted file entries to the shared App Group SQLite cache.
 * Resolves `{status: 'ok', count}` (rows written) or `{status: 'not_now'}`
 * (see `FileProviderCacheWriteResult`). iOS only; no-op on Android.
 *
 * `prune` controls whether rows no longer present are deleted. Pass `true`
 * ONLY when `entries` is the COMPLETE child set for every parent it touches
 * (a full folder listing) — the native side then deletes any cached row under
 * those parents that is not in the incoming set, mirroring the File Provider
 * extension's CacheManager.replaceChildren(parent:with:). Pass `false` (the
 * default) for a partial push (e.g. a single-folder decrypted-name refresh),
 * where deleting "missing" siblings would be wrong.
 *
 * `pruneParents` (only meaningful with `prune: true`) names the parent
 * identifiers whose COMPLETE child set is represented by `entries` — including
 * parents that became EMPTY (every child trashed/deleted remotely), which would
 * otherwise contribute no rows to `entries` and so never get pruned/signaled.
 * Each id is a parent string; use `null` for the root container. The native
 * side seeds these parents with an empty keep-set before the entry loop, so an
 * empty push still deletes every surviving row under them and re-enumerates.
 */
export async function syncFileProviderCache(
  entries: FileProviderCacheEntry[],
  prune = false,
  pruneParents: (string | null)[] | null = null,
): Promise<FileProviderCacheWriteResult> {
  if (typeof BeebeebCryptoModule.syncFileProviderCache !== 'function') return { status: 'ok', count: 0 }
  return toFileProviderCacheWriteResult(await BeebeebCryptoModule.syncFileProviderCache(entries, prune, pruneParents))
}

/**
 * Delete specific entries from the shared App Group SQLite cache and signal the
 * File Provider to re-enumerate their parent folders. Used for local
 * trash/delete write-through so a file removed from inside the app disappears
 * from the iOS Files app immediately. Resolves the rows removed, or `not_now`
 * (see `FileProviderCacheWriteResult`). iOS only; no-op (0 removed) on Android
 * or builds without the native bridge.
 */
export async function removeFileProviderEntries(ids: string[]): Promise<FileProviderCacheWriteResult> {
  if (ids.length === 0) return { status: 'ok', count: 0 }
  if (typeof BeebeebCryptoModule.removeFileProviderEntries !== 'function') return { status: 'ok', count: 0 }
  return toFileProviderCacheWriteResult(await BeebeebCryptoModule.removeFileProviderEntries(ids))
}

/**
 * When the Files extension last told Files "Authentication Required" (Unix seconds), or null.
 * iOS only; null elsewhere or on an older native build.
 */
export async function getFileProviderAuthRequiredAt(): Promise<number | null> {
  if (typeof BeebeebCryptoModule.getFileProviderAuthRequiredAt !== 'function') return null
  const value = await BeebeebCryptoModule.getFileProviderAuthRequiredAt()
  return typeof value === 'number' ? value : null
}

/** Forgets that record once the app has handled it. */
export async function clearFileProviderAuthRequired(): Promise<boolean> {
  if (typeof BeebeebCryptoModule.clearFileProviderAuthRequired !== 'function') return false
  return BeebeebCryptoModule.clearFileProviderAuthRequired()
}

/** Signals Files to reload the root and the working set. */
export async function signalFileProviderEnumerators(): Promise<boolean> {
  if (typeof BeebeebCryptoModule.signalFileProviderEnumerators !== 'function') return false
  return BeebeebCryptoModule.signalFileProviderEnumerators()
}

/** Signals the read-only Beebeeb Trash folder without adding it to Recents/search. */
export async function signalFileProviderTrashEnumerator(): Promise<boolean> {
  if (typeof BeebeebCryptoModule.signalFileProviderTrashEnumerator !== 'function') return false
  return BeebeebCryptoModule.signalFileProviderTrashEnumerator()
}

/**
 * Publish the id of the protected root "Backups" folder to the Files app extension (`null`
 * clears it), so the extension offers no delete, rename or move for it. iOS only; no-op
 * (`count` 0) on Android or builds without the native bridge. `not_now`: see
 * `FileProviderCacheWriteResult`.
 */
export async function setFileProviderProtectedFolder(id: string | null): Promise<FileProviderCacheWriteResult> {
  if (typeof BeebeebCryptoModule.setFileProviderProtectedFolder !== 'function') return { status: 'ok', count: 0 }
  return toFileProviderCacheWriteResult(await BeebeebCryptoModule.setFileProviderProtectedFolder(id))
}

// ─── Run diagnostics ────────────────────────────────────────────────────────

/** What the native side knows about how the previous run ended (plain numbers only). */
export interface PreviousRunNativeFacts {
  /** iOS posted willTerminate: the app was closed normally. */
  cleanExit: boolean
  /** MetricKit crash diagnostics not yet read (exception type / signal numbers). */
  crashes: Array<{ exceptionType?: number; signal?: number }>
}

/** How the previous run ended. Empty facts on builds without the native bridge. */
export async function consumePreviousRunNative(): Promise<PreviousRunNativeFacts> {
  try {
    if (typeof BeebeebCryptoModule.consumePreviousRunNative !== 'function') return { cleanExit: false, crashes: [] }
    const facts = await BeebeebCryptoModule.consumePreviousRunNative()
    return {
      cleanExit: facts?.cleanExit === true,
      crashes: Array.isArray(facts?.crashes) ? facts.crashes : [],
    }
  } catch {
    return { cleanExit: false, crashes: [] }
  }
}

/** This process's memory footprint (phys_footprint) in MB, or null when unavailable. */
export function memoryFootprintMbNative(): number | null {
  try {
    if (typeof BeebeebCryptoModule.memoryFootprintBytesNative !== 'function') return null
    const bytes = Number(BeebeebCryptoModule.memoryFootprintBytesNative())
    return Number.isFinite(bytes) && bytes > 0 ? Math.round(bytes / (1024 * 1024)) : null
  } catch {
    return null
  }
}

// ─── Rust upload bridge ────────────────────────────────────────────────────
//
// Calls the Rust `uploadEncryptedFile()` from the beebeeb-upload crate via
// the native module. The caller provides pre-encrypted chunk file paths and
// the Rust function handles init -> chunk upload -> complete in one call.

export interface UploadEncryptedFileResult {
  fileId: string
  uploadSessionId: string
  chunksUploaded: number
  totalBytes: number
}

export interface DownloadAndDecryptFileNativeResult {
  outputPath: string
  outputUri: string
  plaintextSize: number
  chunksDecrypted: number
}

/**
 * What makes a polled progress snapshot new for the UI: every field the progress row renders.
 * Task 2335 — the old key (`stage` + `chunksCompleted ?? bytesDownloaded`) dropped a stream's
 * startup events that change only `bytesTotal` or `buffering` ("Buffering 0 B of N" never
 * showed, and the "of N" went stale when the tail's length arrived).
 */
function previewProgressKey(ev: PreviewLoadProgressEvent): string {
  return [
    ev.stage,
    ev.chunksCompleted ?? '',
    ev.chunksTotal ?? '',
    ev.bytesDownloaded ?? '',
    ev.bytesTotal ?? '',
    ev.streaming === true ? 'streaming' : '',
    ev.buffering === true ? 'buffering' : '',
  ].join(':')
}

export interface PreviewLoadProgressEvent {
  requestId: string
  fileId: string
  stage: 'downloading' | 'decrypting' | 'complete' | 'error'
  bytesDownloaded?: number
  bytesTotal?: number
  chunksCompleted?: number
  chunksTotal?: number
  error?: string
  /** Task 1683j — the event belongs to a streaming session (buffered-% UI). */
  streaming?: boolean
  /**
   * Task 2335 — a stream's startup download (chunk 0 and the tail, before the
   * player has a URL): `bytesTotal` is the bytes it needs before playback, not
   * the whole file.
   */
  buffering?: boolean
}

/**
 * Upload a file using the Rust upload crate. Expects pre-encrypted chunk
 * files on disk. Handles the full upload protocol (init, chunk upload,
 * complete) in a single call.
 */
export async function uploadEncryptedFileNative(
  apiUrl: string,
  token: string,
  fileId: string,
  nameEncrypted: string,
  parentId: string | null,
  mimeType: string | null,
  isMedia: boolean,
  chunkPaths: string[],
  originalSize: number,
  createdAt: string | null,
): Promise<UploadEncryptedFileResult> {
  return BeebeebCryptoModule.uploadEncryptedFileNative({
    apiUrl,
    token,
    fileId,
    nameEncrypted,
    parentId,
    mimeType,
    isMedia,
    chunkPaths,
    originalSize,
    createdAt,
  })
}

/**
 * Download an encrypted file and decrypt it directly to disk in native code.
 * JS passes only an opaque master-key handle and receives the output URI.
 */
export async function downloadAndDecryptFileNative(
  /**
   * Task 1683h — nullable: null means the native module resolves the master
   * key itself (awaiting its internal key-loaded latch). A stale native
   * build that still declares a non-null Int will fail the argument
   * conversion, which the caller treats as not-available → the 1683g gated
   * fallback still protects legacy builds.
   */
  handleId: number | null,
  apiUrl: string,
  token: string,
  fileId: string,
  outputUri: string,
  options: { onProgress?: (event: PreviewLoadProgressEvent) => void; signal?: AbortSignal } = {},
): Promise<DownloadAndDecryptFileNativeResult> {
  if (typeof BeebeebCryptoModule.downloadAndDecryptFileNative !== 'function') {
    throw new Error('downloadAndDecryptFileNative is not available in this native build')
  }

  const requestId = `preview-${fileId}-${Date.now()}-${Math.random().toString(36).slice(2)}`
  let abortListener: (() => void) | null = null
  let poll: ReturnType<typeof setInterval> | null = null

  if (options.onProgress && typeof BeebeebCryptoModule.getPreviewLoadProgress === 'function') {
    let lastKey = ''
    poll = setInterval(() => {
      const ev = BeebeebCryptoModule.getPreviewLoadProgress(requestId)
      if (ev && ev.requestId === requestId) {
        const k = previewProgressKey(ev as PreviewLoadProgressEvent)
        if (k !== lastKey) {
          lastKey = k
          options.onProgress?.(ev as PreviewLoadProgressEvent)
        }
      }
    }, 200)
  }

  if (options.signal?.aborted) {
    if (poll) clearInterval(poll)
    throw abortError()
  }

  if (options.signal) {
    abortListener = () => {
      if (poll) clearInterval(poll)
      if (typeof BeebeebCryptoModule.cancelDownloadAndDecryptFileNative === 'function') {
        void BeebeebCryptoModule.cancelDownloadAndDecryptFileNative(requestId).catch(() => {})
      }
    }
    options.signal.addEventListener('abort', abortListener, { once: true })
  }

  try {
    return await BeebeebCryptoModule.downloadAndDecryptFileNative(
      handleId,
      apiUrl,
      token,
      fileId,
      outputUri,
      requestId,
    )
  } catch (error) {
    if (options.signal?.aborted) {
      throw abortError()
    }
    throw error
  } finally {
    const finalEv = BeebeebCryptoModule.getPreviewLoadProgress?.(requestId)
    if (finalEv && finalEv.requestId === requestId) {
      options.onProgress?.(finalEv as PreviewLoadProgressEvent)
    }
    if (poll) clearInterval(poll)
    if (options.signal && abortListener) {
      options.signal.removeEventListener('abort', abortListener)
    }
  }
}

export type StreamVideoTerminalStatus =
  | { stage: 'complete'; event?: PreviewLoadProgressEvent | null }
  | { stage: 'error'; event?: PreviewLoadProgressEvent | null; error: string }
  | { stage: 'cancelled'; event?: PreviewLoadProgressEvent | null }

export interface StreamVideoNativeResult {
  /** The loopback URI the player reads (the streaming engine's range server). */
  streamUri: string
  /** Where the final plaintext lands (the preview-cache copy) on completion. */
  outputUri: string
  outputPath: string
  plaintextSize: number
  chunkCount: number
  streamId: string
  /** JS-generated request id used by progress polling and legacy cancellation. */
  requestId: string
  /** Cancels the native stream pump/range server. Idempotent. */
  cancel: () => Promise<void>
  /** Resolves when the native stream reaches complete/error/teardown or is cancelled. */
  terminal: Promise<void>
  /** Non-rejecting terminal outcome; consumers use this to avoid joining failed loopback routes. */
  terminalStatus: Promise<StreamVideoTerminalStatus>
}

/** Progress-poll cadence — matches downloadAndDecryptFileNative's 200 ms. */
const POLL_INTERVAL_MS = 200

/**
 * True when this native build carries the 1683j streaming engine (Android
 * today; the iOS port is recorded in the task file as future work).
 */
export function isStreamVideoNativeAvailable(): boolean {
  return typeof BeebeebCryptoModule.streamVideoNative === 'function'
}

/**
 * Task 1683j — chunked streaming video playback: native fetches the vault's
 * per-chunk AEAD frames, decrypts ahead of the playhead (tail-first, so the
 * MP4 moov parse is unblocked), and serves the decrypted output to ExoPlayer
 * over a loopback range server. The promise resolves once the head is
 * PLAYABLE (chunk 0 + the last chunk decrypted) with the stream URI; the
 * pump keeps filling in the background and the final plaintext lands at
 * `outputPath` (the preview-cache copy) on completion.
 *
 * Progress: the same `getPreviewLoadProgress(requestId)` snapshots as the
 * whole-file path — the streaming session's `decrypting` events carry
 * `streaming: true`, which the UI maps to "Streaming · N% buffered". The
 * poll deliberately OUTLIVES the promise: the session keeps decrypting after
 * playback started, and the poll ends only when the snapshot hits a terminal
 * stage, VANISHES (the session's teardown clears the registry — the reliable
 * completion signal after a long playback), or the caller aborts.
 *
 * Cancel: iOS builds may expose `cancelVideoStreamNative(streamId)` for the
 * stream server. Older Android builds hook into the existing
 * `cancelDownloadAndDecryptFileNative(requestId)` surface, so JS keeps both.
 */
export async function streamVideoNative(
  handleId: number | null,
  apiUrl: string,
  token: string,
  fileId: string,
  outputUri: string,
  sizeBytes: number | null,
  chunkCount: number | null,
  options: { onProgress?: (event: PreviewLoadProgressEvent) => void; signal?: AbortSignal } = {},
): Promise<StreamVideoNativeResult> {
  if (typeof BeebeebCryptoModule.streamVideoNative !== 'function') {
    throw new Error('streamVideoNative is not available in this native build')
  }

  const requestId = `stream-${fileId}-${Date.now()}-${Math.random().toString(36).slice(2)}`
  let streamId: string | null = null
  let terminalResolve!: () => void
  let terminalStatusResolve!: (status: StreamVideoTerminalStatus) => void
  const terminal = new Promise<void>((resolve) => { terminalResolve = resolve })
  const terminalStatus = new Promise<StreamVideoTerminalStatus>((resolve) => { terminalStatusResolve = resolve })
  let lastTerminalEvent: PreviewLoadProgressEvent | null = null
  const readSnapshot = (): PreviewLoadProgressEvent | null => {
    const ev = BeebeebCryptoModule.getPreviewLoadProgress?.(requestId)
    return ev && ev.requestId === requestId ? (ev as PreviewLoadProgressEvent) : null
  }
  const cancelNativeOnly = async () => {
    if (streamId && typeof BeebeebCryptoModule.cancelVideoStreamNative === 'function') {
      await BeebeebCryptoModule.cancelVideoStreamNative(streamId).catch(() => {})
      return
    }
    if (typeof BeebeebCryptoModule.cancelDownloadAndDecryptFileNative === 'function') {
      await BeebeebCryptoModule.cancelDownloadAndDecryptFileNative(requestId).catch(() => {})
    }
  }

  // Long-lived progress pump (see doc comment): stops on a terminal stage,
  // on the snapshot vanishing (session teardown), on abort, or at a 2 h
  // safety cap.
  let lastKey = ''
  let lastSeenStage: string | null = null
  let pollFinished = false
  let terminalFinished = false
  let cancelTerminalPending = false
  let poll: ReturnType<typeof setInterval> | null = null
  const stopPoll = () => {
    if (poll) {
      clearInterval(poll)
      poll = null
    }
  }
  const statusFromEvent = (event: PreviewLoadProgressEvent | null): StreamVideoTerminalStatus => {
    if (event?.stage === 'error') {
      return { stage: 'error', event, error: event.error || 'Video stream failed.' }
    }
    return { stage: 'complete', event }
  }
  const finishTerminal = (synthetic?: PreviewLoadProgressEvent, status?: StreamVideoTerminalStatus) => {
    if (terminalFinished) return
    terminalFinished = true
    pollFinished = true
    stopPoll()
    options.signal?.removeEventListener('abort', abortListener)
    if (synthetic) {
      lastTerminalEvent = synthetic
      options.onProgress?.(synthetic)
    }
    terminalStatusResolve(status ?? statusFromEvent(lastTerminalEvent))
    terminalResolve()
  }
  const stopPollingForCancel = () => {
    if (pollFinished) return
    pollFinished = true
    stopPoll()
    options.signal?.removeEventListener('abort', abortListener)
  }
  const cancelAndFinishTerminal = async () => {
    if (terminalFinished) return
    cancelTerminalPending = true
    stopPollingForCancel()
    await cancelNativeOnly()
    finishTerminal(undefined, { stage: 'cancelled', event: lastTerminalEvent })
  }
  const forward = (ev: PreviewLoadProgressEvent) => {
    const k = previewProgressKey(ev)
    if (k !== lastKey) {
      lastKey = k
      options.onProgress?.(ev)
    }
  }
  poll = setInterval(() => {
    if (pollFinished) return
    const ev = readSnapshot()
    if (!ev) {
      // Snapshot gone: the session's terminal cleanup cleared the registry.
      // Surface a synthetic completion (unless we saw an error) so the UI's
      // buffered badge retires, then stop.
      if (lastSeenStage && lastSeenStage !== 'error') {
        finishTerminal({ requestId, fileId, stage: 'complete' })
      }
      return
    }
    lastSeenStage = ev.stage
    forward(ev)
    if (ev.stage === 'complete' || ev.stage === 'error') {
      lastTerminalEvent = ev
      finishTerminal()
    }
  }, POLL_INTERVAL_MS)

  const abortListener = () => {
    void cancelAndFinishTerminal()
  }
  if (options.signal?.aborted) {
    abortListener()
    throw abortError()
  }
  options.signal?.addEventListener('abort', abortListener, { once: true })

  try {
    const result = (await BeebeebCryptoModule.streamVideoNative({
      requestId,
      handleId,
      apiUrl,
      token,
      fileId,
      outputUri,
      sizeBytes: sizeBytes ?? null,
      chunkCount: chunkCount ?? null,
    })) as StreamVideoNativeResult
    streamId = result.streamId
    return {
      ...result,
      requestId,
      cancel: cancelAndFinishTerminal,
      terminal,
      terminalStatus,
    }
  } catch (error) {
    if (options.signal?.aborted) {
      throw abortError()
    }
    throw error
  } finally {
    // The native call settled: forward the last snapshot (a pre-playable
    // failure's error event, if any), and stop the poll ONLY on failure —
    // a resolved stream keeps pumping after playback started, so the poll
    // stays alive until its own terminal rule fires.
    const finalEv = readSnapshot()
    let finalStatus: StreamVideoTerminalStatus | undefined
    if (finalEv) {
      options.onProgress?.(finalEv)
      if (finalEv.stage === 'complete' || finalEv.stage === 'error') {
        lastTerminalEvent = finalEv
        finalStatus = statusFromEvent(finalEv)
      }
    }
    if (!cancelTerminalPending && !(finalEv && finalEv.stage === 'decrypting' && finalEv.streaming === true)) {
      finishTerminal(undefined, finalStatus)
    }
  }
}

// ─── Backup management ──────────────────────────────────────────────────────

export interface NativeBackupProgress {
  total: number
  completed: number
  inProgress: number
  pending?: number
  waitingToEncrypt?: number
  encryptedPendingUpload?: number
  uploading?: number
  failed?: number
  state?: string
  reason?: string
  lastBackupAt: string | null
  /**
   * Task 1599 followup 2 — a STICKY signal, distinct from `reason` above
   * (which is recomputed fresh from live counters on every poll): set once
   * the native engine confirms a 409 `account_mismatch` on an authenticated
   * upload mutation (the session no longer matches the account the loaded
   * master key is bound to) and cleared only by a fresh, JS-confirmed
   * sign-in. `null`/undefined when nothing stopped the engine for this
   * reason.
   */
  accountMismatchReason?: string | null
  /**
   * Task 1599 followups round 3 (P1) — a monotonic counter, incremented
   * every time native sets a NEW `accountMismatchReason` (never reset). JS
   * uses this to tell "this reason was raised during MY session" apart from
   * "this reason is a leftover from before I started polling" — see
   * `backup-context.tsx`'s `reduceAccountMismatchPoll` for the sign-in
   * lockout loop this guards against. `undefined` on a build predating this
   * field; treated as `0`.
   */
  accountMismatchGeneration?: number
  /**
   * Task 1599 followups round 3 (P2) — set when `NativeBackupEngine.start()`
   * refuses to even attempt loading the master key because its OWN local
   * ownership check (cached-handle owner, or the shared keychain "proven
   * vault key owner" mirror) does not confirm the signed-in account. Unlike
   * `accountMismatchReason` above (server-confirmed, via a 409), this never
   * involves a network round-trip — purely local. The honest message to
   * show; `null`/undefined when nothing is refusing to start for this
   * reason.
   */
  ownerUnconfirmedReason?: string | null
  /**
   * Task 1605 (PR #155 review thread PRRT_kwDOSLX6T86nRLw0) — set when the
   * server confirmed (on a request the native engine itself sent) that
   * this account cannot store data right now for a BILLING reason: a
   * never-paid mandated trial cancelled before its first charge, a lapsed
   * trial/plan, no plan at all, or the 25 GB trial cap. Unlike
   * `accountMismatchReason` above (the SESSION doesn't match the account —
   * ends it) this IS the right account, so it never ends the JS session;
   * like `ownerUnconfirmedReason` it is purely informational. Cleared by
   * native itself on the next successful `start()` call (native's own
   * `accountRefusalStopReason` doc comment). The honest message to show;
   * `null`/undefined when nothing is refusing to upload for this reason.
   */
  accountRefusalReason?: string | null
  /**
   * Task 1667 round 6 — set when the native engine refused to start because
   * it could not open (or empty) the camera-roll backup manifest; it retries
   * on its own (2, 4, 8, 16, then every 30 s) and clears this on the first
   * open that works, on stop and on sign-out. The honest message to show;
   * `null`/undefined otherwise.
   */
  manifestUnavailableReason?: string | null
  /**
   * Task 1667 round 12 — set while camera-roll uploads are paused on the
   * server check: the server cannot say which photos this device already
   * backed up (no `backed_up`, task 2036), the check failed, or the device id
   * is not available yet. Native retries on its own and clears it on the next
   * check that answers, on stop and on sign-out. The honest message to show;
   * `null`/undefined otherwise.
   */
  serverCheckPausedReason?: string | null
}

export type NativeBackupDiagnostics = Record<string, unknown>

export type NativeBackupCategory = 'camera_roll' | 'contacts' | 'calendar'

export interface NativeCategoryBackupStatus {
  lastScanAt: string | null
  lastScanCount: number
  lastUploadAt: string | null
  hasParentFolder?: boolean
  /** Task 0819: the configured category folder id (Contacts//Calendar/). The
   *  reconcile checks it against /files/index to detect a server-side deletion. */
  parentFolderId?: string | null
  hasKnownBackupState?: boolean
  /** A backup run is in flight (in memory only; never left over from a dead process). */
  running?: boolean
  progressDone?: number
  progressTotal?: number
  /** The OS permission is denied or restricted right now. */
  permissionDenied?: boolean
  /** The user shared only some contacts with the app (limited access). */
  limitedAccess?: boolean
  /** Outcome of the last run; a failed run leaves the last good backup untouched. */
  lastRunStatus?: 'ok' | 'failed' | null
  lastRunAt?: string | null
  /** `permission_denied`, `limited_access`, `incomplete_export`, `baseline_unavailable`, `nothing_to_back_up`, `verify_failed`, `export_failed` or `upload_failed`. */
  lastError?: string | null
  /** Entries counted when the exported file was parsed back, and when. */
  verifiedCount?: number | null
  /** Count of the export refused as `incomplete_export`; null otherwise. */
  refusedCount?: number | null
  verifiedAt?: string | null
  /** Uploaded runs, oldest first (capped), used to put counts on the version list. */
  runs?: { at: string; count: number; bytes: number }[]
}

const EMPTY_CATEGORY_BACKUP_STATUS: NativeCategoryBackupStatus = {
  lastScanAt: null,
  lastScanCount: 0,
  lastUploadAt: null,
  hasParentFolder: false,
  parentFolderId: null,
  hasKnownBackupState: false,
  running: false,
  progressDone: 0,
  progressTotal: 0,
  permissionDenied: false,
  limitedAccess: false,
  lastRunStatus: null,
  lastRunAt: null,
  lastError: null,
  verifiedCount: null,
  refusedCount: null,
  verifiedAt: null,
  runs: [],
}

function mapCategoryBackupStatus(status: any): NativeCategoryBackupStatus {
  const runs = Array.isArray(status?.runs)
    ? status.runs
        .filter((r: any) => r && typeof r.at === 'string')
        .map((r: any) => ({ at: String(r.at), count: Number(r.count ?? 0), bytes: Number(r.bytes ?? 0) }))
    : []
  return {
    lastScanAt: status?.lastScanAt ?? null,
    lastScanCount: Number(status?.lastScanCount ?? 0),
    lastUploadAt: status?.lastUploadAt ?? null,
    hasParentFolder: Boolean(status?.hasParentFolder),
    parentFolderId: typeof status?.parentFolderId === 'string' ? status.parentFolderId : null,
    hasKnownBackupState: Boolean(status?.hasKnownBackupState),
    running: Boolean(status?.running),
    progressDone: Number(status?.progressDone ?? 0),
    progressTotal: Number(status?.progressTotal ?? 0),
    permissionDenied: Boolean(status?.permissionDenied),
    limitedAccess: Boolean(status?.limitedAccess),
    lastRunStatus: status?.lastRunStatus === 'ok' || status?.lastRunStatus === 'failed' ? status.lastRunStatus : null,
    lastRunAt: typeof status?.lastRunAt === 'string' ? status.lastRunAt : null,
    lastError: typeof status?.lastError === 'string' ? status.lastError : null,
    verifiedCount: typeof status?.verifiedCount === 'number' ? status.verifiedCount : null,
    refusedCount: typeof status?.refusedCount === 'number' ? status.refusedCount : null,
    verifiedAt: typeof status?.verifiedAt === 'string' ? status.verifiedAt : null,
    runs,
  }
}

/** Set the server folder native backup workers should upload new items into. */
export async function configureBackupFolder(category: NativeBackupCategory, parentFolderId: string | null): Promise<void> {
  if (typeof BeebeebCryptoModule.configureBackupFolder !== 'function') return
  return BeebeebCryptoModule.configureBackupFolder(category, parentFolderId)
}

export interface PhotoBackupAlbum {
  id: string
  title: string
  assetCount: number
}

/** List iOS user albums that can scope camera-roll backup. Empty on unsupported builds/platforms. */
export async function listPhotoBackupAlbums(): Promise<PhotoBackupAlbum[]> {
  if (typeof BeebeebCryptoModule.listPhotoBackupAlbums !== 'function') return []
  const albums = await BeebeebCryptoModule.listPhotoBackupAlbums()
  if (!Array.isArray(albums)) return []
  return albums
    .map((album: any) => ({
      id: String(album?.id ?? ''),
      title: String(album?.title ?? 'Untitled album'),
      assetCount: Number(album?.assetCount ?? 0),
    }))
    .filter((album) => album.id.length > 0 && album.assetCount > 0)
}

/** Empty selection means the default: back up all photos/videos. */
export async function getPhotoBackupSelectedAlbumIds(): Promise<string[]> {
  if (typeof BeebeebCryptoModule.getPhotoBackupSelectedAlbumIds !== 'function') return []
  const ids = await BeebeebCryptoModule.getPhotoBackupSelectedAlbumIds()
  return Array.isArray(ids) ? ids.filter((id): id is string => typeof id === 'string' && id.length > 0) : []
}

/** Persist selected iOS album identifiers. Passing [] restores all-photos backup. */
export async function setPhotoBackupSelectedAlbumIds(albumIds: string[]): Promise<boolean> {
  if (typeof BeebeebCryptoModule.setPhotoBackupSelectedAlbumIds !== 'function') return false
  return BeebeebCryptoModule.setPhotoBackupSelectedAlbumIds(albumIds)
}

/** Whether native camera-roll discovery should include videos. Defaults to true on unsupported builds. */
export async function getPhotoBackupIncludeVideos(): Promise<boolean> {
  if (typeof BeebeebCryptoModule.getPhotoBackupIncludeVideos !== 'function') return true
  return Boolean(await BeebeebCryptoModule.getPhotoBackupIncludeVideos())
}

/** Persist whether native camera-roll discovery should include videos. */
export async function setPhotoBackupIncludeVideos(includeVideos: boolean): Promise<boolean> {
  if (typeof BeebeebCryptoModule.setPhotoBackupIncludeVideos !== 'function') return false
  return BeebeebCryptoModule.setPhotoBackupIncludeVideos(includeVideos)
}

/**
 * Task 1667: hand the canonical device id (`getDeviceId()`) to the native
 * engine, which sends it as `X-Beebeeb-Device-Id` when it records completed
 * uploads in the server's per-device photo-backup map and when it rebuilds an
 * empty manifest from that map. Call before `enablePhotoBackup`. Resolves
 * false on a native build without it.
 */
export async function setBackupDeviceId(
  deviceId: string,
  options: { persisted: boolean } = { persisted: false },
): Promise<boolean> {
  if (typeof BeebeebCryptoModule.setBackupDeviceId !== 'function') return false
  // Task 1667 round 13 (review item 1): native replaces an existing,
  // DIFFERENT id only when this says the id is durable (read from, or
  // persisted to, secure storage). Resolves native's verdict: false when it
  // refused (it logs why) or on a build without the function.
  const accepted = await BeebeebCryptoModule.setBackupDeviceId(deviceId, options.persisted)
  return accepted !== false
}

/**
 * Task 1667 round 2: second half of a sign-out whose native in-place reset of
 * the backup manifest failed (`purgePlaintextStorage()` reported
 * `backupManifestResetFailed`). Call only after the JS expo-sqlite handle on
 * the manifest is closed; `allowUnlink` = that close succeeded. Resolves
 * `{ ok: 0, unlinked: 0 }` on a native build without it. Round 6: `reopened`
 * 1 = the native engine's handle is open again on the resulting file.
 */
export async function finishBackupManifestPurge(
  allowUnlink: boolean,
): Promise<{ ok: number; unlinked: number; reopened?: number }> {
  if (typeof BeebeebCryptoModule.finishBackupManifestPurge !== 'function') return { ok: 0, unlinked: 0 }
  return (await BeebeebCryptoModule.finishBackupManifestPurge(allowUnlink)) as {
    ok: number
    unlinked: number
    reopened?: number
  }
}

/**
 * Task 1667 round 10: the native gate before EVERY JS (expo-sqlite) open of
 * the backup manifest (`BackupDatabase.openAndMigrate`). `priorHandlesClosed`
 * = JS holds no connection on the file right now. `ok` 1: JS may open (no
 * sign-out reset is pending; one still pending was applied natively first).
 * `ok` 0: JS must not open now; `reason` is the native `OpenFailure`.
 * Resolves `{ ok: 1, reason: 'no_native_manifest' }` on a native build
 * without it: no native engine owns the file there (Android), so no native
 * reset can be pending on it.
 */
export async function admitBackupManifestJsOpen(
  priorHandlesClosed: boolean,
): Promise<{ ok: number; reason: string | null }> {
  if (typeof BeebeebCryptoModule.admitBackupManifestJsOpen !== 'function') {
    return { ok: 1, reason: 'no_native_manifest' }
  }
  const r = (await BeebeebCryptoModule.admitBackupManifestJsOpen(priorHandlesClosed)) as {
    ok: number
    reason?: string | null
  }
  return { ok: r.ok, reason: r.reason ?? null }
}

/**
 * Task 1667 round 2: mark every completed camera-roll upload the server's
 * per-device map does not know yet, while the session still works. Call from
 * sign-out BEFORE the session is revoked. Bounded natively (~8 s); what is
 * left is kept for that account's next sign-in on this device.
 */
export async function flushBackupServerMarksForSignOut(): Promise<{ candidates: number; marked: number }> {
  if (typeof BeebeebCryptoModule.flushBackupServerMarksForSignOut !== 'function') return { candidates: 0, marked: 0 }
  return (await BeebeebCryptoModule.flushBackupServerMarksForSignOut()) as { candidates: number; marked: number }
}

/**
 * Start camera roll backup. Registers PHPhotoLibrary observer and schedules BGProcessingTask.
 *
 * `userId` (task 1531 [P0]) tags every newly-staged asset with the account it
 * was encrypted for and, before this call's `start()` drains anything, sweeps
 * any staged asset left over from a DIFFERENT account on this device — see
 * `purgeMismatchedStagedAssets` in NativeBackupEngine.swift. Always pass the
 * currently signed-in user's id, never a cached/stale one.
 */
export async function enablePhotoBackup(authToken: string, userId: string): Promise<void> {
  return BeebeebCryptoModule.enablePhotoBackup(authToken, userId)
}

export async function disablePhotoBackup(): Promise<void> {
  return BeebeebCryptoModule.disablePhotoBackup()
}

/**
 * Task 1531 [P1] round 6 (delta review 3, finding N1): full sign-out /
 * account-switch teardown. Disables Contacts, Calendar and Camera Roll
 * backup and THEN unconditionally clears the shared native account +
 * purges every staged-but-unuploaded asset in one native call — unlike
 * calling `disablePhotoBackup`/`disableContactsBackup`/
 * `disableCalendarBackup` separately (still correct for the single-surface
 * Camera Roll toggle, but NOT for full teardown: `disablePhotoBackup`'s
 * purge is conditional on Contacts/Calendar's own `isBound` state, and
 * Expo dispatches these three native calls serially in call order, so
 * `disablePhotoBackup` always ran BEFORE the other two cleared their own
 * state — the purge was skipped on every sign-out with Contacts/Calendar
 * backup on). Falls back to disabling each surface separately on older
 * native builds that don't expose this yet.
 */
export async function teardownAllBackup(): Promise<void> {
  if (typeof BeebeebCryptoModule.teardownAllBackup !== 'function') {
    await Promise.all([
      disablePhotoBackup().catch(() => {}),
      disableContactsBackup().catch(() => {}),
      disableCalendarBackup().catch(() => {}),
    ]);
    return;
  }
  return BeebeebCryptoModule.teardownAllBackup()
}

/**
 * Start contacts backup. Requests CNContactStore access and uploads an
 * encrypted vCard.
 *
 * `userId` (task 1531 [P0]) binds every upload to the account it was
 * exported for — `NativeEncryptedBackupUploader` refuses to upload when it
 * no longer matches the device's current account. Always pass the currently
 * signed-in user's id, never a cached/stale one.
 */
export async function enableContactsBackup(authToken: string, userId: string): Promise<void> {
  return BeebeebCryptoModule.enableContactsBackup(authToken, userId)
}

/** Resume contacts backup observers without forcing an immediate export. */
export async function resumeContactsBackup(authToken: string, userId: string): Promise<void> {
  if (typeof BeebeebCryptoModule.resumeContactsBackup !== 'function') {
    return BeebeebCryptoModule.enableContactsBackup(authToken, userId)
  }
  return BeebeebCryptoModule.resumeContactsBackup(authToken, userId)
}

/** Bind Contacts backup and request access without starting an export. */
export async function prepareContactsBackup(authToken: string, userId: string): Promise<void> {
  if (typeof BeebeebCryptoModule.prepareContactsBackup !== 'function') {
    throw new Error('Contacts backup is not available in this build.')
  }
  return BeebeebCryptoModule.prepareContactsBackup(authToken, userId)
}

export async function disableContactsBackup(): Promise<void> {
  return BeebeebCryptoModule.disableContactsBackup()
}

export async function getContactsBackupStatus(): Promise<NativeCategoryBackupStatus> {
  if (typeof BeebeebCryptoModule.getContactsBackupStatus !== 'function') {
    return EMPTY_CATEGORY_BACKUP_STATUS
  }
  return mapCategoryBackupStatus(await BeebeebCryptoModule.getContactsBackupStatus())
}

export type NativeCategoryBackupRunAdmission =
  | 'started'
  | 'already_running'
  | 'not_bound'
  | 'account_refused'

function requireCategoryBackupStarted(
  kind: 'Contacts' | 'Calendar',
  admission: unknown,
): 'started' {
  if (admission === 'started') return admission
  if (admission === 'already_running') throw new Error(`${kind} backup is already running.`)
  if (admission === 'not_bound') throw new Error(`${kind} backup is not ready yet. Try again.`)
  if (admission === 'account_refused') throw new Error(`${kind} backup is paused for this account.`)
  throw new Error(`${kind} backup could not confirm that it started.`)
}

/** Run a contacts backup now and reject unless native accepted the run. */
export async function runContactsBackupNow(options?: { force?: boolean }): Promise<'started'> {
  if (typeof BeebeebCryptoModule.runContactsBackupNow !== 'function') {
    throw new Error('Contacts backup is not available in this build.')
  }
  // `force` skips the incomplete-export rule for this one run; verification still applies.
  const admission = await BeebeebCryptoModule.runContactsBackupNow(options?.force === true)
  return requireCategoryBackupStarted('Contacts', admission)
}

/** Run a calendar backup now and reject unless native accepted the run. */
export async function runCalendarBackupNow(options?: { force?: boolean }): Promise<'started'> {
  if (typeof BeebeebCryptoModule.runCalendarBackupNow !== 'function') {
    throw new Error('Calendar backup is not available in this build.')
  }
  // `force` skips the incomplete-export rule for this one run; verification still applies.
  const admission = await BeebeebCryptoModule.runCalendarBackupNow(options?.force === true)
  return requireCategoryBackupStarted('Calendar', admission)
}

/** Wake an already-running camera-roll drain after JS requeues manifest rows. */
export async function wakePhotoBackupDrain(): Promise<void> {
  if (typeof BeebeebCryptoModule.wakePhotoBackupDrain !== 'function') return
  return BeebeebCryptoModule.wakePhotoBackupDrain()
}

/**
 * Task 0819: clear the contacts backup's local scan/upload state + SHA dedup
 * digest so the next run re-uploads after the server copy was deleted. No-op
 * when the native module is unavailable.
 */
export async function resetContactsBackup(): Promise<void> {
  if (typeof BeebeebCryptoModule.resetContactsBackup !== 'function') return
  return BeebeebCryptoModule.resetContactsBackup()
}

/**
 * Start calendar backup. Requests EKEventStore access and uploads an
 * encrypted iCal.
 *
 * `userId` (task 1531 [P0]) binds every upload to the account it was
 * exported for — `NativeEncryptedBackupUploader` refuses to upload when it
 * no longer matches the device's current account. Always pass the currently
 * signed-in user's id, never a cached/stale one.
 */
export async function enableCalendarBackup(authToken: string, userId: string): Promise<void> {
  return BeebeebCryptoModule.enableCalendarBackup(authToken, userId)
}

/** Resume calendar backup observers without forcing an immediate export. */
export async function resumeCalendarBackup(authToken: string, userId: string): Promise<void> {
  if (typeof BeebeebCryptoModule.resumeCalendarBackup !== 'function') {
    return BeebeebCryptoModule.enableCalendarBackup(authToken, userId)
  }
  return BeebeebCryptoModule.resumeCalendarBackup(authToken, userId)
}

/** Bind Calendar backup and request access without starting an export. */
export async function prepareCalendarBackup(authToken: string, userId: string): Promise<void> {
  if (typeof BeebeebCryptoModule.prepareCalendarBackup !== 'function') {
    throw new Error('Calendar backup is not available in this build.')
  }
  return BeebeebCryptoModule.prepareCalendarBackup(authToken, userId)
}

export async function disableCalendarBackup(): Promise<void> {
  return BeebeebCryptoModule.disableCalendarBackup()
}

export async function getCalendarBackupStatus(): Promise<NativeCategoryBackupStatus> {
  if (typeof BeebeebCryptoModule.getCalendarBackupStatus !== 'function') {
    return EMPTY_CATEGORY_BACKUP_STATUS
  }
  return mapCategoryBackupStatus(await BeebeebCryptoModule.getCalendarBackupStatus())
}

/**
 * Task 0819: clear the calendar backup's local scan/upload state + every
 * per-calendar SHA dedup digest so the next run re-uploads after the server
 * copy was deleted. No-op when the native module is unavailable.
 */
export async function resetCalendarBackup(): Promise<void> {
  if (typeof BeebeebCryptoModule.resetCalendarBackup !== 'function') return
  return BeebeebCryptoModule.resetCalendarBackup()
}

/** Returns live backup queue statistics from the on-device SQLite store. */
export async function getBackupProgress(): Promise<NativeBackupProgress> {
  return BeebeebCryptoModule.getBackupProgress()
}

/**
 * Batched decrypt-to-file (task 0438). Slices a contiguous encrypted body
 * into chunks in Rust, decrypts each, appends plaintext to `outputPath`,
 * returns total bytes written.
 *
 * Module-load-time conditional export: when the Swift turbomodule has not yet
 * exposed `decryptContiguousToFile` (e.g. a build before the ios-engineer
 * Expo `AsyncFunction` wrapper landed), this export resolves to `undefined`
 * so the runtime probe in `src/lib/decrypt-to-file.ts` correctly reports the
 * bridge as not yet ready and callers fall through to the per-chunk JS loop.
 *
 * Wire contract (matches rust-engineer's `decrypt_contiguous_to_file`):
 *   fileKey    — 32-byte AES-256-GCM key
 *   body       — nonce(12) || ciphertext || tag(16) per chunk, concatenated
 *   chunkSize  — plaintext bytes per chunk (last is remainder)
 *   outputPath — absolute device filesystem path; Rust appends, returns bytes
 */
export const decryptContiguousToFile:
  | ((fileKey: Uint8Array, body: Uint8Array, chunkSize: number, outputPath: string) => Promise<number>)
  | undefined =
  typeof BeebeebCryptoModule.decryptContiguousToFile === 'function'
    ? (fileKey, body, chunkSize, outputPath) =>
        BeebeebCryptoModule.decryptContiguousToFile(fileKey, body, chunkSize, outputPath) as Promise<number>
    : undefined

/**
 * Stream-decrypt a LOCAL offline ciphertext file to a plaintext output file
 * without ever buffering the whole blob in the JS heap (task 1683d — the
 * offline open path's whole-file base64 read/write was the 1683 OOM class at
 * >100 MB). Kotlin reads the encrypted file from disk with the 1683b
 * chunk-window loop, decrypts chunk-wise and renames a `.tmp` output into
 * place; progress/cancel ride the preview-download surface
 * (`getPreviewLoadProgress` / `cancelDownloadAndDecryptFileNative`).
 *
 * Module-load-time conditional export: `undefined` when the native build
 * predates the function — callers fall through to the legacy JS path.
 */
export const decryptLocalFileNative:
  | ((params: {
      fileKey: Uint8Array
      inputUri: string
      outputUri: string
      chunkSizeBytes: number
      chunkCount: number
      originalSize: number
      requestId: string
      fileId?: string
      signal?: AbortSignal
    }) => Promise<{ outputPath: string; outputUri: string; plaintextSize: number; chunksDecrypted: number }>)
  | undefined =
  typeof BeebeebCryptoModule.decryptLocalFileNative === 'function'
    ? async (params) => {
        // Signal → the existing preview-download cancel surface (the Kotlin
        // side stores the decrypt under the same requestId registry).
        const abortListener = () => {
          if (typeof BeebeebCryptoModule.cancelDownloadAndDecryptFileNative === 'function') {
            void BeebeebCryptoModule.cancelDownloadAndDecryptFileNative(params.requestId).catch(() => {})
          }
        }
        params.signal?.addEventListener('abort', abortListener, { once: true })
        try {
          return (await BeebeebCryptoModule.decryptLocalFileNative(params)) as {
            outputPath: string
            outputUri: string
            plaintextSize: number
            chunksDecrypted: number
          }
        } finally {
          params.signal?.removeEventListener('abort', abortListener)
        }
      }
    : undefined

/** Returns a debug-only native backup diagnostic snapshot. */
export async function getNativeBackupDiagnostics(): Promise<NativeBackupDiagnostics | null> {
  if (typeof BeebeebCryptoModule.getNativeBackupDiagnostics !== 'function') return null
  return BeebeebCryptoModule.getNativeBackupDiagnostics()
}

/**
 * Trigger an immediate native scan + batch, then leave the native watcher
 * running.
 *
 * `userId` (task 1531 [P2-4]) is checked against the engine's already-bound
 * account (if any) and the call refused on a mismatch — otherwise a manual
 * trigger could write a token for a different account than the one
 * `currentAccountId` is bound to. Always pass the currently signed-in user's
 * id, never a cached/stale one.
 */
export async function triggerImmediateBackup(authToken: string, userId: string): Promise<NativeBackupProgress> {
  return BeebeebCryptoModule.triggerImmediateBackup(authToken, userId)
}

// ─── Share Extension dropbox (iOS only) ─────────────────────────────────────
//
// The Share Extension drops files into the App Group container and the main
// app picks them up here. Android share-target intents are a separate flow.

export interface PendingShareSummary {
  /** UUID assigned by the extension when the share landed. */
  id: string
  /** User-facing filename, e.g. "IMG_1234.jpg". */
  filename: string
  /** MIME type if the extension could detect one. */
  mimeType?: string
  sizeBytes: number
  /** Unix epoch seconds when the share was saved. */
  timestamp: number
  /** "image" | "video" | "file" | "url" | "text" | "data" */
  kind: string
}

export interface PendingShareResource extends PendingShareSummary {
  /** file:// URI inside the main-app sandbox, ready for `fetch().blob()`. */
  uri: string
}

/** List the pending shares currently in the App Group dropbox. iOS only. */
export async function listPendingShares(): Promise<PendingShareSummary[]> {
  return BeebeebCryptoModule.listPendingShares()
}

/** Move a single share from the App Group into the main-app sandbox. iOS only. */
export async function consumePendingShare(id: string): Promise<PendingShareResource> {
  return BeebeebCryptoModule.consumePendingShare(id)
}

/** Remove one pending share from the App Group after a successful upload. iOS only. */
export async function acknowledgePendingShare(id: string): Promise<boolean> {
  return BeebeebCryptoModule.acknowledgePendingShare(id)
}

/** Wipe the App Group dropbox. Returns the number of files removed. iOS only. */
export async function clearAllPendingShares(): Promise<number> {
  return BeebeebCryptoModule.clearAllPendingShares()
}

// ─── Backup progress notification ──────────────────────────────────────────

/**
 * Show a backup completion notification. Progress notifications are deliberately
 * suppressed; foreground progress is shown in the app.
 */
export async function updateBackupNotification(
  uploaded: number,
  total: number,
  throughputMBps: number,
  isComplete: boolean,
  completionBody?: string,
): Promise<void> {
  if (typeof BeebeebCryptoModule.updateBackupNotification !== 'function') return;
  return BeebeebCryptoModule.updateBackupNotification(
    uploaded,
    total,
    throughputMBps,
    isComplete,
    completionBody ?? null,
  );
}

export async function configureBackupNotificationSettings(
  settings: BackupNotificationSettings,
): Promise<void> {
  if (typeof BeebeebCryptoModule.configureBackupNotificationSettings !== 'function') return;
  return BeebeebCryptoModule.configureBackupNotificationSettings(
    settings.backupSummaries,
    settings.noChangeCheckins,
    settings.actionNeeded,
  );
}

/**
 * Remove the backup progress notification immediately.
 */
export async function clearBackupNotification(): Promise<void> {
  if (typeof BeebeebCryptoModule.clearBackupNotification !== 'function') return;
  return BeebeebCryptoModule.clearBackupNotification();
}

// ─── Local thumbnail generation for video and RAW (DNG) files ──────────────
//
// These functions generate a medium WebP thumbnail from a local file URI and write
// it to a temp path on disk. The caller is responsible for encrypting and
// uploading the thumbnail, and for cleaning up the temp file.

/**
 * Extract a frame from a local video file (MP4/MOV) using AVAssetImageGenerator.
 * Returns the path to a temporary WebP thumbnail file.
 */
export async function generateVideoThumbnail(
  localUri: string,
  maxSize: number = 768,
): Promise<string> {
  return BeebeebCryptoModule.generateVideoThumbnail(localUri, maxSize)
}

/**
 * Generate a WebP thumbnail from a local DNG (RAW) photo using UIImage/CoreImage.
 * Returns the path to a temporary WebP thumbnail file.
 */
export async function generateDngThumbnail(
  localUri: string,
  maxSize: number = 768,
): Promise<string> {
  return BeebeebCryptoModule.generateDngThumbnail(localUri, maxSize)
}

// ─── Native thumbnail pipeline ──────────────────────────────────────────────
//
// Downloads the full encrypted file via native URLSession, decrypts to disk
// via Rust, resizes with UIImage (no JS heap), encrypts the thumbnail WebP
// as a single AES-256-GCM chunk, and uploads via PUT. Zero JS memory usage.

/**
 * Generate and upload a thumbnail entirely in native code. Downloads the
 * encrypted file via URLSession, decrypts to disk with Rust, resizes with
 * UIImage, re-encrypts with Rust, uploads via PUT. The JS heap never holds
 * the image data.
 *
 * @returns true on success, false if the file could not be processed.
 */
export async function generateAndUploadThumbnailNative(
  handleId: number,
  apiUrl: string,
  token: string,
  fileId: string,
  maxSize: number,
): Promise<boolean> {
  if (typeof BeebeebCryptoModule.generateAndUploadThumbnailNative !== 'function') return false
  return BeebeebCryptoModule.generateAndUploadThumbnailNative(handleId, apiUrl, token, fileId, maxSize)
}

/**
 * Generate and upload a medium thumbnail from an iOS Photos local identifier.
 * This avoids downloading the full remote file during camera-roll repair.
 */
export async function generateAndUploadPhotoLibraryThumbnailNative(
  handleId: number,
  apiUrl: string,
  token: string,
  fileId: string,
  localIdentifier: string,
  mediaTypeHint: string | null | undefined,
  maxSize: number,
  variant: 'small' | 'medium' | 'large' = 'medium',
): Promise<boolean> {
  if (typeof BeebeebCryptoModule.generateAndUploadPhotoLibraryThumbnailNative !== 'function') return false
  return BeebeebCryptoModule.generateAndUploadPhotoLibraryThumbnailNative(
    handleId,
    apiUrl,
    token,
    fileId,
    localIdentifier,
    mediaTypeHint ?? null,
    maxSize,
    variant,
  )
}

/**
 * Encode a photo (PhotoKit id or a decrypted local file path), encrypt it with the
 * file key and PUT it as the file's photo preview. Rejects above 8 MiB encrypted.
 */
export async function uploadPhotoPreviewNative(
  handleId: number,
  apiUrl: string,
  token: string,
  fileId: string,
  localIdentifier: string | null,
  sourcePath: string | null,
  format: 'heic' | 'jpeg',
  px: number,
  expectedUser: string | null = null,
): Promise<{ bytes: number }> {
  return BeebeebCryptoModule.uploadPhotoPreviewNative(
    handleId, apiUrl, token, fileId, localIdentifier, sourcePath, format, px, expectedUser,
  )
}

/**
 * Mirror the account's photo preview setting into the native backup engine (app
 * UserDefaults), together with the account it was read for. The engine makes a
 * preview after each image upload only while enabled AND only for a batch of that
 * same account; a missing or different account means disabled.
 */
export function setPhotoPreviewSetting(
  enabled: boolean,
  format: 'heic' | 'jpeg',
  px: number,
  accountId: string | null,
): void {
  if (typeof BeebeebCryptoModule.setPhotoPreviewSetting !== 'function') return
  BeebeebCryptoModule.setPhotoPreviewSetting(enabled, format, px, accountId ?? '')
}

/** Forget the mirrored photo preview setting (sign-out / account purge). */
export function clearPhotoPreviewSetting(): void {
  if (typeof BeebeebCryptoModule.clearPhotoPreviewSetting !== 'function') return
  BeebeebCryptoModule.clearPhotoPreviewSetting()
}

/**
 * Download + decrypt a photo preview to `destPath` (inside Caches/beebeeb-previews-v1/).
 * Rejects with code `preview_missing` (404) or `preview_corrupt` (bad or truncated
 * ciphertext); no partial file is left behind.
 */
export async function downloadPhotoPreviewNative(
  handleId: number,
  apiUrl: string,
  token: string,
  fileId: string,
  destPath: string,
): Promise<{ bytes: number; format: string; px: number }> {
  return BeebeebCryptoModule.downloadPhotoPreviewNative(handleId, apiUrl, token, fileId, destPath)
}

/**
 * Encode a library photo as a preview sample (plaintext, Caches only) for the compare view.
 * A plaintext writer: call it through `src/lib/photo-compare-samples.ts`, which holds a
 * plaintext lease for the whole encode (the PhotoKit fetch may wait on iCloud).
 */
export async function encodePhotoPreviewSample(
  localIdentifier: string,
  format: 'heic' | 'jpeg',
  px: number,
): Promise<{ path: string; bytes: number; width: number; height: number }> {
  return BeebeebCryptoModule.encodePhotoPreviewSample(localIdentifier, format, px)
}

/** Encode the readable file copy returned by the system photo picker. */
export async function encodePhotoPreviewSampleFromSource(
  sourcePath: string,
  format: 'heic' | 'jpeg',
  px: number,
): Promise<{ path: string; bytes: number; width: number; height: number }> {
  if (typeof BeebeebCryptoModule.encodePhotoPreviewSampleFromSource !== 'function') {
    throw new Error('Picker-file photo samples need a newer native build')
  }
  return BeebeebCryptoModule.encodePhotoPreviewSampleFromSource(sourcePath, format, px)
}

/** Average encoded preview size over a few library photos; nothing is written. */
export async function estimatePhotoPreviewBytes(
  localIdentifiers: string[],
  format: 'heic' | 'jpeg',
  px: number,
): Promise<{ averageBytes: number; sampled: number }> {
  return BeebeebCryptoModule.estimatePhotoPreviewBytes(localIdentifiers, format, px)
}

/**
 * Downsampled original (JPEG q1.0 in the samples dir) for the compare view.
 * `originalBytes` is the size of the original file in the library, when PhotoKit reports it.
 * Same plaintext rule as `encodePhotoPreviewSample`: go through `photo-compare-samples.ts`.
 */
export async function originalPhotoForCompare(
  localIdentifier: string,
  maxPx: number,
): Promise<{ path: string; width: number; height: number; originalBytes?: number }> {
  return BeebeebCryptoModule.originalPhotoForCompare(localIdentifier, maxPx)
}

/** Downsample the readable file copy returned by the system photo picker. */
export async function originalPhotoForCompareFromSource(
  sourcePath: string,
  maxPx: number,
): Promise<{ path: string; width: number; height: number; originalBytes?: number }> {
  if (typeof BeebeebCryptoModule.originalPhotoForCompareFromSource !== 'function') {
    throw new Error('Picker-file comparison needs a newer native build')
  }
  return BeebeebCryptoModule.originalPhotoForCompareFromSource(sourcePath, maxPx)
}

// ─── Amber Constellation — display side ─────────────────────────────────────

/**
 * Initialise a new pairing session: derives an ephemeral X25519 keypair, the
 * 6-digit confirmation code, and the encoded payload that gets transmitted via
 * the visual constellation. Defaults to a 5-minute expiry.
 */
export async function constellationNewSession(
  expiresInSecs = 300,
): Promise<ConstellationSessionInit> {
  return BeebeebCryptoModule.constellationNewSession(expiresInSecs)
}

/**
 * Encode the next frame for a given pairing payload. Returns deterministic
 * node positions and quantized brightness values that the renderer applies.
 * Call this every ~200ms (5 fps data rate) advancing `frameIndex` each tick.
 */
export async function constellationEncode(
  payload: Uint8Array,
  frameIndex: number,
): Promise<ConstellationFrame> {
  return BeebeebCryptoModule.constellationEncode(payload, frameIndex)
}

// ─── Thumbnail worker pool bridge ───────────────────────────────────────────

/**
 * Worker pool functions for thumbnail regeneration on iOS.
 * All methods are no-ops when the native ThumbnailService module is unavailable
 * (Android, Expo Go, builds without the xcframework).
 */
export const BeebeebThumbnails = {
  getThumbnail: (fileId: string, width: number, height: number): Promise<{ uri: string; source: string }> => {
    if (!BeebeebThumbnailsModule?.getThumbnail) return Promise.reject(new Error('ThumbnailService not available'))
    return BeebeebThumbnailsModule.getThumbnail(fileId, width, height)
  },
  regenerateThumbnail: (fileId: string, qualityPreset: string): Promise<RegenResult> => {
    if (!BeebeebThumbnailsModule?.regenerateThumbnail) return Promise.reject(new Error('ThumbnailService not available'))
    return BeebeebThumbnailsModule.regenerateThumbnail(fileId, qualityPreset)
  },
  pauseWorkers: (): Promise<void> => {
    if (!BeebeebThumbnailsModule?.pauseWorkers) return Promise.resolve()
    return BeebeebThumbnailsModule.pauseWorkers()
  },
  resumeWorkers: (): Promise<void> => {
    if (!BeebeebThumbnailsModule?.resumeWorkers) return Promise.resolve()
    return BeebeebThumbnailsModule.resumeWorkers()
  },
  retryFile: (fileId: string): Promise<void> => {
    if (!BeebeebThumbnailsModule?.retryFile) return Promise.resolve()
    return BeebeebThumbnailsModule.retryFile(fileId)
  },
  cancelAllWorkers: (): Promise<void> => {
    if (!BeebeebThumbnailsModule?.cancelAllWorkers) return Promise.resolve()
    return BeebeebThumbnailsModule.cancelAllWorkers()
  },
  getQueueStats: (): Promise<QueueStats> => {
    if (!BeebeebThumbnailsModule?.getQueueStats) return Promise.resolve({ pending: 0, running: 0, succeeded: 0, failedRetry: 0, failedPerm: 0, filesPerSec: 0, etaSec: 0, isPaused: false, isThermalThrottled: false })
    return BeebeebThumbnailsModule.getQueueStats()
  },
  listFailedPermanentFiles: (): Promise<string[]> => {
    if (!BeebeebThumbnailsModule?.listFailedPermanentFiles) return Promise.resolve([])
    return BeebeebThumbnailsModule.listFailedPermanentFiles()
  },
  clearQueueOnSignOut: (): Promise<void> => {
    if (!BeebeebThumbnailsModule?.clearQueueOnSignOut) return Promise.resolve()
    return BeebeebThumbnailsModule.clearQueueOnSignOut()
  },
}

// ─── Native manual upload (task 1310) ────────────────────────────────────────
//
// The Swift side encrypts a file straight from disk with the core streaming
// encryptor and PUTs the frames itself, reporting byte-level progress through a
// snapshot JS polls. JS keeps the upload-session protocol (see api.ts).

export interface NativeUploadPlan {
  chunkSizeBytes: number
  chunkCount: number
}

export interface NativeUploadProgressEvent {
  requestId: string
  stage: 'encrypting' | 'uploading' | 'complete' | 'error'
  chunksUploaded: number
  chunksTotal: number
  bytesUploaded: number
  bytesTotal: number
  cryptoBytesPerSec?: number
  error?: string
}

export interface NativeUploadChunksParams {
  handleId: number
  apiUrl: string
  token: string
  fileId: string
  inputUri: string
  uploadSessionId: string
  chunkSizeBytes: number
  chunkCount: number
  startChunkIndex: number
}

export interface NativeUploadChunksResult {
  chunksUploaded: number
  bytesUploaded: number
  bytesTotal: number
  cryptoBytesPerSec: number
}

/** True when this native build ships the streaming upload engine. */
export function isNativeUploadAvailable(): boolean {
  return (
    nativeFlag &&
    typeof BeebeebCryptoModule.planUploadChunksNative === 'function' &&
    typeof BeebeebCryptoModule.uploadChunksNative === 'function'
  )
}

/** Chunk layout beebeeb-core plans for this file under the mobile profile. */
export function planUploadChunksNative(fileSizeBytes: number): NativeUploadPlan {
  const plan = BeebeebCryptoModule.planUploadChunksNative(fileSizeBytes) as NativeUploadPlan
  return { chunkSizeBytes: Number(plan.chunkSizeBytes), chunkCount: Number(plan.chunkCount) }
}

/**
 * Encrypt + PUT every chunk from `startChunkIndex` on into an existing upload
 * session. Progress snapshots are polled every `pollIntervalMs` (default 150)
 * and forwarded to `onProgress` whenever they change. Rejects with an Error
 * whose message carries the `bb_upload_error` envelope on transport/server
 * failures — see `parseNativeUploadError` in src/lib/native-upload-bridge.ts.
 */
export async function uploadChunksNative(
  params: NativeUploadChunksParams,
  options: { onProgress?: (event: NativeUploadProgressEvent) => void; signal?: AbortSignal; pollIntervalMs?: number } = {},
): Promise<NativeUploadChunksResult> {
  const requestId = `upload-${params.fileId}-${Date.now()}-${Math.random().toString(36).slice(2)}`
  let poll: ReturnType<typeof setInterval> | null = null
  let lastKey = ''

  const emit = (ev: NativeUploadProgressEvent) => {
    const key = `${ev.stage}:${ev.chunksUploaded}:${ev.bytesUploaded}`
    if (key === lastKey) return
    lastKey = key
    options.onProgress?.(ev)
  }

  const flush = () => {
    const ev = BeebeebCryptoModule.getUploadProgressNative?.(requestId) as NativeUploadProgressEvent | null | undefined
    if (!ev || ev.requestId !== requestId) return
    emit(ev)
  }

  const abortListener = () => {
    void BeebeebCryptoModule.cancelUploadNative?.(requestId).catch(() => {})
  }
  if (options.signal?.aborted) throw uploadAbortError()
  options.signal?.addEventListener('abort', abortListener, { once: true })
  if (options.onProgress) poll = setInterval(flush, options.pollIntervalMs ?? 150)

  try {
    const result = (await BeebeebCryptoModule.uploadChunksNative({ ...params, requestId })) as NativeUploadChunksResult
    const completed = {
      chunksUploaded: Number(result.chunksUploaded),
      bytesUploaded: Number(result.bytesUploaded),
      bytesTotal: Number(result.bytesTotal),
      cryptoBytesPerSec: Number(result.cryptoBytesPerSec),
    }
    // A tiny upload can finish before the first 150 ms poll. Native removes
    // its snapshot as the promise settles, so synthesize the same terminal
    // progress event from the returned counters before handing control back.
    emit({
      requestId,
      stage: 'complete',
      chunksUploaded: completed.chunksUploaded,
      chunksTotal: params.chunkCount,
      bytesUploaded: completed.bytesUploaded,
      bytesTotal: completed.bytesTotal,
      cryptoBytesPerSec: completed.cryptoBytesPerSec,
    })
    return completed
  } catch (error) {
    if (options.signal?.aborted) throw uploadAbortError()
    throw error
  } finally {
    if (poll) clearInterval(poll)
    options.signal?.removeEventListener('abort', abortListener)
  }
}

function uploadAbortError(): Error {
  const error = new Error('Upload cancelled.')
  error.name = 'AbortError'
  return error
}

// Keep this list complete: older native builds must never partially enable sharing.
const sharedKeyNativeNames = [
  'sharedFolderOpenOwnerKey', 'sharedFolderGenerate', 'sharedFolderRelease', 'sharedFileKeysLoad',
  'sharedFileKeyOpenOwnerWrap', 'sharedFileKeyIsLoaded', 'sharedWrapChildKeys', 'sharedAdoptWrap',
  'sharedFolderEncryptName', 'sharedFolderDecryptName', 'folderLinkMint', 'folderLinkRecoverKc', 'sharedKeysClear',
] as const

export function isSharedKeysNativeReady(): boolean {
  return nativeFlag && sharedKeyNativeNames.every(name => typeof BeebeebCryptoModule[name] === 'function')
}
export async function sharedFolderOpenOwnerKey(masterHandleId: number, folderId: string, ownerWrapped: Uint8Array): Promise<number> {
  return BeebeebCryptoModule.sharedFolderOpenOwnerKey(masterHandleId, folderId, ownerWrapped)
}
export async function sharedFolderGenerate(masterHandleId: number, folderId: string): Promise<{ handleId: number; ownerWrapped: Uint8Array }> {
  const result = await BeebeebCryptoModule.sharedFolderGenerate(masterHandleId, folderId)
  return { handleId: result.handleId, ownerWrapped: coerceBytes(result.ownerWrapped) }
}
export async function sharedFolderRelease(folderHandleId: number): Promise<void> {
  await BeebeebCryptoModule.sharedFolderRelease(folderHandleId)
}
export async function sharedFileKeysLoad(masterHandleId: number, folderHandleId: number, entries: SharedKeyEntry[]): Promise<{ loaded: string[]; failed: string[] }> {
  return BeebeebCryptoModule.sharedFileKeysLoad(masterHandleId, folderHandleId,
    entries.map(entry => ({ fileId: entry.fileId, kind: entry.kind, wrapped: Array.from(entry.wrapped) })))
}
export async function sharedFileKeyOpenOwnerWrap(masterHandleId: number, fileId: string, ownerWrapped: Uint8Array): Promise<boolean> {
  return BeebeebCryptoModule.sharedFileKeyOpenOwnerWrap(masterHandleId, fileId, ownerWrapped)
}
export function sharedFileKeyIsLoaded(fileId: string): boolean {
  return BeebeebCryptoModule.sharedFileKeyIsLoaded(fileId)
}
export async function sharedWrapChildKeys(masterHandleId: number, folderHandleId: number, fileIds: string[], kind: 1 | 2 = 1): Promise<SharedKeyEntry[]> {
  const rows = await BeebeebCryptoModule.sharedWrapChildKeys(masterHandleId, folderHandleId, fileIds, kind)
  return rows.map((row: { fileId: string; wrapped: Uint8Array | string; kind: 1 | 2 }) => ({ fileId: row.fileId, kind: row.kind, wrapped: coerceBytes(row.wrapped) }))
}
export async function sharedAdoptWrap(masterHandleId: number, fileId: string): Promise<Uint8Array> {
  return coerceBytes(await BeebeebCryptoModule.sharedAdoptWrap(masterHandleId, fileId))
}
export async function sharedFolderEncryptName(folderHandleId: number, text: string): Promise<string> {
  return BeebeebCryptoModule.sharedFolderEncryptName(folderHandleId, text)
}
export async function sharedFolderDecryptName(folderHandleId: number, envelope: string): Promise<string | null> {
  return BeebeebCryptoModule.sharedFolderDecryptName(folderHandleId, envelope)
}
/** L6: callers allocate the canonical share UUID before minting these wraps. */
export async function folderLinkMint(masterHandleId: number, folderHandleId: number, token: string, passphrase: string | null, shareId: string): Promise<FolderLinkMint> {
  if (!shareId) throw new Error('A share id is required for owner recovery')
  const result = await BeebeebCryptoModule.folderLinkMint(masterHandleId, folderHandleId, token, passphrase, shareId)
  return { kc: result.kc, wrappedFolderKey: coerceBytes(result.wrappedFolderKey),
    ownerWrappedKey: coerceBytes(result.ownerWrappedKey), ownerWrappedToken: coerceBytes(result.ownerWrappedToken) }
}
export async function folderLinkRecoverKc(masterHandleId: number, folderHandleId: number, ownerWrappedKey: Uint8Array, shareId: string): Promise<string | null> {
  if (!shareId) throw new Error('A share id is required for owner recovery')
  return BeebeebCryptoModule.folderLinkRecoverKc(masterHandleId, folderHandleId, ownerWrappedKey, shareId)
}
export async function sharedKeysClear(): Promise<void> { await BeebeebCryptoModule.sharedKeysClear() }


// ─── Account sign-in (epic account-signin, I3) ─────────────────────────────
// Thin over `AccountSignIn.swift`, which drives core's `account_signin` flow and owns the
// HTTP, the ASWebAuthenticationSession and the QR picture. Codes, QR text and tokens stay
// in native memory except the session token and key that the app must adopt (I6.2, I6.6).

export type AccountEndReason = 'denied' | 'wrong_code' | 'expired' | 'failed'

export interface AccountSignedIn {
  /** The session token the app stores. Null only for the account page's own cookie session. */
  sessionToken: string | null
  sessionId: string
  accountId: string
  email: string
  /** The account key, for the vault to adopt; the caller zeroes it. */
  masterKey: Uint8Array
}

export interface AccountSignInShown {
  /** The QR as a PNG data URI. The QR text itself never reaches JavaScript. */
  qrImage: string
  /** The 12 characters (ABCD-EFGH-JKLM) to type on a signed-in device. */
  typedCode: string
  expiresIn: number
}

export type AccountSignInPoll =
  | { state: 'waiting'; secs: number }
  | { state: 'done'; signedIn: AccountSignedIn }
  | { state: 'ended'; reason: AccountEndReason }

export type AccountBrowserResult =
  | { state: 'done'; signedIn: AccountSignedIn }
  | { state: 'cancelled' }
  | { state: 'ended'; reason: AccountEndReason }

export interface AccountRequestFacts {
  requestId: string
  clientLabel: string
  via: string
  deviceName: string
  deviceKind: string
  version: string
  measured: { at: string | null; country: string | null; address: string | null; sameNetwork: boolean | null }
  expiresIn: number
}

export type AccountApprovalStep =
  | { step: 'review'; facts: AccountRequestFacts }
  | { step: 'wait'; secs: number }
  | { step: 'approved' }
  | { step: 'ended'; reason: AccountEndReason }

interface AccountSignInNative {
  accountSignInBrowser(baseUrl: string, deviceName: string, version: string): Promise<Record<string, unknown>>
  accountSignInQrStart(baseUrl: string, deviceName: string, version: string): Promise<Record<string, unknown>>
  accountSignInQrPoll(): Promise<Record<string, unknown>>
  accountSignInCancel(): Promise<void>
  accountApprovalBegin(baseUrl: string, token: string, via: string, text: string): Promise<Record<string, unknown>>
  accountApprovalPoll(): Promise<Record<string, unknown>>
  accountApprovalApprove(handleId: number, accountId: string): Promise<Record<string, unknown>>
  accountApprovalDeny(reason: string): Promise<Record<string, unknown>>
  accountApprovalClose(): Promise<void>
}

function accountNative(): AccountSignInNative {
  const m = BeebeebCryptoModule as unknown as Partial<AccountSignInNative>
  if (typeof m.accountSignInBrowser !== 'function') throw new Error('Account sign-in is not available in this native build')
  return m as AccountSignInNative
}

function accountSignedIn(raw: Record<string, unknown>): AccountSignedIn {
  const token = raw.sessionToken
  return {
    sessionToken: typeof token === 'string' && token.length > 0 ? token : null,
    sessionId: String(raw.sessionId ?? ''),
    accountId: String(raw.accountId ?? ''),
    email: String(raw.email ?? ''),
    masterKey: coerceBytes(raw.masterKey as never),
  }
}

function accountReason(raw: Record<string, unknown>): AccountEndReason {
  const r = raw.reason
  return r === 'denied' || r === 'wrong_code' || r === 'expired' ? r : 'failed'
}

function accountApprovalStep(raw: Record<string, unknown>): AccountApprovalStep {
  switch (raw.step) {
    case 'review': {
      const f = raw.facts as Record<string, unknown>
      const m = (f.measured ?? {}) as Record<string, unknown>
      const s = (v: unknown) => (typeof v === 'string' ? v : null)
      return {
        step: 'review',
        facts: {
          requestId: String(f.requestId ?? ''),
          clientLabel: String(f.clientLabel ?? ''),
          via: String(f.via ?? ''),
          deviceName: String(f.deviceName ?? ''),
          deviceKind: String(f.deviceKind ?? ''),
          version: String(f.version ?? ''),
          measured: { at: s(m.at), country: s(m.country), address: s(m.address), sameNetwork: typeof m.sameNetwork === 'boolean' ? m.sameNetwork : null },
          expiresIn: Number(f.expiresIn ?? 0),
        },
      }
    }
    case 'wait':
      return { step: 'wait', secs: Number(raw.secs ?? 2) }
    case 'approved':
      return { step: 'approved' }
    default:
      return { step: 'ended', reason: accountReason(raw) }
  }
}

export async function accountSignInBrowser(baseUrl: string, deviceName: string, version: string): Promise<AccountBrowserResult> {
  const r = await accountNative().accountSignInBrowser(baseUrl, deviceName, version)
  if (r.state === 'done') return { state: 'done', signedIn: accountSignedIn(r) }
  if (r.state === 'cancelled') return { state: 'cancelled' }
  return { state: 'ended', reason: accountReason(r) }
}

export async function accountSignInQrStart(baseUrl: string, deviceName: string, version: string): Promise<AccountSignInShown> {
  const r = await accountNative().accountSignInQrStart(baseUrl, deviceName, version)
  return { qrImage: String(r.qrImage ?? ''), typedCode: String(r.typedCode ?? ''), expiresIn: Number(r.expiresIn ?? 0) }
}

export async function accountSignInQrPoll(): Promise<AccountSignInPoll> {
  const r = await accountNative().accountSignInQrPoll()
  if (r.state === 'done') return { state: 'done', signedIn: accountSignedIn(r) }
  if (r.state === 'waiting') return { state: 'waiting', secs: Number(r.secs ?? 2) }
  return { state: 'ended', reason: accountReason(r) }
}

export async function accountSignInCancel(): Promise<void> {
  await accountNative().accountSignInCancel()
}

export async function accountApprovalBegin(baseUrl: string, token: string, via: string, text: string): Promise<AccountApprovalStep> {
  return accountApprovalStep(await accountNative().accountApprovalBegin(baseUrl, token, via, text))
}

export async function accountApprovalPoll(): Promise<AccountApprovalStep> {
  return accountApprovalStep(await accountNative().accountApprovalPoll())
}

/** `handleId` is the unlocked vault's master-key handle; the key itself never leaves native memory. */
export async function accountApprovalApprove(handleId: number, accountId: string): Promise<AccountApprovalStep> {
  return accountApprovalStep(await accountNative().accountApprovalApprove(handleId, accountId))
}

export async function accountApprovalDeny(reason: 'refused' | 'wrong_code'): Promise<AccountApprovalStep> {
  return accountApprovalStep(await accountNative().accountApprovalDeny(reason))
}

export async function accountApprovalClose(): Promise<void> {
  await accountNative().accountApprovalClose()
}
