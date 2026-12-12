// @ts-nocheck
/**
 * ir-16 — no whole-file string read may reach readAsStringAsync above its
 * limit: the size is checked first and an over-limit file throws a normal
 * Error with 0 read calls.
 */
import { beforeEach, describe, expect, mock, test } from 'bun:test';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';

const files = new Map<string, number | undefined>();
const calls = { info: 0, read: 0, deleted: [] as string[] };

mock.module('expo-file-system/legacy', () => ({
  EncodingType: { Base64: 'base64', UTF8: 'utf8' },
  getInfoAsync: async (uri: string) => {
    calls.info += 1;
    return files.has(uri) ? { exists: true, size: files.get(uri) } : { exists: false };
  },
  readAsStringAsync: async (uri: string) => {
    calls.read += 1;
    if (!files.has(uri)) throw new Error('ENOENT');
    return 'content';
  },
  deleteAsync: async (uri: string) => {
    calls.deleted.push(uri);
    files.delete(uri);
  },
}));

const b = await import('./bounded-read');
const URI = 'file:///doc/x';

beforeEach(() => {
  files.clear();
  calls.info = 0;
  calls.read = 0;
  calls.deleted = [];
});

describe('readBoundedString', () => {
  for (const [name, limit] of [
    ['JSON cache (8 MB)', b.JSON_CACHE_LIMIT_BYTES],
    ['text preview (5 MB)', b.TEXT_PREVIEW_LIMIT_BYTES],
    ['base64 (150 MB)', b.BASE64_READ_LIMIT_BYTES],
  ] as const) {
    test(`${name}: limit + 1 bytes never reaches readAsStringAsync`, async () => {
      files.set(URI, limit + 1);
      const err = await b.readBoundedString(URI, { limitBytes: limit, encoding: 'base64' }).catch((e) => e);
      expect(err).toBeInstanceOf(Error);
      expect(err).toBeInstanceOf(b.FileTooLargeError);
      expect(err.message).toBe(b.TOO_LARGE_TO_PREVIEW_MESSAGE);
      expect(calls.read).toBe(0);
    });
    test(`${name}: exactly the limit reads once`, async () => {
      files.set(URI, limit);
      expect(await b.readBoundedString(URI, { limitBytes: limit })).toBe('content');
      expect(calls.read).toBe(1);
    });
  }

  test('the limits are the decided values', () => {
    expect(b.JSON_CACHE_LIMIT_BYTES).toBe(8 * 1024 * 1024);
    expect(b.TEXT_PREVIEW_LIMIT_BYTES).toBe(5 * 1024 * 1024);
    expect(b.BASE64_READ_LIMIT_BYTES).toBe(150_000_000);
    // base64 with line feeds is ~1.352 x the file size: stays under the Hermes limit.
    expect(Math.ceil(b.BASE64_READ_LIMIT_BYTES * 1.352)).toBeLessThan(268_435_456);
  });

  test('a file of unknown size is refused (fails closed)', async () => {
    files.set(URI, undefined);
    await expect(b.readBoundedString(URI, { limitBytes: 10 })).rejects.toBeInstanceOf(b.FileTooLargeError);
    expect(calls.read).toBe(0);
  });

  test('a known size skips getInfoAsync and is still enforced', async () => {
    files.set(URI, 1);
    await expect(b.readBoundedString(URI, { limitBytes: 10, knownSize: 11 })).rejects.toBeInstanceOf(b.FileTooLargeError);
    expect(calls.info).toBe(0);
    expect(calls.read).toBe(0);
    expect(await b.readBoundedString(URI, { limitBytes: 10, knownSize: 10 })).toBe('content');
    expect(calls.info).toBe(0);
    expect(calls.read).toBe(1);
  });

  test('a missing file is a normal error, not a read', async () => {
    await expect(b.readBoundedString(URI, { limitBytes: 10 })).rejects.toThrow('File is missing.');
    expect(calls.read).toBe(0);
  });
});

describe('readBoundedCacheFile', () => {
  test('an over-limit cache file is deleted and read as empty', async () => {
    files.set(URI, b.JSON_CACHE_LIMIT_BYTES + 1);
    expect(await b.readBoundedCacheFile(URI)).toBeNull();
    expect(calls.read).toBe(0);
    expect(calls.deleted).toEqual([URI]);
  });
  test('a missing cache file is empty without a delete', async () => {
    expect(await b.readBoundedCacheFile(URI)).toBeNull();
    expect(calls.read).toBe(0);
    expect(calls.deleted).toEqual([]);
  });
  test('a cache file at the limit reads once', async () => {
    files.set(URI, b.JSON_CACHE_LIMIT_BYTES);
    expect(await b.readBoundedCacheFile(URI)).toBe('content');
    expect(calls.read).toBe(1);
    expect(calls.deleted).toEqual([]);
  });
});

describe('shareSelectedPhotos bound', () => {
  test('one 200 MB photo is refused by the selection cap', () => {
    expect(b.SHARE_ZIP_TOTAL_LIMIT_BYTES).toBe(150_000_000);
    expect(b.shareSelectionTooLarge([{ size_bytes: 200_000_000 }])).toBe(true);
    expect(b.shareSelectionTooLarge([{ size_bytes: 150_000_000 }])).toBe(false);
    expect(b.shareSelectionTooLarge(Array.from({ length: 51 }, () => ({ size_bytes: 1 })))).toBe(true);
  });

  test('a 200 MB photo with a wrong size_bytes is refused before its base64 read', async () => {
    // size_bytes said 1 KB, so the selection cap passed; the per-file check stops it.
    expect(b.shareSelectionTooLarge([{ size_bytes: 1024 }])).toBe(false);
    files.set(URI, 200_000_000);
    await expect(
      b.readBoundedString(URI, { limitBytes: b.SHARE_ZIP_TOTAL_LIMIT_BYTES, encoding: 'base64' }),
    ).rejects.toBeInstanceOf(b.FileTooLargeError);
    expect(calls.read).toBe(0);
  });

  test('PhotosScreen uses the cap and the per-file check before the base64 read', () => {
    const src = readFileSync(join(import.meta.dir, '../screens/PhotosScreen.tsx'), 'utf8');
    const start = src.indexOf('const shareSelectedPhotos = useCallback(');
    const region = src.slice(start, src.indexOf('}, [', start));
    expect(region).toContain('shareSelectionTooLarge(selectedPhotos)');
    expect(region).not.toContain('250_000_000');
    expect(region).toContain('readBoundedString(decryptedUri');
    expect(region).not.toContain('readAsStringAsync');
  });
});

describe('every whole-file string read is routed through the bound', () => {
  for (const rel of [
    'name-cache.ts',
    'photo-preview-cache.ts',
    'local-identifier-map.ts',
    '../screens/PreviewScreen.tsx',
  ]) {
    test(`${rel} has no direct readAsStringAsync`, () => {
      const src = readFileSync(join(import.meta.dir, rel), 'utf8');
      expect(src).not.toContain('readAsStringAsync');
    });
  }
  test('native-decrypt has no unbounded readAsStringAsync and no decryptToString', () => {
    const src = readFileSync(join(import.meta.dir, 'native-decrypt.ts'), 'utf8');
    expect(src).not.toContain('readAsStringAsync');
    expect(src).not.toContain('decryptToString');
  });
});
