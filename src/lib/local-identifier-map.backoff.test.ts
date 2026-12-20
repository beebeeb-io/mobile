// @ts-nocheck
// fixall C2 (2026-12-14): iOS 262 asked GET /files/photo-backup/identifiers
// three times in five seconds (app start, the Photos tab, a second mount)
// while every answer was cut off. A failed refresh now opens a backoff window;
// the map already on disk keeps serving the grid.
import { beforeEach, describe, expect, mock, test } from 'bun:test';

let fetchCalls = 0;
let fetchImpl = async () => ({});
const disk = new Map();

mock.module('expo-file-system/legacy', () => ({
  documentDirectory: 'file:///docs/',
  getInfoAsync: async (path) => ({ exists: disk.has(path) }),
  readAsStringAsync: async (path) => disk.get(path),
  writeAsStringAsync: async (path, value) => { disk.set(path, value); },
  deleteAsync: async (path) => { disk.delete(path); },
}));
mock.module('./api', () => ({
  fetchPhotoBackupIdentifierMap: async () => { fetchCalls += 1; return fetchImpl(); },
  photoBackupClearAssociation: async () => {},
}));
mock.module('./plaintext-storage', () => ({ notePlaintextPathCreated: () => {} }));
mock.module('./thumbnail-cache', () => ({
  invalidateCachedThumbnail: async () => {},
  invalidateCachedThumbnails: async () => {},
  filterIdsWithCachedThumbnails: async () => [],
}));
mock.module('./thumbnail', () => ({ invalidateInMemoryThumbCache: () => {} }));
mock.module('./thumbnail-events', () => ({ onAssociationCleared: () => () => {} }));
mock.module('expo-modules-core', () => ({ requireOptionalNativeModule: () => null }));
mock.module('../services/BackupDatabase', () => ({ getRemoteToLocalMap: async () => new Map() }));

const {
  clearLocalIdentifierMap,
  getLocalIdentifier,
  initLocalIdentifierMap,
  refreshLocalIdentifierMap,
} = await import('./local-identifier-map');

const realNow = Date.now;
let clock = 1_000_000;
const realWarn = console.warn;

beforeEach(async () => {
  Date.now = () => clock;
  console.warn = () => {};
  await clearLocalIdentifierMap();
  disk.clear();
  fetchCalls = 0;
  fetchImpl = async () => ({});
  clock += 10_000_000;
});

describe('local identifier map refresh backoff (fixall C2)', () => {
  test('a failed refresh is not repeated by the next caller inside the backoff', async () => {
    fetchImpl = async () => { throw new Error('Could not reach the server.'); };
    await refreshLocalIdentifierMap();
    expect(fetchCalls).toBe(1);
    await refreshLocalIdentifierMap();
    await initLocalIdentifierMap();
    await refreshLocalIdentifierMap();
    expect(fetchCalls).toBe(1);
    clock += 29_999;
    await refreshLocalIdentifierMap();
    expect(fetchCalls).toBe(1);
    clock += 1;
    await refreshLocalIdentifierMap();
    expect(fetchCalls).toBe(2);
  });

  test('the wait doubles per consecutive failure, capped at 5 minutes; a success ends it', async () => {
    fetchImpl = async () => { throw new Error('cut off'); };
    let expected = 0;
    for (const wait of [30_000, 60_000, 120_000, 240_000, 300_000, 300_000]) {
      await refreshLocalIdentifierMap();
      expected += 1;
      expect(fetchCalls).toBe(expected);
      clock += wait - 1;
      await refreshLocalIdentifierMap();
      expect(fetchCalls).toBe(expected);
      clock += 1;
    }
    fetchImpl = async () => ({ f1: 'asset-1' });
    await refreshLocalIdentifierMap();
    expect(getLocalIdentifier('f1')).toBe('asset-1');
    // After a success a refresh asks again at once (event-boundary refresh).
    const before = fetchCalls;
    await refreshLocalIdentifierMap();
    expect(fetchCalls).toBe(before + 1);
    // ...and the next failure starts at 30 s again.
    fetchImpl = async () => { throw new Error('cut off'); };
    await refreshLocalIdentifierMap();
    clock += 30_000;
    await refreshLocalIdentifierMap();
    expect(fetchCalls).toBe(before + 3);
  });

  test("a 429's Retry-After longer than the backoff is waited out", async () => {
    fetchImpl = async () => { throw Object.assign(new Error('busy'), { status: 429, retryAfterSeconds: 120 }); };
    await refreshLocalIdentifierMap();
    clock += 119_999;
    await refreshLocalIdentifierMap();
    expect(fetchCalls).toBe(1);
    clock += 1;
    await refreshLocalIdentifierMap();
    expect(fetchCalls).toBe(2);
  });

  test('the map already on disk keeps answering while the refresh fails', async () => {
    fetchImpl = async () => ({ f1: 'asset-1' });
    await refreshLocalIdentifierMap();
    fetchImpl = async () => { throw new Error('cut off'); };
    await refreshLocalIdentifierMap();
    await refreshLocalIdentifierMap();
    expect(getLocalIdentifier('f1')).toBe('asset-1');
  });

  test('sign-out clears the backoff: the next account asks at once', async () => {
    fetchImpl = async () => { throw new Error('cut off'); };
    await refreshLocalIdentifierMap();
    expect(fetchCalls).toBe(1);
    await clearLocalIdentifierMap();
    await refreshLocalIdentifierMap();
    expect(fetchCalls).toBe(2);
  });
});
