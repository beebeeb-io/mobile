// @ts-nocheck
/**
 * ir-16 — the cache readers: an over-limit cache file is deleted and read as
 * empty, and never reaches readAsStringAsync.
 */
import { beforeEach, describe, expect, mock, test } from 'bun:test';

const DOC = 'file:///doc/';
const CACHE = 'file:///caches/';
const files = new Map<string, { size: number; text: string }>();
const calls = { read: [] as string[], deleted: [] as string[] };

mock.module('expo-file-system/legacy', () => ({
  documentDirectory: DOC,
  cacheDirectory: CACHE,
  EncodingType: { Base64: 'base64', UTF8: 'utf8' },
  getInfoAsync: async (uri: string) => {
    const f = files.get(uri);
    return f ? { exists: true, isDirectory: false, size: f.size, uri } : { exists: false, uri };
  },
  readAsStringAsync: async (uri: string) => {
    calls.read.push(uri);
    const f = files.get(uri);
    if (!f) throw new Error('ENOENT');
    return f.text;
  },
  deleteAsync: async (uri: string) => {
    calls.deleted.push(uri);
    files.delete(uri);
  },
  readDirectoryAsync: async () => [],
  makeDirectoryAsync: async () => undefined,
  writeAsStringAsync: async () => undefined,
  moveAsync: async () => undefined,
  copyAsync: async () => undefined,
}));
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
mock.module('expo-modules-core', () => ({ requireOptionalNativeModule: () => null }));
mock.module('expo-secure-store', () => ({
  getItemAsync: async () => null,
  setItemAsync: async () => {},
  deleteItemAsync: async () => {},
  AFTER_FIRST_UNLOCK_THIS_DEVICE_ONLY: 1,
}));
mock.module('../../modules/beebeeb-crypto', () => ({
  hardenPlaintextStorage: async () => ({}),
  auditPlaintextStorage: async () => [],
  downloadPhotoPreviewNative: async () => null,
}));
mock.module('./api', () => ({
  getApiUrl: () => 'http://api.test',
  getToken: async () => 'tok',
  fetchPhotoBackupIdentifierMap: async () => ({}),
  photoBackupClearAssociation: async () => {},
}));
mock.module('./plaintext-storage', () => ({ notePlaintextPathCreated: () => {} }));
mock.module('./runtime-trace', () => ({ recordRuntimeTrace: () => null }));
mock.module('./thumbnail', () => ({ invalidateInMemoryThumbCache: () => {} }));
mock.module('./thumbnail-events', () => ({ onAssociationCleared: () => () => {} }));

const { JSON_CACHE_LIMIT_BYTES } = await import('./bounded-read');
const { loadNameCache } = await import('./name-cache');
const preview = await import('./photo-preview-cache');
const idMap = await import('./local-identifier-map');

const OVER = JSON_CACHE_LIMIT_BYTES + 1;

beforeEach(() => {
  files.clear();
  calls.read = [];
  calls.deleted = [];
});

describe('name-cache', () => {
  const uri = `${DOC}beebeeb-name-cache-v1.json`;
  test('an over-limit cache is deleted and read as empty', async () => {
    files.set(uri, { size: OVER, text: '{"a":{"name":"x"}}' });
    expect(await loadNameCache()).toEqual({});
    expect(calls.read).toEqual([]);
    expect(calls.deleted).toContain(uri);
  });
  test('a cache at the limit reads once', async () => {
    files.set(uri, { size: JSON_CACHE_LIMIT_BYTES, text: '{"a":{"name":"x","mime":null,"version":1}}' });
    expect(await loadNameCache()).toEqual({ a: { name: 'x', mime: null, version: 1 } });
    expect(calls.read).toEqual([uri]);
  });
});

describe('photo-preview-cache index', () => {
  const uri = `${CACHE}beebeeb-previews-v1/.lru-index.json`;
  test('an over-limit index is deleted and read as empty', async () => {
    preview.__resetPreviewCacheForTests({ now: () => 1, totalDisk: async () => 1e11, handleId: () => 7 });
    files.set(uri, { size: OVER, text: '{}' });
    files.set(`${CACHE}beebeeb-previews-v1/a.img`, { size: 5, text: '' });
    // A hit touches the LRU index, which loads it from disk.
    expect(await preview.getCachedPreview('a')).toBe(`${CACHE}beebeeb-previews-v1/a.img`);
    expect(calls.read).not.toContain(uri);
    expect(calls.deleted).toContain(uri);
  });
});

describe('local-identifier-map', () => {
  const uri = `${DOC}local-id-map.json`;
  test('an over-limit disk map is deleted and read as empty', async () => {
    files.set(uri, { size: OVER, text: '{"identifiers":{"f":"a"}}' });
    await idMap.initLocalIdentifierMap();
    expect(calls.read).not.toContain(uri);
    expect(calls.deleted).toContain(uri);
  });
});
