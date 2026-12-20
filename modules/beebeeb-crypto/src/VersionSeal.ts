/**
 * Version-commitment bridge (client-version-commitment epic, "Interfaces / Mobile bridge").
 *
 * Every call takes the vault handle id; native resolves the key itself, no key crosses
 * the bridge. An unreadable current name rejects with code ERR_VERSION_UNREADABLE.
 * Swift lands in task 07, Kotlin in task 28; until then these throw "not available".
 */

import BeebeebCryptoModule from './BeebeebCryptoModule'

function native(name: string): (...args: any[]) => any {
  let fn: unknown
  try {
    fn = (BeebeebCryptoModule as any)?.[name]
  } catch {
    fn = undefined
  }
  if (typeof fn !== 'function') {
    throw new Error(`${name} is not available in this build`)
  }
  return (...args: any[]) => (fn as (...a: any[]) => any).apply(BeebeebCryptoModule, args)
}

export interface OpenUploadEncryptorArgs {
  fileId: string
  fileSize: number
  currentNameEncrypted: string | null
  inputUri: string | null
}

export interface OpenUploadEncryptorResult {
  encryptorId: string
  chunkSizeBytes: number
  chunkCount: number
}

export async function sealRenameName(
  handleId: number,
  fileId: string,
  currentNameEncrypted: string,
  newName: string,
  mime: string | null,
): Promise<string> {
  return native('sealRenameName')(handleId, fileId, currentNameEncrypted, newName, mime)
}

/** Sealed for the pin the name records. */
export async function sealThumbnail(
  handleId: number,
  fileId: string,
  nameEncrypted: string,
  plaintext: Uint8Array,
): Promise<Uint8Array> {
  return native('sealThumbnail')(handleId, fileId, nameEncrypted, plaintext)
}

/** currentNameEncrypted null = new file; with inputUri the encryptor reads the file itself. */
export async function openUploadEncryptor(
  handleId: number,
  args: OpenUploadEncryptorArgs,
): Promise<OpenUploadEncryptorResult> {
  return native('openUploadEncryptor')(handleId, args)
}

/** One frame, JS path. */
export async function uploadEncryptorPushChunk(
  encryptorId: string,
  plaintext: Uint8Array,
): Promise<Uint8Array> {
  return native('uploadEncryptorPushChunk')(encryptorId, plaintext)
}

/** After frame 0; returns the successor sealed name. */
export async function uploadEncryptorSealName(
  encryptorId: string,
  newName: string,
  mime: string | null,
  extras?: Record<string, unknown>,
): Promise<string> {
  // The extras argument is only sent when there is something to seal, so a name-only seal keeps its 3-argument call.
  if (extras && Object.keys(extras).length > 0) {
    return native('uploadEncryptorSealName')(encryptorId, newName, mime, extras)
  }
  return native('uploadEncryptorSealName')(encryptorId, newName, mime)
}

export async function uploadEncryptorFinish(encryptorId: string): Promise<void> {
  return native('uploadEncryptorFinish')(encryptorId)
}

/** Idempotent; called on success, failure and abort. */
export async function releaseUploadEncryptor(encryptorId: string): Promise<void> {
  return native('releaseUploadEncryptor')(encryptorId)
}
