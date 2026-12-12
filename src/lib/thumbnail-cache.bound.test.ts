// @ts-nocheck
/**
 * ir-13 — bulk invalidation is bounded: at most 160 `deleteAsync` in flight
 * (32 ids x 5 candidate paths), and every variant is still deleted.
 */
import { describe, expect, mock, test } from 'bun:test';

const fs = { inFlight: 0, peak: 0, deleted: new Set<string>() };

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
mock.module('expo-file-system/legacy', () => ({
  documentDirectory: 'file:///doc/',
  cacheDirectory: 'file:///cache/',
  EncodingType: { Base64: 'base64' },
  readDirectoryAsync: async () => [],
  getInfoAsync: async () => ({ exists: false }),
  deleteAsync: async (uri: string) => {
    fs.inFlight += 1;
    fs.peak = Math.max(fs.peak, fs.inFlight);
    try {
      await new Promise((resolve) => setTimeout(resolve, 0));
      fs.deleted.add(uri);
    } finally {
      fs.inFlight -= 1;
    }
  },
  makeDirectoryAsync: async () => undefined,
  writeAsStringAsync: async () => undefined,
  moveAsync: async () => undefined,
  copyAsync: async () => undefined,
}));

const { invalidateCachedThumbnails } = await import('./thumbnail-cache');

describe('ir-13 — invalidateCachedThumbnails is bounded', () => {
  test('10,000 ids: peak in-flight deleteAsync <= 160 and every variant deleted', async () => {
    const ids = Array.from({ length: 10_000 }, (_, i) => `id-${i}`);
    await invalidateCachedThumbnails(ids);
    expect(fs.peak).toBeGreaterThan(0);
    expect(fs.peak).toBeLessThanOrEqual(160);
    expect(fs.inFlight).toBe(0);
    expect(fs.deleted.size).toBe(50_000);
    for (const id of [ids[0], ids[4321], ids[9999]]) {
      for (const suffix of ['small.webp', 'medium.webp', 'large.webp', 'webp', 'jpg']) {
        expect(fs.deleted.has(`file:///doc/beebeeb-thumbnails-v3/${id}.${suffix}`)).toBe(true);
      }
    }
  }, 30_000);
});
