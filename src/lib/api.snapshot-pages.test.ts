// @ts-nocheck
import { beforeEach, describe, expect, mock, test } from 'bun:test';

const store = new Map<string, string>();
const fetchCalls: Array<{ url: string; init: RequestInit }> = [];
let fetchQueue: Array<() => Promise<Response>> = [];

mock.module('@react-native-async-storage/async-storage', () => ({
  default: {
    getItem: async () => null,
    setItem: async () => {},
    removeItem: async () => {},
    multiRemove: async () => {},
    getAllKeys: async () => [],
  },
}));
mock.module('expo-constants', () => ({
  default: { expoConfig: { extra: { apiUrl: 'https://api.test' } } },
}));

mock.module('expo-secure-store', () => ({
  getItemAsync: async (key: string) => store.get(key) ?? null,
  setItemAsync: async (key: string, value: string) => { store.set(key, value); },
  deleteItemAsync: async (key: string) => { store.delete(key); },
}));

mock.module('expo-file-system/legacy', () => ({}));

mock.module('react-native', () => ({
  Platform: { OS: 'ios' },
}));

mock.module('../../modules/beebeeb-crypto', () => ({
  mirrorBackupClientSession: async () => true,
  mirrorSessionToAppGroup: async () => true,
  isNativeUploadAvailable: () => false,
  planUploadChunksNative: () => ({ chunkSizeBytes: 0, chunkCount: 0 }),
  uploadChunksNative: async () => { throw new Error('native upload not mocked'); },
  opaqueLoginStart: async () => { throw new Error('opaque not mocked in this test'); },
}));

mock.module('./file-index-cache', () => ({
  clearCachedFileIndex: async () => {},
}));

mock.module('./sync-client', () => ({
  getDeviceId: async () => 'device-1',
}));

mock.module('./announcement-context', () => ({
  setAnnouncement: () => {},
  clearAnnouncement: () => {},
}));

mock.module('./rate-limited-fetch', () => ({
  rateLimitedFetch: async (url: string, init: RequestInit) => {
    fetchCalls.push({ url, init });
    const next = fetchQueue.shift();
    if (!next) throw new Error(`unexpected fetch: ${url}`);
    return next();
  },
}));

const TOKEN_KEY = 'beebeeb_session_token';

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

async function loadFreshApi() {
  return import(`./api?snapshotPagesTest=${Math.random()}`);
}

beforeEach(() => {
  store.clear();
  fetchCalls.length = 0;
  fetchQueue = [];
});

// fixall C2 (2026-12-14): GET /sync/snapshot is asked for in pages
// (`?limit=5000[&cursor=…]`, server routes/sync/read.rs), not as the legacy
// one-body answer that a 341k-row vault could not finish.
describe('paged sync snapshot (fixall C2)', () => {
  const node = (id: string) => ({ id, parent_id: null, is_folder: false });

  test('walks every page by next_cursor and returns the nodes with the heads of the first page', async () => {
    const api = await loadFreshApi();
    fetchQueue.push(async () => jsonResponse({ seq_id: 42, user_seq: 7, nodes: [node('a'), node('b')], next_cursor: 'c1' }));
    fetchQueue.push(async () => jsonResponse({ seq_id: 42, user_seq: 7, nodes: [node('c')], next_cursor: 'c 2' }));
    fetchQueue.push(async () => jsonResponse({ seq_id: 42, user_seq: 7, nodes: [node('d')], next_cursor: null }));
    const snap = await api.getSnapshot();
    expect(snap.seq_id).toBe(42);
    expect(snap.nodes.map((n) => n.id)).toEqual(['a', 'b', 'c', 'd']);
    expect(fetchCalls.map((c) => c.url)).toEqual([
      'https://api.test/api/v1/sync/snapshot?limit=5000',
      'https://api.test/api/v1/sync/snapshot?limit=5000&cursor=c1',
      'https://api.test/api/v1/sync/snapshot?limit=5000&cursor=c%202',
    ]);
  });

  test('a server without the paged form answers the whole tree once: one request', async () => {
    const api = await loadFreshApi();
    fetchQueue.push(async () => jsonResponse({ seq_id: 9, nodes: [node('a'), node('b')] }));
    const snap = await api.getSnapshot();
    expect(snap).toEqual({ seq_id: 9, nodes: [node('a'), node('b')] });
    expect(fetchCalls.length).toBe(1);
  });

  test('a cursor that does not advance fails instead of looping', async () => {
    const api = await loadFreshApi();
    fetchQueue.push(async () => jsonResponse({ seq_id: 1, nodes: [node('a')], next_cursor: 'same' }));
    fetchQueue.push(async () => jsonResponse({ seq_id: 1, nodes: [node('b')], next_cursor: 'same' }));
    await expect(api.getSnapshot()).rejects.toThrow('Sync snapshot cursor did not advance');
    expect(fetchCalls.length).toBe(2);
  });

  test('a failed page fails the whole snapshot (no partial tree)', async () => {
    const api = await loadFreshApi();
    fetchQueue.push(async () => jsonResponse({ seq_id: 1, nodes: [node('a')], next_cursor: 'c1' }));
    fetchQueue.push(async () => { throw new TypeError('Network request failed'); });
    await expect(api.getSnapshot()).rejects.toThrow();
  });
});
