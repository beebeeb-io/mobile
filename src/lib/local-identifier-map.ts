/**
 * Local identifier map — task 0552.
 *
 * Maps `file_id → iOS PHAsset.localIdentifier` for the authenticated user so
 * the photo grid can short-circuit thumbnail rendering: if a file's
 * `localIdentifier` is still resolvable in PhotoKit, we render directly from
 * the OS-level cached image and skip the encrypted-blob download entirely.
 *
 * - **Loaded once after auth**, then persisted to disk so the map survives
 *   restart (refreshing only after each successful `photoBackupMark()`).
 * - **Single-shot fetch.** At ~80 bytes/row for typical PHAsset identifiers
 *   even a 100k-photo vault stays under 8 MB — pagination buys us nothing
 *   except complexity. The endpoint is rate-limited at the file-routes tier
 *   (1k req/60s/user); we refresh on event boundaries, not on demand.
 * - **Android-safe.** This module is iOS-targeted. On Android the map is
 *   empty (PHAsset doesn't exist) and `getLocalIdentifier` always returns
 *   null, which is exactly the behaviour we want — Android falls through to
 *   the encrypted-thumbnail path unchanged.
 */

import * as FileSystem from 'expo-file-system/legacy';
import { accountEpoch, isCurrentAccountEpoch, type AccountEpoch } from './account-epoch';
import { fetchPhotoBackupIdentifierMap, photoBackupClearAssociation } from './api';
import { notePlaintextPathCreated } from './plaintext-storage';
import { readBoundedCacheFile } from './bounded-read';
import {
  filterIdsWithCachedThumbnails,
  invalidateCachedThumbnail,
  invalidateCachedThumbnails,
} from './thumbnail-cache';
import { invalidateInMemoryThumbCache } from './thumbnail';
import { onAssociationCleared } from './thumbnail-events';
import { failureBackoffMs } from './failure-backoff';

let ThumbnailServiceNative: {
  setLocalIdentifierMap?: (map: Record<string, string>) => Promise<void>;
  removeLocalIdentifier?: (fileId: string) => Promise<void>;
} | null = null;
try {
  // eslint-disable-next-line @typescript-eslint/no-require-imports
  const mod = require('expo-modules-core');
  ThumbnailServiceNative = mod.requireOptionalNativeModule?.('ThumbnailService') ?? null;
} catch {
  ThumbnailServiceNative = null;
}

type MapChangeListener = (changedFileId: string) => void;
const mapChangeListeners = new Set<MapChangeListener>();

export function onLocalMapChanged(listener: MapChangeListener): () => void {
  mapChangeListeners.add(listener);
  return () => {
    mapChangeListeners.delete(listener);
  };
}

function emitMapChanged(fileId: string): void {
  for (const listener of mapChangeListeners) {
    try {
      listener(fileId);
    } catch (err) {
      console.warn('[local-identifier-map] listener threw', err);
    }
  }
}

const STORAGE_FILE = `${FileSystem.documentDirectory ?? ''}local-id-map.json`;

interface PersistedMap {
  /** ISO timestamp when the map was last fetched from the server. */
  fetched_at: string;
  /** file_id (UUID) → PHAsset.localIdentifier */
  identifiers: Record<string, string>;
}

let inMemoryMap: Record<string, string> = {};
let isReady = false;
let inflightFetch: Promise<void> | null = null;

// fixall C2 (2026-12-14): iOS 262 asked for the map three times in five
// seconds (app start, the Photos tab, a second mount) while every answer was
// cut off mid-body. After a failed refresh no request starts before
// `refreshNotBefore`: 30 s, doubling per consecutive failure up to 5 minutes,
// never shorter than a 429's Retry-After. The map already loaded keeps
// answering. A success, and sign-out, end the wait.
export const IDENTIFIER_MAP_FAILURE_BACKOFF_MS = 30_000;
export const IDENTIFIER_MAP_FAILURE_BACKOFF_MAX_MS = 5 * 60_000;
let refreshFailures = 0;
let refreshNotBefore = 0;
/** Bumped at sign-out, so a refresh that settles after it leaves no backoff
 *  behind for the next account. */
let refreshGeneration = 0;

/** Quick synchronous lookup once the map has been hydrated. */
export function getLocalIdentifier(fileId: string): string | null {
  if (!isReady) return null;
  return inMemoryMap[fileId] ?? null;
}

/** Returns the currently-known map size — useful for diagnostics. */
export function getLocalIdentifierMapSize(): number {
  return Object.keys(inMemoryMap).length;
}

/**
 * Whether the map is hydrated (either from disk or from a successful fetch).
 * Callers that need to wait for it should `await refreshLocalIdentifierMap()`.
 */
export function isLocalIdentifierMapReady(): boolean {
  return isReady;
}

/**
 * Hydrate the map at app launch.
 *
 * Behaviour:
 *  1. Read the disk cache so the photo grid has an immediate answer on cold
 *     start (PhotoKit decisions block render, so a stale-but-present map is
 *     strictly better than a network round-trip on every launch).
 *  2. Kick off a fresh fetch in the background. Returns the disk hydration
 *     promise — the network refresh is fire-and-forget.
 */
let associationListenerRegistered = false;

export async function initLocalIdentifierMap(): Promise<void> {
  await loadFromDisk();
  if (!associationListenerRegistered) {
    onAssociationCleared(({ fileId }) => {
      void removeLocalIdentifier(fileId);
    });
    associationListenerRegistered = true;
  }
  // Fire and forget — never block app startup on this.
  void refreshLocalIdentifierMap();
}

/**
 * Fetch the latest map from the server, persist it, and atomically swap the
 * in-memory copy. Coalesces concurrent callers onto the same inflight promise
 * so we never issue duplicate requests when the grid scrolls fast.
 */
export async function refreshLocalIdentifierMap(): Promise<void> {
  if (inflightFetch) return inflightFetch;
  if (Date.now() < refreshNotBefore) return;
  const generation = refreshGeneration;
  inflightFetch = (async () => {
    const epoch = accountEpoch();
    try {
      const next = await fetchPhotoBackupIdentifierMap();
      if (generation === refreshGeneration) {
        refreshFailures = 0;
        refreshNotBefore = 0;
      }
      // Files that are NEWLY PhotoKit-backed (weren't in the map before, are
      // now) probably have a poisoned encrypted-blob cache from before the
      // PhotoKit short-circuit landed. Drop those cache entries so the
      // PhotoKit path can take over on the next render. Best-effort, async.
      const previouslyKnown = new Set(Object.keys(inMemoryMap));
      const newlyKnown = Object.keys(next).filter((id) => !previouslyKnown.has(id));
      inMemoryMap = next;
      isReady = true;
      await saveToDisk({ fetched_at: new Date().toISOString(), identifiers: next });
      // Fire invalidation in the background — never block the refresh.
      // Drop both the on-disk cache AND the in-memory map so the next
      // render re-stats and pulls from PhotoKit.
      for (const id of newlyKnown) invalidateInMemoryThumbCache(id);
      // ir-13 — after sign-in every server id is "new"; only ids the thumbnail
      // index holds a variant for have anything to delete (none right after
      // the sign-out purge), and the bulk call runs in bounded chunks.
      void filterIdsWithCachedThumbnails(newlyKnown)
        .then((cached) => invalidateCachedThumbnails(cached))
        .catch((err) => console.warn('[local-identifier-map] cache invalidation failed', err));
      if (ThumbnailServiceNative?.setLocalIdentifierMap) {
        await ThumbnailServiceNative.setLocalIdentifierMap(next).catch((err) => {
          console.warn('[local-identifier-map] native sync failed', err);
        });
      }
    } catch (err) {
      // Network failure or a response cut mid-body — keep the disk cache and
      // add what this device's own backup database knows, so the PhotoKit
      // shortcut does not depend on this one request. A file_id neither
      // source knows falls through to the encrypted-blob path.
      console.warn('[local-identifier-map] refresh failed', err);
      if (generation === refreshGeneration) {
        refreshFailures += 1;
        refreshNotBefore =
          Date.now() +
          failureBackoffMs(refreshFailures, err, {
            baseMs: IDENTIFIER_MAP_FAILURE_BACKOFF_MS,
            maxMs: IDENTIFIER_MAP_FAILURE_BACKOFF_MAX_MS,
          });
      }
      await seedFromLocalBackupDatabase(epoch);
    } finally {
      inflightFetch = null;
    }
  })();
  return inflightFetch;
}

/**
 * One delayed retry of the local fallback (fixall M4 review): at cold launch
 * the backup database cannot be opened until the manifest open gate is
 * registered, so `getRemoteToLocalMap` can throw while the identifiers GET
 * fails at the same moment, and nothing else would ask again until the next
 * unlock or launch. Exactly one timer at a time, and the retry itself never
 * schedules another: no loop. A later failed refresh may arm it again.
 */
export const LOCAL_FALLBACK_RETRY_MS = 20_000;
let localFallbackRetry: ReturnType<typeof setTimeout> | null = null;

function cancelLocalFallbackRetry(): void {
  if (localFallbackRetry !== null) {
    clearTimeout(localFallbackRetry);
    localFallbackRetry = null;
  }
}

/**
 * The fallback for a failed server fetch: `backup_assets` holds file id →
 * PHAsset identifier for everything this device backed up. Nothing is written
 * if the account changed while the database was read. An unreadable database
 * arms the single delayed retry above (`mayRetry`).
 */
async function seedFromLocalBackupDatabase(epoch: AccountEpoch, mayRetry = true): Promise<void> {
  try {
    const { getRemoteToLocalMap } = await import('../services/BackupDatabase');
    const local = await getRemoteToLocalMap();
    if (local.size === 0 || !isCurrentAccountEpoch(epoch)) return;
    await seedLocalIdentifierMap(Object.fromEntries(local));
  } catch (err) {
    console.warn('[local-identifier-map] local fallback failed', err);
    if (mayRetry && localFallbackRetry === null && isCurrentAccountEpoch(epoch)) {
      localFallbackRetry = setTimeout(() => {
        localFallbackRetry = null;
        if (isCurrentAccountEpoch(epoch)) void seedFromLocalBackupDatabase(epoch, false);
      }, LOCAL_FALLBACK_RETRY_MS);
    }
  }
}

/**
 * Seed the native worker's localIdentifier map directly from LOCAL data
 * (e.g. the `backup_assets` remote→local map) WITHOUT a server round-trip.
 *
 * Why this exists: the thumbnail repair worker resolves each
 * file's PHAsset.localIdentifier from the native map. That map was historically
 * only ever populated from the server endpoint via `refreshLocalIdentifierMap()`,
 * but the sole writer of that server table (`photoBackupMark`) has had no runtime
 * callers since the native backup engine landed (task 0631) — so the server map
 * is empty and every repair failed with 404 "no local identifier mapping" →
 * permanent fail. Seeding the native map from the SAME local source the
 * eligibility filter uses makes the worker and the eligibility set agree by
 * construction (task 0883).
 *
 * Merges into the in-memory + on-disk map, then pushes the FULL merged map to
 * the native module (native `setLocalIdentifierMap` replaces wholesale).
 */
export async function seedLocalIdentifierMap(entries: Record<string, string>): Promise<void> {
  inMemoryMap = { ...inMemoryMap, ...entries };
  isReady = true;
  await saveToDisk({ fetched_at: new Date().toISOString(), identifiers: { ...inMemoryMap } });
  if (ThumbnailServiceNative?.setLocalIdentifierMap) {
    await ThumbnailServiceNative.setLocalIdentifierMap({ ...inMemoryMap }).catch((err) => {
      console.warn('[local-identifier-map] native seed failed', err);
    });
  }
}

/**
 * Remove a single fileId from the local-identifier map. Triggered when the
 * native `ThumbnailService` emits `onAssociationCleared` (which fires after a
 * PhotoKit `requestImage` returns PHPhotosErrorDomain code 3164, "asset not
 * found").
 *
 * Effects:
 *  1. Drops the entry from the in-memory map AND the persisted disk copy.
 *  2. Invalidates both the in-memory thumbnail cache and the on-disk one so
 *     the next render re-resolves via the remote path.
 *  3. Fires `onLocalMapChanged` so other listeners (the native side, primarily)
 *     can purge their state too.
 *  4. Calls the server's `/clear-association` endpoint so the server-side
 *     `user_local_identifiers` row for THIS device is deleted (the Plan A
 *     migration re-keys the table to `(user_id, device_id, file_id)`).
 */
export async function removeLocalIdentifier(fileId: string): Promise<void> {
  if (!(fileId in inMemoryMap)) return;
  delete inMemoryMap[fileId];
  await saveToDisk({
    fetched_at: new Date().toISOString(),
    identifiers: { ...inMemoryMap },
  });
  invalidateInMemoryThumbCache(fileId);
  void invalidateCachedThumbnail(fileId).catch((err) => {
    console.warn('[local-identifier-map] cache invalidation failed', err);
  });
  emitMapChanged(fileId);
  if (ThumbnailServiceNative?.removeLocalIdentifier) {
    await ThumbnailServiceNative.removeLocalIdentifier(fileId).catch((err) => {
      console.warn('[local-identifier-map] native removeLocalIdentifier failed', err);
    });
  }
  try {
    await photoBackupClearAssociation(fileId);
  } catch (err) {
    // Best-effort: a transient network failure here just means the server
    // row stays until the next time the user opens this file. The local
    // map is the truth for render-path purposes.
    console.warn('[local-identifier-map] clear-association POST failed', err);
  }
}

/**
 * Clear the map (sign-out hygiene).
 */
export async function clearLocalIdentifierMap(): Promise<void> {
  cancelLocalFallbackRetry();
  inMemoryMap = {};
  isReady = false;
  refreshGeneration += 1;
  refreshFailures = 0;
  refreshNotBefore = 0;
  try {
    await FileSystem.deleteAsync(STORAGE_FILE, { idempotent: true });
  } catch {
    // best-effort
  }
  if (ThumbnailServiceNative?.setLocalIdentifierMap) {
    await ThumbnailServiceNative.setLocalIdentifierMap({}).catch(() => {});
  }
}

async function loadFromDisk(): Promise<void> {
  try {
    const raw = await readBoundedCacheFile(STORAGE_FILE); // ir-16: over-limit file is deleted, read as empty
    if (raw === null) return;
    const parsed = JSON.parse(raw) as PersistedMap;
    if (parsed && typeof parsed === 'object' && parsed.identifiers && typeof parsed.identifiers === 'object') {
      inMemoryMap = parsed.identifiers;
      isReady = true;
    }
  } catch (err) {
    console.warn('[local-identifier-map] disk load failed', err);
  }
}

async function saveToDisk(payload: PersistedMap): Promise<void> {
  try {
    await FileSystem.writeAsStringAsync(STORAGE_FILE, JSON.stringify(payload));
    notePlaintextPathCreated();
  } catch (err) {
    console.warn('[local-identifier-map] disk save failed', err);
  }
}
