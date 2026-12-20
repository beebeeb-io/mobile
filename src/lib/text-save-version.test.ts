// @ts-nocheck — bun runs this; `bun:test` types aren't in the Expo tsconfig
// Client-version-commitment 15: the editor save passes the current sealed name and base version, a second
// save in a row counts from the name the server returned, and the refusal codes stop the retry loop.
import { describe, expect, mock, test } from 'bun:test'

const uploads: any[] = []
let nextResult: any = null
mock.module('./api', () => ({
  uploadEncryptedChunked: async (p: any) => {
    uploads.push(p)
    if (nextResult instanceof Error) throw nextResult
    return nextResult
  },
  abandonFileUpload: async () => {},
}))

const { saveTextFileVersion } = await import('./text-file-save')
const { runTextSave } = await import('./text-save-flow')

function refusal(status: number, code: string) {
  const e = new Error(code) as any
  e.status = status
  e.code = code
  return e
}

// Mirrors PreviewScreen.saveAsNewVersion's wiring: name from the last complete, base from the last version.
async function editorSave(state: { name: string; version: number }, text: string) {
  let savedName = state.name
  const r = await runTextSave(
    {
      save: async (base) => {
        const u = await saveTextFileVersion({
          fileId: 'f1',
          nameEncrypted: state.name,
          name: 'a.txt',
          mimeType: 'text/plain',
          text,
          encryptChunkFn: async () => ({ nonce: new Uint8Array(12), ciphertext: new Uint8Array(1) }),
          versionReplace: { baseVersionNumber: base },
        })
        savedName = u.name_encrypted
        return u.version_number
      },
      uploadStarted: () => false,
      abandon: async () => {},
      readCurrentVersion: async () => state.version,
    },
    { baseVersionNumber: state.version },
  )
  if (r.kind === 'saved') {
    state.name = savedName
    state.version = r.versionNumber
  }
  return r
}

describe('editor save version commitment', () => {
  test('passes the current sealed name, the plaintext name and the base version', async () => {
    uploads.length = 0
    nextResult = { name_encrypted: 'sealed-2', version_number: 4 }
    await editorSave({ name: 'sealed-1', version: 3 }, 'hi')
    expect(uploads[0].version).toEqual({ name: 'a.txt', mime: 'text/plain', currentNameEncrypted: 'sealed-1' })
    expect(uploads[0].versionReplace.baseVersionNumber).toBe(3)
  })

  test('two saves in a row count from n+1 then n+2', async () => {
    uploads.length = 0
    const state = { name: 'sealed-1', version: 3 }
    nextResult = { name_encrypted: 'sealed-2', version_number: 4 }
    await editorSave(state, 'one')
    nextResult = { name_encrypted: 'sealed-3', version_number: 5 }
    await editorSave(state, 'two')
    expect(uploads.map((u) => u.versionReplace.baseVersionNumber)).toEqual([3, 4])
    expect(uploads.map((u) => u.version.currentNameEncrypted)).toEqual(['sealed-1', 'sealed-2'])
    expect(state).toEqual({ name: 'sealed-3', version: 5 })
  })

  test('a new file (Keep both) has no current name', async () => {
    uploads.length = 0
    nextResult = { name_encrypted: 'n', version_number: 1 }
    await saveTextFileVersion({
      fileId: 'f2',
      name: 'a (copy).txt',
      mimeType: 'text/plain',
      text: 'x',
      encryptChunkFn: async () => ({ nonce: new Uint8Array(12), ciphertext: new Uint8Array(1) }),
    })
    expect(uploads[0].version.currentNameEncrypted).toBeNull()
    expect(uploads[0].versionReplace).toBeUndefined()
  })

  for (const [status, code] of [[400, 'version_metadata_required'], [426, 'client_upgrade_required'], [409, 'unreadable']] as const) {
    test(`${status} ${code} stops after one attempt`, async () => {
      uploads.length = 0
      nextResult = refusal(status, code)
      const r = await editorSave({ name: 's', version: 1 }, 't')
      expect(uploads.length).toBe(1)
      expect(r.kind).toBe('error')
    })
  }
})
