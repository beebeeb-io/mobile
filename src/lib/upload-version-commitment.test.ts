// @ts-nocheck
/**
 * Client-version-commitment task 12: every JS-driven upload and rename carries the version commitment.
 * Mocked crypto (upload-version-test-helpers) and fetch; the data at stake is a protected file's name.
 */
import { beforeEach, describe, expect, mock, test } from 'bun:test'
import { TEST_SEALED_NAME, installFakeVersionedCrypto } from './upload-version-test-helpers'
import { VersionUnreadableError } from './versioned-upload-crypto'

const store = new Map<string, string>()
const fetchCalls: Array<{ url: string; init: RequestInit }> = []
let fetchQueue: Array<() => Promise<Response>> = []
const heartbeatCalls: Array<{ url: string }> = []
let uploadAsyncQueue: Array<{ status: number; body: string }> = []
const uploadAsyncCalls: Array<{ url: string; options: Record<string, unknown> }> = []

mock.module('@react-native-async-storage/async-storage', () => ({
  default: {
    getItem: async () => null,
    setItem: async () => {},
    removeItem: async () => {},
    multiRemove: async () => {},
    getAllKeys: async () => [],
  },
}))
mock.module('expo-constants', () => ({
  default: { expoConfig: { extra: { apiUrl: 'https://api.test' } } },
}))
mock.module('expo-secure-store', () => ({
  getItemAsync: async (key: string) => store.get(key) ?? null,
  setItemAsync: async (key: string, value: string) => { store.set(key, value) },
  deleteItemAsync: async (key: string) => { store.delete(key) },
}))
mock.module('expo-file-system/legacy', () => ({
  cacheDirectory: 'file:///cache/',
  EncodingType: { Base64: 'base64' },
  FileSystemUploadType: { BINARY_CONTENT: 0 },
  FileSystemSessionType: { BACKGROUND: 0, FOREGROUND: 1 },
  writeAsStringAsync: async () => {},
  deleteAsync: async () => {},
  uploadAsync: async (url: string, _uri: string, options: Record<string, unknown>) => {
    uploadAsyncCalls.push({ url, options })
    const next = uploadAsyncQueue.shift()
    if (!next) throw new Error(`unexpected chunk upload: ${url}`)
    return { status: next.status, body: next.body, headers: {} }
  },
}))
mock.module('react-native', () => ({ Platform: { OS: 'ios' } }))
mock.module('../../modules/beebeeb-crypto', () => ({
  mirrorBackupClientSession: async () => true,
  mirrorSessionToAppGroup: async () => true,
  isNativeUploadAvailable: () => false,
  planUploadChunksNative: () => null,
  uploadChunksNative: async () => { throw new Error('native path not expected in this file') },
}))
mock.module('./file-index-cache', () => ({ clearCachedFileIndex: async () => {} }))
mock.module('./sync-client', () => ({ getDeviceId: async () => 'device-1' }))
mock.module('./announcement-context', () => ({ setAnnouncement: () => {}, clearAnnouncement: () => {} }))
mock.module('./rate-limited-fetch', () => ({
  rateLimitedFetch: async (url: string, init: RequestInit) => {
    fetchCalls.push({ url, init })
    if (url.endsWith('/heartbeat')) {
      heartbeatCalls.push({ url })
      return jsonResponse({ lease_seconds: 3600, heartbeat_interval_secs: 1 })
    }
    const next = fetchQueue.shift()
    if (!next) throw new Error(`unexpected fetch: ${url}`)
    return next()
  },
}))

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
}

function initResponse(sessionId: string, opts?: { chunkCount?: number; heartbeatIntervalSecs?: number; leaseSeconds?: number }): () => Promise<Response> {
  return async () => jsonResponse({
    file_id: 'F',
    upload_session_id: sessionId,
    chunk_size_bytes: 4_194_304,
    chunk_count: opts?.chunkCount ?? 1,
    lease_seconds: opts?.leaseSeconds ?? 3600,
    heartbeat_interval_secs: opts?.heartbeatIntervalSecs ?? 9_999, // huge: never fires in a fast test
  })
}

function requestBody(call: { init: RequestInit }): Record<string, unknown> {
  return JSON.parse(call.init.body as string)
}

async function loadFreshApi() {
  return import(`./api?versionCommitTest=${Math.random()}`)
}


const CURRENT_NAME = 'current-sealed-name'

beforeEach(() => {
  store.clear()
  fetchCalls.length = 0
  fetchQueue = []
  heartbeatCalls.length = 0
  uploadAsyncQueue = []
  uploadAsyncCalls.length = 0
})

function completeResponse(): () => Promise<Response> {
  return async () => jsonResponse({ id: 'F', name_encrypted: TEST_SEALED_NAME })
}

const abandonCalls = () => fetchCalls.filter((c) => c.url.includes('/upload/abandon'))

describe('uploads carry a version commitment (client-version-commitment task 12)', () => {
  test('a replace sends the same sealed name at init and complete, with the header, and never PATCHes', async () => {
    store.set('beebeeb_session_token', 'test-token')
    const { calls } = installFakeVersionedCrypto()
    fetchQueue.push(initResponse('S1'), completeResponse())
    uploadAsyncQueue.push({ status: 200, body: '{}' })
    const { uploadEncryptedChunked } = await loadFreshApi()

    await uploadEncryptedChunked({
      fileId: 'F',
      version: { name: 'a.txt', mime: 'text/plain', currentNameEncrypted: CURRENT_NAME },
      plaintextSizeBytes: 1_000,
      versionReplace: { fileId: 'F', baseVersionNumber: 3 },
      readPlainChunk: async () => new Uint8Array(10),
    })

    const init = fetchCalls.find((c) => c.url.endsWith('/uploads/init'))!
    const complete = fetchCalls.find((c) => c.url.endsWith('/complete'))!
    expect(requestBody(init).file_name).toBe(TEST_SEALED_NAME)
    expect(requestBody(init).version_metadata_encrypted).toBe(TEST_SEALED_NAME)
    expect(requestBody(complete)).toEqual({ name_encrypted: TEST_SEALED_NAME, version_metadata_encrypted: TEST_SEALED_NAME })
    expect((init.init.headers as Record<string, string>)['X-Beebeeb-Capabilities']).toBe('version-metadata-v1,file-write-v2')
    expect((complete.init.headers as Record<string, string>)['X-Beebeeb-Capabilities']).toBe('version-metadata-v1,file-write-v2')
    expect(fetchCalls.some((c) => c.init.method === 'PATCH')).toBe(false)
    expect(fetchCalls.some((c) => c.url.endsWith('/files/upload/init'))).toBe(false)
    // The encryptor was opened on the current name, finished, and released.
    expect(calls.open[0].currentNameEncrypted).toBe(CURRENT_NAME)
    expect(calls.finish).toEqual(['enc-1'])
    expect(calls.release).toEqual(['enc-1'])
  })

  test('a new file does the same (no current name)', async () => {
    store.set('beebeeb_session_token', 'test-token')
    const { calls } = installFakeVersionedCrypto()
    fetchQueue.push(initResponse('S1'), completeResponse())
    uploadAsyncQueue.push({ status: 200, body: '{}' })
    const { uploadEncryptedChunked } = await loadFreshApi()

    await uploadEncryptedChunked({
      fileId: 'F',
      version: { name: 'new.txt', mime: null, currentNameEncrypted: null },
      plaintextSizeBytes: 1_000,
      readPlainChunk: async () => new Uint8Array(10),
    })

    const init = fetchCalls.find((c) => c.url.endsWith('/uploads/init'))!
    const complete = fetchCalls.find((c) => c.url.endsWith('/complete'))!
    expect(requestBody(init).version_metadata_encrypted).toBe(TEST_SEALED_NAME)
    expect(requestBody(complete).name_encrypted).toBe(TEST_SEALED_NAME)
    expect(requestBody(complete).version_metadata_encrypted).toBe(TEST_SEALED_NAME)
    expect(calls.open[0].currentNameEncrypted).toBeNull()
    expect(calls.sealName[0]).toMatchObject({ name: 'new.txt', mime: null })
    expect(fetchCalls.some((c) => c.init.method === 'PATCH')).toBe(false)
  })

  test('an unreadable current name makes no request at all', async () => {
    store.set('beebeeb_session_token', 'test-token')
    installFakeVersionedCrypto({
      open: async () => { throw Object.assign(new Error('ERR_VERSION_UNREADABLE'), { code: 'ERR_VERSION_UNREADABLE' }) },
    })
    const { uploadEncryptedChunked, friendlyError, VERSION_UNREADABLE_COPY } = await loadFreshApi()

    const err = await uploadEncryptedChunked({
      fileId: 'F',
      version: { name: 'a.txt', mime: null, currentNameEncrypted: CURRENT_NAME },
      plaintextSizeBytes: 1_000,
      readPlainChunk: async () => new Uint8Array(10),
    }).catch((e: unknown) => e)

    expect(err).toBeInstanceOf(VersionUnreadableError)
    expect(friendlyError(err)).toBe(VERSION_UNREADABLE_COPY)
    expect(VERSION_UNREADABLE_COPY).toBe("Beebeeb can't read this file's details on this device, so it left the file unchanged.")
    expect(fetchCalls).toHaveLength(0)
    expect(uploadAsyncCalls).toHaveLength(0)
  })

  test('a stored v2 session restarts from chunk 0 in a fresh session', async () => {
    store.set('beebeeb_session_token', 'test-token')
    store.set('beebeeb_upload_resume_rk', JSON.stringify({
      protocol: 'v2', fileId: 'F', uploadSessionId: 'OLD', chunkSizeBytes: 4_194_304, chunkCount: 2,
      plaintextSizeBytes: 5_000_000, parentId: null, mimeType: null, lastUploadedChunkIndex: 0, selfMinted: true,
    }))
    installFakeVersionedCrypto()
    fetchQueue.push(initResponse('S2', { chunkCount: 2 }), completeResponse())
    uploadAsyncQueue.push({ status: 200, body: '{}' }, { status: 200, body: '{}' })
    const { uploadEncryptedChunked } = await loadFreshApi()

    await uploadEncryptedChunked({
      fileId: 'F',
      version: { name: 'a.mp4', mime: 'video/mp4', currentNameEncrypted: CURRENT_NAME },
      plaintextSizeBytes: 5_000_000,
      resumeKey: 'rk',
      versionReplace: { fileId: 'F', baseVersionNumber: 1 },
      readPlainChunk: async () => new Uint8Array(10),
    })

    expect(uploadAsyncCalls.map((c) => c.url)).toEqual([
      'https://api.test/api/v1/uploads/S2/chunks/0',
      'https://api.test/api/v1/uploads/S2/chunks/1',
    ])
    expect(abandonCalls()).toHaveLength(0)
  })

  test("another client's live session is not abandoned: the person is told, nothing is sent", async () => {
    store.set('beebeeb_session_token', 'test-token')
    store.set('beebeeb_upload_resume_rk', JSON.stringify({
      protocol: 'v2', fileId: 'F', uploadSessionId: 'MINE', chunkSizeBytes: 4_194_304, chunkCount: 1,
      plaintextSizeBytes: 1_000, parentId: null, mimeType: null, lastUploadedChunkIndex: -1, selfMinted: true,
    }))
    const { calls } = installFakeVersionedCrypto()
    // The 409 names a session that is not the stored one: it is someone else's live upload.
    fetchQueue.push(async () => jsonResponse({ error: 'conflict', message: 'upload is already in progress for this file', upload_session_id: 'THEIRS' }, 409))
    const { uploadEncryptedChunked, friendlyError, FileChangedElsewhereError } = await loadFreshApi()

    const err = await uploadEncryptedChunked({
      fileId: 'F',
      version: { name: 'a.txt', mime: null, currentNameEncrypted: CURRENT_NAME },
      plaintextSizeBytes: 1_000,
      resumeKey: 'rk',
      versionReplace: { fileId: 'F', baseVersionNumber: 1 },
      readPlainChunk: async () => new Uint8Array(10),
    }).catch((e: unknown) => e)

    expect(err).toBeInstanceOf(FileChangedElsewhereError)
    expect(friendlyError(err)).toBe('This file is being changed somewhere else. Try again in a moment.')
    expect(abandonCalls()).toHaveLength(0)
    expect(uploadAsyncCalls).toHaveLength(0)
    expect(calls.release).toEqual(['enc-1'])
  })

  test('a 409 naming this client\'s own stored session abandons it once and retries the init', async () => {
    store.set('beebeeb_session_token', 'test-token')
    store.set('beebeeb_upload_resume_rk', JSON.stringify({
      protocol: 'v2', fileId: 'F', uploadSessionId: 'MINE', chunkSizeBytes: 4_194_304, chunkCount: 1,
      plaintextSizeBytes: 1_000, parentId: null, mimeType: null, lastUploadedChunkIndex: -1, selfMinted: true,
    }))
    installFakeVersionedCrypto()
    fetchQueue.push(
      async () => jsonResponse({ error: 'conflict', upload_session_id: 'MINE' }, 409),
      async () => jsonResponse({}, 200), // abandon
      initResponse('S2'),
      completeResponse(),
    )
    uploadAsyncQueue.push({ status: 200, body: '{}' })
    const { uploadEncryptedChunked } = await loadFreshApi()

    await uploadEncryptedChunked({
      fileId: 'F',
      version: { name: 'a.txt', mime: null, currentNameEncrypted: CURRENT_NAME },
      plaintextSizeBytes: 1_000,
      resumeKey: 'rk',
      versionReplace: { fileId: 'F', baseVersionNumber: 1 },
      readPlainChunk: async () => new Uint8Array(10),
    })

    expect(abandonCalls()).toHaveLength(1)
    expect(fetchCalls.filter((c) => c.url.endsWith('/uploads/init'))).toHaveLength(2)
  })

  test('the encryptor is released when a chunk upload fails', async () => {
    store.set('beebeeb_session_token', 'test-token')
    const { calls } = installFakeVersionedCrypto()
    fetchQueue.push(initResponse('S1'))
    uploadAsyncQueue.push({ status: 500, body: '{"error":"boom"}' })
    const { uploadEncryptedChunked } = await loadFreshApi()

    const err = await uploadEncryptedChunked({
      fileId: 'F',
      version: { name: 'a.txt', mime: null, currentNameEncrypted: null },
      plaintextSizeBytes: 1_000,
      readPlainChunk: async () => new Uint8Array(10),
    }).catch((e: unknown) => e)

    expect(err).toBeInstanceOf(Error)
    expect(calls.release).toEqual(['enc-1'])
    expect(calls.finish).toEqual([])
    expect(fetchCalls.some((c) => c.url.endsWith('/complete'))).toBe(false)
  })

  test('a server with no v2 upload endpoint is refused without ever using the legacy v1 init', async () => {
    store.set('beebeeb_session_token', 'test-token')
    const { calls } = installFakeVersionedCrypto()
    fetchQueue.push(async () => jsonResponse({ error: 'not found' }, 404))
    const { uploadEncryptedChunked } = await loadFreshApi()

    const err = await uploadEncryptedChunked({
      fileId: 'F',
      version: { name: 'a.txt', mime: null, currentNameEncrypted: null },
      plaintextSizeBytes: 1_000,
      readPlainChunk: async () => new Uint8Array(10),
    }).catch((e: unknown) => e)

    expect(err).toBeInstanceOf(Error)
    expect(fetchCalls).toHaveLength(1)
    expect(fetchCalls.some((c) => c.url.endsWith('/files/upload/init'))).toBe(false)
    expect(calls.release).toEqual(['enc-1'])
  })

  test('renameFile sends the capability header with the sealed name', async () => {
    store.set('beebeeb_session_token', 'test-token')
    fetchQueue.push(async () => jsonResponse({}))
    const { renameFile, versionMetadataHeaders, VERSION_METADATA_CAPABILITY } = await loadFreshApi()

    await renameFile('F', 'sealed-new-name')

    expect(VERSION_METADATA_CAPABILITY).toBe('version-metadata-v1')
    expect(versionMetadataHeaders()).toEqual({ 'X-Beebeeb-Capabilities': 'version-metadata-v1' })
    expect(fetchCalls[0].init.method).toBe('PATCH')
    expect((fetchCalls[0].init.headers as Record<string, string>)['X-Beebeeb-Capabilities']).toBe('version-metadata-v1')
    expect(requestBody(fetchCalls[0])).toEqual({ name_encrypted: 'sealed-new-name' })
  })
})

describe('scanner OCR extras and crypto rate on the versioned upload path (task 33)', () => {
  test('a scanned upload with OCR extras seals them with the name', async () => {
    store.set('beebeeb_session_token', 'test-token')
    const { calls } = installFakeVersionedCrypto()
    fetchQueue.push(initResponse('S1'), completeResponse())
    uploadAsyncQueue.push({ status: 200, body: '{}' })
    const { uploadEncryptedChunked } = await loadFreshApi()
    const { versionSealExtras } = await import('./encrypted-metadata')

    await uploadEncryptedChunked({
      fileId: 'F',
      version: {
        name: 'scan.pdf', mime: 'application/pdf', currentNameEncrypted: null,
        extras: versionSealExtras({ note: 'Invoice 42', aiSummary: 'An invoice', aiDocType: 'invoice', ai: true }),
      },
      plaintextSizeBytes: 10,
      readPlainChunk: async () => new Uint8Array(10),
    })

    expect(calls.sealName[0]).toMatchObject({ name: 'scan.pdf', mime: 'application/pdf' })
    expect(calls.sealName[0].extras).toMatchObject({ note: 'Invoice 42' })
  })

  test('no extras: sealName gets none', async () => {
    const { versionSealExtras } = await import('./encrypted-metadata')
    expect(versionSealExtras(undefined)).toBeUndefined()
    expect(versionSealExtras({ note: '' })).toBeUndefined()
  })

  test('a progress event carries a numeric crypto rate once encrypting took >50ms', async () => {
    store.set('beebeeb_session_token', 'test-token')
    installFakeVersionedCrypto({
      pushChunk: async (_id, plain) => {
        await new Promise((r) => setTimeout(r, 70))
        return new Uint8Array(plain.length + 28)
      },
    })
    fetchQueue.push(initResponse('S1'), completeResponse())
    uploadAsyncQueue.push({ status: 200, body: '{}' })
    const { uploadEncryptedChunked } = await loadFreshApi()
    const events: Array<{ phase: string; cryptoBytesPerSec?: number }> = []

    await uploadEncryptedChunked({
      fileId: 'F',
      version: { name: 'a.bin', mime: null, currentNameEncrypted: null },
      plaintextSizeBytes: 1_000,
      readPlainChunk: async () => new Uint8Array(1_000),
      onProgress: (p) => events.push(p),
    })

    const uploading = events.find((e) => e.phase === 'uploading')!
    expect(typeof uploading.cryptoBytesPerSec).toBe('number')
    expect(uploading.cryptoBytesPerSec!).toBeGreaterThan(0)
  })
})
