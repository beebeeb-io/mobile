// @ts-nocheck
/**
 * Task ir-17 proof (b) and (c): no response body reaches JS as one unbounded
 * string. Expo 57's native fetch resolves text()/json() as ONE native string
 * and Hermes traps (uncatchable) above 268,435,456 characters, so request()
 * streams every body with a byte count, and the two unbounded listings are
 * parsed row by row. text() and json() are never called.
 */
import { beforeEach, describe, expect, mock, test } from 'bun:test';

let fetchQueue: Array<() => Response> = [];
const fetchedUrls: string[] = [];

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
  getItemAsync: async () => 'token-1',
  setItemAsync: async () => {},
  deleteItemAsync: async () => {},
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
    fetchedUrls.push(url);
    const next = fetchQueue.shift();
    if (!next) throw new Error(`unexpected fetch: ${url}`);
    return next();
  },
}));

const api = await import('./api');
const { getFileIndex, getAllImages, getMe, ApiError, MAX_RESPONSE_BODY_BYTES, RESPONSE_TOO_LARGE } = api;

const encoder = new TextEncoder();
const MB32 = 32 * 1024 * 1024;

/** Counts of the forbidden whole-body readers on every response handed out. */
const forbidden = { text: 0, json: 0 };

function spied(res: Response): Response {
  res.text = async () => { forbidden.text += 1; throw new Error('text() must not be called'); };
  res.json = async () => { forbidden.json += 1; throw new Error('json() must not be called'); };
  return res;
}

/** A streamed response that hands `bytes` out in `chunk`-byte pieces. */
function streamed(bytes: Uint8Array, init: ResponseInit = {}, chunk = 64 * 1024): Response {
  let offset = 0;
  const stream = new ReadableStream<Uint8Array>({
    pull(controller) {
      if (offset >= bytes.length) {
        controller.close();
        return;
      }
      controller.enqueue(bytes.slice(offset, offset + chunk));
      offset += chunk;
    },
  });
  return spied(new Response(stream, { status: 200, headers: { 'content-type': 'application/json' }, ...init }));
}

/** No readable stream (an RN-fetch build): only arrayBuffer() works. */
function bufferOnly(bytes: Uint8Array): Response {
  return {
    ok: true,
    status: 200,
    statusText: 'OK',
    headers: new Headers({ 'content-type': 'application/json' }),
    body: null,
    arrayBuffer: async () => bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength),
    text: async () => { forbidden.text += 1; throw new Error('text() must not be called'); },
    json: async () => { forbidden.json += 1; throw new Error('json() must not be called'); },
  } as unknown as Response;
}

function fileRow(i: number) {
  return {
    id: `f-${i}`,
    name_encrypted: `enc-é-"${i}"`,
    size_bytes: i,
    is_folder: false,
    chunk_count: 1,
    created_at: '2026-12-01T00:00:00Z',
    updated_at: '2026-12-01T00:00:00Z',
    is_media: true,
  };
}

/** A JSON object of exactly `size` bytes: {"pad":"xxx…"}. */
function objectOfSize(size: number): Uint8Array {
  const overhead = '{"pad":""}'.length;
  const bytes = new Uint8Array(size);
  bytes.set(encoder.encode('{"pad":"'), 0);
  bytes.fill(0x78, 8, 8 + size - overhead);
  bytes.set(encoder.encode('"}'), size - 2);
  return bytes;
}

beforeEach(() => {
  fetchQueue = [];
  fetchedUrls.length = 0;
  forbidden.text = 0;
  forbidden.json = 0;
});

describe('getFileIndex / getAllImages parse the listing row by row (ir-17 b)', () => {
  test('getFileIndex from a streamed body: same response, text()/json() never called', async () => {
    const files = Array.from({ length: 3_000 }, (_, i) => fileRow(i));
    const body = { hash: 'h1', changed: true, count: files.length, files };
    fetchQueue.push(() => streamed(encoder.encode(JSON.stringify(body)), {}, 4_099));
    const index = await getFileIndex();
    expect(index).toEqual(body);
    expect(forbidden).toEqual({ text: 0, json: 0 });
  });

  test('getFileIndex with an unchanged hash (no files member)', async () => {
    fetchQueue.push(() => streamed(encoder.encode('{"hash":"h1","changed":false,"count":3000}')));
    expect(await getFileIndex('h1')).toEqual({ hash: 'h1', changed: false, count: 3000 });
    expect(fetchedUrls[0]).toContain('/api/v1/files/index?hash=h1');
    expect(forbidden).toEqual({ text: 0, json: 0 });
  });

  test('getFileIndex without a readable stream reads arrayBuffer() in slices', async () => {
    const files = Array.from({ length: 500 }, (_, i) => fileRow(i));
    fetchQueue.push(() => bufferOnly(encoder.encode(JSON.stringify({ hash: 'h2', changed: true, count: 500, files }))));
    expect((await getFileIndex()).files).toEqual(files);
    expect(forbidden).toEqual({ text: 0, json: 0 });
  });

  test('getAllImages from /files/media, and from the legacy fallback', async () => {
    const files = Array.from({ length: 1_000 }, (_, i) => fileRow(i));
    fetchQueue.push(() => streamed(encoder.encode(JSON.stringify({ files })), {}, 1_000));
    expect(await getAllImages()).toEqual(files);

    fetchQueue.push(() => new Response('{"error":"not found"}', { status: 404 }));
    fetchQueue.push(() => streamed(encoder.encode(JSON.stringify({ files: files.slice(0, 10) }))));
    expect(await getAllImages()).toEqual(files.slice(0, 10));
    expect(fetchedUrls.slice(1)).toEqual(['https://api.test/api/v1/files/media', 'https://api.test/api/v1/files/all-images']);
    expect(forbidden).toEqual({ text: 0, json: 0 });
  });

  test('a listing row above 1 MB ends in response_too_large', async () => {
    const huge = `{"files":[{"id":"${'y'.repeat(1024 * 1024 + 10)}"}]}`;
    fetchQueue.push(() => streamed(encoder.encode(huge)));
    const err = await getFileIndex().catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.code).toBe(RESPONSE_TOO_LARGE);
    expect(err.status).toBe(0);
  });
});

describe('request() bounds every body at 32 MB (ir-17 c)', () => {
  test('the cap is 32 MB', () => {
    expect(MAX_RESPONSE_BODY_BYTES).toBe(MB32);
  });

  test('a body of exactly 32 MB parses', async () => {
    fetchQueue.push(() => streamed(objectOfSize(MB32)));
    const me = await getMe();
    expect(me.pad.length).toBe(MB32 - 10);
    expect(forbidden).toEqual({ text: 0, json: 0 });
  }, 60_000);

  test('a body of 32 MB + 1 byte ends in ApiError response_too_large', async () => {
    fetchQueue.push(() => streamed(objectOfSize(MB32 + 1)));
    const err = await getMe().catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.code).toBe(RESPONSE_TOO_LARGE);
    expect(err.status).toBe(0);
    expect(forbidden).toEqual({ text: 0, json: 0 });
  }, 60_000);

  test('a Content-Length above 32 MB is refused before reading', async () => {
    let pulled = 0;
    const stream = new ReadableStream<Uint8Array>({
      pull(controller) {
        pulled += 1;
        controller.enqueue(new Uint8Array(16));
      },
    });
    fetchQueue.push(() => spied(new Response(stream, { status: 200, headers: { 'content-length': String(MB32 + 1) } })));
    const err = await getMe().catch((e) => e);
    expect(err.code).toBe(RESPONSE_TOO_LARGE);
    expect(pulled).toBeLessThanOrEqual(1);
    expect(forbidden).toEqual({ text: 0, json: 0 });
  });

  test('32 MB + 1 without a stream (arrayBuffer fallback) is refused too', async () => {
    fetchQueue.push(() => bufferOnly(objectOfSize(MB32 + 1)));
    const err = await getMe().catch((e) => e);
    expect(err.code).toBe(RESPONSE_TOO_LARGE);
    expect(forbidden).toEqual({ text: 0, json: 0 });
  }, 60_000);

  test('an error body is read the same bounded way', async () => {
    fetchQueue.push(() => spied(new Response('{"error":"nope","message":"No."}', { status: 400 })));
    const err = await getMe().catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(400);
    expect(err.message).toBe('No.');
    expect(forbidden).toEqual({ text: 0, json: 0 });
  });
});
