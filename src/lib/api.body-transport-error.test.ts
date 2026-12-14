// @ts-nocheck
/**
 * Cause M2 (fixall, 2026-12-14) — a connection that drops while a response
 * body is being read.
 *
 * The Photos tab loads GET /files/index. On a 341,379-row account the body
 * failed on its last read; the rejection was the native transport error, a
 * plain `Error`, and `request()` passed it on as it was. Its text reads like a
 * sentence, so `friendlyError` put it on the Photos screen verbatim.
 *
 * A failed fetch already becomes `ApiError(0)` ("Could not reach the
 * server…"); a body that fails after the headers arrived now does too.
 *
 * Same mock scaffold as `api.friendly-error-mapping.test.ts`.
 */
import { beforeEach, describe, expect, mock, test } from 'bun:test';

const store = new Map<string, string>();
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
mock.module('react-native', () => ({ Platform: { OS: 'ios' } }));
mock.module('../../modules/beebeeb-crypto', () => ({
  mirrorBackupClientSession: async () => true,
  mirrorSessionToAppGroup: async () => true,
  isNativeUploadAvailable: () => false,
  planUploadChunksNative: () => ({ chunkSizeBytes: 0, chunkCount: 0 }),
  uploadChunksNative: async () => { throw new Error('native upload not mocked'); },
  isNativeAvailable: true,
}));
mock.module('./file-index-cache', () => ({ clearCachedFileIndex: async () => {} }));
mock.module('./sync-client', () => ({ getDeviceId: async () => 'device-1' }));
mock.module('./announcement-context', () => ({ setAnnouncement: () => {}, clearAnnouncement: () => {} }));
mock.module('./rate-limited-fetch', () => ({
  rateLimitedFetch: async (url: string) => {
    const next = fetchQueue.shift();
    if (!next) throw new Error(`unexpected fetch: ${url}`);
    return next();
  },
}));

const NATIVE_TEXT = 'The network connection was lost.';
const OWN_COPY = 'Could not reach the server. Check your connection and try again.';

/** 200 with headers, then a body whose stream fails part-way. */
function droppedBody(error: Error): Response {
  const body = new ReadableStream({
    start(controller) {
      controller.enqueue(new TextEncoder().encode('{"hash":"h1","changed":true,"count":2,"files":[{"id":"a"},'));
      controller.error(error);
    },
  });
  return new Response(body, { status: 200, headers: { 'content-type': 'application/json' } });
}

async function loadFreshApi() {
  return import(`./api?bodyTransportErrorTest=${Math.random()}`);
}

beforeEach(() => {
  store.clear();
  fetchQueue = [];
  store.set('beebeeb_session_token', 'session-token');
});

describe('a connection dropped while the body is read (fixall M2)', () => {
  test('GET /files/index rejects with ApiError(0); the screen shows the app\'s own copy, not the native text', async () => {
    fetchQueue.push(async () => droppedBody(new Error(NATIVE_TEXT)));
    const { ApiError, friendlyError, getFileIndex } = await loadFreshApi();
    const err = await getFileIndex().catch((caught) => caught);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(0);
    expect(friendlyError(err)).toBe(OWN_COPY);
    expect(friendlyError(err)).not.toContain(NATIVE_TEXT);
  });

  test('a body that is not JSON is not reported as a connection problem', async () => {
    fetchQueue.push(async () => new Response('<html>bad gateway</html>', { status: 200 }));
    const { ApiError, getFileIndex } = await loadFreshApi();
    const err = await getFileIndex().catch((caught) => caught);
    expect(err).not.toBeInstanceOf(ApiError);
  });

  test('an abort stays an abort', async () => {
    const abort = new Error('Aborted');
    abort.name = 'AbortError';
    fetchQueue.push(async () => droppedBody(abort));
    const { getFileIndex } = await loadFreshApi();
    const err = await getFileIndex().catch((caught) => caught);
    expect(err).toBe(abort);
  });
});
