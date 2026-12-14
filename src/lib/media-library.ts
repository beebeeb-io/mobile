/**
 * media-library — the Photos tab's rows: the server's media listing, kept in
 * the vault mirror (fix-all 2026-12-14, M2).
 *
 * Before: the Photos tab loaded the WHOLE account (GET /files/index, 341,379
 * rows for 40,533 media on the account that failed), threw everything away
 * when the last read of that one body failed, kept nothing, and Retry
 * downloaded it all again.
 *
 * Now:
 *   - only media rows are read (GET /files/media), newest first;
 *   - in pages when the server has the paged form (`limit` + `cursor`): one
 *     page is one request, a failed page is asked again alone, and the cursor
 *     is stored, so a kill or a relaunch continues where the walk was;
 *   - from a server without the paged form the same request streams every
 *     row in one body; rows are stored as they arrive, so what was received
 *     before a dropped connection is kept and shown;
 *   - rows go straight into the mirror; the first rows are on screen while
 *     the rest still loads; the next launch shows the stored listing at once;
 *   - after the first walk the listing is kept current from sync ops (a
 *     deleted file leaves, this device's own uploads arrive, a rename or a new
 *     thumbnail is patched), so it is not downloaded again on every focus. It
 *     is walked again when it is marked stale (a file of unknown kind arrived
 *     in numbers), on pull-to-refresh, when sync is not keeping it current,
 *     and once a day.
 */

import type { FileEntry, MediaListingRead, SyncNode, SyncOp } from './api';
import { failureBackoffMs } from './failure-backoff';
import {
  SNAPSHOT_MAX_BUSY_WAITS,
  SNAPSHOT_MAX_RETRY_AFTER_MS,
  SNAPSHOT_PAGE_LIMIT,
  SNAPSHOT_PAGE_RETRY_MS,
} from './snapshot-walk';
import type { MediaState, VaultMirror } from './vault-mirror';

/** The first request is small so the first screen is quick; the rest are the server's maximum. */
export const MEDIA_FIRST_PAGE_ROWS = 1_000;
export const MEDIA_PAGE_ROWS = SNAPSHOT_PAGE_LIMIT;
/** How old a complete listing may be when sync is not keeping it current. */
export const MEDIA_REVALIDATE_MS = 5 * 60_000;
/** How old it may be when sync IS keeping it current. */
export const MEDIA_MAX_AGE_MS = 24 * 60 * 60_000;
/** Sync counts as keeping the listing current for this long after its last sign of life. */
export const MEDIA_SYNC_CURRENT_MS = 3 * 60_000;
/** A stored walk is continued when it is younger than this. */
export const MEDIA_WALK_RESUME_MS = 6 * 60 * 60_000;
/** Subscribers hear about arriving rows at most this often during a walk. */
export const MEDIA_NOTIFY_INTERVAL_MS = 2_500;
/** New files of unknown kind looked up one by one, up to this many per burst; beyond it the listing is walked again. */
export const MEDIA_CLASSIFY_FETCH_LIMIT = 25;
/** After a walk failed for good: wait this long (doubling, up to the cap) before an unforced load tries again. */
const WALK_FAILURE_BACKOFF = { baseMs: 30_000, maxMs: 5 * 60_000 };
const ROWS_PER_READ = 4_000;

export interface MediaLibrarySnapshot {
  rows: FileEntry[];
  /** True when the listing is whole (some walk reached its end). */
  complete: boolean;
  /** True while a walk is running. */
  loading: boolean;
  /** Why the last walk stopped, when it did not reach its end. Cleared by a walk that does. */
  error: unknown | null;
}

export interface MediaLibraryStatus {
  rows: number;
  complete: boolean;
  loading: boolean;
  error: unknown | null;
}

export interface MediaLibraryDeps {
  mirror: () => VaultMirror | null;
  readListing: (
    cursor: string | null,
    limit: number,
    onRows: (rowsJson: string, count: number) => Promise<void>,
  ) => Promise<MediaListingRead>;
  /** `is_media` for ids this device uploaded itself; ids it does not know are absent. */
  classifyOwn: (fileIds: string[]) => Promise<Map<string, boolean>>;
  /** One file row by id (`is_media` included); rejects with status 404 when gone. */
  fetchFile: (id: string) => Promise<FileEntry>;
  now: () => number;
  sleep: (ms: number) => Promise<void>;
  random?: () => number;
}

/** A folder of the tree, as far as source membership needs it. */
export interface MediaFolderRow {
  id: string;
  parent_id: string | null;
  name_encrypted: string;
  is_folder: true;
}

interface Session {
  mirror: VaultMirror;
  folders: { seq: number; rows: MediaFolderRow[] } | null;
  walk: Promise<void> | null;
  error: unknown | null;
  failures: number;
  nextAttemptAt: number;
  syncCurrentAt: number | null;
  staleDuringWalk: boolean;
  lastNotifyAt: number;
  firstRows: { promise: Promise<void>; resolve: () => void } | null;
  cache: { revision: number; rows: FileEntry[] } | null;
  pendingCreates: Set<string>;
  classifyTimer: ReturnType<typeof setTimeout> | null;
}

function statusOf(err: unknown): number | null {
  const status = (err as { status?: unknown } | null)?.status;
  return typeof status === 'number' ? status : null;
}

function isFatal(err: unknown): boolean {
  const status = statusOf(err);
  if ((err as { name?: unknown } | null)?.name === 'StaleAccountError') return true;
  return status === 401 || status === 403 || status === 409;
}

function jittered(ms: number, random: () => number): number {
  return Math.max(1, Math.floor(ms * (0.8 + random() * 0.4)));
}

/** A tree node as a listing row, for a file this device knows is media. */
function listingRowFromNode(node: SyncNode, nowIso: string): FileEntry {
  return {
    id: node.id,
    name_encrypted: node.name_encrypted,
    parent_id: node.parent_id ?? null,
    size_bytes: node.size_bytes,
    is_folder: false,
    is_uploading: node.is_uploading,
    is_starred: node.is_starred,
    is_media: true,
    has_thumbnail: node.has_thumbnail,
    chunk_count: node.chunk_count ?? 1,
    version_number: node.version_number,
    storage_pool_id: node.storage_pool_id ?? null,
    created_at: node.created_at ?? nowIso,
    updated_at: node.updated_at ?? nowIso,
    has_preview: node.has_preview,
    preview_format: node.preview_format,
    preview_px: node.preview_px,
    preview_bytes: node.preview_bytes,
    file_request_id: node.file_request_id,
    sender_ephemeral_pubkey: node.sender_ephemeral_pubkey,
    wrapped_content_key: node.wrapped_content_key,
  };
}

export function createMediaLibrary(deps: MediaLibraryDeps) {
  const random = deps.random ?? Math.random;
  let session: Session | null = null;
  const listeners = new Set<() => void>();

  function sessionFor(mirror: VaultMirror): Session {
    if (session && session.mirror === mirror) return session;
    if (session?.classifyTimer) clearTimeout(session.classifyTimer);
    session = {
      mirror,
      walk: null,
      error: null,
      failures: 0,
      nextAttemptAt: 0,
      syncCurrentAt: null,
      folders: null,
      staleDuringWalk: false,
      lastNotifyAt: 0,
      firstRows: null,
      cache: null,
      pendingCreates: new Set(),
      classifyTimer: null,
    };
    return session;
  }

  function current(): Session | null {
    const mirror = deps.mirror();
    if (!mirror || mirror.isClosed) return null;
    return sessionFor(mirror);
  }

  function notify(): void {
    for (const listener of [...listeners]) {
      try {
        listener();
      } catch {
        // A listener never breaks a walk.
      }
    }
  }

  function notifyRows(s: Session, force = false): void {
    if (s.firstRows) {
      s.firstRows.resolve();
      s.firstRows = null;
    }
    const now = deps.now();
    if (!force && now - s.lastNotifyAt < MEDIA_NOTIFY_INTERVAL_MS) return;
    s.lastNotifyAt = now;
    notify();
  }

  function keptCurrentBySync(s: Session): boolean {
    return s.syncCurrentAt !== null && deps.now() - s.syncCurrentAt < MEDIA_SYNC_CURRENT_MS;
  }

  function isStale(s: Session, state: MediaState): boolean {
    if (!state.complete || state.fetchedAt === null) return true;
    // Marked stale (`markMediaStale`): whatever sync says, it is walked again.
    if (state.fetchedAt === 0) return true;
    const age = deps.now() - state.fetchedAt;
    if (age >= MEDIA_MAX_AGE_MS) return true;
    if (keptCurrentBySync(s)) return false;
    return age >= MEDIA_REVALIDATE_MS;
  }

  async function runWalk(s: Session): Promise<void> {
    const mirror = s.mirror;
    const stored = mirror.mediaState().walk;
    const resumable =
      stored !== null && stored.cursor !== null && deps.now() - stored.startedAt < MEDIA_WALK_RESUME_MS;
    let cursor: string | null = resumable && stored ? stored.cursor : null;
    if (!resumable) mirror.beginMediaWalk(deps.now());
    let first = !resumable;
    let failures = 0;
    let busyWaits = 0;
    for (;;) {
      if (mirror.isClosed) return;
      try {
        const read = await deps.readListing(cursor, first ? MEDIA_FIRST_PAGE_ROWS : MEDIA_PAGE_ROWS, async (rowsJson) => {
          await mirror.ingestMediaRows(rowsJson);
          notifyRows(s);
        });
        failures = 0;
        busyWaits = 0;
        first = false;
        // A server without the paged form: this one body was the whole listing.
        if (read.nextCursor === undefined) break;
        mirror.setMediaWalkCursor(read.nextCursor, read.version);
        if (read.nextCursor === null) break;
        cursor = read.nextCursor;
      } catch (err) {
        if (mirror.isClosed) return;
        if (isFatal(err)) throw err;
        const status = statusOf(err);
        if (status === 400 && cursor !== null) {
          // The cursor was refused: start over (rows already stored stay until the walk ends).
          cursor = null;
          first = true;
          mirror.beginMediaWalk(deps.now());
          continue;
        }
        if (status === 429) {
          busyWaits += 1;
          if (busyWaits > SNAPSHOT_MAX_BUSY_WAITS) throw err;
          const asked = (err as { retryAfterSeconds?: unknown }).retryAfterSeconds;
          const seconds = typeof asked === 'number' && asked > 0 ? asked : 5;
          await deps.sleep(jittered(Math.min(seconds * 1_000, SNAPSHOT_MAX_RETRY_AFTER_MS), random));
          continue;
        }
        // No answer, a 5xx, or a body that broke off. Rows that arrived are stored;
        // the same request is made again (a paged one from its cursor).
        if (failures >= SNAPSHOT_PAGE_RETRY_MS.length) throw err;
        await deps.sleep(jittered(SNAPSHOT_PAGE_RETRY_MS[failures], random));
        failures += 1;
      }
    }
    if (mirror.isClosed) return;
    mirror.finishMediaWalk(deps.now());
    if (s.staleDuringWalk) {
      // A file of unknown kind arrived while pages were being read: it may sit
      // behind the cursor. One more walk, later.
      s.staleDuringWalk = false;
      mirror.markMediaStale();
    }
  }

  function startWalk(s: Session): Promise<void> {
    if (s.walk) return s.walk;
    let resolveFirst!: () => void;
    const firstRows = { promise: new Promise<void>((resolve) => { resolveFirst = resolve; }), resolve: () => resolveFirst() };
    s.firstRows = firstRows;
    const walk = runWalk(s)
      .then(
        () => {
          s.error = null;
          s.failures = 0;
          s.nextAttemptAt = 0;
        },
        (err) => {
          s.error = err;
          s.failures += 1;
          s.nextAttemptAt = deps.now() + failureBackoffMs(s.failures, err, WALK_FAILURE_BACKOFF);
        },
      )
      .finally(() => {
        if (s.walk === walk) s.walk = null;
        firstRows.resolve();
        if (s.firstRows === firstRows) s.firstRows = null;
        notifyRows(s, true);
      });
    s.walk = walk;
    return walk;
  }

  async function readRows(s: Session): Promise<FileEntry[]> {
    const mirror = s.mirror;
    const revision = mirror.mediaChangeCount;
    if (s.cache && s.cache.revision === revision) return s.cache.rows;
    const rows: FileEntry[] = [];
    let after: { createdAt: string; id: string } | undefined;
    for (;;) {
      const page = mirror.mediaRowsPage(ROWS_PER_READ, after);
      for (const row of page) rows.push(row);
      if (page.length < ROWS_PER_READ) break;
      const last = page[page.length - 1];
      after = { createdAt: last.created_at ?? '', id: last.id };
      // Let a tap or a frame through between slices of a large listing.
      await new Promise<void>((resolve) => setTimeout(resolve, 0));
      if (mirror.isClosed) return rows;
    }
    // Rows that arrived while this read ran make it out of date at once; only a
    // read that saw a settled listing is kept.
    if (mirror.mediaChangeCount === revision) s.cache = { revision, rows };
    return rows;
  }

  /**
   * The listing for the screen. Starts a walk when one is due, waits for the
   * first rows when there are none yet (and for the whole walk when `force`),
   * and returns what the mirror holds. Rejects only when there is nothing to
   * show and the walk failed. Returns null when there is no mirror (the caller
   * uses the original whole-index path).
   */
  async function load(options: { force?: boolean } = {}): Promise<MediaLibrarySnapshot | null> {
    const s = current();
    if (!s) return null;
    const state = s.mirror.mediaState();
    const due = options.force || isStale(s, state);
    if (due && !s.walk && (options.force || deps.now() >= s.nextAttemptAt)) void startWalk(s);
    if (s.walk) {
      if (options.force) await s.walk;
      else if (state.rows === 0 && s.firstRows) await s.firstRows.promise;
    }
    if (s.mirror.isClosed) return null;
    const rows = await readRows(s);
    if (rows.length === 0 && s.error && !s.walk) throw s.error;
    const after = s.mirror.isClosed ? state : s.mirror.mediaState();
    return { rows, complete: after.complete, loading: s.walk !== null, error: s.error };
  }

  function status(): MediaLibraryStatus | null {
    const s = current();
    if (!s) return null;
    try {
      const state = s.mirror.mediaState();
      return { rows: state.rows, complete: state.complete, loading: s.walk !== null, error: s.error };
    } catch {
      return null;
    }
  }

  /**
   * The account's folders (not trashed), for source membership. Null until the
   * sync tree is whole on disk: before that nobody knows the folder tree.
   */
  function folderRows(): MediaFolderRow[] | null {
    const s = current();
    if (!s) return null;
    try {
      const tree = s.mirror.treeState();
      if (!tree.complete) return null;
      if (s.folders && s.folders.seq === tree.seq) return s.folders.rows;
      const rows = s.mirror.folderRows();
      s.folders = { seq: tree.seq, rows };
      return rows;
    } catch {
      return null;
    }
  }

  /** The sync tree became whole (or changed shape): screens that filter by folder read again. */
  function noteTreeReady(): void {
    const s = current();
    if (!s) return;
    s.folders = null;
    notifyRows(s, true);
  }

  function subscribe(listener: () => void): () => void {
    listeners.add(listener);
    return () => {
      listeners.delete(listener);
    };
  }

  /** Sync showed a sign of life (stream open, a catch-up): ops are keeping the listing current. */
  function noteSyncCurrent(): void {
    const s = current();
    if (s) s.syncCurrentAt = deps.now();
  }

  /** Sync stopped keeping things current (stream lost): fall back to revalidating by age. */
  function noteSyncLost(): void {
    const s = current();
    if (s) s.syncCurrentAt = null;
  }

  function markStale(s: Session): void {
    if (s.walk) s.staleDuringWalk = true;
    else s.mirror.markMediaStale();
  }

  async function classifyPending(s: Session): Promise<void> {
    const ids = [...s.pendingCreates];
    s.pendingCreates.clear();
    if (ids.length === 0 || s.mirror.isClosed) return;
    const nowIso = new Date(deps.now()).toISOString();
    let known: Map<string, boolean>;
    try {
      known = await deps.classifyOwn(ids);
    } catch {
      known = new Map();
    }
    if (s.mirror.isClosed) return;
    const unknown: string[] = [];
    let added = false;
    for (const id of ids) {
      const isMedia = known.get(id);
      if (isMedia === undefined) {
        unknown.push(id);
        continue;
      }
      if (!isMedia) continue;
      const node = s.mirror.getNode(id);
      if (node && !node.is_folder && !node.is_trashed) {
        added = s.mirror.putMediaRowIfAbsent(listingRowFromNode(node, nowIso)) || added;
      }
    }
    if (unknown.length > MEDIA_CLASSIFY_FETCH_LIMIT) {
      markStale(s);
    } else {
      for (const id of unknown) {
        if (s.mirror.isClosed) return;
        try {
          const row = await deps.fetchFile(id);
          if (s.mirror.isClosed) return;
          if (row.is_media === true && !row.is_folder) {
            s.mirror.putMediaRow(row);
            added = true;
          }
        } catch (err) {
          // Gone again: nothing to list. Anything else: let a walk find out.
          if (statusOf(err) !== 404) markStale(s);
        }
      }
    }
    if (added) notifyRows(s, true);
  }

  /** Every remote sync op the client applied, in order. Cheap and never throws. */
  function noteRemoteOp(op: SyncOp): void {
    const s = current();
    if (!s) return;
    const payload = op.payload ?? {};
    const id = typeof payload.id === 'string' ? payload.id : null;
    if (!id) return;
    try {
      switch (op.op_type) {
        case 'file_create':
          s.pendingCreates.add(id);
          if (!s.classifyTimer) {
            s.classifyTimer = setTimeout(() => {
              s.classifyTimer = null;
              void classifyPending(s).catch(() => {});
            }, 400);
          }
          break;
        case 'file_update': {
          const fields: Partial<FileEntry> = {};
          if (typeof payload.size_bytes === 'number') fields.size_bytes = payload.size_bytes;
          if (typeof payload.has_thumbnail === 'boolean') fields.has_thumbnail = payload.has_thumbnail;
          if (typeof payload.version_number === 'number') fields.version_number = payload.version_number;
          if (typeof payload.has_preview === 'boolean') fields.has_preview = payload.has_preview;
          if ('preview_format' in payload) fields.preview_format = payload.preview_format as FileEntry['preview_format'];
          if ('preview_px' in payload) fields.preview_px = payload.preview_px as number | null;
          if ('preview_bytes' in payload) fields.preview_bytes = payload.preview_bytes as number | null;
          if (Object.keys(fields).length > 0) s.mirror.patchMediaRow(id, fields);
          break;
        }
        case 'file_rename':
          if (typeof payload.new_name_encrypted === 'string') {
            s.mirror.patchMediaRow(id, { name_encrypted: payload.new_name_encrypted });
          }
          break;
        case 'file_move':
          s.mirror.patchMediaRow(id, { parent_id: (payload.new_parent_id as string | null | undefined) ?? null });
          break;
        case 'file_restore':
          // The restored rows are not in the listing and the op carries none of them.
          markStale(s);
          break;
        default:
          break;
      }
    } catch {
      // The mirror closed under us (sign-out).
    }
  }

  /** Files went to the Trash or were deleted (here or on another device). */
  function noteFilesDeleted(ids: string[]): void {
    const s = current();
    if (!s || ids.length === 0) return;
    try {
      const before = s.mirror.mediaChangeCount;
      s.mirror.removeMedia(ids);
      if (s.mirror.mediaChangeCount !== before) notifyRows(s, true);
    } catch {
      // closed
    }
  }

  /** A file this device just uploaded and knows to be media: list it now. */
  function noteOwnMediaUpload(row: FileEntry): void {
    const s = current();
    if (!s) return;
    try {
      if (s.mirror.putMediaRowIfAbsent({ ...row, is_media: true })) notifyRows(s, true);
    } catch {
      // closed
    }
  }

  /** Test seam: wait for the walk and the classification in flight. */
  async function settled(): Promise<void> {
    const s = session;
    if (!s) return;
    if (s.walk) await s.walk;
    if (s.classifyTimer) {
      clearTimeout(s.classifyTimer);
      s.classifyTimer = null;
      await classifyPending(s);
    }
  }

  return {
    load,
    status,
    folderRows,
    noteTreeReady,
    subscribe,
    noteSyncCurrent,
    noteSyncLost,
    noteRemoteOp,
    noteFilesDeleted,
    noteOwnMediaUpload,
    settled,
  };
}

export type MediaLibrary = ReturnType<typeof createMediaLibrary>;

// ---------------------------------------------------------------------------
// The app's instance. Installed by the app shell (media-library-app.ts), so
// that this module, and the modules that only ASK for the library, import
// nothing from api.ts. Not installed (web, unit tests of the original path):
// callers use the whole-index path they always had.
// ---------------------------------------------------------------------------

let installed: MediaLibrary | null = null;

export function installMediaLibrary(library: MediaLibrary | null): void {
  installed = library;
}

/** The installed library when the signed-in account has a mirror right now, else null. */
export function activeMediaLibrary(): MediaLibrary | null {
  if (!installed) return null;
  return installed.status() !== null ? installed : null;
}
