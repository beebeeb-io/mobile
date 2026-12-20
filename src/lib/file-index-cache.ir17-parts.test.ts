// @ts-nocheck
/**
 * Task ir-17 proof (d): the on-disk index cache never writes or reads one
 * string above 8 MB. Rows are stored in parts; an old single-file cache above
 * 8 MB is deleted without being read.
 */
import { beforeEach, describe, expect, mock, test } from 'bun:test';

const DOC = 'file:///tmp/docs/';
const LEGACY_FILE = `${DOC}beebeeb-file-index-cache-v1.json`;
const DIR = `${DOC}beebeeb-file-index-cache-v2/`;
const MB8 = 8 * 1024 * 1024;

const files = new Map<string, string>();
/** Sizes reported by getInfoAsync for files the test only pretends exist. */
const fakeSizes = new Map<string, number>();
const writes: Array<{ uri: string; bytes: number }> = [];
const reads: string[] = [];

mock.module('@react-native-async-storage/async-storage', () => ({
  default: {
    getItem: async () => null,
    setItem: async () => {},
    removeItem: async () => {},
  },
}));

mock.module('expo-file-system/legacy', () => ({
  documentDirectory: DOC,
  makeDirectoryAsync: async () => {},
  getInfoAsync: async (uri: string) => {
    if (fakeSizes.has(uri)) return { exists: true, size: fakeSizes.get(uri) };
    const value = files.get(uri);
    return value === undefined ? { exists: false } : { exists: true, size: Buffer.byteLength(value, 'utf8') };
  },
  readAsStringAsync: async (uri: string) => {
    reads.push(uri);
    const value = files.get(uri);
    if (value === undefined) throw new Error('no such file');
    return value;
  },
  writeAsStringAsync: async (uri: string, value: string) => {
    writes.push({ uri, bytes: Buffer.byteLength(value, 'utf8') });
    files.set(uri, value);
  },
  deleteAsync: async (uri: string) => {
    fakeSizes.delete(uri);
    for (const key of [...files.keys()]) if (key === uri || (uri.endsWith('/') && key.startsWith(uri))) files.delete(key);
  },
}));

mock.module('./plaintext-storage', () => ({ notePlaintextPathCreated: () => {} }));

const { loadCachedFileIndex, saveCachedFileIndex, clearCachedFileIndex, fileIndexCacheWriteScope, MAX_ROWS_PER_PART } =
  await import('./file-index-cache');

function row(i: number) {
  return {
    id: `00000000-0000-4000-8000-${String(i).padStart(12, '0')}`,
    // ~1.2 KB rows, like the real index; multi-byte characters count double on disk.
    name_encrypted: `${'Q'.repeat(600)}-é漢-${i}`,
    size_bytes: i,
    is_folder: i % 40 === 0,
    chunk_count: 1,
    created_at: '2026-12-01T00:00:00.000Z',
    updated_at: '2026-12-01T00:00:00.000Z',
    wrapped_content_key: 'K'.repeat(400),
    is_media: i % 2 === 0,
  };
}

beforeEach(() => {
  files.clear();
  fakeSizes.clear();
  writes.length = 0;
  reads.length = 0;
});

describe('file index cache in parts (task ir-17)', () => {
  test('100,000 rows round-trip; every part written is at most 8 MB', async () => {
    const rows = Array.from({ length: 100_000 }, (_, i) => row(i));
    await saveCachedFileIndex('hash-100k', rows, 1234, 77, fileIndexCacheWriteScope());

    expect(writes.length).toBeGreaterThan(1);
    for (const w of writes) {
      expect(w.uri.startsWith(DIR)).toBe(true);
      expect(w.bytes).toBeLessThanOrEqual(MB8);
    }
    const partCount = writes.filter((w) => w.uri.includes('/part-')).length;
    expect(partCount).toBeGreaterThanOrEqual(Math.ceil(rows.length / MAX_ROWS_PER_PART));

    const loaded = await loadCachedFileIndex();
    expect(loaded?.hash).toBe('hash-100k');
    expect(loaded?.seq).toBe(77);
    expect(loaded?.storedAt).toBe(1234);
    expect(loaded?.files.length).toBe(rows.length);
    expect(loaded?.files).toEqual(rows);
    for (const uri of reads) expect(Buffer.byteLength(files.get(uri) ?? '', 'utf8')).toBeLessThanOrEqual(MB8);
  }, 120_000);

  test('a rewrite replaces the previous parts (no stale part is left behind)', async () => {
    await saveCachedFileIndex('h1', Array.from({ length: 12_000 }, (_, i) => row(i)), 1, undefined, fileIndexCacheWriteScope());
    await saveCachedFileIndex('h2', [row(1)], 2, undefined, fileIndexCacheWriteScope());
    const parts = [...files.keys()].filter((k) => k.includes('/part-'));
    expect(parts.length).toBe(1);
    expect((await loadCachedFileIndex())?.files).toEqual([row(1)]);
  });

  test('a 9 MB legacy single-file cache is deleted and reads as no cache, never read', async () => {
    fakeSizes.set(LEGACY_FILE, 9 * 1024 * 1024);
    expect(await loadCachedFileIndex()).toBeNull();
    expect(reads.filter((uri) => uri === LEGACY_FILE).length).toBe(0);
    expect(fakeSizes.has(LEGACY_FILE)).toBe(false);
  });

  test('a small legacy single-file cache is migrated into parts', async () => {
    files.set(LEGACY_FILE, JSON.stringify({ hash: 'old', files: [row(5)], storedAt: 9, seq: 3 }));
    const loaded = await loadCachedFileIndex();
    expect(loaded).toEqual({ hash: 'old', files: [row(5)], storedAt: 9, seq: 3 });
    expect(files.has(LEGACY_FILE)).toBe(false);
    expect(files.has(`${DIR}index.json`)).toBe(true);
    expect((await loadCachedFileIndex())?.hash).toBe('old');
  });

  test('a part above 8 MB on disk is not read; the cache is dropped', async () => {
    await saveCachedFileIndex('h', [row(1), row(2)], 1, undefined, fileIndexCacheWriteScope());
    const part = [...files.keys()].find((k) => k.includes('/part-'));
    fakeSizes.set(part, MB8 + 1);
    reads.length = 0;
    expect(await loadCachedFileIndex()).toBeNull();
    expect(reads).not.toContain(part);
    expect([...files.keys()].filter((k) => k.startsWith(DIR))).toEqual([]);
  });

  test('clear removes every part and the legacy file', async () => {
    await saveCachedFileIndex('h', [row(1)], 1, undefined, fileIndexCacheWriteScope());
    files.set(LEGACY_FILE, '{}');
    await clearCachedFileIndex();
    expect([...files.keys()]).toEqual([]);
    expect(await loadCachedFileIndex()).toBeNull();
  });
});
