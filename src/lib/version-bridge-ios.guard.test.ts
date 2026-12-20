// @ts-nocheck — source guards run in Bun; app tsconfig has no Bun ambient types.
import { describe, expect, test } from 'bun:test'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const root = join(import.meta.dir, '..', '..')
const read = (p: string) => readFileSync(join(root, p), 'utf8')
const ios = 'modules/beebeeb-crypto/ios/'

describe('version-commitment bridge, iOS side (task 07)', () => {
  const module = read(ios + 'BeebeebCryptoModule.swift')
  const bridge = read(ios + 'VersionSealBridge.swift')
  const uploader = read(ios + 'NativeManualUploader.swift')

  test('the seven bridge functions are registered', () => {
    for (const name of [
      'sealRenameName', 'sealThumbnail', 'openUploadEncryptor', 'uploadEncryptorPushChunk',
      'uploadEncryptorSealName', 'uploadEncryptorFinish', 'releaseUploadEncryptor',
    ]) {
      expect(module).toContain(`AsyncFunction("${name}")`)
    }
  })

  test('writes go through core key-based writers and the sealing rules', () => {
    for (const call of [
      'ChunkEncryptorHandle.forPushWithFileKey', 'ChunkEncryptorHandle.fromFileWithFileKey', 'applyRecordedPin',
      'encryptNameForNextVersion', 'encryptNameCarryingVersion', 'encryptThumbnailFor', 'SharedKeyOps.fileKey',
    ]) {
      expect(bridge).toContain(call)
    }
    expect(bridge).toContain('ERR_VERSION_UNREADABLE')
    // an unreadable current name never falls back to a plain seal
    expect(bridge).not.toContain('encryptName(')
    expect(bridge).not.toContain('encryptNameWithChunkFormat')
  })

  test('the native uploader continues from an encryptor and refuses without one', () => {
    expect(uploader).not.toContain('ChunkEncryptorHandle.fromFile(')
    expect(uploader).toContain('takeFrameZero')
    expect(module).toMatch(/encryptorId[\s\S]{0,200}encryptor_required/)
  })

  test('encryptors are released with the shared keys (lock, sign-out, release)', () => {
    const clears = module.match(/self\.sharedKeys\.clear\(\)/g) ?? []
    const pairs = module.match(/self\.sharedKeys\.clear\(\); VersionEncryptorRegistry\.shared\.releaseAll\(\)/g) ?? []
    expect(clears.length).toBeGreaterThanOrEqual(5)
    expect(pairs.length).toBe(clears.length - 1)
    expect(module).toMatch(/URLCache\.shared\.removeAllCachedResponses\(\)\s+VersionEncryptorRegistry\.shared\.releaseAll\(\)/)
  })

  test('crypto-context registers the upload seam at unlock and clears it at lock', () => {
    const ctx = read('src/lib/crypto-context.tsx')
    expect(ctx).toContain('registerVersionedUploadCrypto(versioned)')
    expect((ctx.match(/registerVersionedUploadCrypto\(null\)/g) ?? []).length).toBeGreaterThanOrEqual(3)
    expect(ctx).toContain('sealRenameName: sealRenameNameFn')
    expect(ctx).toContain('sealThumbnail: sealThumbnailFn')
    // Backup self-heal rename needs the sealer too, or it skips every file.
    expect(ctx).toMatch(/setBackupEncryption\(\{[\s\S]{0,400}sealRenameName: sealRenameNameFn/)
    expect(ctx).toContain('toVersionError')
  })
})
