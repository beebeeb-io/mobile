/**
 * Versioned upload crypto: the JS seam between uploads and the native version-commitment
 * bridge (client-version-commitment epic, "Interfaces / Mobile JS").
 * crypto-context registers an implementation at unlock and clears it at lock.
 */

export interface VersionedUploadCrypto {
  open(args: {
    fileId: string
    fileSize: number
    currentNameEncrypted: string | null
    inputUri: string | null
  }): Promise<{ encryptorId: string; chunkSizeBytes: number; chunkCount: number }>
  pushChunk(encryptorId: string, plaintext: Uint8Array): Promise<Uint8Array>
  /** `extras`: the scanner's on-device OCR note and summary (snake_case keys, as in the metadata blob); sealed with the name. */
  sealName(encryptorId: string, name: string, mime: string | null, extras?: Record<string, unknown>): Promise<string>
  finish(encryptorId: string): Promise<void>
  release(encryptorId: string): Promise<void>
}

export const VERSION_UNREADABLE_CODE = 'ERR_VERSION_UNREADABLE'

export class VersionUnreadableError extends Error {
  constructor(message = 'The current version of this file could not be read') {
    super(message)
    this.name = 'VersionUnreadableError'
  }
}

let registered: VersionedUploadCrypto | null = null

export function registerVersionedUploadCrypto(crypto: VersionedUploadCrypto | null): void {
  registered = crypto
}

export function versionedUploadCrypto(): VersionedUploadCrypto {
  if (!registered) throw new Error('Vault is locked')
  return registered
}

/** Maps the native ERR_VERSION_UNREADABLE rejection to VersionUnreadableError; anything else passes through. */
export function toVersionError(err: unknown): unknown {
  if (err instanceof VersionUnreadableError) return err
  const e = err as { code?: unknown; message?: unknown } | null | undefined
  if (
    e &&
    (e.code === VERSION_UNREADABLE_CODE ||
      (typeof e.message === 'string' && e.message.includes(VERSION_UNREADABLE_CODE)))
  ) {
    return new VersionUnreadableError()
  }
  return err
}
