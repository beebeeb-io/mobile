// @ts-nocheck
// snapshot-walk: the paged, resumable read of the sync tree (fix-all 2026-12-14, M3).
// A fake server pages a tree by cursor; the mirror is the real one on bun's SQLite.
import { afterEach, describe, expect, test } from 'bun:test';

import {
  SNAPSHOT_MAX_BUSY_WAITS,
  SNAPSHOT_PAGE_LIMIT,
  SNAPSHOT_PAGE_RETRY_MS,
  SnapshotWalkCancelledError,
  SnapshotWalkPausedError,
  walkSnapshotIntoMirror,
} from './snapshot-walk';
import { mirrorNode, openTestMirror, snapshotPage, type TestMirror } from './vault-mirror.testing';

let open: TestMirror[] = [];
afterEach(() => {
  for (const t of open) t.cleanup();
  open = [];
});

/** A server holding `total` nodes that answers `pageSize` per request (whatever limit is asked, up to it). */
function fakeServer(total: number, pageSize: number) {
  const ids = Array.from({ length: total }, (_, i) => `n-${String(i).padStart(6, '0')}`);
  const calls: Array<{ cursor: string | null; limit: number }> = [];
  let failNext: Array<() => unknown> = [];
  const fetchSnapshotPage = async (cursor: string | null, limit: number) => {
    calls.push({ cursor, limit });
    const failure = failNext.shift();
    if (failure) {
      const outcome = failure();
      if (typeof outcome === 'string') return outcome;
      throw outcome;
    }
    const start = cursor === null ? 0 : Number(cursor.replace('after-', '')) + 1;
    const size = Math.min(pageSize, limit);
    const slice = ids.slice(start, start + size);
    const end = start + slice.length;
    return snapshotPage(
      slice.map((id) => mirrorNode(id)),
      end >= total ? null : `after-${end - 1}`,
      4_242,
      17,
    );
  };
  return {
    calls,
    fetchSnapshotPage,
    fail: (...failures: Array<() => unknown>) => {
      failNext.push(...failures);
    },
  };
}

function harness(total: number, pageSize: number) {
  const t = openTestMirror();
  open.push(t);
  const server = fakeServer(total, pageSize);
  const sleeps: number[] = [];
  let cancelled = false;
  let clock = 1_000;
  const pages: number[] = [];
  const deps = () => ({
    mirror: {
      treeState: () => t.mirror.treeState(),
      beginTreeWalk: (now: number) => t.mirror.beginTreeWalk(now),
      ingestTreePage: (body: string) => t.mirror.ingestTreePage(body),
      finishTreeWalk: () => t.mirror.finishTreeWalk(),
      fetchSnapshotPage: server.fetchSnapshotPage,
    },
    now: () => clock,
    sleep: async (ms: number) => {
      sleeps.push(ms);
    },
    isCancelled: () => cancelled,
    onPage: (walk) => pages.push(walk.rows),
    random: () => 0.5, // jitter factor exactly 1.0
  });
  return {
    t,
    server,
    sleeps,
    pages,
    deps,
    cancel: () => {
      cancelled = true;
    },
    advance: (ms: number) => {
      clock += ms;
    },
  };
}

const apiError = (status: number, extra: Record<string, unknown> = {}) => Object.assign(new Error(`http ${status}`), { status, ...extra });

describe('walkSnapshotIntoMirror', () => {
  test('walks every page; the tree is complete at the first page\'s heads', async () => {
    const h = harness(23, 10);
    const result = await walkSnapshotIntoMirror(h.deps());
    expect(result).toEqual({ seq: 4_242, rows: 23, pages: 3, resumed: false, retries: 0 });
    expect(h.server.calls).toEqual([
      { cursor: null, limit: SNAPSHOT_PAGE_LIMIT },
      { cursor: 'after-9', limit: SNAPSHOT_PAGE_LIMIT },
      { cursor: 'after-19', limit: SNAPSHOT_PAGE_LIMIT },
    ]);
    expect(h.pages).toEqual([10, 20, 23]);
    expect(h.t.mirror.treeState()).toEqual({ complete: true, seq: 4_242, walk: null });
    expect(h.t.mirror.nodeCount()).toBe(23);
  });

  test('a dropped page is asked again alone, not from the first page', async () => {
    // The SECOND request fails twice: no answer, then a body that was cut.
    const h2 = harness(30, 10);
    let n = 0;
    const real = h2.server.fetchSnapshotPage;
    const deps = h2.deps();
    deps.mirror.fetchSnapshotPage = async (cursor, limit) => {
      n += 1;
      if (n === 2) throw apiError(0);
      if (n === 3) {
        const body = await real(cursor, limit);
        return body.slice(0, body.length - 25); // the body was cut
      }
      return real(cursor, limit);
    };
    const result = await walkSnapshotIntoMirror(deps);
    expect(result.rows).toBe(30);
    expect(result.retries).toBe(2);
    // Requests: page 1, page 2 (fails), page 2 (cut), page 2, page 3. Page 1 was asked once.
    expect(h2.server.calls.map((c) => c.cursor)).toEqual([null, 'after-9', 'after-9', 'after-19']);
    expect(h2.sleeps).toEqual([SNAPSHOT_PAGE_RETRY_MS[0], SNAPSHOT_PAGE_RETRY_MS[1]]);
    expect(h2.t.mirror.nodeCount()).toBe(30);
  });

  test('a 429 waits the server\'s Retry-After and does not count as a failure', async () => {
    const h = harness(20, 10);
    h.server.fail(
      () => apiError(429, { retryAfterSeconds: 7 }),
      () => apiError(429),
    );
    const result = await walkSnapshotIntoMirror(h.deps());
    expect(result.rows).toBe(20);
    expect(h.sleeps).toEqual([7_000, 5_000]);
    expect(h.server.calls.map((c) => c.cursor)).toEqual([null, null, null, 'after-9']);
  });

  test('a page that keeps failing pauses the walk; the next call continues at that page', async () => {
    const h = harness(30, 10);
    const deps = h.deps();
    const real = deps.mirror.fetchSnapshotPage;
    let down = false;
    deps.mirror.fetchSnapshotPage = async (cursor, limit) => {
      if (down) {
        h.server.calls.push({ cursor, limit });
        throw apiError(0);
      }
      const body = await real(cursor, limit);
      if (cursor === null) down = true; // the network drops after the first page
      return body;
    };
    await expect(walkSnapshotIntoMirror(deps)).rejects.toBeInstanceOf(SnapshotWalkPausedError);
    expect(h.sleeps).toEqual([...SNAPSHOT_PAGE_RETRY_MS]);
    expect(h.t.mirror.treeState()).toMatchObject({ complete: false, walk: { cursor: 'after-9', rows: 10, pages: 1 } });
    // A struggling connection was asked for smaller pages.
    expect(h.server.calls[h.server.calls.length - 1].limit).toBeLessThan(SNAPSHOT_PAGE_LIMIT);

    // Later (a relaunch): the stored walk continues, page 1 is not read again.
    const again = h.t.reopen();
    down = false;
    h.server.calls.length = 0;
    const deps2 = h.deps();
    deps2.mirror = {
      treeState: () => again.treeState(),
      beginTreeWalk: (now) => again.beginTreeWalk(now),
      ingestTreePage: (body) => again.ingestTreePage(body),
      finishTreeWalk: () => again.finishTreeWalk(),
      fetchSnapshotPage: h.server.fetchSnapshotPage,
    };
    const result = await walkSnapshotIntoMirror(deps2);
    expect(result).toMatchObject({ seq: 4_242, rows: 30, pages: 3, resumed: true });
    expect(h.server.calls.map((c) => c.cursor)).toEqual(['after-9', 'after-19']);
    expect(again.nodeCount()).toBe(30);
  });

  test('a page shrunk after failures grows back once pages arrive again', async () => {
    const h = harness(40_000, 5_000);
    const deps = h.deps();
    const real = deps.mirror.fetchSnapshotPage;
    let failures = 4;
    deps.mirror.fetchSnapshotPage = async (cursor, limit) => {
      if (cursor !== null && failures > 0) {
        failures -= 1;
        h.server.calls.push({ cursor, limit });
        throw apiError(0);
      }
      return real(cursor, limit);
    };
    const result = await walkSnapshotIntoMirror(deps);
    expect(result.rows).toBe(40_000);
    const limits = h.server.calls.map((c) => c.limit);
    // Full size, the same page four times while it fails (halved from the second failure on), then growing back.
    expect(limits.slice(0, 5)).toEqual([5_000, 5_000, 5_000, 2_500, 1_250]);
    expect(limits[5]).toBe(625);
    expect(limits.slice(6, 10)).toEqual([1_250, 2_500, 5_000, 5_000]);
    expect(h.t.mirror.nodeCount()).toBe(40_000);
  });

  test('too many 429s in a row pause the walk', async () => {
    const h = harness(10, 10);
    h.server.fail(...Array.from({ length: SNAPSHOT_MAX_BUSY_WAITS + 1 }, () => () => apiError(429, { retryAfterSeconds: 1 })));
    await expect(walkSnapshotIntoMirror(h.deps())).rejects.toBeInstanceOf(SnapshotWalkPausedError);
    expect(h.sleeps).toHaveLength(SNAPSHOT_MAX_BUSY_WAITS);
  });

  test('a session error is final: no retry, no pause', async () => {
    const h = harness(10, 10);
    h.server.fail(() => apiError(401));
    await expect(walkSnapshotIntoMirror(h.deps())).rejects.toMatchObject({ status: 401 });
    expect(h.sleeps).toEqual([]);
    expect(h.server.calls).toHaveLength(1);
  });

  test('a refused cursor restarts the walk once', async () => {
    const h = harness(20, 10);
    const deps = h.deps();
    const real = deps.mirror.fetchSnapshotPage;
    let refused = 0;
    deps.mirror.fetchSnapshotPage = async (cursor, limit) => {
      if (cursor === 'after-9' && refused === 0) {
        refused += 1;
        h.server.calls.push({ cursor, limit });
        throw apiError(400, { code: 'bad_cursor' });
      }
      return real(cursor, limit);
    };
    const result = await walkSnapshotIntoMirror(deps);
    expect(result.rows).toBe(20);
    expect(h.server.calls.map((c) => c.cursor)).toEqual([null, 'after-9', null, 'after-9']);
    expect(h.t.mirror.nodeCount()).toBe(20);
  });

  test('a stored walk older than a day starts over', async () => {
    const h = harness(20, 10);
    h.t.mirror.beginTreeWalk(1_000);
    await h.t.mirror.ingestTreePage(snapshotPage([mirrorNode('stale-node')], 'after-9'));
    h.advance(25 * 60 * 60_000);
    const result = await walkSnapshotIntoMirror(h.deps());
    expect(result.resumed).toBe(false);
    expect(h.server.calls[0].cursor).toBeNull();
    expect(h.t.mirror.hasNode('stale-node')).toBe(false);
    expect(h.t.mirror.nodeCount()).toBe(20);
  });

  test('restart ignores a stored walk', async () => {
    const h = harness(20, 10);
    h.t.mirror.beginTreeWalk(1_000);
    await h.t.mirror.ingestTreePage(snapshotPage([mirrorNode('n-000000')], 'after-9'));
    const result = await walkSnapshotIntoMirror({ ...h.deps(), restart: true });
    expect(result.resumed).toBe(false);
    expect(h.server.calls[0].cursor).toBeNull();
  });

  test('cancelling stops between pages and keeps the position', async () => {
    const h = harness(30, 10);
    const deps = h.deps();
    deps.onPage = () => h.cancel();
    await expect(walkSnapshotIntoMirror(deps)).rejects.toBeInstanceOf(SnapshotWalkCancelledError);
    expect(h.server.calls).toHaveLength(1);
    expect(h.t.mirror.treeState()).toMatchObject({ complete: false, walk: { cursor: 'after-9' } });
  });

  test('a server without paging answers everything in one body', async () => {
    const h = harness(0, 10);
    const deps = h.deps();
    deps.mirror.fetchSnapshotPage = async () => snapshotPage([mirrorNode('a'), mirrorNode('b')], undefined, 9, 1);
    const result = await walkSnapshotIntoMirror(deps);
    expect(result).toMatchObject({ seq: 9, rows: 2, pages: 1 });
    expect(h.t.mirror.treeState().complete).toBe(true);
  });

  test('an empty vault is one empty page', async () => {
    const h = harness(0, 10);
    const result = await walkSnapshotIntoMirror(h.deps());
    expect(result).toMatchObject({ rows: 0, pages: 1, seq: 4_242 });
    expect(h.t.mirror.treeState()).toEqual({ complete: true, seq: 4_242, walk: null });
  });
});
