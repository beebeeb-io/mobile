// @ts-nocheck
/**
 * Task ir-19 proof: the readers in api.ts that read a response body outside
 * request() (confirm-opaque start/finish, the plaintext confirm fallback, the
 * chunked upload init/chunk/complete, the thumbnail PUT error body, the share
 * passphrase verify, the share download error body, the breach range) go
 * through the same bounded body read as request(). A 32 MB + 1 byte body never
 * reaches text()/json(): a success body ends in ApiError response_too_large, an
 * error body falls back to the status line as before.
 */
import { afterEach, beforeEach, describe, expect, mock, test } from 'bun:test';

const store = new Map<string, string>();
const fetchedUrls: string[] = [];
let fetchQueue: Array<() => Response> = [];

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
  opaqueLoginStart: async () => ({ state: new Uint8Array([1]), message: new Uint8Array([2]) }),
  opaqueLoginFinish: async () => ({ message: new Uint8Array([3]) }),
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
const {
  ApiError,
  IncorrectPasswordError,
  MAX_RESPONSE_BODY_BYTES,
  RESPONSE_TOO_LARGE,
  confirmAction,
  downloadSharedFileBlob,
  fetchBreachRange,
  uploadFile,
  uploadThumbnail,
  verifySharePassphrase,
} = api;

const TOKEN_KEY = 'beebeeb_session_token';
const MB32 = 32 * 1024 * 1024;
const OVER = MB32 + 1;

/** Counts of the forbidden whole-body readers on every response handed out. */
const forbidden = { text: 0, json: 0 };
/** Bytes pulled from oversized streams (the read stops just past the cap). */
let pulledBytes = 0;

function spied(res: Response): Response {
  res.text = async () => { forbidden.text += 1; throw new Error('text() must not be called'); };
  res.json = async () => { forbidden.json += 1; throw new Error('json() must not be called'); };
  return res;
}

const MB1 = new Uint8Array(1024 * 1024).fill(0x78);

/** A 32 MB + 1 byte body, streamed 1 MB at a time, no Content-Length. */
function oversized(status = 200): Response {
  let sent = 0;
  const stream = new ReadableStream<Uint8Array>({
    pull(controller) {
      if (sent >= OVER) {
        controller.close();
        return;
      }
      const piece = OVER - sent >= MB1.length ? MB1 : MB1.subarray(0, OVER - sent);
      sent += piece.length;
      pulledBytes += piece.length;
      controller.enqueue(piece);
    },
  });
  return spied(new Response(stream, { status, headers: { 'content-type': 'application/json' } }));
}

function json(body: unknown, status = 200): Response {
  return spied(new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } }));
}

function expectTooLarge(err: unknown) {
  expect(err).toBeInstanceOf(ApiError);
  expect(err.code).toBe(RESPONSE_TOO_LARGE);
  expect(err.status).toBe(0);
}

function expectBounded() {
  expect(forbidden).toEqual({ text: 0, json: 0 });
  expect(pulledBytes).toBe(OVER);
  expect(fetchQueue).toHaveLength(0);
}

const START_OK = { server_message: 'AQ==', server_state: 'state', ksf_version: 1 };
/** 5 MB + 1: above the simple-upload threshold, so two 4 MB chunks. */
const bigBlob = () => new Blob([new Uint8Array(5 * 1024 * 1024 + 1)]);
const META = { name_encrypted: 'enc', size_bytes: 5 * 1024 * 1024 + 1 };

const realFetch = globalThis.fetch;

beforeEach(() => {
  store.clear();
  store.set(TOKEN_KEY, 'session-token');
  fetchQueue = [];
  fetchedUrls.length = 0;
  forbidden.text = 0;
  forbidden.json = 0;
  pulledBytes = 0;
});

afterEach(() => {
  globalThis.fetch = realFetch;
});

describe('success bodies above 32 MB end in response_too_large (ir-19)', () => {
  test('the cap is the request() cap', () => {
    expect(MAX_RESPONSE_BODY_BYTES).toBe(MB32);
  });

  test('confirmAction: confirm-opaque-start body', async () => {
    fetchQueue.push(() => oversized());
    expectTooLarge(await confirmAction('pw').catch((e) => e));
    expectBounded();
  });

  test('confirmAction: confirm-opaque-finish body', async () => {
    fetchQueue.push(() => json(START_OK), () => oversized());
    expectTooLarge(await confirmAction('pw').catch((e) => e));
    expectBounded();
  });

  test('confirmAction plaintext fallback: /auth/confirm body', async () => {
    fetchQueue.push(() => json({ opaque_unavailable: true }, 409), () => oversized());
    expectTooLarge(await confirmAction('pw').catch((e) => e));
    expectBounded();
  });

  test('uploadFile (chunked): init body', async () => {
    fetchQueue.push(() => oversized());
    expectTooLarge(await uploadFile(META, bigBlob()).catch((e) => e));
    expectBounded();
  });

  test('uploadFile (chunked): complete body', async () => {
    fetchQueue.push(
      () => json({ file_id: 'f1', chunk_count: 2 }),
      () => json({}),
      () => json({}),
      () => oversized(),
    );
    expectTooLarge(await uploadFile(META, bigBlob()).catch((e) => e));
    expectBounded();
  });

  test('verifySharePassphrase: share metadata body', async () => {
    fetchQueue.push(() => oversized());
    expectTooLarge(await verifySharePassphrase('tok', 'pass').catch((e) => e));
    expectBounded();
  });
});

describe('error bodies above 32 MB fall back to the status, unread (ir-19)', () => {
  test('confirmAction: confirm-opaque-start 409', async () => {
    fetchQueue.push(() => oversized(409));
    const err = await confirmAction('pw').catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(409);
    expectBounded();
  });

  test('confirmAction: confirm-opaque-start 500', async () => {
    fetchQueue.push(() => oversized(500));
    const err = await confirmAction('pw').catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(500);
    expectBounded();
  });

  test('confirmAction: confirm-opaque-finish 500', async () => {
    fetchQueue.push(() => json(START_OK), () => oversized(500));
    const err = await confirmAction('pw').catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(500);
    expectBounded();
  });

  test('confirmAction plaintext fallback: 401 is a wrong password', async () => {
    fetchQueue.push(() => json({ opaque_unavailable: true }, 409), () => oversized(401));
    const err = await confirmAction('pw').catch((e) => e);
    expect(err).toBeInstanceOf(IncorrectPasswordError);
    expectBounded();
  });

  test('uploadThumbnail: PUT error body', async () => {
    fetchQueue.push(() => oversized(500));
    const err = await uploadThumbnail('f1', new Uint8Array([1, 2, 3])).catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(500);
    expectBounded();
  });

  test('uploadFile (chunked): init error body', async () => {
    fetchQueue.push(() => oversized(500));
    const err = await uploadFile(META, bigBlob()).catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(500);
    expectBounded();
  });

  test('uploadFile (chunked): chunk error body', async () => {
    fetchQueue.push(() => json({ file_id: 'f1', chunk_count: 2 }), () => oversized(500));
    const err = await uploadFile(META, bigBlob()).catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(500);
    expectBounded();
  });

  test('uploadFile (chunked): complete error body', async () => {
    fetchQueue.push(
      () => json({ file_id: 'f1', chunk_count: 2 }),
      () => json({}),
      () => json({}),
      () => oversized(500),
    );
    const err = await uploadFile(META, bigBlob()).catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(500);
    expectBounded();
  });

  test('verifySharePassphrase: error body', async () => {
    fetchQueue.push(() => oversized(404));
    const err = await verifySharePassphrase('tok', 'pass').catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(404);
    expectBounded();
  });

  test('downloadSharedFileBlob: error body', async () => {
    fetchQueue.push(() => oversized(404));
    const err = await downloadSharedFileBlob('tok').catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(404);
    expectBounded();
  });
});

describe('fetchBreachRange reads at most 256 KiB, never text() (ir-19)', () => {
  test('a 32 MB + 1 body without Content-Length is an outage (null)', async () => {
    globalThis.fetch = async () => oversized();
    expect(await fetchBreachRange('/api/v1/breach/range/{prefix}', 'ABCDE')).toBeNull();
    expect(forbidden).toEqual({ text: 0, json: 0 });
    expect(pulledBytes).toBeLessThanOrEqual(2 * 1024 * 1024);
  });

  test('a normal range body is returned unchanged', async () => {
    const body = '0018A45C4D1DEF81644B54AB7F969B88D65:1\r\n00D4F6E8FA6EECAD2A3AA415EEC418D38EC:2';
    globalThis.fetch = async () => spied(new Response(body, { status: 200 }));
    expect(await fetchBreachRange('/api/v1/breach/range/{prefix}', 'ABCDE')).toBe(body);
    expect(forbidden).toEqual({ text: 0, json: 0 });
  });
});
