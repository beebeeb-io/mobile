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
  getInfoAsync: async () => ({ exists: disk !== null }),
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
mock.module('./thumbnail-cache', () => ({ invalidateCachedThumbnail: async () => undefined }));
mock.module('./thumbnail', () => ({ invalidateInMemoryThumbCache: () => {} }));
mock.module('./thumbnail-events', () => ({ onAssociationCleared: () => () => {} }));

const { advanceAccountEpoch } = await import('./account-epoch');
const {
  clearLocalIdentifierMap,
  getLocalIdentifier,
  getLocalIdentifierMapSize,
  initLocalIdentifierMap,
  isLocalIdentifierMapReady,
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

  test('a cut GET with an unreadable local database leaves the map as it was', async () => {
    fetchImpl = cutResponse;
    localMapImpl = async () => {
      throw new Error('database is locked');
    };

    await refreshLocalIdentifierMap();

    expect(isLocalIdentifierMapReady()).toBe(false);
    expect(getLocalIdentifierMapSize()).toBe(0);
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
