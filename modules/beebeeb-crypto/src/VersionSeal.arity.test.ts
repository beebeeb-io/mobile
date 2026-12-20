// @ts-nocheck
import { describe, expect, mock, test } from 'bun:test'

// The native uploadEncryptorSealName declares 4 arguments: id, name, mime, extrasJson (string or null).
const nativeArgs: unknown[][] = []
mock.module('./BeebeebCryptoModule', () => ({
  default: {
    uploadEncryptorSealName: (...args: unknown[]) => {
      nativeArgs.push(args)
      if (args.length !== 4) throw new Error('Expo: wrong argument count')
      return Promise.resolve('sealed')
    },
  },
}))

describe('uploadEncryptorSealName native arity', () => {
  test('OCR extras reach the native seal as extrasJson; none sends null', async () => {
    const { uploadEncryptorSealName } = await import('./VersionSeal')
    const extras = { note: 'Invoice 42', ai_summary: 'x' }
    await expect(uploadEncryptorSealName('E', 'scan.pdf', 'application/pdf', extras)).resolves.toBe('sealed')
    await expect(uploadEncryptorSealName('E', 'scan.pdf', null)).resolves.toBe('sealed')
    expect(nativeArgs[0][3]).toBe(JSON.stringify(extras))
    expect(nativeArgs[1][3]).toBeNull()
  })
})
