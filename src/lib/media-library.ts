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
/**
 * While a walk runs the screen shows the newest rows (they arrive first) and a
 * count that moves; the whole listing is read from disk once, when the walk
 * ends. Re-reading and re-rendering a 40,000-row grid on every page would cost
 * more than the walk itself.
 */
/** How often the count alone is reported during a walk. */
export const MEDIA_STATUS_NOTIFY_MS = 1_500;
/**
 * Row changes that come from sync ops (a delete, an upload) are reported at
 * most this often: the pace the Photos tab already re-reads at while a backup
 * runs (photo-refresh.ts BACKUP_REFRESH_INTERVAL_MS).
 */
export const MEDIA_OPS_NOTIFY_MS = 15_000;

/** `rows`: the listing's rows changed, read them again. `status`: only its state or count did. */
export type MediaLibraryChange = 'rows' | 'status';
/** New files of unknown kind looked up one by one, up to this many per burst; beyond it the listing is walked again. */
export const MEDIA_CLASSIFY_FETCH_LIMIT = 25;
/** After a walk failed for good: wait this long (doubling, up to the cap) before an unforced load tries again. */
const WALK_FAILURE_BACKOFF = { baseMs: 30_000, maxMs: 5 * 60_000 };
const ROWS_PER_READ = 4_000;
/**
 * A stored listing larger than this is handed to the screen in two steps: its
 * newest rows at once (the first screens of the grid), the whole of it when it
 * has been read from disk.
 */
export const MEDIA_FIRST_SCREEN_ROWS = 2_000;

export interface MediaLibrarySnapshot {
  rows: FileEntry[];
  /**
   * True when `rows` is the whole listing (some walk reached its end and all of
   * it was read). False while a walk is still filling it, and for the first
   * step of a large stored listing (its newest rows only).
   */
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
  /**
   * When this device's own uploads were taken (file id -> ISO date), from its
   * backup record. A sync op carries no date, and the grid is ordered by it:
   * without this a photo from 2019 backed up today would sit at the top until
   * the next walk. Ids it does not know are absent.
   */
  ownTakenAt?: (fileIds: string[]) => Promise<Map<string, string>>;
  /** One file row by id (`is_media` included); rejects with status 404 when gone. */
  fetchFile: (id: string) => Promise<FileEntry>;
  now: () => number;
  sleep: (ms: number) => Promise<void>;
  random?: () => number;
  /** Timings for the app's runtime trace (a walk, a read from disk). */
  trace?: (name: string, fields: Record<string, string | number | boolean>) => void;
}

/** A folder of the tree, as far as source membership needs it. */
export interface MediaFolderRow {
  id: string;
  parent_id: string | null;
  name_encrypted: string;
  is_folder: true;
}

/** One change to the listing that a sync op made, as data: it can be applied to rows read before or after it. */
type RowEdit =
  | { kind: 'add'; row: FileEntry; replace: boolean }
  | { kind: 'remove'; ids: string[] }
  | { kind: 'patch'; id: string; fields: Partial<FileEntry> };

function rowTime(row: FileEntry): number {
  return Date.parse(row.created_at ?? '') || 0;
}

/** What a run of edits comes to for one id. */
interface IdOutcome {
  /** The row that was listed before the edits is dropped. */
  removed: boolean;
  /** A row to list (after a remove, or when none is listed, or in place of the listed one when `replace`). */
  row: FileEntry | null;
  replace: boolean;
  /** Fields for the row that was listed before, when it stays. */
  patch: Partial<FileEntry> | null;
}

/**
 * Apply edits, in order, to rows sorted newest first (ties by id, descending).
 * Returns a new array, or the same one when nothing changed; `rows` itself is
 * never touched (the screen may hold it).
 *
 * Safe to apply to rows that already contain an edit's effect: an add of a row
 * that is there is skipped (or replaces it), a remove of a row that is gone
 * does nothing, a patch sets the same fields again.
 *
 * One pass over the rows however many edits there are: a long backup queues
 * thousands of them while the Photos tab is not looking.
 */
export function applyRowEdits(rows: FileEntry[], edits: RowEdit[]): FileEntry[] {
  if (edits.length === 0) return rows;
  const outcomes = new Map<string, IdOutcome>();
  const outcomeFor = (id: string): IdOutcome => {
    let outcome = outcomes.get(id);
    if (!outcome) {
      outcome = { removed: false, row: null, replace: false, patch: null };
      outcomes.set(id, outcome);
    }
    return outcome;
  };
  for (const edit of edits) {
    if (edit.kind === 'remove') {
      for (const id of edit.ids) {
        const outcome = outcomeFor(id);
        outcome.removed = true;
        outcome.row = null;
        outcome.replace = false;
        outcome.patch = null;
      }
    } else if (edit.kind === 'patch') {
      const outcome = outcomeFor(edit.id);
      if (outcome.row) outcome.row = { ...outcome.row, ...edit.fields, id: edit.id };
      if (!outcome.replace && !outcome.removed) outcome.patch = { ...outcome.patch, ...edit.fields };
    } else {
      const outcome = outcomeFor(edit.row.id);
      if (edit.replace) {
        outcome.row = edit.row;
        outcome.replace = true;
        outcome.patch = null;
      } else if (outcome.row === null) {
        outcome.row = edit.row;
      }
    }
  }
  let changed = false;
  const kept: FileEntry[] = [];
  for (const row of rows) {
    const outcome = outcomes.get(row.id);
    if (!outcome) {
      kept.push(row);
      continue;
    }
    if (outcome.removed || (outcome.row !== null && outcome.replace)) {
      // Dropped; `outcome.row`, when there is one, is listed below.
      changed = true;
      continue;
    }
    // The listed row stays: an add for it is skipped.
    outcome.row = null;
    if (outcome.patch) {
      kept.push({ ...row, ...outcome.patch, id: row.id });
      changed = true;
    } else {
      kept.push(row);
    }
  }
  const added: Array<{ row: FileEntry; at: number }> = [];
  for (const outcome of outcomes.values()) {
    if (outcome.row) added.push({ row: outcome.row, at: rowTime(outcome.row) });
  }
  if (added.length === 0) return changed ? kept : rows;
  added.sort((a, b) => b.at - a.at || (a.row.id < b.row.id ? 1 : a.row.id > b.row.id ? -1 : 0));
  // Merge the two sorted runs.
  const out: FileEntry[] = new Array(kept.length + added.length);
  let i = 0;
  let j = 0;
  let k = 0;
  while (i < kept.length && j < added.length) {
    const row = kept[i];
    const at = rowTime(row);
    const next = added[j];
    if (at > next.at || (at === next.at && row.id > next.row.id)) {
      out[k++] = row;
      i += 1;
    } else {
      out[k++] = next.row;
      j += 1;
    }
  }
  while (i < kept.length) out[k++] = kept[i++];
  while (j < added.length) out[k++] = added[j++].row;
  return out;
}

/** Edits queued on the rows in memory are applied when this many wait, at the latest. */
const PENDING_EDITS_MAX = 2_000;

interface Session {
  mirror: VaultMirror;
  folders: { revision: number; rows: MediaFolderRow[] } | null;
  walk: Promise<void> | null;
  error: unknown | null;
  failures: number;
  nextAttemptAt: number;
  syncCurrentAt: number | null;
  staleDuringWalk: boolean;
  /** Rows the walk had stored when subscribers were last told to re-read; 0: not yet in this walk. */
  rowsNotified: number;
  lastStatusAt: number;
  lastOpsNotifyAt: number;
  opsTimer: ReturnType<typeof setTimeout> | null;
  firstRows: { promise: Promise<void>; resolve: () => void } | null;
  /**
   * The whole listing as last read from disk, kept current by `pending`: edits
   * from sync ops, applied in one pass when the rows are next asked for (one
   * copy of a 50,000-element array per upload was 2 MB of garbage a second).
   */
  cache: { revision: number; rows: FileEntry[]; pending: RowEdit[] } | null;
  /** The read of the whole listing from disk that is running, if any. */
  reading: Promise<FileEntry[]> | null;
  /** Edits made while that read runs: replayed on its result (non-null only during a read). */
  journal: RowEdit[] | null;
  /** Bumped when a walk starts or ends: a read that spans one is not kept. */
  walkSerial: number;
  /** The screen was handed the newest rows only and is owed ONE 'rows' when the read in flight ends. */
  readOwesRows: boolean;
  /** The newest rows as last read from disk, for loads that arrive while nothing changed. */
  newest: { revision: number; rows: FileEntry[] } | null;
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
  const listeners = new Set<(change: MediaLibraryChange) => void>();

  function sessionFor(mirror: VaultMirror): Session {
    if (session && session.mirror === mirror) return session;
    if (session?.classifyTimer) clearTimeout(session.classifyTimer);
    if (session?.opsTimer) clearTimeout(session.opsTimer);
    session = {
      mirror,
      walk: null,
      error: null,
      failures: 0,
      nextAttemptAt: 0,
      syncCurrentAt: null,
      folders: null,
      staleDuringWalk: false,
      rowsNotified: 0,
      lastStatusAt: 0,
      lastOpsNotifyAt: 0,
      opsTimer: null,
      firstRows: null,
      cache: null,
      reading: null,
      journal: null,
      walkSerial: 0,
      readOwesRows: false,
      newest: null,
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

  function notify(change: MediaLibraryChange): void {
    for (const listener of [...listeners]) {
      try {
        listener(change);
      } catch {
        // A listener never breaks a walk.
      }
    }
  }

  /** A batch of the walk was stored: `rows` is how many the walk has stored so far. */
  function walkStored(s: Session, rows: number): void {
    if (s.firstRows) {
      s.firstRows.resolve();
      s.firstRows = null;
    }
    const now = deps.now();
    if (s.rowsNotified === 0) {
      // The first rows of this walk are stored: the first screen can be drawn.
      s.rowsNotified = rows;
      s.lastStatusAt = now;
      notify('rows');
    } else if (now - s.lastStatusAt >= MEDIA_STATUS_NOTIFY_MS) {
      s.lastStatusAt = now;
      notify('status');
    }
  }

  /** Rows changed because of a sync op: tell subscribers now, or once the quiet interval is over. */
  function opsChangedRows(s: Session): void {
    const now = deps.now();
    if (now - s.lastOpsNotifyAt >= MEDIA_OPS_NOTIFY_MS) {
      s.lastOpsNotifyAt = now;
      notify('rows');
      return;
    }
    if (s.opsTimer) return;
    s.opsTimer = setTimeout(() => {
      s.opsTimer = null;
      s.lastOpsNotifyAt = deps.now();
      if (!s.mirror.isClosed) notify('rows');
    }, MEDIA_OPS_NOTIFY_MS);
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
    const walkStartedAt = deps.now();
    for (;;) {
      if (mirror.isClosed) return;
      try {
        const read = await deps.readListing(cursor, first ? MEDIA_FIRST_PAGE_ROWS : MEDIA_PAGE_ROWS, async (rowsJson) => {
          const walk = await mirror.ingestMediaRows(rowsJson);
          walkStored(s, walk.rows);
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
    const listed = mirror.finishMediaWalk(deps.now());
    deps.trace?.('media.walk', { rows: listed, resumed: resumable, ms: deps.now() - walkStartedAt });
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
    s.rowsNotified = 0;
    s.walkSerial += 1;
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
        s.walkSerial += 1;
        firstRows.resolve();
        if (s.firstRows === firstRows) s.firstRows = null;
        // The walk is over (whole, or stopped early): one last full read.
        notify('rows');
      });
    s.walk = walk;
    return walk;
  }

  function newestFirst(rows: FileEntry[]): FileEntry[] {
    // One date parse per row, then a numeric sort (ties by id, like the server).
    const keyed = rows.map((row) => ({ row, at: Date.parse(row.created_at ?? '') || 0 }));
    keyed.sort((a, b) => b.at - a.at || (a.row.id < b.row.id ? 1 : a.row.id > b.row.id ? -1 : 0));
    return keyed.map((k) => k.row);
  }

  /**
   * Every row of the listing, newest first, read from disk in slices that let
   * a frame through. The result is kept (`s.cache`) and from then on edited in
   * place as ops arrive, so the disk is read again only after a walk.
   *
   * Ops keep arriving while the slices are read (during a backup, several a
   * second). Their edits are journaled and replayed on what was read, so one
   * read is enough however busy the listing is. (Waiting for a quiet listing
   * instead read 43,000 rows over and over for as long as the backup ran.)
   */
  function readRows(s: Session): Promise<FileEntry[]> {
    const mirror = s.mirror;
    if (s.cache && s.cache.revision === mirror.mediaChangeCount) return Promise.resolve(cachedRows(s.cache));
    if (s.reading) return s.reading;
    const startedAt = deps.now();
    const walkSerial = s.walkSerial;
    const journal: RowEdit[] = [];
    s.journal = journal;
    const reading = (async () => {
      const byId = new Map<string, FileEntry>();
      let after = 0;
      for (;;) {
        const slice = mirror.mediaRowsSlice(ROWS_PER_READ, after);
        // A row rewritten while this read ran can come by twice: the later copy wins.
        for (const row of slice.rows) byId.set(row.id, row);
        if (slice.rows.length < ROWS_PER_READ) break;
        after = slice.lastRowid;
        await new Promise<void>((resolve) => setTimeout(resolve, 0));
        if (mirror.isClosed) break;
      }
      const rows = applyRowEdits(newestFirst([...byId.values()]), journal);
      // A walk that started or ended meanwhile rewrote rows wholesale: this
      // read is shown, but the next load reads again.
      if (!mirror.isClosed && s.walkSerial === walkSerial && s.walk === null) {
        s.cache = { revision: mirror.mediaChangeCount, rows, pending: [] };
        s.newest = null;
      }
      deps.trace?.('media.read', { rows: rows.length, ms: deps.now() - startedAt });
      return rows;
    })().finally(() => {
      if (s.reading === reading) s.reading = null;
      if (s.journal === journal) s.journal = null;
    });
    s.reading = reading;
    // One 'rows' for the read, however many loads were answered with the
    // newest rows while it ran. (One per load made every read end in as many
    // re-reads as there had been loads, and the number only grew.)
    void reading.then(
      () => {
        if (!s.readOwesRows) return;
        s.readOwesRows = false;
        if (!mirror.isClosed) notify('rows');
      },
      () => {
        s.readOwesRows = false;
      },
    );
    return reading;
  }

  /** The newest rows (a first screen), read from disk once per state of the listing. */
  function newestRows(s: Session): FileEntry[] {
    const revision = s.mirror.mediaChangeCount;
    if (s.newest && s.newest.revision === revision) return s.newest.rows;
    const rows = s.mirror.mediaNewest(MEDIA_FIRST_SCREEN_ROWS);
    s.newest = { revision, rows };
    return rows;
  }

  /**
   * Apply to the rows in memory what was just written to the mirror, so a
   * single delete, upload or rename costs no read of the whole listing.
   * `before` is the mirror's change count from before that write; rows in
   * memory that were not at it are left alone (the next load reads). A read in
   * flight gets the edit through its journal.
   */
  function editCache(s: Session, before: number, edit: RowEdit): void {
    const after = s.mirror.mediaChangeCount;
    if (after === before) return;
    if (s.journal) s.journal.push(edit);
    if (!s.cache || s.cache.revision !== before) return;
    s.cache.pending.push(edit);
    s.cache.revision = after;
    if (s.cache.pending.length >= PENDING_EDITS_MAX) cachedRows(s.cache);
  }

  /** The rows in memory with every queued edit applied. */
  function cachedRows(cache: NonNullable<Session['cache']>): FileEntry[] {
    if (cache.pending.length > 0) {
      cache.rows = applyRowEdits(cache.rows, cache.pending);
      cache.pending = [];
    }
    return cache.rows;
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
    const warm = s.cache !== null && s.cache.revision === s.mirror.mediaChangeCount;
    if (!warm && s.walk) {
      // Pages are still arriving, newest first: show the newest rows now. The
      // whole listing is read once, when the walk has ended.
      return { rows: newestRows(s), complete: false, loading: true, error: s.error };
    }
    if (!warm && !options.force && state.rows > MEDIA_FIRST_SCREEN_ROWS * 2) {
      // A large stored listing, nothing read yet (a relaunch, or a walk just
      // ended): its newest rows now, all of it when it is off the disk.
      const first = newestRows(s);
      s.readOwesRows = true;
      void readRows(s).catch(() => {});
      return { rows: first, complete: false, loading: false, error: s.error };
    }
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
      // Read again only when a folder changed: a backup writes thousands of
      // file rows, and 26,000 folder rows were read from disk for each of them.
      const revision = s.mirror.folderChangeCount;
      if (s.folders && s.folders.revision === revision) return s.folders.rows;
      const rows = s.mirror.folderRows();
      s.folders = { revision, rows };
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
    notify('rows');
  }

  function subscribe(listener: (change: MediaLibraryChange) => void): () => void {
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
    const ownMedia = ids.filter((id) => known.get(id) === true);
    let takenAt = new Map<string, string>();
    if (ownMedia.length > 0 && deps.ownTakenAt) {
      try {
        takenAt = await deps.ownTakenAt(ownMedia);
      } catch {
        takenAt = new Map();
      }
      if (s.mirror.isClosed) return;
    }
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
        const row = listingRowFromNode(node, nowIso);
        const taken = takenAt.get(id);
        const parsed = taken ? Date.parse(taken) : NaN;
        if (Number.isFinite(parsed)) row.created_at = new Date(parsed).toISOString();
        added = addRow(s, row, false) || added;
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
            addRow(s, row, true);
            added = true;
          }
        } catch (err) {
          // Gone again: nothing to list. Anything else: let a walk find out.
          if (statusOf(err) !== 404) markStale(s);
        }
      }
    }
    if (added) opsChangedRows(s);
  }

  /** Patch a listing row; subscribers hear about it only when a row actually changed. */
  function patch(s: Session, id: string, fields: Partial<FileEntry>): void {
    const before = s.mirror.mediaChangeCount;
    s.mirror.patchMediaRow(id, fields);
    if (s.mirror.mediaChangeCount === before) return;
    editCache(s, before, { kind: 'patch', id, fields });
    opsChangedRows(s);
  }

  /**
   * List one more row. `replace`: the server's own row for that id (it wins
   * over whatever is listed); otherwise only when the id is not listed yet.
   */
  function addRow(s: Session, row: FileEntry, replace: boolean): boolean {
    const before = s.mirror.mediaChangeCount;
    if (replace) s.mirror.putMediaRow(row);
    else if (!s.mirror.putMediaRowIfAbsent(row)) return false;
    editCache(s, before, { kind: 'add', row, replace });
    return true;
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
          if (Object.keys(fields).length > 0) patch(s, id, fields);
          break;
        }
        case 'file_rename':
          if (typeof payload.new_name_encrypted === 'string') {
            patch(s, id, { name_encrypted: payload.new_name_encrypted });
          }
          break;
        case 'file_move':
          patch(s, id, { parent_id: (payload.new_parent_id as string | null | undefined) ?? null });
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
      if (s.mirror.mediaChangeCount === before) return;
      editCache(s, before, { kind: 'remove', ids });
      opsChangedRows(s);
    } catch {
      // closed
    }
  }

  /** A file this device just uploaded and knows to be media: list it now. */
  function noteOwnMediaUpload(row: FileEntry): void {
    const s = current();
    if (!s) return;
    try {
      if (addRow(s, { ...row, is_media: true }, false)) opsChangedRows(s);
    } catch {
      // closed
    }
  }

  /** Test seam: wait for the walk and the classification in flight. */
  async function settled(): Promise<void> {
    const s = session;
    if (!s) return;
    if (s.walk) await s.walk;
    if (s.reading) await s.reading.catch(() => {});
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
