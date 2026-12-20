import AsyncStorage from '@react-native-async-storage/async-storage';
import * as FileSystem from 'expo-file-system/legacy';
import type { FileEntry } from './api';
import { notePlaintextPathCreated } from './plaintext-storage';
import { accountEpoch, advanceAccountEpoch, isCurrentAccountEpoch, type AccountEpoch } from './account-epoch';

/** Legacy single-value AsyncStorage copy (read once, migrated, removed). */
const FILE_INDEX_CACHE_KEY = 'beebeeb:file-index-cache:v1';
/** Legacy single-file cache (task ir-17: read only when at most `MAX_CACHE_STRING_BYTES`). */
const FILE_INDEX_CACHE_PATH = `${FileSystem.documentDirectory ?? ''}beebeeb-file-index-cache-v1.json`;
/**
 * Task ir-17: the cache in parts. A directory holding `index.json` (hash,
 * storedAt, seq, the part names) and `part-<write>-<n>.json` files, each a JSON
 * array of rows. Without a documents directory the same names are AsyncStorage
 * keys under `FILE_INDEX_CACHE_KEY_V2`.
 */
const FILE_INDEX_CACHE_DIR = `${FileSystem.documentDirectory ?? ''}beebeeb-file-index-cache-v2/`;
const FILE_INDEX_CACHE_KEY_V2 = 'beebeeb:file-index-cache:v2:';
const MANIFEST_NAME = 'index.json';

/**
 * Task ir-17: no cache string above 8 MB is ever written or read (Hermes traps
 * on a string above 268,435,456 characters; a 200,000-row cache was ~240 MB).
 */
export const MAX_CACHE_STRING_BYTES = 8 * 1024 * 1024;
/** Characters per part. A UTF-16 unit is at most 3 UTF-8 bytes, so 2 Mi characters stay under 8 MB on disk. */
const MAX_PART_CHARS = 2 * 1024 * 1024;
/** Rows per part, so a load parses bounded arrays. */
export const MAX_ROWS_PER_PART = 5_000;

export interface CachedFileIndex {
  hash: string;
  files: FileEntry[];
  storedAt: number;
  /**
   * The CRDT sync cursor (`SyncClient.lastSeq`) this cache was written at,
   * when the writer is `sync-client.ts`'s `persistCacheNow` — undefined for
   * writes from the REST `/files/index` path (FilesScreen and friends),
   * which have no sync cursor to stamp. Task 1302 follow-up: a
   * returning-device catch-up may only seed its in-memory tree from this
   * cache when `seq` exactly equals the freshly-loaded `lastSeq` — the cache
   * write is debounced ~800ms behind the synchronous `lastSeq` persist, so a
   * kill mid-debounce can leave the cache older than `lastSeq`, and without
   * this check that gap would be silently, permanently skipped.
   */
  seq?: number;
}

function isFileEntry(value: unknown): value is FileEntry {
  if (!value || typeof value !== 'object') return false;
  const entry = value as Partial<FileEntry>;
  return (
    typeof entry.id === 'string' &&
    typeof entry.name_encrypted === 'string' &&
    typeof entry.size_bytes === 'number' &&
    typeof entry.is_folder === 'boolean' &&
    typeof entry.chunk_count === 'number' &&
    typeof entry.created_at === 'string' &&
    typeof entry.updated_at === 'string'
  );
}

/**
 * Task 1959: bumped on every `clearCachedFileIndex()` (sign-out, account
 * switch). `file-index-loader.ts` stamps the generation it last checked the
 * server at, so a cache written after a clear is never treated as already
 * revalidated.
 */
let cacheGeneration = 0;

export function fileIndexCacheGeneration(): number {
  return cacheGeneration;
}

/**
 * Task 1959 round 2: the account epoch each loaded cache object was read
 * under (captured when the read STARTED). The file-index loader refuses a
 * caller-supplied cache read under another account. A WeakMap, not a field,
 * so the object's shape (and anything that serialises it) is unchanged.
 */
const readEpochs = new WeakMap<CachedFileIndex, AccountEpoch>();

export function cachedFileIndexEpoch(index: CachedFileIndex): AccountEpoch | undefined {
  return readEpochs.get(index);
}

export async function loadCachedFileIndex(): Promise<CachedFileIndex | null> {
  // Round 3: the account epoch and cache generation, together, as of the
  // moment this read STARTED. The legacy migration below writes under this
  // scope, never under whatever is current when its AsyncStorage read answers.
  const scope = fileIndexCacheWriteScope();
  const loaded = await loadCachedFileIndexUntagged(scope);
  // Cleared while it was being read: whatever came back belonged to the
  // signed-out account.
  if (!loaded || cacheGeneration !== scope.generation) return null;
  readEpochs.set(loaded, scope.epoch);
  return loaded;
}

async function loadCachedFileIndexUntagged(scope: FileIndexCacheWriteScope): Promise<CachedFileIndex | null> {
  const parted = await loadFromStore();
  if (parted) return parted;

  const legacyFile = await loadLegacyFile();
  if (legacyFile) {
    // Task ir-17: move it into parts under the scope the read STARTED with
    // (same rule as the AsyncStorage migration below).
    await saveCachedFileIndex(legacyFile.hash, legacyFile.files, legacyFile.storedAt, legacyFile.seq, scope).catch(() => {});
    return legacyFile;
  }

  try {
    const raw = await AsyncStorage.getItem(FILE_INDEX_CACHE_KEY);
    if (!raw) return null;
    const parsed = parseCachedFileIndex(raw);
    if (!parsed) {
      await AsyncStorage.removeItem(FILE_INDEX_CACHE_KEY);
      return null;
    }
    // Task 1959 round 3 (Codex P1 on PR #181): migrate under the scope the
    // read STARTED with. A sign-out that cleared the cache while getItem() was
    // pending moved the generation and the epoch, so this write is dropped at
    // its turn in the queue and A's rows never reach the file B reads next.
    await saveCachedFileIndex(parsed.hash, parsed.files, parsed.storedAt, parsed.seq, scope).catch(() => {});
    await AsyncStorage.removeItem(FILE_INDEX_CACHE_KEY).catch(() => {});
    return parsed;
  } catch {
    await AsyncStorage.removeItem(FILE_INDEX_CACHE_KEY).catch(() => {});
    return null;
  }
}

// Ensure the cache directory exists. On a fresh iOS install the Documents
// folder is created lazily by the system on first access, and an immediate
// writeAsStringAsync there raises "folder doesn't exist" with the filename as
// the offending path. Idempotent makeDirectoryAsync({intermediates: true}) is
// the documented expo-file-system pattern for this guard.
async function ensureCacheDirectory(): Promise<void> {
  if (!FileSystem.documentDirectory) return;
  try {
    await FileSystem.makeDirectoryAsync(FILE_INDEX_CACHE_DIR, {
      intermediates: true,
    });
  } catch {
    // already exists or transient permission — writeAsStringAsync will surface
    // any real error
  }
}

/**
 * Task 1959 round 2: every write and every clear of the cache runs through
 * this one queue, in call order. Without it a clear (sign-out) could delete
 * the file while a write that started before it was still waiting on
 * `ensureDocumentDirectory()`, and the write then put the signed-out
 * account's rows back on disk for the next account to read.
 */
let fileOps: Promise<unknown> = Promise.resolve();

function serialized<T>(op: () => Promise<T>): Promise<T> {
  const run = fileOps.then(op, op);
  fileOps = run.catch(() => {});
  return run;
}

/**
 * Task 1959 round 3: who a cache write belongs to — the account epoch AND the
 * cache generation, captured together, synchronously, when the work that
 * produced the rows STARTED (before its first await). Required on every write:
 * a writer cannot forget it, and cannot capture it late. Round 2 made the
 * epoch optional and captured the generation at the write call, which is
 * after the window; the legacy migration wrote with neither and recreated a
 * signed-out account's rows (Codex P1, file-index-cache.ts:72).
 */
export interface FileIndexCacheWriteScope {
  readonly epoch: AccountEpoch;
  readonly generation: number;
}

/** Capture the write scope now. Call it where the work starts. */
export function fileIndexCacheWriteScope(): FileIndexCacheWriteScope {
  return { epoch: accountEpoch(), generation: cacheGeneration };
}

function isCurrentWriteScope(scope: FileIndexCacheWriteScope): boolean {
  return scope.generation === cacheGeneration && isCurrentAccountEpoch(scope.epoch);
}


// ---------------------------------------------------------------------------
// Parts (task ir-17)
// ---------------------------------------------------------------------------

interface CacheManifest {
  v: 2;
  hash: string;
  storedAt: number;
  seq?: number;
  count: number;
  parts: string[];
}

class CacheStringTooLargeError extends Error {}

/** Where the parts live: files in the cache directory, or AsyncStorage keys. */
interface PartStore {
  /** The stored string, null when absent. Throws for one above the size cap. */
  read(name: string): Promise<string | null>;
  write(name: string, value: string): Promise<void>;
  remove(name: string): Promise<void>;
  /** Remove every part and the manifest. */
  removeAll(manifest: CacheManifest | null): Promise<void>;
}

const diskStore: PartStore = {
  async read(name) {
    const uri = `${FILE_INDEX_CACHE_DIR}${name}`;
    const info = await FileSystem.getInfoAsync(uri);
    if (!info.exists) return null;
    const size = (info as { size?: unknown }).size;
    if (typeof size === 'number' && size > MAX_CACHE_STRING_BYTES) throw new CacheStringTooLargeError(name);
    return FileSystem.readAsStringAsync(uri);
  },
  async write(name, value) {
    await FileSystem.writeAsStringAsync(`${FILE_INDEX_CACHE_DIR}${name}`, value);
  },
  async remove(name) {
    await FileSystem.deleteAsync(`${FILE_INDEX_CACHE_DIR}${name}`, { idempotent: true }).catch(() => {});
  },
  async removeAll() {
    await FileSystem.deleteAsync(FILE_INDEX_CACHE_DIR, { idempotent: true }).catch(() => {});
  },
};

const asyncStorageStore: PartStore = {
  read: (name) => AsyncStorage.getItem(`${FILE_INDEX_CACHE_KEY_V2}${name}`),
  write: (name, value) => AsyncStorage.setItem(`${FILE_INDEX_CACHE_KEY_V2}${name}`, value),
  remove: (name) => AsyncStorage.removeItem(`${FILE_INDEX_CACHE_KEY_V2}${name}`).catch(() => {}),
  async removeAll(manifest) {
    let known = manifest;
    if (!known) known = await readManifest(asyncStorageStore).catch(() => null);
    for (const name of known?.parts ?? []) await asyncStorageStore.remove(name);
    await asyncStorageStore.remove(MANIFEST_NAME);
  },
};

function cacheStore(): PartStore {
  return FileSystem.documentDirectory ? diskStore : asyncStorageStore;
}

const PART_NAME_RE = /^part-[A-Za-z0-9]+-\d+\.json$/;

async function readManifest(store: PartStore): Promise<CacheManifest | null> {
  const raw = await store.read(MANIFEST_NAME);
  if (raw === null) return null;
  if (raw.length > MAX_PART_CHARS) throw new CacheStringTooLargeError(MANIFEST_NAME);
  const parsed = JSON.parse(raw) as Partial<CacheManifest>;
  if (
    parsed.v !== 2 ||
    typeof parsed.hash !== 'string' ||
    typeof parsed.storedAt !== 'number' ||
    typeof parsed.count !== 'number' ||
    (parsed.seq !== undefined && typeof parsed.seq !== 'number') ||
    !Array.isArray(parsed.parts) ||
    !parsed.parts.every((name) => typeof name === 'string' && PART_NAME_RE.test(name))
  ) {
    throw new Error('invalid file index cache manifest');
  }
  return parsed as CacheManifest;
}

/**
 * Rows as JSON arrays of at most `MAX_ROWS_PER_PART` rows and `MAX_PART_CHARS`
 * characters each. Null when one row alone is above the part cap (not cached).
 */
export function buildCacheParts(files: FileEntry[]): string[] | null {
  const parts: string[] = [];
  let current: string[] = [];
  let chars = 2;
  for (const row of files) {
    const json = JSON.stringify(row);
    if (json.length + 2 > MAX_PART_CHARS) return null;
    if (current.length > 0 && (current.length >= MAX_ROWS_PER_PART || chars + 1 + json.length > MAX_PART_CHARS)) {
      parts.push(`[${current.join(',')}]`);
      current = [];
      chars = 2;
    }
    chars += json.length + (current.length > 0 ? 1 : 0);
    current.push(json);
  }
  if (current.length > 0) parts.push(`[${current.join(',')}]`);
  return parts;
}

function newWriteId(): string {
  return `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 8)}`;
}

export async function saveCachedFileIndex(
  hash: string,
  files: FileEntry[],
  storedAt: number,
  seq: number | undefined,
  scope: FileIndexCacheWriteScope,
): Promise<void> {
  // The type makes `scope` required; this keeps an untyped caller (a test
  // under ts-nocheck, a JS call site) from writing unscoped.
  if (!scope || typeof scope.generation !== 'number' || !scope.epoch) {
    throw new TypeError('saveCachedFileIndex: a write scope is required (fileIndexCacheWriteScope())');
  }
  const parts = buildCacheParts(files);
  await serialized(async () => {
    if (FileSystem.documentDirectory) await ensureCacheDirectory();
    // Checked synchronously right before the write: a clear queued after this
    // write runs after it (and deletes it); a clear that ran before it wins.
    if (!isCurrentWriteScope(scope)) return;
    const store = cacheStore();
    const previous = await readManifest(store).catch(() => null);
    if (!parts) {
      // A row too large to cache: keep no cache rather than a stale one.
      await store.removeAll(previous);
      return;
    }
    const writeId = newWriteId();
    const names: string[] = [];
    for (let i = 0; i < parts.length; i += 1) {
      // An account switch mid-write (the epoch is not queued): leave nothing.
      if (!isCurrentWriteScope(scope)) {
        for (const name of names) await store.remove(name);
        return;
      }
      const name = `part-${writeId}-${i}.json`;
      await store.write(name, parts[i]);
      names.push(name);
    }
    if (!isCurrentWriteScope(scope)) {
      for (const name of names) await store.remove(name);
      return;
    }
    const manifest: CacheManifest = {
      v: 2,
      hash,
      storedAt,
      ...(seq !== undefined ? { seq } : {}),
      count: files.length,
      parts: names,
    };
    await store.write(MANIFEST_NAME, JSON.stringify(manifest));
    if (FileSystem.documentDirectory) notePlaintextPathCreated();
    for (const name of previous?.parts ?? []) {
      if (!names.includes(name)) await store.remove(name);
    }
    // The pre-parts single file is superseded.
    if (FileSystem.documentDirectory) {
      await FileSystem.deleteAsync(FILE_INDEX_CACHE_PATH, { idempotent: true }).catch(() => {});
    }
  });
}

export async function clearCachedFileIndex(): Promise<void> {
  cacheGeneration += 1;
  // Round 2: a cache clear is an account boundary on its own too (clearToken
  // already advanced it; this covers any other caller).
  advanceAccountEpoch();
  await serialized(() =>
    Promise.all([
      AsyncStorage.removeItem(FILE_INDEX_CACHE_KEY),
      cacheStore().removeAll(null),
      FileSystem.documentDirectory
        ? FileSystem.deleteAsync(FILE_INDEX_CACHE_PATH, { idempotent: true }).catch(() => {})
        : Promise.resolve(),
    ]),
  );
}

/** The parted cache, or null (absent, or damaged: then removed). */
async function loadFromStore(): Promise<CachedFileIndex | null> {
  const store = cacheStore();
  let manifest: CacheManifest | null;
  try {
    manifest = await readManifest(store);
  } catch {
    await store.removeAll(null).catch(() => {});
    return null;
  }
  if (!manifest) return null;
  try {
    const files: FileEntry[] = [];
    for (const name of manifest.parts) {
      const raw = await store.read(name);
      if (raw === null) throw new Error(`missing file index cache part ${name}`);
      if (raw.length > MAX_PART_CHARS) throw new CacheStringTooLargeError(name);
      const rows = JSON.parse(raw) as unknown;
      if (!Array.isArray(rows) || !rows.every(isFileEntry)) throw new Error('invalid file index cache part');
      for (const row of rows) files.push(row);
    }
    if (files.length !== manifest.count) throw new Error('file index cache row count mismatch');
    return {
      hash: manifest.hash,
      files,
      storedAt: manifest.storedAt,
      ...(manifest.seq !== undefined ? { seq: manifest.seq } : {}),
    };
  } catch {
    await store.removeAll(manifest).catch(() => {});
    return null;
  }
}

/**
 * The pre-parts single file. Task ir-17: above `MAX_CACHE_STRING_BYTES` (or
 * of unknown size) it is deleted without being read; otherwise read once and
 * deleted (the caller migrates it into parts).
 */
async function loadLegacyFile(): Promise<CachedFileIndex | null> {
  if (!FileSystem.documentDirectory) return null;
  try {
    const info = await FileSystem.getInfoAsync(FILE_INDEX_CACHE_PATH);
    if (!info.exists) return null;
    const size = (info as { size?: unknown }).size;
    if (typeof size !== 'number' || size > MAX_CACHE_STRING_BYTES) {
      await FileSystem.deleteAsync(FILE_INDEX_CACHE_PATH, { idempotent: true }).catch(() => {});
      return null;
    }
    const raw = await FileSystem.readAsStringAsync(FILE_INDEX_CACHE_PATH);
    await FileSystem.deleteAsync(FILE_INDEX_CACHE_PATH, { idempotent: true }).catch(() => {});
    return raw.length > MAX_CACHE_STRING_BYTES ? null : parseCachedFileIndex(raw);
  } catch {
    await FileSystem.deleteAsync(FILE_INDEX_CACHE_PATH, { idempotent: true }).catch(() => {});
    return null;
  }
}

function parseCachedFileIndex(raw: string): CachedFileIndex | null {
  try {
    const parsed = JSON.parse(raw) as Partial<CachedFileIndex>;
    if (
      typeof parsed.hash !== 'string' ||
      !Array.isArray(parsed.files) ||
      typeof parsed.storedAt !== 'number' ||
      !parsed.files.every(isFileEntry) ||
      (parsed.seq !== undefined && typeof parsed.seq !== 'number')
    ) {
      return null;
    }
    return {
      hash: parsed.hash,
      files: parsed.files,
      storedAt: parsed.storedAt,
      ...(parsed.seq !== undefined ? { seq: parsed.seq } : {}),
    };
  } catch {
    return null;
  }
}
