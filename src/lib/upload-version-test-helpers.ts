/**
 * Test double for the versioned-upload crypto seam (client-version-commitment, task 12).
 * Registers a fake encryptor that plans 4 MiB chunks like the JS loop, returns `plaintext + 28` bytes per
 * chunk, and seals every name to the same string. Not a test file itself.
 */
import { registerVersionedUploadCrypto, type VersionedUploadCrypto } from './versioned-upload-crypto'

export const TEST_SEALED_NAME = 'sealed-name'
export const TEST_VERSION = { name: 'a.txt', mime: 'text/plain', currentNameEncrypted: null as string | null }

const CHUNK = 4 * 1024 * 1024

export interface FakeVersionedCalls {
  open: Array<{ fileId: string; fileSize: number; currentNameEncrypted: string | null; inputUri: string | null }>
  pushChunk: Array<{ encryptorId: string; length: number }>
  sealName: Array<{ encryptorId: string; name: string; mime: string | null; extras?: Record<string, unknown> }>
  finish: string[]
  release: string[]
}

export function installFakeVersionedCrypto(opts: {
  plan?: (fileSize: number) => { chunkSizeBytes: number; chunkCount: number }
  sealed?: string
  open?: VersionedUploadCrypto['open']
  pushChunk?: VersionedUploadCrypto['pushChunk']
} = {}): { calls: FakeVersionedCalls; fake: VersionedUploadCrypto } {
  const calls: FakeVersionedCalls = { open: [], pushChunk: [], sealName: [], finish: [], release: [] }
  const plan = opts.plan ?? ((size: number) => ({ chunkSizeBytes: CHUNK, chunkCount: Math.max(1, Math.ceil(size / CHUNK)) }))
  let n = 0
  const fake: VersionedUploadCrypto = {
    open: opts.open ?? (async (args) => {
      calls.open.push(args)
      n += 1
      return { encryptorId: 'enc-' + n, ...plan(args.fileSize) }
    }),
    pushChunk: opts.pushChunk ?? (async (encryptorId, plaintext) => {
      calls.pushChunk.push({ encryptorId, length: plaintext.length })
      return new Uint8Array(plaintext.length + 28)
    }),
    sealName: async (encryptorId, name, mime, extras) => {
      calls.sealName.push({ encryptorId, name, mime, extras })
      return opts.sealed ?? TEST_SEALED_NAME
    },
    finish: async (encryptorId) => { calls.finish.push(encryptorId) },
    release: async (encryptorId) => { calls.release.push(encryptorId) },
  }
  registerVersionedUploadCrypto(fake)
  return { calls, fake }
}
