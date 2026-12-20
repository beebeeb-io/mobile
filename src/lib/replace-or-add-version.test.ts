// @ts-nocheck
/**
 * Client-version-commitment (task 14): an overwrite hands the upload the CURRENT sealed name of the row it
 * replaces, read fresh, and a rename seals through the context, never a plain encryptMetadata.
 */
import { describe, expect, mock, test } from 'bun:test'
import { readFileSync } from 'node:fs'

class ApiError extends Error {
  constructor(public status: number, message: string, public code?: string) { super(message) }
}
class UploadInitRefusedError extends ApiError {
  constructor(message: string) { super(403, message, 'forbidden') }
}
mock.module('./api', () => ({ ApiError, UploadInitRefusedError, getFile: async () => ({ name_encrypted: 'unused' }) }))

const { uploadReplacingOrAdding, sealRenameFromFresh } = await import('./replace-or-add')

describe('rename seals against the fresh name, not the list copy', () => {
  test('the name read now (newer counter) is what gets sealed', async () => {
    const seal = mock(async (_id: string, current: string) => 'SEALED(' + current + ')')
    const out = await sealRenameFromFresh('f1', seal, async () => ({ name_encrypted: 'FRESH-v2' }))
    expect(seal).toHaveBeenCalledWith('f1', 'FRESH-v2')
    expect(out).toBe('SEALED(FRESH-v2)')
  })
  test('a failed fresh read seals nothing, so no rename PATCH follows', async () => {
    const seal = mock(async () => 'x')
    const patch = mock(async () => {})
    const rename = async () => { patch(await sealRenameFromFresh('f1', seal, async () => { throw new Error('offline') })) }
    await expect(rename()).rejects.toThrow('offline')
    expect(seal).not.toHaveBeenCalled()
    expect(patch).not.toHaveBeenCalled()
  })
})

describe('overwrite passes the freshly read current name', () => {
  test('the name read now, not the list copy, and the file id go to the upload', async () => {
    let serverName = 'name-v1'
    const reads: string[] = []
    const readRow = async (id: string) => { reads.push(id); return { name_encrypted: serverName } }
    serverName = 'name-v2-after-rename-elsewhere'
    const calls: unknown[] = []
    await uploadReplacingOrAdding('listed', 'listed', async () => 'fresh', async (id, replacing, cur) => {
      calls.push([id, replacing, cur])
    }, readRow)
    expect(reads).toEqual(['listed'])
    expect(calls).toEqual([['listed', true, 'name-v2-after-rename-elsewhere']])
  })

  test('a plain new upload reads nothing and passes no name', async () => {
    const readRow = async () => { throw new Error('must not read') }
    const calls: unknown[] = []
    await uploadReplacingOrAdding(undefined, 'new', async () => 'x', async (id, replacing, cur) => { calls.push([id, replacing, cur]) }, readRow)
    expect(calls).toEqual([['new', false, undefined]])
  })

  test('an add-only refusal becomes a new file with no current name', async () => {
    const calls: unknown[] = []
    await uploadReplacingOrAdding('listed', 'listed', async () => 'minted', async (id, replacing, cur) => {
      calls.push([id, replacing, cur])
      if (replacing) throw new UploadInitRefusedError('forbidden')
    }, async () => ({ name_encrypted: 'n' }))
    expect(calls).toEqual([['listed', true, 'n'], ['minted', false, undefined]])
  })

  test('a failed read stops the overwrite, nothing is uploaded', async () => {
    const run = mock(async () => 1)
    await expect(uploadReplacingOrAdding('listed', 'listed', async () => 'm', run, async () => { throw new Error('offline') })).rejects.toThrow('offline')
    expect(run).not.toHaveBeenCalled()
  })
})

describe('rename seals through the context', () => {
  const src = readFileSync(new URL('../screens/FilesScreen.tsx', import.meta.url), 'utf8')
  const start = src.indexOf('const submitRename = async')
  const body = src.slice(start, src.indexOf('const promptMove', start))
  test('submitRename (shared by the iOS prompt and the Android modal) calls sealRenameName with the row id and current sealed name, never encryptMetadata', () => {
    expect(body).toContain('sealRenameFromFresh(item.id, (id, current) => sealRenameName(id, current, next, mimeTypeFor(item)))')
    expect(body).not.toContain('item.name_encrypted, next')
    expect(body).not.toContain('encryptMetadata')
  })
})
