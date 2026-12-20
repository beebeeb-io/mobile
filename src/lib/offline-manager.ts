/**
 * Offline download manager (tasks 0793 / 0794).
 *
 * A process-wide singleton that owns the "make available offline" pipeline:
 *   - a concurrency-limited download queue with REAL byte progress (via
 *     `FileSystem.createDownloadResumable`), so the file row can show
 *     queued → downloading N% → available;
 *   - the on-disk manifest (which files + which folders the user pinned),
 *     persisted to SecureStore so state survives relaunch;
 *   - a version-counter subscription so React can re-render via
 *     `useSyncExternalStore` without prop-drilling.
 *
 * Privacy: downloads go ONLY to our own API (`getDownloadUrl`) and the bytes
 * written to `OFFLINE_DIR` are the SAME end-to-end-encrypted blobs the server
 * stores — they are NOT decrypted at rest. Decryption happens client-side at
 * open time, exactly like the streaming preview path. No cloud round-trip, no
 * plaintext on disk.
 */

import * as FileSystem from 'expo-file-system/legacy';
import * as SecureStore from 'expo-secure-store';
import { getDownloadUrl, getToken } from './api';
import { fetchSealedName } from './sealed-name';
import { notePlaintextPathCreated } from './plaintext-storage';
import { recordRuntimeTrace } from './runtime-trace';

export type OfflineState = 'queued' | 'downloading' | 'available' | 'error';

export interface OfflineStatus {
  state: OfflineState;
  /** 0..1 — only meaningful while `downloading`. */
  progress: number;
}

export interface OfflineAggregate {
  state: OfflineState;
  /** 0..1 across the whole set. */
  progress: number;
  total: number;
  done: number;
}

interface ManifestEntry {
  fileId: string;
  fileName: string;
  savedAt: string;
  // Chunk metadata captured from the download response headers — required to
  // decrypt the local copy later WITHOUT the network (0803). The offline blob
  // is the raw chunk stream; without the upload chunk size, a multi-chunk file
  // can't be sliced correctly.
  sizeBytes?: number;
  chunkCount?: number;
  chunkSize?: number;
  /** The file's sealed name at save time: the pin its content decrypts under, offline too. */
  nameEncrypted?: string;
}

export interface OfflineFileMeta {
  sizeBytes?: number;
  chunkCount?: number;
  chunkSize?: number;
  nameEncrypted?: string;
}

function headerInt(headers: Record<string, string> | undefined, key: string): number | undefined {
  if (!headers) return undefined;
  const lower = key.toLowerCase();
  for (const k of Object.keys(headers)) {
    if (k.toLowerCase() === lower) {
      const n = Number.parseInt(headers[k], 10);
      return Number.isFinite(n) && n > 0 ? n : undefined;
    }
  }
  return undefined;
}

interface PersistedManifest {
  files: ManifestEntry[];
  folders: string[];
}

const OFFLINE_KEY = 'beebeeb_offline_files';
const OFFLINE_FOLDERS_KEY = 'beebeeb_offline_folders';
export const OFFLINE_DIR = `${FileSystem.documentDirectory}offline/`;
const MAX_CONCURRENT = 3;

export function offlineFilePath(fileId: string): string {
  return `${OFFLINE_DIR}${fileId}`;
}

type Listener = () => void;

interface QueueJob {
  fileId: string;
  fileName: string;
}

class OfflineManager {
  private status = new Map<string, OfflineStatus>();
  private manifest = new Map<string, ManifestEntry>();
  private folders = new Set<string>();
  private queue: QueueJob[] = [];
  private activeCount = 0;
  private initialized = false;
  private listeners = new Set<Listener>();
  private version = 0;
  /** Bumped by clearAll(); a download that started under an older one writes nothing. */
  private generation = 0;
  private cancelWaiters = new Set<() => void | Promise<void>>();

  // -- subscription (useSyncExternalStore) ---------------------------------

  subscribe = (fn: Listener): (() => void) => {
    this.listeners.add(fn);
    return () => {
      this.listeners.delete(fn);
    };
  };

  getVersion = (): number => this.version;

  private emit() {
    this.version += 1;
    for (const fn of this.listeners) fn();
  }

  // -- lifecycle -----------------------------------------------------------

  async init(): Promise<void> {
    if (this.initialized) return;
    this.initialized = true;
    try {
      const rawFiles = await SecureStore.getItemAsync(OFFLINE_KEY);
      if (rawFiles) {
        const list = JSON.parse(rawFiles) as ManifestEntry[];
        for (const entry of list) {
          this.manifest.set(entry.fileId, entry);
          this.status.set(entry.fileId, { state: 'available', progress: 1 });
        }
      }
      const rawFolders = await SecureStore.getItemAsync(OFFLINE_FOLDERS_KEY);
      if (rawFolders) {
        for (const id of JSON.parse(rawFolders) as string[]) this.folders.add(id);
      }
    } catch {
      // Corrupt manifest — start clean rather than crash.
    }
    this.emit();
  }

  // -- queries -------------------------------------------------------------

  getStatus(fileId: string): OfflineStatus | undefined {
    return this.status.get(fileId);
  }

  isAvailable(fileId: string): boolean {
    return this.status.get(fileId)?.state === 'available';
  }

  isFolderOffline(folderId: string): boolean {
    return this.folders.has(folderId);
  }

  /** All pinned offline FILE ids (manifest keys) — for the server reconcile
   *  (0817) to drop on-disk copies whose remote file no longer exists. */
  offlineFileIds(): string[] {
    return [...this.manifest.keys()];
  }

  /** All pinned offline FOLDER ids — reconcile drops pins for deleted folders. */
  offlineFolderIds(): string[] {
    return [...this.folders];
  }

  /** Chunk metadata captured at download time, for offline decryption (0803). */
  getMeta(fileId: string): OfflineFileMeta | undefined {
    const entry = this.manifest.get(fileId);
    if (!entry) return undefined;
    return { sizeBytes: entry.sizeBytes, chunkCount: entry.chunkCount, chunkSize: entry.chunkSize, nameEncrypted: entry.nameEncrypted };
  }

  /** Aggregate status across a set of file ids (for a folder row, 0794). */
  aggregate(fileIds: string[]): OfflineAggregate {
    const total = fileIds.length;
    if (total === 0) return { state: 'available', progress: 1, total: 0, done: 0 };
    let done = 0;
    let progressSum = 0;
    let anyError = false;
    let anyActive = false;
    for (const id of fileIds) {
      const st = this.status.get(id);
      if (!st) continue;
      if (st.state === 'available') {
        done += 1;
        progressSum += 1;
      } else if (st.state === 'downloading' || st.state === 'queued') {
        anyActive = true;
        progressSum += st.progress;
      } else if (st.state === 'error') {
        anyError = true;
      }
    }
    const progress = progressSum / total;
    let state: OfflineState;
    if (done === total) state = 'available';
    else if (anyActive) state = 'downloading';
    else if (anyError) state = 'error';
    else state = 'queued';
    return { state, progress, total, done };
  }

  // -- mutations -----------------------------------------------------------

  /** Enqueue one or more files for offline download (idempotent). */
  makeFilesAvailable(files: { id: string; name: string }[]): void {
    let changed = false;
    for (const f of files) {
      const st = this.status.get(f.id);
      if (st && (st.state === 'available' || st.state === 'downloading' || st.state === 'queued')) {
        continue;
      }
      this.status.set(f.id, { state: 'queued', progress: 0 });
      this.queue.push({ fileId: f.id, fileName: f.name });
      changed = true;
    }
    if (changed) {
      this.emit();
      this.pump();
    }
  }

  markFolderOffline(folderId: string): void {
    if (!this.folders.has(folderId)) {
      this.folders.add(folderId);
      void this.persistFolders();
      this.emit();
    }
  }

  async removeFile(fileId: string): Promise<void> {
    this.queue = this.queue.filter((j) => j.fileId !== fileId);
    this.status.delete(fileId);
    this.manifest.delete(fileId);
    await FileSystem.deleteAsync(offlineFilePath(fileId), { idempotent: true }).catch(() => {});
    await this.persistFiles();
    this.emit();
  }

  /** Remove a folder pin and all of its (passed-in) descendant files. */
  async removeFolder(folderId: string, descendantFileIds: string[]): Promise<void> {
    this.folders.delete(folderId);
    this.queue = this.queue.filter((j) => !descendantFileIds.includes(j.fileId));
    for (const id of descendantFileIds) {
      this.status.delete(id);
      this.manifest.delete(id);
      await FileSystem.deleteAsync(offlineFilePath(id), { idempotent: true }).catch(() => {});
    }
    await this.persistFiles();
    await this.persistFolders();
    this.emit();
  }

  // -- internals -----------------------------------------------------------

  private pump(): void {
    while (this.activeCount < MAX_CONCURRENT && this.queue.length > 0) {
      const job = this.queue.shift()!;
      this.activeCount += 1;
      void this.download(job).finally(() => {
        this.activeCount -= 1;
        this.pump();
      });
    }
  }

  private async download(job: QueueJob): Promise<void> {
    const { fileId, fileName } = job;
    this.status.set(fileId, { state: 'downloading', progress: 0 });
    this.emit();
    let lastPct = -1;
    const gen = this.generation;
    const isStale = () => gen !== this.generation;
    let cancel: () => void = () => {};
    let pauser: (() => Promise<void>) | null = null;
    const cancelled = new Promise<'cancelled'>((resolve) => {
      cancel = () => resolve('cancelled');
      this.cancelWaiters.add(cancel);
    });
    try {
      const dirInfo = await FileSystem.getInfoAsync(OFFLINE_DIR);
      if (isStale()) return;
      if (!dirInfo.exists) {
        await FileSystem.makeDirectoryAsync(OFFLINE_DIR, { intermediates: true });
        if (isStale()) return;
        notePlaintextPathCreated();
      }
      const token = await getToken();
      if (isStale()) return;
      if (!token) throw new Error('Not signed in');

      const resumable = FileSystem.createDownloadResumable(
        getDownloadUrl(fileId),
        offlineFilePath(fileId),
        { headers: { Authorization: `Bearer ${token}` } },
        (p) => {
          if (gen !== this.generation) return;
          const total = p.totalBytesExpectedToWrite;
          const pct = total > 0 ? p.totalBytesWritten / total : 0;
          // Throttle re-renders to whole-percent changes.
          const whole = Math.round(pct * 100);
          if (whole === lastPct) return;
          lastPct = whole;
          this.status.set(fileId, { state: 'downloading', progress: pct });
          this.emit();
        },
      );

      let pausePromise: Promise<void> | null = null;
      pauser = () => {
        pausePromise ??= resumable.pauseAsync().then(() => undefined).catch(() => undefined);
        return pausePromise;
      };
      this.cancelWaiters.add(pauser);
      if (isStale()) {
        await pauser();
        return;
      }
      const pending = resumable.downloadAsync();
      pending.catch(() => {});
      const raced = await Promise.race([pending, cancelled]);
      if (raced === 'cancelled' || gen !== this.generation) {
        await pauser();
        await FileSystem.deleteAsync(offlineFilePath(fileId), { idempotent: true }).catch(() => {});
        return;
      }
      const result = raced;

      // If the user removed this file while it was downloading, its status was
      // deleted — honor that, drop the bytes, and don't re-add to the manifest.
      if (!this.status.has(fileId)) {
        await FileSystem.deleteAsync(offlineFilePath(fileId), { idempotent: true }).catch(() => {});
        return;
      }
      if (!result || result.status >= 400) {
        throw new Error(`Download failed (${result?.status ?? 'no response'})`);
      }

      // Capture the chunk metadata from the response headers so the local copy
      // can be decrypted later with no network (0803).
      const headers = result.headers as Record<string, string> | undefined;
      // Best effort: without it the copy opens as v1 only (a v2 copy is fetched again on the next online open).
      const nameEncrypted = await fetchSealedName(fileId);
      this.manifest.set(fileId, {
        fileId,
        fileName,
        savedAt: new Date().toISOString(),
        sizeBytes: headerInt(headers, 'X-Original-Size'),
        chunkCount: headerInt(headers, 'X-Chunk-Count'),
        chunkSize: headerInt(headers, 'X-Chunk-Size'),
        nameEncrypted,
      });
      this.status.set(fileId, { state: 'available', progress: 1 });
      await this.persistFiles();
      this.emit();
    } catch {
      await FileSystem.deleteAsync(offlineFilePath(fileId), { idempotent: true }).catch(() => {});
      if (gen !== this.generation) return;
      this.status.set(fileId, { state: 'error', progress: 0 });
      this.emit();
    } finally {
      this.cancelWaiters.delete(cancel);
      if (pauser) this.cancelWaiters.delete(pauser);
    }
  }

  private async persistFiles(): Promise<void> {
    const payload: ManifestEntry[] = [...this.manifest.values()];
    // Task 1683d: a swallowed failure here silently desyncs the pin state —
    // the row shows "available offline" but a relaunch (or a purge-then-
    // relaunch) finds no manifest and drops the local copy. Never throw (the
    // pin flow must not break), but leave a trace with the entry count so the
    // failure is observable in diagnostics.
    try {
      await SecureStore.setItemAsync(OFFLINE_KEY, JSON.stringify(payload));
    } catch (err) {
      recordRuntimeTrace('offline.manifest.persist_failed', {
        key: OFFLINE_KEY,
        entries: payload.length,
        error: err instanceof Error ? err.message : String(err),
      });
    }
  }

  private async persistFolders(): Promise<void> {
    try {
      await SecureStore.setItemAsync(OFFLINE_FOLDERS_KEY, JSON.stringify([...this.folders]));
    } catch (err) {
      recordRuntimeTrace('offline.manifest.persist_failed', {
        key: OFFLINE_FOLDERS_KEY,
        folders: this.folders.size,
        error: err instanceof Error ? err.message : String(err),
      });
    }
  }

  /** Test seam. */
  __snapshotForTest(): { statuses: Record<string, OfflineStatus>; folders: string[] } {
    return {
      statuses: Object.fromEntries(this.status),
      folders: [...this.folders],
    };
  }

  /**
   * "Clear offline files" from the cache page: cancel every in-flight download
   * (each job still releases its own slot, so `activeCount` stays right), drop
   * the queue, the manifest and the pins, and delete the blobs. A job that
   * finishes after this sees a newer generation and writes nothing.
   */
  async clearAll(): Promise<void> {
    this.generation += 1;
    const cancellations = [...this.cancelWaiters].map((fn) => Promise.resolve(fn()));
    this.queue = [];
    this.status.clear();
    this.manifest.clear();
    this.folders.clear();
    // A resumable owns its destination until pause settles. Deleting first can
    // race a late write that recreates bytes after Clear has returned.
    await Promise.allSettled(cancellations);
    await FileSystem.deleteAsync(OFFLINE_DIR, { idempotent: true }).catch(() => {});
    await Promise.allSettled([
      SecureStore.deleteItemAsync(OFFLINE_KEY),
      SecureStore.deleteItemAsync(OFFLINE_FOLDERS_KEY),
    ]);
    this.emit();
  }

  /**
   * Sign-out purge (task 1683d, ora-2 ruling): forget the persisted offline
   * state — both SecureStore manifest keys and every in-memory map/queue — so
   * the NEXT account starts with an empty offline set. The pinned blobs under
   * `offline/` are deleted by the sweep itself (account-cleanup.ts); this
   * clears the state that would re-list them. Never throws.
   */
  async clearPersistedOfflineState(): Promise<void> {
    await Promise.allSettled([
      SecureStore.deleteItemAsync(OFFLINE_KEY),
      SecureStore.deleteItemAsync(OFFLINE_FOLDERS_KEY),
    ]);
    this.status.clear();
    this.manifest.clear();
    this.folders.clear();
    this.queue = [];
    this.activeCount = 0;
    this.emit();
  }
}

export const offlineManager = new OfflineManager();
export type { PersistedManifest };
