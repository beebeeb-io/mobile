/**
 * snapshot-walk — read the whole sync tree into the vault mirror, a page at a
 * time (fix-all 2026-12-14, M3).
 *
 * The server pages `GET /sync/snapshot?limit=N[&cursor=C]` (at most 5,000
 * nodes a page; every page repeats the first page's heads). One page is one
 * request and one database commit; the cursor for the next page is stored in
 * that same commit. So:
 *   - a page that fails is asked again, alone: after the server's
 *     `Retry-After` for a 429, on a short ladder for a dropped or slow
 *     connection;
 *   - a walk that gives up (the network stays down) or is cut by a kill
 *     continues at the page it had reached, also after a relaunch;
 *   - memory is one page of text, never the tree.
 *
 * Deliberately free of imports from `api.ts` (the sync client's tests replace
 * that module): errors are read by shape.
 */

import type { SyncMirror, SyncWalkState } from './sync-tree-store';

/** Nodes per page: the server's maximum. */
export const SNAPSHOT_PAGE_LIMIT = 5_000;
/** The smallest page a struggling connection is asked for. */
export const SNAPSHOT_MIN_PAGE_LIMIT = 500;
/** Waits between tries of one page after a dropped / slow / cut response. */
export const SNAPSHOT_PAGE_RETRY_MS = [1_000, 2_000, 4_000, 8_000, 16_000, 30_000] as const;
/** How many 429s in a row one page waits out before the walk pauses. */
export const SNAPSHOT_MAX_BUSY_WAITS = 12;
/** Longest single wait a 429 can ask for. */
export const SNAPSHOT_MAX_RETRY_AFTER_MS = 60_000;
/** A stored walk older than this starts over (its heads are too far behind to be worth the replay). */
export const SNAPSHOT_WALK_MAX_AGE_MS = 24 * 60 * 60_000;

/** The walk stopped before its end and can be continued later from where it is. */
export class SnapshotWalkPausedError extends Error {
  constructor(
    message: string,
    readonly cause?: unknown,
  ) {
    super(message);
    this.name = 'SnapshotWalkPausedError';
  }
}

/** The owner stopped the walk (sign-out, client stopped). Nothing to retry. */
export class SnapshotWalkCancelledError extends Error {
  constructor() {
    super('snapshot walk cancelled');
    this.name = 'SnapshotWalkCancelledError';
  }
}

export interface SnapshotWalkDeps {
  mirror: Pick<SyncMirror, 'treeState' | 'beginTreeWalk' | 'ingestTreePage' | 'finishTreeWalk' | 'fetchSnapshotPage'>;
  now: () => number;
  sleep: (ms: number) => Promise<void>;
  isCancelled: () => boolean;
  /** After every stored page. */
  onPage?: (walk: SyncWalkState) => void;
  /** 0..1; injectable so tests are exact. */
  random?: () => number;
  /** Start from the first page even when a walk is stored. */
  restart?: boolean;
}

export interface SnapshotWalkResult {
  /** The sync cursor the tree is complete at. */
  seq: number;
  rows: number;
  pages: number;
  /** True when this call continued a stored walk instead of starting one. */
  resumed: boolean;
  /** Requests that had to be repeated. */
  retries: number;
}

interface ErrorShape {
  status?: unknown;
  code?: unknown;
  retryAfterSeconds?: unknown;
  name?: unknown;
}

function shapeOf(err: unknown): ErrorShape {
  return err && typeof err === 'object' ? (err as ErrorShape) : {};
}

function statusOf(err: unknown): number | null {
  const status = shapeOf(err).status;
  return typeof status === 'number' ? status : null;
}

/** A response the client must not repeat as is. */
function isFatal(err: unknown): boolean {
  const status = statusOf(err);
  if (shapeOf(err).name === 'StaleAccountError') return true;
  if (shapeOf(err).code === 'response_too_large') return true;
  // Signed out, suspended, not found: the caller's own handling applies.
  return status === 401 || status === 403 || status === 404 || status === 409;
}

function jittered(ms: number, random: () => number): number {
  return Math.max(1, Math.floor(ms * (0.8 + random() * 0.4)));
}

/**
 * Walk (or continue) the snapshot into the mirror. Resolves when the tree is
 * complete. Rejects with `SnapshotWalkPausedError` when a page keeps failing
 * (call again later: it continues), `SnapshotWalkCancelledError` when stopped,
 * or the server's own error when that is final.
 */
export async function walkSnapshotIntoMirror(deps: SnapshotWalkDeps): Promise<SnapshotWalkResult> {
  const random = deps.random ?? Math.random;
  const { mirror } = deps;
  const stored = mirror.treeState().walk;
  const resumable =
    !deps.restart &&
    stored !== null &&
    stored.cursor !== null &&
    stored.pages > 0 &&
    deps.now() - stored.startedAt < SNAPSHOT_WALK_MAX_AGE_MS;
  let walk: SyncWalkState = resumable && stored ? stored : mirror.beginTreeWalk(deps.now());
  let limit = SNAPSHOT_PAGE_LIMIT;
  let retries = 0;
  let restartedForBadCursor = false;

  const cancelled = () => {
    if (deps.isCancelled()) throw new SnapshotWalkCancelledError();
  };

  for (;;) {
    cancelled();
    let failures = 0;
    let busyWaits = 0;
    let page: Awaited<ReturnType<SyncMirror['ingestTreePage']>> | null = null;
    while (page === null) {
      try {
        const body = await mirror.fetchSnapshotPage(walk.cursor, limit);
        cancelled();
        page = await mirror.ingestTreePage(body);
      } catch (err) {
        if (err instanceof SnapshotWalkCancelledError) throw err;
        cancelled();
        if (isFatal(err)) throw err;
        const status = statusOf(err);
        if (status === 400) {
          // The server refused the cursor. Start over once; a second refusal is final.
          if (restartedForBadCursor || walk.cursor === null) throw err;
          restartedForBadCursor = true;
          walk = mirror.beginTreeWalk(deps.now());
          retries += 1;
          continue;
        }
        retries += 1;
        if (status === 429) {
          busyWaits += 1;
          if (busyWaits > SNAPSHOT_MAX_BUSY_WAITS) {
            throw new SnapshotWalkPausedError('the server stayed busy; the walk continues later', err);
          }
          const asked = shapeOf(err).retryAfterSeconds;
          const seconds = typeof asked === 'number' && asked > 0 ? asked : 5;
          await deps.sleep(jittered(Math.min(seconds * 1_000, SNAPSHOT_MAX_RETRY_AFTER_MS), random));
          continue;
        }
        // No answer, a 5xx, or a body that was cut / did not parse.
        if (failures >= SNAPSHOT_PAGE_RETRY_MS.length) {
          throw new SnapshotWalkPausedError('a snapshot page kept failing; the walk continues later', err);
        }
        const wait = SNAPSHOT_PAGE_RETRY_MS[failures];
        failures += 1;
        // A connection that cannot carry a full page gets a smaller one.
        if (failures >= 2) limit = Math.max(SNAPSHOT_MIN_PAGE_LIMIT, Math.floor(limit / 2));
        await deps.sleep(jittered(wait, random));
        cancelled();
      }
    }
    walk = page.walk;
    // A page arrived whole: the connection carries this size, so try the next
    // size up (a page shrunk for one bad minute must not stay small for the
    // other 300,000 rows).
    if (limit < SNAPSHOT_PAGE_LIMIT) limit = Math.min(SNAPSHOT_PAGE_LIMIT, limit * 2);
    deps.onPage?.(walk);
    // `undefined`: a server without the paged form answered the whole tree in this one body.
    if (page.nextCursor === null || page.nextCursor === undefined) break;
  }

  cancelled();
  const seq = mirror.finishTreeWalk();
  return { seq, rows: walk.rows, pages: walk.pages, resumed: resumable, retries };
}
