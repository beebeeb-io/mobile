// @ts-nocheck
// media-library: the Photos tab's rows from the paged media listing, kept in the
// vault mirror (fix-all 2026-12-14, M2). The mirror is the real one on bun's
// SQLite; the listing server is a fake that pages (or, as an old server, does not).
import { afterEach, describe, expect, test } from 'bun:test';

import {
  applyRowEdits,
  MEDIA_CLASSIFY_FETCH_LIMIT,
  MEDIA_FIRST_PAGE_ROWS,
  MEDIA_MAX_AGE_MS,
  MEDIA_PAGE_ROWS,
  MEDIA_REVALIDATE_MS,
  createMediaLibrary,
} from './media-library';
import { SNAPSHOT_PAGE_RETRY_MS } from './snapshot-walk';
import { mediaRow, mirrorNode, openTestMirror, snapshotPage, type TestMirror } from './vault-mirror.testing';

let open: TestMirror[] = [];
afterEach(() => {
  for (const t of open) t.cleanup();
  open = [];
});

const apiError = (status: number, extra: Record<string, unknown> = {}) => Object.assign(new Error(`http ${status}`), { status, ...extra });

/** The whole listing as the screen ends up with it: a large stored one arrives in two steps. */
async function whole(library) {
  // Start (or join) the walk and let it end; then the read of the whole listing from disk.
  await library.load();
  await library.settled();
  await library.load();
  await library.settled();
  return library.load();
}

function listingRows(total: number) {
  // Newest first: p-0000 is the newest.
  return Array.from({ length: total }, (_, i) =>
    mediaRow(`p-${String(i).padStart(5, '0')}`, new Date(Date.UTC(2026, 0, 1) - i * 60_000).toISOString()),
  );
}

/** `paged: false` is a server that ignores limit/cursor and answers everything, with no next_cursor. */
function fakeListing(rows: unknown[], options: { paged?: boolean; pageCap?: number; version?: number } = {}) {
  const paged = options.paged ?? true;
  const calls: Array<{ cursor: string | null; limit: number }> = [];
  let failures: Array<(deliver: (rows: unknown[]) => Promise<void>) => Promise<unknown>> = [];
  const state = { rows, version: options.version ?? 3 };
  const readListing = async (cursor: string | null, limit: number, onRows: (json: string, count: number) => Promise<void>) => {
    calls.push({ cursor, limit });
    const deliver = async (batch: unknown[]) => {
      for (let i = 0; i < batch.length; i += 1_000) {
        const slice = batch.slice(i, i + 1_000);
        await onRows(JSON.stringify(slice), slice.length);
      }
    };
    const failure = failures.shift();
    if (failure) throw await failure(deliver);
    if (!paged) {
      await deliver(state.rows);
      return { nextCursor: undefined, version: null, rows: state.rows.length };
    }
    const start = cursor === null ? 0 : Number(cursor);
    const size = Math.min(limit, options.pageCap ?? limit);
    const slice = state.rows.slice(start, start + size);
    await deliver(slice);
    const end = start + slice.length;
    return { nextCursor: end >= state.rows.length ? null : String(end), version: state.version, rows: slice.length };
  };
  return { calls, readListing, state, failNext: (...f: typeof failures) => failures.push(...f) };
}

function harness(server: ReturnType<typeof fakeListing>, owner = 'user-1') {
  const t = openTestMirror(owner);
  open.push(t);
  let clock = 1_000_000;
  const sleeps: number[] = [];
  const own = new Map<string, boolean>();
  const files = new Map<string, unknown>();
  const fetched: string[] = [];
  let mirror: unknown = t.mirror;
  const library = createMediaLibrary({
    mirror: () => mirror,
    readListing: server.readListing,
    classifyOwn: async (ids) => new Map(ids.filter((id) => own.has(id)).map((id) => [id, own.get(id)])),
    fetchFile: async (id) => {
      fetched.push(id);
      if (!files.has(id)) throw apiError(404);
      return files.get(id);
    },
    now: () => clock,
    sleep: async (ms) => {
      sleeps.push(ms);
    },
    random: () => 0.5,
  });
  let notifications = 0;
  library.subscribe(() => {
    notifications += 1;
  });
  return {
    t,
    library,
    sleeps,
    own,
    files,
    fetched,
    advance: (ms: number) => {
      clock += ms;
    },
    notifications: () => notifications,
    setMirror: (m: unknown) => {
      mirror = m;
    },
  };
}

describe('first load', () => {
  test('pages: a small first page, then full pages; the listing is whole and newest first', async () => {
    const server = fakeListing(listingRows(12_500));
    const h = harness(server);
    const first = await h.library.load();
    // The first rows are on screen while the rest still loads.
    expect(first.rows.length).toBeGreaterThanOrEqual(MEDIA_FIRST_PAGE_ROWS);
    expect(first.rows[0].id).toBe('p-00000');
    await h.library.settled();
    const all = await whole(h.library);
    expect(all).toMatchObject({ complete: true, loading: false, error: null });
    expect(all.rows).toHaveLength(12_500);
    expect(all.rows[12_499].id).toBe('p-12499');
    expect(server.calls).toEqual([
      { cursor: null, limit: MEDIA_FIRST_PAGE_ROWS },
      { cursor: '1000', limit: MEDIA_PAGE_ROWS },
      { cursor: '6000', limit: MEDIA_PAGE_ROWS },
      { cursor: '11000', limit: MEDIA_PAGE_ROWS },
    ]);
    expect(h.t.mirror.mediaState()).toMatchObject({ complete: true, rows: 12_500, version: 3, walk: null });
  });

  test('a server without paging: one body, rows stored as they arrive', async () => {
    const server = fakeListing(listingRows(3_500), { paged: false });
    const h = harness(server);
    await h.library.load();
    await h.library.settled();
    const all = await h.library.load();
    expect(all.rows).toHaveLength(3_500);
    expect(all.complete).toBe(true);
    expect(server.calls).toHaveLength(1);
  });

  test('no mirror: null (the caller uses the whole-index path)', async () => {
    const h = harness(fakeListing([]));
    h.setMirror(null);
    expect(await h.library.load()).toBeNull();
    expect(h.library.status()).toBeNull();
  });

  test('an empty account is a whole, empty listing', async () => {
    const h = harness(fakeListing([]));
    const result = await h.library.load();
    await h.library.settled();
    expect((await h.library.load()).complete).toBe(true);
    expect(result.rows).toEqual([]);
  });
});

describe('a large stored listing (a relaunch)', () => {
  test('its newest rows at once, the whole listing when it is off the disk; nothing is asked of the server', async () => {
    const rows = listingRows(9_000);
    const t = openTestMirror();
    open.push(t);
    t.mirror.beginMediaWalk(900_000);
    await t.mirror.ingestMediaRows(JSON.stringify(rows));
    t.mirror.finishMediaWalk(999_000);
    const again = t.reopen();
    const server = fakeListing(rows);
    const changes: string[] = [];
    const traced: Array<{ name: string; rows: number }> = [];
    const library = createMediaLibrary({
      mirror: () => again,
      readListing: server.readListing,
      classifyOwn: async () => new Map(),
      fetchFile: async () => {
        throw apiError(404);
      },
      now: () => 1_000_000,
      sleep: async () => {},
      trace: (name, fields) => traced.push({ name, rows: fields.rows }),
    });
    library.subscribe((c) => changes.push(c));
    const first = await library.load();
    // The first step: the newest 2,000, marked as not the whole listing (nothing is pruned against it).
    expect(first.rows).toHaveLength(2_000);
    expect(first.rows[0].id).toBe('p-00000');
    expect(first.rows[1_999].id).toBe('p-01999');
    expect(first.complete).toBe(false);
    expect(first.loading).toBe(false);
    await library.settled();
    // The screen is told once that all rows can be read now.
    expect(changes).toEqual(['rows']);
    const all = await library.load();
    expect(all.rows).toHaveLength(9_000);
    expect(all.complete).toBe(true);
    expect(all.rows[8_999].id).toBe('p-08999');
    expect(server.calls).toEqual([]);
    expect(traced).toEqual([{ name: 'media.read', rows: 9_000 }]);
  });

  test('a small stored listing is read in one step', async () => {
    const rows = listingRows(500);
    const t = openTestMirror();
    open.push(t);
    t.mirror.beginMediaWalk(900_000);
    await t.mirror.ingestMediaRows(JSON.stringify(rows));
    t.mirror.finishMediaWalk(999_000);
    const library = createMediaLibrary({
      mirror: () => t.mirror,
      readListing: fakeListing(rows).readListing,
      classifyOwn: async () => new Map(),
      fetchFile: async () => {
        throw apiError(404);
      },
      now: () => 1_000_000,
      sleep: async () => {},
    });
    const all = await library.load();
    expect(all.rows).toHaveLength(500);
    expect(all.complete).toBe(true);
  });
});

describe('how often the screen is told to re-read', () => {
  test('a 40,000-row walk asks the screen to read twice, not once per page', async () => {
    const server = fakeListing(listingRows(40_000));
    const t = openTestMirror();
    open.push(t);
    let clock = 1_000_000;
    const changes: string[] = [];
    const library = createMediaLibrary({
      mirror: () => t.mirror,
      readListing: async (cursor, limit, onRows) => {
        // Each stored batch takes a little time, as on a device.
        return server.readListing(cursor, limit, async (json, count) => {
          clock += 400;
          await onRows(json, count);
        });
      },
      classifyOwn: async () => new Map(),
      fetchFile: async () => {
        throw apiError(404);
      },
      now: () => clock,
      sleep: async () => {},
    });
    library.subscribe((change) => changes.push(change));
    const first = await library.load();
    // While pages arrive the screen has the newest rows, marked as not the whole listing.
    expect(first.rows.length).toBeLessThanOrEqual(2_000);
    expect(first.rows[0].id).toBe('p-00000');
    expect(first).toMatchObject({ complete: false, loading: true });
    await library.settled();
    // During the walk: the first rows, and its end. Nothing per page.
    expect(changes.filter((c) => c === 'rows')).toHaveLength(2);
    // The count line still moves in between.
    expect(changes.filter((c) => c === 'status').length).toBeGreaterThan(5);
    // After the walk: the newest rows at once, then one read of the whole listing from disk.
    const afterWalk = await library.load();
    expect(afterWalk.rows).toHaveLength(2_000);
    await library.settled();
    expect(changes.filter((c) => c === 'rows')).toHaveLength(3);
    const all = await library.load();
    expect(all.rows).toHaveLength(40_000);
    expect(all).toMatchObject({ complete: true, loading: false });
    // And from then on nothing is read again: the same array comes back.
    expect((await library.load()).rows).toBe(all.rows);
    expect(changes.filter((c) => c === 'rows')).toHaveLength(3);
  });

  test('changes from sync ops are reported at once, then at most once per quiet interval', async () => {
    const server = fakeListing(listingRows(10));
    const h = harness(server);
    await h.library.load();
    await h.library.settled();
    const before = h.notifications();
    h.library.noteFilesDeleted(['p-00000']);
    h.library.noteFilesDeleted(['p-00001']);
    h.library.noteFilesDeleted(['p-00002']);
    // One at once; the rest are folded into a later one.
    expect(h.notifications()).toBe(before + 1);
    expect((await h.library.load()).rows).toHaveLength(7);
  });

  test('a delete, an upload and a rename edit the rows in memory: the listing is not read from disk again', async () => {
    const rows = listingRows(6_000);
    const t = openTestMirror();
    open.push(t);
    const reads: number[] = [];
    const own = new Map([['mine', true]]);
    const library = createMediaLibrary({
      mirror: () => t.mirror,
      readListing: fakeListing(rows).readListing,
      classifyOwn: async (ids) => new Map(ids.filter((id) => own.has(id)).map((id) => [id, true])),
      fetchFile: async () => {
        throw apiError(404);
      },
      now: () => 1_000_000,
      sleep: async () => {},
      trace: (name, fields) => {
        if (name === 'media.read') reads.push(fields.rows);
      },
    });
    const all = await whole(library);
    expect(all.rows).toHaveLength(6_000);
    expect(reads).toEqual([6_000]);

    library.noteFilesDeleted(['p-00003']);
    library.noteRemoteOp({ seq_id: 1, op_type: 'file_rename', payload: { id: 'p-00001', new_name_encrypted: 'renamed' }, created_at: '' });
    t.mirror.putNode(mirrorNode('mine', { parent_id: 'camera-roll', created_at: '2027-01-01T00:00:00+00:00' }));
    library.noteRemoteOp({ seq_id: 2, op_type: 'file_create', payload: { id: 'mine' }, created_at: '' });
    await library.settled();

    const after = await library.load();
    expect(after.rows).toHaveLength(6_000);
    expect(after.rows[0].id).toBe('mine');
    expect(after.rows.find((r) => r.id === 'p-00001')?.name_encrypted).toBe('renamed');
    expect(after.rows.some((r) => r.id === 'p-00003')).toBe(false);
    expect(after.complete).toBe(true);
    // Still the one read from the start.
    expect(reads).toEqual([6_000]);
    // And the rows in memory match what is on disk.
    const fromDisk = t.mirror.mediaNewest(10_000).map((r) => r.id);
    expect(after.rows.map((r) => r.id)).toEqual(fromDisk);
  });
});

describe('failures', () => {
  test('a page that fails is asked again alone; earlier pages are not read again', async () => {
    const server = fakeListing(listingRows(7_000));
    const t = openTestMirror();
    open.push(t);
    const sleeps: number[] = [];
    // The request for the second page (cursor 1000) fails twice, then works.
    let secondPageFailures = [apiError(0), apiError(503)];
    const library = createMediaLibrary({
      mirror: () => t.mirror,
      readListing: async (cursor, limit, onRows) => {
        if (cursor === '1000' && secondPageFailures.length > 0) {
          server.calls.push({ cursor, limit });
          throw secondPageFailures.shift();
        }
        return server.readListing(cursor, limit, onRows);
      },
      classifyOwn: async () => new Map(),
      fetchFile: async () => {
        throw apiError(404);
      },
      now: () => 1_000_000,
      sleep: async (ms) => {
        sleeps.push(ms);
      },
      random: () => 0.5,
    });
    const all = await whole(library);
    expect(all.rows).toHaveLength(7_000);
    expect(all.error).toBeNull();
    expect(server.calls.map((c) => c.cursor)).toEqual([null, '1000', '1000', '1000', '6000']);
    expect(sleeps).toEqual([SNAPSHOT_PAGE_RETRY_MS[0], SNAPSHOT_PAGE_RETRY_MS[1]]);
  });

  test('a 429 waits the server\'s Retry-After', async () => {
    const server = fakeListing(listingRows(10));
    const h = harness(server);
    server.failNext(async () => apiError(429, { retryAfterSeconds: 9 }));
    await h.library.load();
    await h.library.settled();
    expect(h.sleeps).toEqual([9_000]);
    expect((await h.library.load()).rows).toHaveLength(10);
  });

  test('an old server whose body breaks off: the rows that arrived are kept and shown', async () => {
    const rows = listingRows(3_000);
    const server = fakeListing(rows, { paged: false });
    const h = harness(server);
    // Every try delivers the first 2,000 rows and then the connection drops.
    const cut = async (deliver) => {
      await deliver(rows.slice(0, 2_000));
      return apiError(0, { code: 'response_interrupted', rowsDelivered: 2_000 });
    };
    server.failNext(...Array.from({ length: SNAPSHOT_PAGE_RETRY_MS.length + 1 }, () => cut));
    const first = await h.library.load();
    expect(first.rows.length).toBeGreaterThan(0);
    await h.library.settled();
    const after = await h.library.load();
    expect(after.rows).toHaveLength(2_000);
    expect(after.rows[0].id).toBe('p-00000');
    expect(after.complete).toBe(false);
    expect(after.error).toMatchObject({ status: 0 });
    // It gave up after the ladder; an unforced load leaves the server alone for a while...
    const calls = server.calls.length;
    await h.library.load();
    expect(server.calls.length).toBe(calls);
    // ...and Retry (force) asks again at once, now successfully.
    const retried = await h.library.load({ force: true });
    expect(retried).toMatchObject({ complete: true, error: null });
    expect(retried.rows).toHaveLength(3_000);
  });

  test('nothing to show and the walk failed: the load rejects with the server\'s error', async () => {
    const server = fakeListing(listingRows(10));
    const h = harness(server);
    server.failNext(async () => apiError(401));
    await expect(h.library.load()).rejects.toMatchObject({ status: 401 });
    expect(h.sleeps).toEqual([]);
  });

  test('a walk cut by a kill continues at its cursor after a relaunch', async () => {
    // What a killed process leaves behind: 6,000 rows stored, the walk at cursor 6000.
    const rows = listingRows(9_000);
    const t = openTestMirror();
    open.push(t);
    t.mirror.beginMediaWalk(999_000);
    await t.mirror.ingestMediaRows(JSON.stringify(rows.slice(0, 6_000)));
    t.mirror.setMediaWalkCursor('6000', 3);
    const again = t.reopen();

    const server = fakeListing(rows);
    const library = createMediaLibrary({
      mirror: () => again,
      readListing: server.readListing,
      classifyOwn: async () => new Map(),
      fetchFile: async () => {
        throw apiError(404);
      },
      now: () => 1_000_000,
      sleep: async () => {},
    });
    // Rows from before the kill are there at once (the newest of them), with no request needed for them.
    const first = await library.load();
    expect(first.rows.length).toBeGreaterThanOrEqual(2_000);
    expect(first.rows[0].id).toBe('p-00000');
    await library.settled();
    // Only the pages after the stored cursor were asked for.
    expect(server.calls.map((c) => c.cursor)).toEqual(['6000']);
    const all = await whole(library);
    expect(all).toMatchObject({ complete: true });
    expect(all.rows).toHaveLength(9_000);
  });
});

describe('staying current without downloading again', () => {
  async function loaded(total = 50, options = {}) {
    const server = fakeListing(listingRows(total), options);
    const h = harness(server);
    await h.library.load();
    await h.library.settled();
    server.calls.length = 0;
    return { server, h };
  }

  test('a fresh listing is served from the mirror; an old one is walked again', async () => {
    const { server, h } = await loaded();
    await h.library.load();
    await h.library.load();
    expect(server.calls).toEqual([]);
    h.advance(MEDIA_REVALIDATE_MS + 1);
    const stale = await h.library.load();
    // The stored rows are returned at once; the walk runs behind them.
    expect(stale.rows).toHaveLength(50);
    await h.library.settled();
    expect(server.calls.length).toBe(1);
  });

  test('while sync keeps it current the listing is not walked again, up to a day', async () => {
    const { server, h } = await loaded();
    h.advance(MEDIA_REVALIDATE_MS * 3);
    h.library.noteSyncCurrent();
    await h.library.load();
    expect(server.calls).toEqual([]);
    h.advance(MEDIA_MAX_AGE_MS);
    h.library.noteSyncCurrent();
    await h.library.load();
    await h.library.settled();
    expect(server.calls.length).toBe(1);
  });

  test('sync lost: back to revalidating by age', async () => {
    const { server, h } = await loaded();
    h.library.noteSyncCurrent();
    h.advance(MEDIA_REVALIDATE_MS + 1);
    h.library.noteSyncLost();
    await h.library.load();
    await h.library.settled();
    expect(server.calls.length).toBe(1);
  });

  test('a second walk removes rows the server no longer lists', async () => {
    const { server, h } = await loaded(5);
    server.state.rows = server.state.rows.slice(0, 3);
    const after = await h.library.load({ force: true });
    expect(after.rows.map((r) => r.id)).toEqual(['p-00000', 'p-00001', 'p-00002']);
  });

  test('deleted files leave the listing at once', async () => {
    const { server, h } = await loaded(5);
    const before = h.notifications();
    h.library.noteFilesDeleted(['p-00001', 'p-00003', 'not-media']);
    expect((await h.library.load()).rows.map((r) => r.id)).toEqual(['p-00000', 'p-00002', 'p-00004']);
    expect(h.notifications()).toBe(before + 1);
    h.library.noteFilesDeleted(['not-media']);
    expect(h.notifications()).toBe(before + 1);
    expect(server.calls).toEqual([]);
  });

  test('this device\'s own upload arrives from its sync op, classified locally', async () => {
    const { server, h } = await loaded(2);
    // The sync client put the node in the tree, then reported the op.
    h.t.mirror.beginTreeWalk(1);
    await h.t.mirror.ingestTreePage(
      snapshotPage([mirrorNode('mine', { parent_id: 'camera-roll', created_at: '2026-06-01T00:00:00+00:00' }), mirrorNode('doc')], null),
    );
    h.t.mirror.finishTreeWalk();
    h.own.set('mine', true);
    h.own.set('doc', false);
    h.library.noteRemoteOp({ seq_id: 1, op_type: 'file_create', payload: { id: 'mine' }, created_at: '' });
    h.library.noteRemoteOp({ seq_id: 2, op_type: 'file_create', payload: { id: 'doc' }, created_at: '' });
    await h.library.settled();
    const rows = (await h.library.load()).rows;
    expect(rows.map((r) => r.id)).toEqual(['mine', 'p-00000', 'p-00001']);
    expect(rows[0]).toMatchObject({ is_media: true, parent_id: 'camera-roll', is_folder: false });
    expect(server.calls).toEqual([]);
    expect(h.fetched).toEqual([]);
  });

  test('an own upload is listed at the date the photo was taken, not at the upload', async () => {
    const t = openTestMirror();
    open.push(t);
    const server = fakeListing(listingRows(3));
    const library = createMediaLibrary({
      mirror: () => t.mirror,
      readListing: server.readListing,
      classifyOwn: async (ids) => new Map(ids.map((id) => [id, true])),
      ownTakenAt: async (ids) => new Map(ids.filter((id) => id === 'old-photo').map((id) => [id, '2019-06-01 12:00:00'])),
      fetchFile: async () => {
        throw apiError(404);
      },
      now: () => Date.UTC(2026, 11, 14),
      sleep: async () => {},
    });
    await whole(library);
    // The tree got both files from their sync ops, stamped "now".
    t.mirror.putNode(mirrorNode('old-photo', { created_at: '2026-12-14T00:00:00.000Z' }));
    t.mirror.putNode(mirrorNode('no-record', { created_at: '2026-12-14T00:00:00.000Z' }));
    library.noteRemoteOp({ seq_id: 1, op_type: 'file_create', payload: { id: 'old-photo' }, created_at: '' });
    library.noteRemoteOp({ seq_id: 2, op_type: 'file_create', payload: { id: 'no-record' }, created_at: '' });
    await library.settled();
    const rows = (await library.load()).rows;
    // The 2019 photo sorts last; the one without a record keeps the op's date and sorts first.
    expect(rows.map((r) => r.id)).toEqual(['no-record', 'p-00000', 'p-00001', 'p-00002', 'old-photo']);
    expect(rows[4].created_at.startsWith('2019-06-01')).toBe(true);
  });

  test('a file from another device is looked up by id; only media is listed', async () => {
    const { server, h } = await loaded(1);
    h.files.set('theirs', mediaRow('theirs', '2026-07-01T00:00:00+00:00'));
    h.files.set('their-doc', { ...mediaRow('their-doc', '2026-07-01T00:00:00+00:00'), is_media: false });
    for (const id of ['theirs', 'their-doc', 'vanished']) {
      h.library.noteRemoteOp({ seq_id: 1, op_type: 'file_create', payload: { id }, created_at: '' });
    }
    await h.library.settled();
    expect(h.fetched.sort()).toEqual(['their-doc', 'theirs', 'vanished']);
    expect((await h.library.load()).rows.map((r) => r.id)).toEqual(['theirs', 'p-00000']);
    expect(server.calls).toEqual([]);
  });

  test('many files of unknown kind at once: the listing is marked stale and walked again', async () => {
    const { server, h } = await loaded(1);
    for (let i = 0; i <= MEDIA_CLASSIFY_FETCH_LIMIT; i += 1) {
      h.library.noteRemoteOp({ seq_id: i, op_type: 'file_create', payload: { id: `x-${i}` }, created_at: '' });
    }
    await h.library.settled();
    expect(h.fetched).toEqual([]);
    h.library.noteSyncCurrent();
    await h.library.load();
    await h.library.settled();
    expect(server.calls.length).toBe(1);
  });

  test('rename, move, thumbnail and restore ops', async () => {
    const { server, h } = await loaded(2);
    const opOf = (type, payload) => ({ seq_id: 1, op_type: type, payload, created_at: '' });
    h.library.noteRemoteOp(opOf('file_rename', { id: 'p-00000', new_name_encrypted: 'renamed' }));
    h.library.noteRemoteOp(opOf('file_move', { id: 'p-00000', new_parent_id: 'elsewhere' }));
    h.library.noteRemoteOp(opOf('file_update', { id: 'p-00001', has_thumbnail: false, size_bytes: 5 }));
    h.library.noteRemoteOp(opOf('file_update', { id: 'not-in-listing', size_bytes: 5 }));
    const rows = (await h.library.load()).rows;
    expect(rows[0]).toMatchObject({ id: 'p-00000', name_encrypted: 'renamed', parent_id: 'elsewhere' });
    expect(rows[1]).toMatchObject({ id: 'p-00001', has_thumbnail: false, size_bytes: 5 });
    expect(server.calls).toEqual([]);
    h.library.noteSyncCurrent();
    h.library.noteRemoteOp(opOf('file_restore', { id: 'whatever' }));
    await h.library.load();
    await h.library.settled();
    expect(server.calls.length).toBe(1);
  });

  test('an unchanged listing hands back the same array (no re-render)', async () => {
    const { h } = await loaded(10);
    const a = (await h.library.load()).rows;
    const b = (await h.library.load()).rows;
    expect(b).toBe(a);
    h.library.noteFilesDeleted(['p-00000']);
    expect((await h.library.load()).rows).not.toBe(a);
  });
});

describe('a backup in progress (ops arrive several times a second)', () => {
  test('the listing is read from disk once, however many ops land while it is read', async () => {
    const rows = listingRows(13_000);
    const t = openTestMirror();
    open.push(t);
    t.mirror.beginMediaWalk(900_000);
    await t.mirror.ingestMediaRows(JSON.stringify(rows));
    t.mirror.finishMediaWalk(999_000);
    const reads: number[] = [];
    const library = createMediaLibrary({
      mirror: () => t.mirror,
      readListing: fakeListing(rows).readListing,
      classifyOwn: async (ids) => new Map(ids.map((id) => [id, true])),
      ownTakenAt: async (ids) => new Map(ids.map((id) => [id, '2027-03-01T00:00:00Z'])),
      fetchFile: async () => {
        throw apiError(404);
      },
      now: () => 1_000_000,
      sleep: async () => {},
      trace: (name, fields) => {
        if (name === 'media.read') reads.push(fields.rows);
      },
    });
    // Ops keep landing while the read's slices are fetched (it yields between slices).
    let n = 0;
    const pump = setInterval(() => {
      n += 1;
      t.mirror.putNode(mirrorNode(`up-${n}`, { parent_id: 'camera-roll' }));
      library.noteRemoteOp({ seq_id: n, op_type: 'file_create', payload: { id: `up-${n}` }, created_at: '' });
      library.noteRemoteOp({ seq_id: n, op_type: 'file_update', payload: { id: `p-${String(n).padStart(5, '0')}`, has_thumbnail: false }, created_at: '' });
      if (n % 3 === 0) library.noteFilesDeleted([`p-${String(5_000 + n).padStart(5, '0')}`]);
    }, 0);
    const first = await library.load();
    expect(first.rows).toHaveLength(2_000);
    for (let i = 0; i < 6; i += 1) {
      await library.settled();
      await library.load();
    }
    clearInterval(pump);
    await library.settled();
    const all = await library.load();
    // One read of the whole listing, although the listing never stopped changing.
    expect(reads).toHaveLength(1);
    expect(all.complete).toBe(true);
    // What is in memory is exactly what is on disk.
    const onDisk = new Map(t.mirror.mediaNewest(50_000).map((r) => [r.id, r]));
    expect(all.rows.length).toBe(onDisk.size);
    for (const row of all.rows) {
      const stored = onDisk.get(row.id);
      expect(stored).toBeDefined();
      expect(row.has_thumbnail).toBe(stored.has_thumbnail);
    }
    // Sorted newest first, the uploads (2027) on top.
    expect(all.rows[0].id.startsWith('up-')).toBe(true);
    const times = all.rows.map((r) => Date.parse(r.created_at));
    expect(times.every((time, i) => i === 0 || times[i - 1] >= time)).toBe(true);
    // Ops did land while the read ran (it yields between its slices).
    expect(n).toBeGreaterThanOrEqual(3);
  });
});

describe('applyRowEdits (edits from sync ops, applied to the rows in memory in one pass)', () => {
  const at = (minutesAgo: number) => new Date(Date.UTC(2026, 0, 1) - minutesAgo * 60_000).toISOString();
  const row = (id: string, minutesAgo: number, extra: Record<string, unknown> = {}) => ({ ...mediaRow(id, at(minutesAgo)), ...extra });
  const base = () => [row('a', 10), row('b', 20), row('c', 30)];
  const ids = (rows) => rows.map((r) => r.id);

  test('no edits, or edits that change nothing: the same array', () => {
    const rows = base();
    expect(applyRowEdits(rows, [])).toBe(rows);
    expect(applyRowEdits(rows, [{ kind: 'remove', ids: ['zz'] }])).toBe(rows);
    expect(applyRowEdits(rows, [{ kind: 'patch', id: 'zz', fields: { is_starred: true } }])).toBe(rows);
    // An add of a row that is listed is skipped.
    expect(applyRowEdits(rows, [{ kind: 'add', row: row('b', 1), replace: false }])).toBe(rows);
  });

  test('the given rows are never touched', () => {
    const rows = base();
    const copy = [...rows];
    const out = applyRowEdits(rows, [
      { kind: 'remove', ids: ['a'] },
      { kind: 'add', row: row('n', 0), replace: false },
      { kind: 'patch', id: 'b', fields: { is_starred: true } },
    ]);
    expect(rows).toEqual(copy);
    expect(rows[1].is_starred).toBe(false);
    expect(ids(out)).toEqual(['n', 'b', 'c']);
    expect(out[1].is_starred).toBe(true);
  });

  test('adds land at their date; ties go by id, larger first', () => {
    const out = applyRowEdits(base(), [
      { kind: 'add', row: row('old', 99), replace: false },
      { kind: 'add', row: row('new', 0), replace: false },
      { kind: 'add', row: row('mid', 25), replace: false },
      { kind: 'add', row: row('bb', 20), replace: false },
      { kind: 'add', row: row('aa', 20), replace: false },
    ]);
    expect(ids(out)).toEqual(['new', 'a', 'bb', 'b', 'aa', 'mid', 'c', 'old']);
  });

  test('a replacing add takes the place of the listed row, at its own date', () => {
    const out = applyRowEdits(base(), [{ kind: 'add', row: row('c', 5, { size_bytes: 7 }), replace: true }]);
    expect(ids(out)).toEqual(['c', 'a', 'b']);
    expect(out[0].size_bytes).toBe(7);
  });

  test('edits for one id apply in order', () => {
    // patch, remove, add again, patch: the re-added row with the last patch.
    const again = applyRowEdits(base(), [
      { kind: 'patch', id: 'b', fields: { size_bytes: 1 } },
      { kind: 'remove', ids: ['b'] },
      { kind: 'add', row: row('b', 15, { size_bytes: 2 }), replace: false },
      { kind: 'patch', id: 'b', fields: { is_starred: true } },
    ]);
    expect(ids(again)).toEqual(['a', 'b', 'c']);
    expect(again[1].size_bytes).toBe(2);
    expect(again[1].is_starred).toBe(true);
    expect(again[1].created_at).toBe(at(15));
    // add then remove: gone.
    expect(ids(applyRowEdits(base(), [{ kind: 'add', row: row('n', 0), replace: false }, { kind: 'remove', ids: ['n'] }]))).toEqual(['a', 'b', 'c']);
    // remove then a patch: a patch of a row that is gone does nothing.
    expect(ids(applyRowEdits(base(), [{ kind: 'remove', ids: ['a'] }, { kind: 'patch', id: 'a', fields: { size_bytes: 9 } }]))).toEqual(['b', 'c']);
    // an add (new id) then patches: the added row carries them.
    const added = applyRowEdits(base(), [
      { kind: 'add', row: row('n', 0), replace: false },
      { kind: 'patch', id: 'n', fields: { is_starred: true } },
      { kind: 'add', row: row('n', 50), replace: false },
    ]);
    expect(ids(added)).toEqual(['n', 'a', 'b', 'c']);
    expect(added[0].is_starred).toBe(true);
    // an add of a listed id is skipped, and the patch after it reaches the listed row.
    const listed = applyRowEdits(base(), [
      { kind: 'add', row: row('b', 0, { size_bytes: 5 }), replace: false },
      { kind: 'patch', id: 'b', fields: { is_starred: true } },
    ]);
    expect(ids(listed)).toEqual(['a', 'b', 'c']);
    expect(listed[1].created_at).toBe(at(20));
    expect(listed[1].is_starred).toBe(true);
  });

  test('applying edits to rows that already show them changes nothing more', () => {
    const edits = [
      { kind: 'add', row: row('n', 0), replace: false },
      { kind: 'remove', ids: ['a'] },
      { kind: 'patch', id: 'b', fields: { is_starred: true } },
      { kind: 'add', row: row('c', 3, { size_bytes: 4 }), replace: true },
    ];
    const once = applyRowEdits(base(), edits);
    const twice = applyRowEdits(once, edits);
    expect(twice).toEqual(once);
    expect(ids(once)).toEqual(['n', 'c', 'b']);
  });

  test('20,000 edits on 60,000 rows are one pass (well under a second)', () => {
    const rows = Array.from({ length: 60_000 }, (_, i) => row(`p-${String(i).padStart(6, '0')}`, i + 10));
    const edits = [];
    for (let i = 0; i < 10_000; i += 1) {
      edits.push({ kind: 'add', row: row(`n-${String(i).padStart(6, '0')}`, -i - 1), replace: false });
      edits.push({ kind: 'patch', id: `n-${String(i).padStart(6, '0')}`, fields: { is_starred: true } });
    }
    const started = performance.now();
    const out = applyRowEdits(rows, edits);
    const ms = performance.now() - started;
    expect(out).toHaveLength(70_000);
    expect(out[0].id).toBe('n-009999');
    expect(out[0].is_starred).toBe(true);
    expect(out[9_999].id).toBe('n-000000');
    expect(out[10_000].id).toBe('p-000000');
    expect(ms).toBeLessThan(1_000);
  });
});

describe('triggers that arrive faster than a read takes', () => {
  test('loads answered while the listing is read are owed one "rows" between them, not one each', async () => {
    const rows = listingRows(13_000);
    const t = openTestMirror();
    open.push(t);
    t.mirror.beginMediaWalk(900_000);
    await t.mirror.ingestMediaRows(JSON.stringify(rows));
    t.mirror.finishMediaWalk(999_000);
    const reads: number[] = [];
    const library = createMediaLibrary({
      mirror: () => t.mirror,
      readListing: fakeListing(rows).readListing,
      classifyOwn: async () => new Map(),
      fetchFile: async () => {
        throw apiError(404);
      },
      now: () => 1_000_000,
      sleep: async () => {},
      trace: (name, fields) => {
        if (name === 'media.read') reads.push(fields.rows);
      },
    });
    let rowsEvents = 0;
    const reloaded: Array<Promise<unknown>> = [];
    library.subscribe((change) => {
      if (change !== 'rows') return;
      rowsEvents += 1;
      // The screen: every 'rows' is one more load.
      reloaded.push(library.load());
    });
    // Six triggers land before the read is done (focus, the backup timer, sync ops).
    const answers = await Promise.all(Array.from({ length: 6 }, () => library.load()));
    for (const answer of answers) {
      expect(answer.rows).toHaveLength(2_000);
      expect(answer.complete).toBe(false);
    }
    // The newest rows were read from disk once for the six of them.
    expect(new Set(answers.map((answer) => answer.rows)).size).toBe(1);
    await library.settled();
    await Promise.all(reloaded);
    await library.settled();
    // One read of the whole listing, and ONE 'rows' for it: six would each have
    // become a load, and every read after that would have ended in more.
    expect(reads).toEqual([13_000]);
    expect(rowsEvents).toBe(1);
    const all = await library.load();
    expect(all.rows).toHaveLength(13_000);
    expect(all.complete).toBe(true);
    expect(reads).toEqual([13_000]);
  });
});

describe('folders for source membership', () => {
  test('null until the tree is whole, then the live folders', async () => {
    const h = harness(fakeListing([]));
    expect(h.library.folderRows()).toBeNull();
    h.t.mirror.beginTreeWalk(1);
    await h.t.mirror.ingestTreePage(
      snapshotPage(
        [mirrorNode('backups', { is_folder: true, name_encrypted: 'enc-backups' }), mirrorNode('cam', { is_folder: true, parent_id: 'backups' }), mirrorNode('file', { parent_id: 'cam' })],
        'more',
      ),
    );
    expect(h.library.folderRows()).toBeNull();
    await h.t.mirror.ingestTreePage(snapshotPage([mirrorNode('gone', { is_folder: true, is_trashed: true })], null));
    h.t.mirror.finishTreeWalk();
    const before = h.notifications();
    h.library.noteTreeReady();
    expect(h.notifications()).toBe(before + 1);
    expect(h.library.folderRows()).toEqual([
      { id: 'backups', parent_id: null, name_encrypted: 'enc-backups', is_folder: true },
      { id: 'cam', parent_id: 'backups', name_encrypted: '{"ct":"cam"}', is_folder: true },
    ]);
    expect(h.library.folderRows()).toBe(h.library.folderRows());
  });

  test('a backup writes files, not folders: the folder list is not read from disk again', async () => {
    const h = harness(fakeListing([]));
    h.t.mirror.beginTreeWalk(1);
    await h.t.mirror.ingestTreePage(
      snapshotPage([mirrorNode('backups', { is_folder: true }), mirrorNode('cam', { is_folder: true, parent_id: 'backups' })], null),
    );
    h.t.mirror.finishTreeWalk();
    let folderReads = 0;
    const realFolderRows = h.t.mirror.folderRows.bind(h.t.mirror);
    h.t.mirror.folderRows = () => {
      folderReads += 1;
      return realFolderRows();
    };
    const first = h.library.folderRows();
    expect(first).toHaveLength(2);
    expect(folderReads).toBe(1);
    // 500 uploads land: 500 file rows, and the sync cursor moves each time.
    for (let i = 0; i < 500; i += 1) {
      h.t.mirror.putNode(mirrorNode(`upload-${i}`, { parent_id: 'cam' }));
      h.t.mirror.setTreeSeq(100 + i);
      expect(h.library.folderRows()).toBe(first);
    }
    expect(folderReads).toBe(1);
    // A folder is made (or renamed, moved, trashed, deleted): read again.
    h.t.mirror.putNode(mirrorNode('album', { is_folder: true, parent_id: 'backups' }));
    expect(h.library.folderRows()).toHaveLength(3);
    expect(folderReads).toBe(2);
    h.t.mirror.setTrashed(['album'], true);
    expect(h.library.folderRows()).toHaveLength(2);
    expect(folderReads).toBe(3);
    h.t.mirror.deleteNodes(['cam']);
    expect(h.library.folderRows()).toHaveLength(1);
    expect(folderReads).toBe(4);
  });
});

describe('account boundary', () => {
  test('a closed mirror ends everything quietly', async () => {
    const server = fakeListing(listingRows(10));
    const h = harness(server);
    await h.library.load();
    await h.library.settled();
    h.t.mirror.close();
    expect(await h.library.load()).toBeNull();
    h.library.noteFilesDeleted(['p-00000']);
    h.library.noteRemoteOp({ seq_id: 1, op_type: 'file_rename', payload: { id: 'p-00000', new_name_encrypted: 'x' }, created_at: '' });
    expect(h.library.folderRows()).toBeNull();
  });
});
