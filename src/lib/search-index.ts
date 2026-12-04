/**
 * Encrypted search index — mobile client.
 *
 * Mirrors `repos/web/src/lib/search-index.ts`:
 *   - Server stores an opaque encrypted blob at GET/PUT /api/v1/index.
 *   - Client encrypts the blob with an AES-256-GCM key derived from the master
 *     key using HKDF-SHA-256 over `info = "beebeeb-search-index"`. The web
 *     uses Web Crypto's `subtle.deriveBits`; mobile reuses the native
 *     `deriveFileKey` (also HKDF-SHA-256 over the info string), so both
 *     clients land on the same 32-byte key for the same vault.
 *   - The plaintext blob is JSON: `{ version, updated_at, files: { [id]: entry } }`.
 *
 * Wire format on the wire: `nonce(12) || ciphertext(plaintext + 16-byte GCM tag)`.
 */

import { encryptChunk, decryptChunk } from '../../modules/beebeeb-crypto'
import { getApiUrl, getToken, captureRequestAuthSnapshot, endSessionForAccountMismatch } from './api'
import { rateLimitedFetch } from './rate-limited-fetch'
import { withServerBusyRetry } from './server-busy-retry'
import { expectedUserHeaders } from './expected-user'
import {
  DEFAULT_SCREEN_REQUEST_TIMEOUT_MS,
  fetchWithDeadline,
  readResponseArrayBufferWithDeadline,
  readResponseJsonWithDeadline,
} from './fetch-deadline'

export interface SearchIndexEntry {
  name: string
  path: string
  type: string
  size: number
  parent: string | null
  starred: boolean
  created: string
  modified: string
  tags: string[]
}

export interface SearchIndex {
  version: number
  updated_at: string
  files: Record<string, SearchIndexEntry>
}

function encodeUtf8(input: string): Uint8Array {
  const bytes: number[] = []
  for (let i = 0; i < input.length; i++) {
    let code = input.charCodeAt(i)
    if (code >= 0xd800 && code <= 0xdbff && i + 1 < input.length) {
      const next = input.charCodeAt(i + 1)
      if (next >= 0xdc00 && next <= 0xdfff) {
        code = 0x10000 + ((code - 0xd800) << 10) + (next - 0xdc00)
        i += 1
      }
    }

    if (code <= 0x7f) {
      bytes.push(code)
    } else if (code <= 0x7ff) {
      bytes.push(0xc0 | (code >> 6), 0x80 | (code & 0x3f))
    } else if (code <= 0xffff) {
      bytes.push(0xe0 | (code >> 12), 0x80 | ((code >> 6) & 0x3f), 0x80 | (code & 0x3f))
    } else {
      bytes.push(
        0xf0 | (code >> 18),
        0x80 | ((code >> 12) & 0x3f),
        0x80 | ((code >> 6) & 0x3f),
        0x80 | (code & 0x3f),
      )
    }
  }
  return new Uint8Array(bytes)
}

function decodeUtf8(bytes: Uint8Array): string {
  let out = ''
  for (let i = 0; i < bytes.length; i++) {
    const b1 = bytes[i]!
    if (b1 < 0x80) {
      out += String.fromCharCode(b1)
    } else if (b1 >= 0xc0 && b1 < 0xe0) {
      const b2 = bytes[++i] ?? 0
      out += String.fromCharCode(((b1 & 0x1f) << 6) | (b2 & 0x3f))
    } else if (b1 >= 0xe0 && b1 < 0xf0) {
      const b2 = bytes[++i] ?? 0
      const b3 = bytes[++i] ?? 0
      out += String.fromCharCode(((b1 & 0x0f) << 12) | ((b2 & 0x3f) << 6) | (b3 & 0x3f))
    } else {
      const b2 = bytes[++i] ?? 0
      const b3 = bytes[++i] ?? 0
      const b4 = bytes[++i] ?? 0
      const code = ((b1 & 0x07) << 18) | ((b2 & 0x3f) << 12) | ((b3 & 0x3f) << 6) | (b4 & 0x3f)
      const adjusted = code - 0x10000
      out += String.fromCharCode(0xd800 + (adjusted >> 10), 0xdc00 + (adjusted & 0x3ff))
    }
  }
  return out
}

async function encryptIndex(index: SearchIndex, indexKey: Uint8Array): Promise<Uint8Array> {
  const json = JSON.stringify(index)
  const plaintext = encodeUtf8(json)
  const { nonce, ciphertext } = await encryptChunk(indexKey, plaintext)

  const out = new Uint8Array(nonce.length + ciphertext.length)
  out.set(nonce, 0)
  out.set(ciphertext, nonce.length)
  return out
}

async function decryptIndex(data: Uint8Array, indexKey: Uint8Array): Promise<SearchIndex> {
  if (data.length <= 12) {
    throw new Error('Encrypted index is too small to decrypt')
  }
  const nonce = data.slice(0, 12)
  const ciphertext = data.slice(12)
  const plaintext = await decryptChunk(indexKey, nonce, ciphertext)
  const json = decodeUtf8(plaintext)
  return JSON.parse(json) as SearchIndex
}

export async function fetchIndex(indexKey: Uint8Array): Promise<SearchIndex | null> {
  const token = await getToken()
  if (!token) return null

  // Only 404 means "no index". A 429 server_busy waits Retry-After; any other
  // non-OK answer throws so the caller never rebuilds and PUTs on a failed read.
  const res = await withServerBusyRetry(() =>
    fetchWithDeadline(rateLimitedFetch, `${getApiUrl()}/api/v1/index`, {
      headers: { Authorization: `Bearer ${token}` },
    }, DEFAULT_SCREEN_REQUEST_TIMEOUT_MS),
  )
  if (res.status === 404) return null
  if (!res.ok) throw new Error(`Fetching the search index failed (${res.status})`)

  const blob = new Uint8Array(await readResponseArrayBufferWithDeadline(res, DEFAULT_SCREEN_REQUEST_TIMEOUT_MS))
  return decryptIndex(blob, indexKey)
}

/**
 * Task 1870 r2 (Codex P1): the index is one last-write-wins blob. Each
 * `saveIndex` call takes the next generation synchronously at call time; a
 * `server_busy` retry is only allowed while its call is still the latest.
 * Otherwise an older snapshot, retried after a newer one was already stored,
 * would go out without the newer save's ETag and overwrite it. A superseded
 * save stops retrying and resolves `null` quietly — the newer save carries
 * the newer state.
 */
let latestSaveGeneration = 0

export async function saveIndex(
  index: SearchIndex,
  indexKey: Uint8Array,
  etag?: string,
): Promise<string | null> {
  const generation = ++latestSaveGeneration
  const isLatestSave = () => generation === latestSaveGeneration
  // Task 1594 round 3 (Codex T6): snapshot the session at this call's own
  // start, mirroring the upload paths — see `endSessionForAccountMismatch`.
  const authSnapshot = await captureRequestAuthSnapshot()
  if (!authSnapshot.token) return null

  const encrypted = await encryptIndex(index, indexKey)
  const headers: Record<string, string> = {
    Authorization: `Bearer ${authSnapshot.token}`,
    'Content-Type': 'application/octet-stream',
    // Task 1594 fix 4 — a mutation: name the unlocked key's owner (server 1554).
    ...expectedUserHeaders(),
  }
  if (etag) headers['If-Match'] = etag

  // Task 1870: PUT /index buffers its whole body, so a full server-side upload
  // budget answers 429 server_busy — wait Retry-After and re-send (<= 3 times).
  // A non-OK final answer still collapses to `null` below, as before.
  const res = await withServerBusyRetry(() =>
    fetchWithDeadline(rateLimitedFetch, `${getApiUrl()}/api/v1/index`, {
      method: 'PUT',
      headers,
      body: encrypted as unknown as BodyInit,
    }, DEFAULT_SCREEN_REQUEST_TIMEOUT_MS),
    undefined,
    isLatestSave,
  )
  if (!res.ok) {
    // Superseded while busy: not an error, the newer save owns the state.
    if (res.status === 429 && !isLatestSave()) return null
    // Task 1594 round 3 (Codex T6): this PUT can now receive a 409
    // `account_mismatch` (the same header `request()` and the upload paths
    // send). Route it through the same guarded session-teardown instead of
    // collapsing it to `null` like every other non-OK response — a key/
    // session mismatch here must not leave the user silently signed in with
    // index persistence quietly broken.
    if (res.status === 409) {
      const body: { error?: string } = await readResponseJsonWithDeadline<{ error?: string }>(res, DEFAULT_SCREEN_REQUEST_TIMEOUT_MS)
        .catch((): { error?: string } => ({}))
      if (body.error === 'account_mismatch') {
        await endSessionForAccountMismatch(authSnapshot)
      }
    }
    return null
  }
  return res.headers.get('ETag')
}

export function createEmptyIndex(): SearchIndex {
  return { version: 1, updated_at: new Date().toISOString(), files: {} }
}

export function updateIndexEntry(
  index: SearchIndex,
  fileId: string,
  entry: SearchIndexEntry,
): SearchIndex {
  return updateIndexEntries(index, [[fileId, entry]]);
}

/** Apply a decrypted batch with one index clone, rather than one clone per row. */
export function updateIndexEntries(
  index: SearchIndex,
  entries: Iterable<readonly [string, SearchIndexEntry]>,
): SearchIndex {
  const files = { ...index.files };
  let changed = false;
  for (const [fileId, entry] of entries) {
    files[fileId] = entry;
    changed = true;
  }
  if (!changed) return index;
  return {
    ...index,
    updated_at: new Date().toISOString(),
    files,
  }
}

export function removeIndexEntry(index: SearchIndex, fileId: string): SearchIndex {
  const { [fileId]: _removed, ...rest } = index.files
  return { ...index, updated_at: new Date().toISOString(), files: rest }
}

export interface SearchResult {
  id: string
  entry: SearchIndexEntry
  score: number
}

export function searchIndex(index: SearchIndex, query: string): SearchResult[] {
  if (!query.trim()) return []

  const lower = query.toLowerCase()
  const terms = lower.split(/\s+/)

  return Object.entries(index.files)
    .map(([id, entry]) => {
      let score = 0
      const name = entry.name.toLowerCase()
      const path = entry.path.toLowerCase()

      for (const term of terms) {
        if (name === term) score += 10
        else if (name.startsWith(term)) score += 5
        else if (name.includes(term)) score += 3
        else if (path.includes(term)) score += 1
        else if (entry.tags.some((t) => t.toLowerCase().includes(term))) score += 2
      }

      return { id, entry, score }
    })
    .filter((r) => r.score > 0)
    .sort((a, b) => b.score - a.score)
}
