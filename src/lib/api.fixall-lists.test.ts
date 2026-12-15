// @ts-nocheck
// fix-all 2026-12-14 (M2/M3): the list reads of a very large account.
//   - /sync/snapshot is asked for in pages and handed on as text;
//   - /files/media is read in batches while it arrives, paged or not;
//   - a body that breaks off is one typed error with the app's own words, and a
//     list whose JSON document was already complete is accepted;
//   - a whole /files/index above the size line is refused before its rows.
import { beforeEach, describe, expect, mock, test } from 'bun:test';

const store = new Map<string, string>();
const fetchCalls: Array<{ url: string; init: RequestInit }> = [];
let fetchQueue: Array<() => Promise<Response>> = [];

mock.module('@react-native-async-storage/async-storage', () => ({
  default: { getItem: async () => null, setItem: async () => {}, removeItem: async () => {}, multiRemove: async () => {}, getAllKeys: async () => [] },
}));
mock.module('expo-constants', () => ({ default: { expoConfig: { extra: { apiUrl: 'https://api.test' } } } }));
mock.module('expo-secure-store', () => ({
  getItemAsync: async (key: string) => store.get(key) ?? null,
  setItemAsync: async (key: string, value: string) => { store.set(key, value); },
  deleteItemAsync: async (key: string) => { store.delete(key); },
}));
mock.module('expo-file-system/legacy', () => ({}));
mock.module('react-native', () => ({ Platform: { OS: 'ios' } }));
mock.module('../../modules/beebeeb-crypto', () => ({
  mirrorBackupClientSession: async () => true,
  mirrorSessionToAppGroup: async () => true,
  isNativeUploadAvailable: () => false,
  planUploadChunksNative: () => ({ chunkSizeBytes: 0, chunkCount: 0 }),
  uploadChunksNative: async () => { throw new Error('not mocked'); },
  opaqueLoginStart: async () => { throw new Error('not mocked'); },
}));
mock.module('./file-index-cache', () => ({ clearCachedFileIndex: async () => {} }));
mock.module('./sync-client', () => ({ getDeviceId: async () => 'device-1' }));
mock.module('./announcement-context', () => ({ setAnnouncement: () => {}, clearAnnouncement: () => {} }));
mock.module('./rate-limited-fetch', () => ({
  rateLimitedFetch: async (url: string, init: RequestInit) => {
    fetchCalls.push({ url, init });
    const next = fetchQueue.shift();
    if (!next) throw new Error(`unexpected fetch: ${url}`);
    return next();
  },
}));

const TOKEN_KEY = 'beebeeb_session_token';
const NATIVE_TEXT = 'The network connection was lost.';

async function loadApi() {
  const api = await import(`./api?fixallLists=${Math.random()}`);
  store.set(TOKEN_KEY, 'session-token');
  return api;
}

/** A 200 whose body arrives in `chunks` and then either ends or fails like a dropped connection. */
function streamed(chunks: string[], options: { failAfter?: boolean; cancelled?: { value: boolean } } = {}): Response {
  const encoder = new TextEncoder();
  let i = 0;
  const body = new ReadableStream({
    pull(controller) {
      if (i < chunks.length) {
        controller.enqueue(encoder.encode(chunks[i]));
        i += 1;
        return;
      }
      if (options.failAfter) controller.error(new TypeError(NATIVE_TEXT));
      else controller.close();
    },
    cancel() {
      if (options.cancelled) options.cancelled.value = true;
    },
  });
  return new Response(body, { status: 200, headers: { 'content-type': 'application/json' } });
}

function mediaRows(n: number, from = 0) {
  return Array.from({ length: n }, (_, i) => ({ id: `m-${from + i}`, created_at: '2026-01-01T00:00:00Z', is_media: true }));
}

beforeEach(() => {
  store.clear();
  fetchCalls.length = 0;
  fetchQueue = [];
});

describe('getSnapshotPageText', () => {
  test('asks for one page and returns the body as text, unparsed', async () => {
    const api = await loadApi();
    const body = '{"seq_id":9,"user_seq":2,"nodes":[{"id":"a"}],"next_cursor":"abc_-"}';
    fetchQueue.push(async () => streamed([body.slice(0, 20), body.slice(20)]));
    fetchQueue.push(async () => streamed([body]));
    expect(await api.getSnapshotPageText(null, 5000)).toBe(body);
    expect(fetchCalls[0].url).toBe('https://api.test/api/v1/sync/snapshot?limit=5000');
    // fixall M5: the request names its client, so the server log can find the phone.
    expect(fetchCalls[0].init.headers['X-Beebeeb-Client']).toBe('mobile-ios');
    expect(typeof fetchCalls[0].init.headers['X-Beebeeb-Client-Version']).toBe('string');
    await api.getSnapshotPageText('a/b+c=', 1000);
    expect(fetchCalls[1].url).toBe('https://api.test/api/v1/sync/snapshot?limit=1000&cursor=a%2Fb%2Bc%3D');
  });

  test('a 429 carries the server\'s Retry-After', async () => {
    const api = await loadApi();
    fetchQueue.push(async () =>
      new Response(JSON.stringify({ error: 'server_busy', retry_after: 5 }), { status: 429, headers: { 'Retry-After': '5' } }),
    );
    await expect(api.getSnapshotPageText(null, 5000)).rejects.toMatchObject({ status: 429, retryAfterSeconds: 5 });
  });

  test('a page that breaks off is a typed error with the app\'s own sentence', async () => {
    const api = await loadApi();
    fetchQueue.push(async () => streamed(['{"seq_id":9,"user_seq":2,"nodes":[{"id":"a"}'], { failAfter: true }));
    const err = await api.getSnapshotPageText(null, 5000).catch((e) => e);
    expect(err).toBeInstanceOf(api.ApiError);
    expect(err).toMatchObject({ status: 0, code: api.RESPONSE_INTERRUPTED });
    expect(err.message).not.toContain('network connection');
    expect(api.friendlyError(err)).toBe('Could not reach the server. Check your connection and try again.');
  });
});

describe('readMediaListing', () => {
  test('a paged answer: rows in batches as JSON text, the cursor and the version', async () => {
    const api = await loadApi();
    const rows = mediaRows(2_500);
    const body = JSON.stringify({ version: 77, files: rows, next_cursor: 'next-1' });
    fetchQueue.push(async () => streamed([body.slice(0, 5_000), body.slice(5_000, 70_000), body.slice(70_000)]));
    const batches: Array<{ count: number; ids: string[] }> = [];
    const read = await api.readMediaListing('cur', 5000, async (json, count) => {
      batches.push({ count, ids: JSON.parse(json).map((r) => r.id) });
    });
    expect(fetchCalls[0].url).toBe('https://api.test/api/v1/files/media?limit=5000&cursor=cur');
    expect(read).toEqual({ nextCursor: 'next-1', version: 77, rows: 2_500 });
    expect(batches.map((b) => b.count)).toEqual([1_000, 1_000, 500]);
    expect(batches.flatMap((b) => b.ids)).toEqual(rows.map((r) => r.id));
  });

  test('the last page has a null cursor; an old server has none at all', async () => {
    const api = await loadApi();
    fetchQueue.push(async () => streamed([JSON.stringify({ version: 1, files: mediaRows(2), next_cursor: null })]));
    fetchQueue.push(async () => streamed([JSON.stringify({ files: mediaRows(3) })]));
    expect(await api.readMediaListing(null, 1000, () => {})).toEqual({ nextCursor: null, version: 1, rows: 2 });
    expect(await api.readMediaListing(null, 1000, () => {})).toEqual({ nextCursor: undefined, version: null, rows: 3 });
  });

  test('the connection breaks AFTER the document closed (production today): nothing was lost', async () => {
    const api = await loadApi();
    const body = JSON.stringify({ files: mediaRows(1_200) });
    fetchQueue.push(async () => streamed([body.slice(0, 9_000), body.slice(9_000)], { failAfter: true }));
    let seen = 0;
    const read = await api.readMediaListing(null, 1000, (_json, count) => {
      seen += count;
    });
    expect(read).toEqual({ nextCursor: undefined, version: null, rows: 1_200 });
    expect(seen).toBe(1_200);
  });

  test('the connection breaks mid-list: a typed error that says how many rows were handed on', async () => {
    const api = await loadApi();
    const body = JSON.stringify({ files: mediaRows(3_000) });
    const cut = body.slice(0, Math.floor(body.length * 0.7));
    fetchQueue.push(async () => streamed([cut.slice(0, 40_000), cut.slice(40_000)], { failAfter: true }));
    let seen = 0;
    const err = await api.readMediaListing(null, 1000, (_json, count) => {
      seen += count;
    }).catch((e) => e);
    expect(err).toBeInstanceOf(api.ApiError);
    expect(err).toMatchObject({ status: 0, code: api.RESPONSE_INTERRUPTED });
    expect(err.rowsDelivered).toBe(seen);
    expect(seen).toBeGreaterThan(1_500);
    expect(seen).toBeLessThan(3_000);
    expect(api.friendlyError(err)).not.toContain('network connection');
  });

  test('a body that ends early without an error is refused too', async () => {
    const api = await loadApi();
    fetchQueue.push(async () => streamed(['{"files":[{"id":"a"},{"id":"b"}']));
    await expect(api.readMediaListing(null, 1000, () => {})).rejects.toMatchObject({ code: api.RESPONSE_INTERRUPTED });
  });
});

describe('a server that cuts its compressed streamed lists at the end (production, 2026-12-14)', () => {
  const acceptEncoding = (call) => call.init.headers['Accept-Encoding'];

  test('the media listing breaks off: the next first request goes out uncompressed, and arrives whole', async () => {
    const api = await loadApi();
    const rows = mediaRows(2_500);
    const whole = JSON.stringify({ files: rows });
    // Compressed: every row but the tail, then the connection drops.
    fetchQueue.push(async () => streamed([whole.slice(0, whole.length - 400)], { failAfter: true }));
    // Uncompressed: the whole listing.
    fetchQueue.push(async () => streamed([whole]));
    let delivered = 0;
    const onRows = (_json, count) => { delivered += count; };
    await expect(api.readMediaListing(null, 1000, onRows)).rejects.toMatchObject({ code: 'response_interrupted' });
    expect(acceptEncoding(fetchCalls[0])).toBeUndefined();
    const read = await api.readMediaListing(null, 1000, onRows);
    expect(acceptEncoding(fetchCalls[1])).toBe('identity');
    expect(read.nextCursor).toBeUndefined();
    expect(read.rows).toBe(2_500);
  });

  test('a page of a paging server that breaks off keeps its compression', async () => {
    const api = await loadApi();
    fetchQueue.push(async () => streamed(['{"version":3,"files":[{"id":"m-1"}'], { failAfter: true }));
    fetchQueue.push(async () => streamed([JSON.stringify({ version: 3, files: mediaRows(2), next_cursor: null })]));
    await expect(api.readMediaListing('abc', 5000, () => {})).rejects.toMatchObject({ code: 'response_interrupted' });
    await api.readMediaListing('abc', 5000, () => {});
    expect(acceptEncoding(fetchCalls[1])).toBeUndefined();
  });

  test('the whole-vault index is asked for again at once, uncompressed', async () => {
    const api = await loadApi();
    const whole = JSON.stringify({ changed: true, hash: 'h1', count: 3, files: mediaRows(3) });
    fetchQueue.push(async () => streamed([whole.slice(0, whole.length - 20)], { failAfter: true }));
    fetchQueue.push(async () => streamed([whole]));
    const index = await api.getFileIndex();
    expect(index.files).toHaveLength(3);
    expect(fetchCalls).toHaveLength(2);
    expect(acceptEncoding(fetchCalls[0])).toBeUndefined();
    expect(acceptEncoding(fetchCalls[1])).toBe('identity');
    // From then on the streamed lists of this run start uncompressed: no wasted first attempt.
    fetchQueue.push(async () => streamed([whole]));
    await api.getFileIndex();
    expect(fetchCalls).toHaveLength(3);
    expect(acceptEncoding(fetchCalls[2])).toBe('identity');
  });

  test('a list that breaks off uncompressed too is the typed error, after two requests and no more', async () => {
    const api = await loadApi();
    fetchQueue.push(async () => streamed(['{"changed":true,"hash":"h","count":2,"files":[{"id":"a"}'], { failAfter: true }));
    fetchQueue.push(async () => streamed(['{"changed":true,"hash":"h","count":2,"files":[{"id":"a"}'], { failAfter: true }));
    await expect(api.getFileIndex()).rejects.toMatchObject({ code: 'response_interrupted' });
    expect(fetchCalls).toHaveLength(2);
  });

  test('a list that is refused for another reason is not asked for twice', async () => {
    const api = await loadApi();
    fetchQueue.push(async () => new Response(JSON.stringify({ error: 'nope' }), { status: 500 }));
    await expect(api.getFileIndex()).rejects.toMatchObject({ status: 500 });
    expect(fetchCalls).toHaveLength(1);
  });

  test('other requests keep their compression after a streamed list broke off', async () => {
    const api = await loadApi();
    fetchQueue.push(async () => streamed(['{"files":[{"id":"m-1"}'], { failAfter: true }));
    await expect(api.readMediaListing(null, 1000, () => {})).rejects.toMatchObject({ code: 'response_interrupted' });
    const body = '{"seq_id":9,"user_seq":2,"nodes":[],"next_cursor":null}';
    fetchQueue.push(async () => streamed([body]));
    await api.getSnapshotPageText(null, 5000);
    expect(acceptEncoding(fetchCalls[1])).toBeUndefined();
  });
});

describe('getFileIndex on a very large account', () => {
  test('above the line the body is refused before its rows and cancelled', async () => {
    const api = await loadApi();
    const cancelled = { value: false };
    const head = '{"hash":"v4:abc","changed":true,"count":341379,"files":[';
    fetchQueue.push(async () => streamed([head, '{"id":"a"},', '{"id":"b"},'], { cancelled }));
    const err = await api.getFileIndex().catch((e) => e);
    expect(err).toBeInstanceOf(api.ApiError);
    expect(err).toMatchObject({ status: 0, code: 'vault_too_large' });
    expect(api.friendlyError(err)).toContain('too many files');
    await new Promise((r) => setTimeout(r, 5));
    expect(cancelled.value).toBe(true);
  });

  test('below the line it is read as before, and "unchanged" has no rows to refuse', async () => {
    const api = await loadApi();
    fetchQueue.push(async () => streamed([JSON.stringify({ hash: 'h', changed: true, count: 2, files: [{ id: 'a' }, { id: 'b' }] })]));
    fetchQueue.push(async () => streamed([JSON.stringify({ hash: 'h', changed: false, count: 341379 })]));
    expect((await api.getFileIndex()).files.map((f) => f.id)).toEqual(['a', 'b']);
    expect(await api.getFileIndex('h')).toEqual({ hash: 'h', changed: false, count: 341379 });
  });
});

describe('any JSON body', () => {
  test('a cut body is the same typed error, never the parser\'s or the transport\'s words', async () => {
    const api = await loadApi();
    fetchQueue.push(async () => streamed(['{"total_bytes": 12'], { failAfter: true }));
    fetchQueue.push(async () => streamed(['<html>bad gateway</html>']));
    for (let i = 0; i < 2; i += 1) {
      const err = await api.getStorageUsage().catch((e) => e);
      expect(err).toBeInstanceOf(api.ApiError);
      expect(err).toMatchObject({ status: 0, code: api.RESPONSE_INTERRUPTED });
      expect(api.friendlyError(err)).toBe('Could not reach the server. Check your connection and try again.');
    }
  });
});
