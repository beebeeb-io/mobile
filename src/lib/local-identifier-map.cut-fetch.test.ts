// @ts-nocheck — bun runs this; `bun:test` types aren't in the Expo tsconfig
/**
 * Fixall M4: `GET /api/v1/files/photo-backup/identifiers` can be cut mid-body
 * (seen on production: 2 of 2 calls). The refresh then had nothing, so
 * `getLocalIdentifier()` answered null for every file and the PhotoKit
 * thumbnail shortcut was off, although this device's own backup database
 * (`backup_assets`) already knows file id -> PHAsset identifier.
 *
 * Contract: a failed fetch falls back to the local backup database.
 */
import { beforeEach, describe, expect, mock, test } from 'bun:test';

let fetchImpl: () => Promise<Record<string, string>>;
let localMapImpl: () => Promise<Map<string, string>>;
let localMapReads = 0;
let disk: string | null = null;
const nativeMaps: Array<Record<string, string>> = [];

mock.module('./api', () => ({
  fetchPhotoBackupIdentifierMap: () => fetchImpl(),
  photoBackupClearAssociation: async () => undefined,
}));

mock.module('../services/BackupDatabase', () => ({
  getRemoteToLocalMap: () => {
    localMapReads += 1;
    return localMapImpl();
  },
}));

mock.module('expo-file-system/legacy', () => ({
  documentDirectory: '/doc/',
  getInfoAsync: async () => ({ exists: disk !== null, size: disk === null ? 0 : disk.length }),
  readAsStringAsync: async () => disk,
  writeAsStringAsync: async (_uri: string, value: string) => {
    disk = value;
  },
  deleteAsync: async () => {
    disk = null;
  },
}));

mock.module('expo-modules-core', () => ({
  requireOptionalNativeModule: () => ({
    setLocalIdentifierMap: async (map: Record<string, string>) => {
      nativeMaps.push({ ...map });
    },
    removeLocalIdentifier: async () => undefined,
  }),
}));

mock.module('./plaintext-storage', () => ({ notePlaintextPathCreated: () => {} }));
mock.module('./thumbnail-cache', () => ({
  invalidateCachedThumbnail: async () => undefined,
  invalidateCachedThumbnails: async () => undefined,
  filterIdsWithCachedThumbnails: async () => [],
}));
mock.module('./thumbnail', () => ({ invalidateInMemoryThumbCache: () => {} }));
mock.module('./thumbnail-events', () => ({ onAssociationCleared: () => () => {} }));

const { advanceAccountEpoch } = await import('./account-epoch');
const {
  clearLocalIdentifierMap,
  getLocalIdentifier,
  getLocalIdentifierMapSize,
  initLocalIdentifierMap,
  isLocalIdentifierMapReady,
  LOCAL_FALLBACK_RETRY_MS,
  refreshLocalIdentifierMap,
} = await import('./local-identifier-map');

const cutResponse = async () => {
  throw new Error('JSON Parse error: Unexpected end of input');
};

describe('local identifier map when the identifiers GET is cut (fixall M4)', () => {
  beforeEach(async () => {
    await clearLocalIdentifierMap();
    disk = null;
    nativeMaps.length = 0;
    localMapReads = 0;
    fetchImpl = async () => ({});
    localMapImpl = async () => new Map();
    console.warn = () => {};
  });

  test('a cut GET falls back to the local backup database', async () => {
    fetchImpl = cutResponse;
    localMapImpl = async () => new Map([['file-a', 'asset-a'], ['file-b', 'asset-b']]);

    await refreshLocalIdentifierMap();

    expect(isLocalIdentifierMapReady()).toBe(true);
    expect(getLocalIdentifier('file-a')).toBe('asset-a');
    expect(getLocalIdentifier('file-b')).toBe('asset-b');
    expect(nativeMaps.at(-1)).toEqual({ 'file-a': 'asset-a', 'file-b': 'asset-b' });
    expect(JSON.parse(disk).identifiers).toEqual({ 'file-a': 'asset-a', 'file-b': 'asset-b' });
  });

  test('a cut GET keeps the map from disk and adds what the device knows', async () => {
    disk = JSON.stringify({ fetched_at: '2026-12-01T00:00:00.000Z', identifiers: { 'file-old': 'asset-old' } });
    fetchImpl = cutResponse;
    localMapImpl = async () => new Map([['file-a', 'asset-a']]);

    await initLocalIdentifierMap();
    await refreshLocalIdentifierMap();

    expect(getLocalIdentifier('file-old')).toBe('asset-old');
    expect(getLocalIdentifier('file-a')).toBe('asset-a');
  });

  test('an account change during the fallback writes nothing', async () => {
    fetchImpl = cutResponse;
    localMapImpl = async () => {
      advanceAccountEpoch();
      return new Map([['file-a', 'asset-a']]);
    };

    await refreshLocalIdentifierMap();

    expect(getLocalIdentifier('file-a')).toBeNull();
    expect(getLocalIdentifierMapSize()).toBe(0);
    expect(disk).toBeNull();
    expect(nativeMaps).toEqual([]);
  });

  test('a cut GET with an unreadable local database leaves the map as it was, then retries once', async () => {
    fetchImpl = cutResponse;
    let attempts = 0;
    localMapImpl = async () => {
      attempts += 1;
      // Cold launch: the manifest open gate is not registered yet.
      if (attempts === 1) throw new Error('database is locked');
      return new Map([['file-a', 'asset-a']]);
    };
    const timers: Array<{ fn: () => void; ms: number }> = [];
    const realSetTimeout = globalThis.setTimeout;
    globalThis.setTimeout = ((fn: () => void, ms: number) => {
      timers.push({ fn, ms });
      return timers.length as unknown as ReturnType<typeof setTimeout>;
    }) as typeof setTimeout;
    try {
      await refreshLocalIdentifierMap();
      expect(isLocalIdentifierMapReady()).toBe(false);
      expect(getLocalIdentifierMapSize()).toBe(0);
      // Exactly one delayed retry is armed.
      expect(timers.map((t) => t.ms)).toEqual([LOCAL_FALLBACK_RETRY_MS]);

      timers[0].fn();
      await new Promise((resolve) => realSetTimeout(resolve, 0));
      expect(attempts).toBe(2);
      expect(getLocalIdentifier('file-a')).toBe('asset-a');
      expect(nativeMaps.at(-1)).toEqual({ 'file-a': 'asset-a' });
    } finally {
      globalThis.setTimeout = realSetTimeout;
    }
  });

  test('the retry never arms another one, and a sign-out or account change cancels it', async () => {
    fetchImpl = cutResponse;
    localMapImpl = async () => {
      throw new Error('database is locked');
    };
    const timers: Array<{ fn: () => void; ms: number }> = [];
    const cleared: unknown[] = [];
    const realSetTimeout = globalThis.setTimeout;
    const realClearTimeout = globalThis.clearTimeout;
    globalThis.setTimeout = ((fn: () => void, ms: number) => {
      timers.push({ fn, ms });
      return timers.length as unknown as ReturnType<typeof setTimeout>;
    }) as typeof setTimeout;
    globalThis.clearTimeout = ((id: unknown) => {
      cleared.push(id);
    }) as typeof clearTimeout;
    try {
      await refreshLocalIdentifierMap();
      expect(timers.length).toBe(1);
      // The retry fails too: still one timer in total.
      timers[0].fn();
      await new Promise((resolve) => realSetTimeout(resolve, 0));
      expect(timers.length).toBe(1);

      // Armed again by a later failed refresh (after the C2 refresh backoff
      // has run out), then sign-out cancels it.
      const realNow = Date.now;
      Date.now = () => realNow() + 10 * 60_000;
      await refreshLocalIdentifierMap();
      expect(timers.length).toBe(2);
      await clearLocalIdentifierMap();
      expect(cleared).toEqual([2]);

      // An account change before the timer fires: it writes nothing.
      localMapImpl = async () => {
        throw new Error('database is locked');
      };
      await refreshLocalIdentifierMap();
      expect(timers.length).toBe(3);
      advanceAccountEpoch();
      localMapImpl = async () => new Map([['file-z', 'asset-z']]);
      timers[2].fn();
      await new Promise((resolve) => realSetTimeout(resolve, 0));
      expect(getLocalIdentifier('file-z')).toBeNull();
      Date.now = realNow;
    } finally {
      globalThis.setTimeout = realSetTimeout;
      globalThis.clearTimeout = realClearTimeout;
    }
  });

  test('a complete GET is used as is and the local database is not read', async () => {
    fetchImpl = async () => ({ 'file-s': 'asset-s' });
    localMapImpl = async () => new Map([['file-a', 'asset-a']]);

    await refreshLocalIdentifierMap();

    expect(getLocalIdentifier('file-s')).toBe('asset-s');
    expect(getLocalIdentifier('file-a')).toBeNull();
    expect(localMapReads).toBe(0);
  });
});
