// @ts-nocheck
import { describe, expect, mock, test } from 'bun:test'

// The native uploadEncryptorSealName declares 3 arguments; Expo rejects a call with more.
const nativeArgs: unknown[][] = []
mock.module('./BeebeebCryptoModule', () => ({
  default: {
    uploadEncryptorSealName: (...args: unknown[]) => {
      nativeArgs.push(args)
      if (args.length > 3) throw new Error('Expo: too many arguments')
      return Promise.resolve('sealed')
    },
  },
}))

describe('uploadEncryptorSealName native arity', () => {
  test('OCR extras never reach the native seal: exactly 3 args', async () => {
    const { uploadEncryptorSealName } = await import('./VersionSeal')
    const extras = { note: 'Invoice 42', ai_summary: 'x' }
    await expect(uploadEncryptorSealName('E', 'scan.pdf', 'application/pdf', extras)).resolves.toBe('sealed')
    await expect(uploadEncryptorSealName('E', 'scan.pdf', null)).resolves.toBe('sealed')
    expect(nativeArgs.map((x) => x.length)).toEqual([3, 3])
  })
})
