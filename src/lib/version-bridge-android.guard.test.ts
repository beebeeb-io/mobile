// @ts-nocheck — source guards run in Bun; app tsconfig has no Bun ambient types.
import { describe, expect, test } from 'bun:test'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const root = join(import.meta.dir, '..', '..')
const read = (p: string) => readFileSync(join(root, p), 'utf8')
const android = 'modules/beebeeb-crypto/android/src/main/java/'

// Android twin of the iOS seal: the scanner's OCR extras (extrasJson) must reach core's name seal (cvc 46).
describe('version-commitment bridge, Android side: OCR extras (cvc 46)', () => {
  const bridge = read(android + 'expo/modules/beebeebcrypto/VersionSealBridge.kt')
  const binding = read(android + 'uniffi/beebeeb_uniffi/beebeeb_uniffi.kt')

  test('the vendored Kotlin binding seals the name with extrasJson (6 args)', () => {
    expect(binding).toMatch(
      /fun `encryptNameForNextVersion`\([^)]*`versionCounter`: kotlin\.ULong, `extrasJson`: kotlin\.String\?\)/,
    )
  })

  test('VersionEncryptorEntry.sealName passes extrasJson to encryptNameForNextVersion', () => {
    const call = bridge.match(/key\.encryptNameForNextVersion\(([^)]*)\)/)
    expect(call).not.toBeNull()
    expect(call![1]).toMatch(/c\.versionCounter,\s*extrasJson\s*$/)
  })

  test('the module forwards the 4th JS argument to the bridge', () => {
    const module = read(android + 'expo/modules/beebeebcrypto/BeebeebCryptoModule.kt')
    expect(module).toMatch(/uploadEncryptorSealName[\s\S]{0,200}VersionSealBridge\.sealName\(encryptorId, newName, mime, extrasJson\)/)
  })

  test('the "not yet sealed" stopgap is gone', () => {
    expect(bridge).not.toContain('NOT yet sealed')
    expect(bridge).not.toContain('UNUSED_PARAMETER')
  })
})
