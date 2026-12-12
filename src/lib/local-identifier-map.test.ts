// @ts-nocheck
/**
 * ir-13 — the first refresh after sign-in sees every server id as new. Only
 * ids the thumbnail index holds a variant for may be invalidated; with an
 * empty index that is 0 `deleteAsync` calls.
 */
import { beforeEach, describe, expect, mock, test } from 'bun:test';

const fs = { names: [] as string[], deleted: [] as string[], readDirectoryCalls: 0 };
let serverMap: Record<string, string> = {};

mock.module('@react-native-async-storage/async-storage', () => ({
  default: {
    getItem: async () => null,
    setItem: async () => {},
    removeItem: async () => {},
    multiRemove: async () => {},
    getAllKeys: async () => [],
  },
}));
mock.module('react-native', () => ({ NativeModules: {}, Platform: { OS: 'android' } }));
mock.module('../../modules/beebeeb-crypto', () => ({
  hardenPlaintextStorage: async () => ({}),
  auditPlaintextStorage: async () => [],
}));
mock.module('expo-modules-core', () => ({ requireOptionalNativeModule: () => null }));
mock.module('./api', () => ({
  fetchPhotoBackupIdentifierMap: async () => serverMap,
  photoBackupClearAssociation: async () => {},
}));
mock.module('./plaintext-storage', () => ({ notePlaintextPathCreated: () => {} }));
mock.module('./thumbnail', () => ({ invalidateInMemoryThumbCache: () => {} }));
mock.module('./thumbnail-events', () => ({ onAssociationCleared: () => () => {} }));
mock.module('expo-file-system/legacy', () => ({
  documentDirectory: 'file:///doc/',
  cacheDirectory: 'file:///cache/',
  EncodingType: { Base64: 'base64' },
  readDirectoryAsync: async () => {
    fs.readDirectoryCalls += 1;
    return fs.names;
  },
  getInfoAsync: async () => ({ exists: false }),
  readAsStringAsync: async () => '{}',
  deleteAsync: async (uri: string) => { fs.deleted.push(uri); },
  makeDirectoryAsync: async () => undefined,
  writeAsStringAsync: async () => undefined,
  moveAsync: async () => undefined,
  copyAsync: async () => undefined,
}));

const { clearLocalIdentifierMap, refreshLocalIdentifierMap } = await import('./local-identifier-map');
const { clearThumbnailCache } = await import('./thumbnail-cache');

async function settle(): Promise<void> {
  // The invalidation is fire-and-forget; give it time to run to the end.
  for (let i = 0; i < 20; i++) await new Promise((resolve) => setTimeout(resolve, 0));
}

function bigMap(n: number): Record<string, string> {
  const map: Record<string, string> = {};
  for (let i = 0; i < n; i++) map[`file-${i}`] = `asset-${i}/L0/001`;
  return map;
}

describe('ir-13 — refreshLocalIdentifierMap invalidation is scoped to cached ids', () => {
  beforeEach(async () => {
    await clearLocalIdentifierMap();
    await clearThumbnailCache();
    fs.names = [];
    fs.deleted = [];
    fs.readDirectoryCalls = 0;
  });

  test('empty disk-name index + 10,000-id server map issues 0 deleteAsync', async () => {
    serverMap = bigMap(10_000);
    await refreshLocalIdentifierMap();
    await settle();
    expect(fs.readDirectoryCalls).toBe(1);
    expect(fs.deleted).toEqual([]);
  });

  test('only ids with a cached variant are invalidated', async () => {
    fs.names = ['file-7.medium.webp', 'file-9.jpg', 'unrelated.small.webp'];
    serverMap = bigMap(10_000);
    await refreshLocalIdentifierMap();
    await settle();
    const touched = new Set(fs.deleted.map((u) => u.slice(u.lastIndexOf('/') + 1).split('.')[0]));
    expect([...touched].sort()).toEqual(['file-7', 'file-9']);
    expect(fs.deleted.length).toBe(10);
  });
});
