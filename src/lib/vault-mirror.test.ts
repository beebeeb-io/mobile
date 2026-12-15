// @ts-nocheck
// vault-mirror: the on-disk tree and media listing (fix-all 2026-12-14, M2/M3).
// Runs the module's real SQL on bun's SQLite, on a file with two connections.
import { afterEach, describe, expect, test } from 'bun:test';

import { VaultMirror, VaultMirrorError } from './vault-mirror';
import { allMedia, mediaPage, mediaRow, mirrorNode, openTestMirror, snapshotPage, type TestMirror } from './vault-mirror.testing';

let open: TestMirror[] = [];
function fresh(owner?: string): TestMirror {
  const t = openTestMirror(owner);
  open.push(t);
  return t;
}
afterEach(() => {
  for (const t of open) t.cleanup();
  open = [];
});

describe('tree walk', () => {
  test('pages land with their position; the tree is complete only after the last page', async () => {
    const t = fresh();
    const m = t.mirror;
    expect(m.treeState()).toEqual({ complete: false, seq: 0, walk: null });

    m.beginTreeWalk(1_000);
    const first = await m.ingestTreePage(
      snapshotPage([mirrorNode('a', { is_folder: true }), mirrorNode('b', { parent_id: 'a' })], 'cursor-1', 100, 7),
    );
    expect(first.rows).toBe(2);
    expect(first.nextCursor).toBe('cursor-1');
    expect(m.treeState()).toEqual({
      complete: false,
      seq: 0,
      walk: { cursor: 'cursor-1', seqId: 100, userSeq: 7, rows: 2, pages: 1, startedAt: 1_000 },
    });

    // Later pages repeat the first page's heads; a different number must not move them.
    const last = await m.ingestTreePage(snapshotPage([mirrorNode('c', { parent_id: 'a' })], null, 999, 999));
    expect(last.nextCursor).toBeNull();
    expect(last.walk.seqId).toBe(100);
    expect(m.finishTreeWalk()).toBe(100);
    expect(m.treeState()).toEqual({ complete: true, seq: 100, walk: null });
    expect(m.nodeCount()).toBe(3);
    expect(m.childrenOf('a').map((n) => n.id).sort()).toEqual(['b', 'c']);
    expect(m.childrenOf(null).map((n) => n.id)).toEqual(['a']);
    expect(m.getNode('b')).toMatchObject({ id: 'b', parent_id: 'a', is_folder: false, is_trashed: false, size_bytes: 10 });
  });

  test('a walk survives a relaunch: the next page continues at the stored cursor', async () => {
    const t = fresh();
    t.mirror.beginTreeWalk(1_000);
    await t.mirror.ingestTreePage(snapshotPage([mirrorNode('a'), mirrorNode('b')], 'cursor-1'));
    const again = t.reopen();
    const state = again.treeState();
    expect(state.complete).toBe(false);
    expect(state.walk).toMatchObject({ cursor: 'cursor-1', rows: 2, pages: 1 });
    expect(again.nodeCount()).toBe(2);
    await again.ingestTreePage(snapshotPage([mirrorNode('c')], null));
    expect(again.finishTreeWalk()).toBe(100);
    expect(again.nodeCount()).toBe(3);
  });

  test('a cut or malformed body writes nothing and keeps the position', async () => {
    const t = fresh();
    const m = t.mirror;
    m.beginTreeWalk(1_000);
    await m.ingestTreePage(snapshotPage([mirrorNode('a')], 'cursor-1'));
    const whole = snapshotPage([mirrorNode('b'), mirrorNode('c')], 'cursor-2');
    await expect(m.ingestTreePage(whole.slice(0, whole.length - 40))).rejects.toThrow();
    await expect(m.ingestTreePage('{"error":"server_busy"}')).rejects.toBeInstanceOf(VaultMirrorError);
    expect(m.nodeCount()).toBe(1);
    expect(m.treeState().walk).toMatchObject({ cursor: 'cursor-1', rows: 1, pages: 1 });
    // The same page, whole, then goes in.
    await m.ingestTreePage(whole);
    expect(m.nodeCount()).toBe(3);
  });

  test('a body without next_cursor is reported as an unpaged answer', async () => {
    const t = fresh();
    t.mirror.beginTreeWalk(1);
    const result = await t.mirror.ingestTreePage(snapshotPage([mirrorNode('a')], undefined));
    expect(result.nextCursor).toBeUndefined();
  });

  test('a page body crosses into SQL once', async () => {
    const t = fresh();
    t.mirror.beginTreeWalk(1);
    const nodes = Array.from({ length: 500 }, (_, i) => mirrorNode(`n-${String(i).padStart(4, '0')}`));
    const body = snapshotPage(nodes, 'more');
    t.bound.length = 0;
    await t.mirror.ingestTreePage(body);
    expect(t.bound.filter((length) => length === body.length)).toHaveLength(1);
    expect(t.mirror.nodeCount()).toBe(500);
  });

  test('beginTreeWalk empties an earlier tree', async () => {
    const t = fresh();
    const m = t.mirror;
    m.beginTreeWalk(1);
    await m.ingestTreePage(snapshotPage([mirrorNode('a')], null));
    m.finishTreeWalk();
    m.beginTreeWalk(2);
    expect(m.nodeCount()).toBe(0);
    expect(m.treeState()).toMatchObject({ complete: false, seq: 0 });
  });
});

describe('tree reads and writes', () => {
  async function seeded(): Promise<VaultMirror> {
    const t = fresh();
    const m = t.mirror;
    m.beginTreeWalk(1);
    await m.ingestTreePage(
      snapshotPage(
        [
          mirrorNode('root-folder', { is_folder: true }),
          mirrorNode('sub', { is_folder: true, parent_id: 'root-folder' }),
          mirrorNode('deep', { is_folder: true, parent_id: 'sub' }),
          mirrorNode('f1', { parent_id: 'root-folder' }),
          mirrorNode('f2', { parent_id: 'sub' }),
          mirrorNode('f3', { parent_id: 'deep' }),
          mirrorNode('loose'),
        ],
        null,
      ),
    );
    m.finishTreeWalk();
    return m;
  }

  test('subtree, parents, folders', async () => {
    const m = await seeded();
    expect(m.subtreeIds(['sub']).sort()).toEqual(['deep', 'f2', 'f3', 'sub']);
    expect(m.subtreeIds(['missing'])).toEqual(['missing']);
    expect(m.subtreeIds([])).toEqual([]);
    expect(m.parentOf('f3')).toBe('deep');
    expect(m.parentOf('loose')).toBeNull();
    expect(m.parentOf('nope')).toBeUndefined();
    expect(m.folderNodes().map((n) => n.id).sort()).toEqual(['deep', 'root-folder', 'sub']);
    expect([...m.folderParents()].sort()).toEqual([
      ['deep', 'sub'],
      ['root-folder', null],
      ['sub', 'root-folder'],
    ]);
    expect(m.liveFileCount()).toBe(4);
  });

  test('trash flags travel through columns: readers see them without a row rewrite', async () => {
    const m = await seeded();
    m.setTrashed(m.subtreeIds(['sub']), true);
    expect(m.getNode('f3')?.is_trashed).toBe(true);
    expect(m.getNode('f1')?.is_trashed).toBe(false);
    expect(m.isTrashedOrUnderTrashed('f3')).toBe(true);
    expect(m.isTrashedOrUnderTrashed('f1')).toBe(false);
    expect(m.trashedFolderIds().sort()).toEqual(['deep', 'sub']);
    expect(m.folderNodes().map((n) => n.id)).toEqual(['root-folder']);
    expect(m.liveFileCount()).toBe(2);
    expect([...m.liveIdsAmong(['f1', 'f2', 'f3', 'gone'])]).toEqual(['f1']);
    m.setTrashed(['sub', 'deep', 'f2', 'f3'], false);
    expect(m.isTrashedOrUnderTrashed('f3')).toBe(false);
  });

  test('a trashed ancestor hides a descendant that is not itself trashed', async () => {
    const m = await seeded();
    m.setTrashed(['sub'], true);
    expect(m.getNode('f3')?.is_trashed).toBe(false);
    expect(m.isTrashedOrUnderTrashed('f3')).toBe(true);
  });

  test('put, move, delete', async () => {
    const m = await seeded();
    m.putNode({ ...m.getNode('f1'), parent_id: 'deep', size_bytes: 99 });
    expect(m.childrenOf('deep').map((n) => n.id).sort()).toEqual(['f1', 'f3']);
    expect(m.getNode('f1')?.size_bytes).toBe(99);
    m.deleteNodes(m.subtreeIds(['sub']));
    expect(m.nodeCount()).toBe(2);
    expect(m.hasNode('f1')).toBe(false);
    expect(m.hasNode('loose')).toBe(true);
  });

  test('forEachNodeBatch visits every node once, a batch at a time', async () => {
    const m = await seeded();
    const sizes: number[] = [];
    const ids: string[] = [];
    m.forEachNodeBatch(3, (nodes) => {
      sizes.push(nodes.length);
      for (const n of nodes) ids.push(n.id);
    });
    expect(sizes).toEqual([3, 3, 1]);
    expect(ids).toEqual([...ids].sort());
    expect(new Set(ids).size).toBe(7);
    let visits = 0;
    m.forEachNodeBatch(2, () => {
      visits += 1;
      return false;
    });
    expect(visits).toBe(1);
  });

  test('hasMoreChildrenThan counts direct children up to the limit', async () => {
    const t = openTestMirror();
    open.push(t);
    for (let i = 0; i < 12; i += 1) t.mirror.putNode(mirrorNode(`c-${i}`, { parent_id: 'dir' }));
    for (let i = 0; i < 3; i += 1) t.mirror.putNode(mirrorNode(`r-${i}`));
    expect(t.mirror.hasMoreChildrenThan('dir', 11)).toBe(true);
    expect(t.mirror.hasMoreChildrenThan('dir', 12)).toBe(false);
    expect(t.mirror.hasMoreChildrenThan('dir', 500)).toBe(false);
    expect(t.mirror.hasMoreChildrenThan(null, 2)).toBe(true);
    expect(t.mirror.hasMoreChildrenThan(null, 3)).toBe(false);
    expect(t.mirror.hasMoreChildrenThan('nobody', 0)).toBe(false);
  });

  test('the folder change count moves for folders, deletes and trash, not for a file', async () => {
    const t = openTestMirror();
    open.push(t);
    t.mirror.beginTreeWalk(1);
    await t.mirror.ingestTreePage(snapshotPage([mirrorNode('docs', { is_folder: true })], null));
    t.mirror.finishTreeWalk();
    let count = t.mirror.folderChangeCount;
    const moved = () => {
      const now = t.mirror.folderChangeCount;
      const did = now !== count;
      count = now;
      return did;
    };
    t.mirror.putNode(mirrorNode('file-1', { parent_id: 'docs' }));
    t.mirror.putNode(mirrorNode('file-1', { parent_id: null }));
    t.mirror.setTreeSeq(42);
    expect(moved()).toBe(false);
    t.mirror.putNode(mirrorNode('album', { is_folder: true }));
    expect(moved()).toBe(true);
    t.mirror.setTrashed(['album'], true);
    expect(moved()).toBe(true);
    t.mirror.deleteNodes(['album']);
    expect(moved()).toBe(true);
    t.mirror.invalidateTree();
    expect(moved()).toBe(true);
    t.mirror.beginTreeWalk(2);
    expect(moved()).toBe(true);
    await t.mirror.ingestTreePage(snapshotPage([mirrorNode('docs', { is_folder: true })], null));
    expect(moved()).toBe(true);
    t.mirror.clearTree();
    expect(moved()).toBe(true);
  });

  test('the cursor is stored only on a complete tree', async () => {
    const t = fresh();
    t.mirror.setTreeSeq(55);
    expect(t.mirror.treeState().seq).toBe(0);
    const m = await seeded();
    m.setTreeSeq(123);
    expect(m.treeState()).toMatchObject({ complete: true, seq: 123 });
  });
});

describe('the two connections', () => {
  test('ops written from the JS thread while pages are ingested all land; no write waits for a JS turn', async () => {
    const t = fresh();
    const m = t.mirror;
    m.beginTreeWalk(1);
    await m.ingestTreePage(snapshotPage([mirrorNode('seed')], 'c0'));
    m.beginMediaWalk(1);
    // Pages on the bulk connection, with sync writes on the main connection interleaved at every await point.
    const pages: Array<Promise<unknown>> = [];
    let writes = 0;
    const started = Date.now();
    for (let page = 0; page < 12; page += 1) {
      const nodes = Array.from({ length: 400 }, (_, i) => mirrorNode(`p${page}-${i}`));
      pages.push(m.ingestTreePage(snapshotPage(nodes, `c${page + 1}`)));
      pages.push(m.ingestMediaRows(JSON.stringify(Array.from({ length: 200 }, (_, i) => mediaRow(`m${page}-${i}`, '2026-01-01T00:00:00+00:00')))));
      for (let i = 0; i < 20; i += 1) {
        // What the sync client does for an op that arrives mid-page.
        m.putNode(mirrorNode(`op-${page}-${i}`));
        m.putMediaRowIfAbsent(mediaRow(`own-${page}-${i}`, '2026-02-01T00:00:00+00:00'));
        writes += 1;
        await Promise.resolve();
      }
    }
    await Promise.all(pages);
    const elapsed = Date.now() - started;
    expect(m.nodeCount()).toBe(1 + 12 * 400 + writes);
    expect(m.mediaCount()).toBe(12 * 200 + writes);
    expect(m.treeState().walk).toMatchObject({ rows: 1 + 12 * 400, pages: 13, cursor: 'c12' });
    // A lock held across a JS turn would cost a 5 s busy wait per collision.
    expect(elapsed).toBeLessThan(4_000);
  });
});

describe('account boundary', () => {
  test('another owner opens an empty mirror; the same owner keeps everything', async () => {
    const t = fresh('user-a');
    t.mirror.beginTreeWalk(1);
    await t.mirror.ingestTreePage(snapshotPage([mirrorNode('a')], null));
    t.mirror.finishTreeWalk();
    t.mirror.beginMediaWalk(1);
    await t.mirror.ingestMediaPage(mediaPage([mediaRow('p1', '2026-01-01T00:00:00+00:00')], null));
    t.mirror.finishMediaWalk(2);

    const same = t.reopen('user-a');
    expect(same.treeState().complete).toBe(true);
    expect(same.nodeCount()).toBe(1);
    expect(same.mediaCount()).toBe(1);

    const other = t.reopen('user-b');
    expect(other.owner).toBe('user-b');
    expect(other.nodeCount()).toBe(0);
    expect(other.mediaCount()).toBe(0);
    expect(other.treeState()).toEqual({ complete: false, seq: 0, walk: null });
    expect(other.mediaState().complete).toBe(false);
  });

  test('a closed mirror refuses every call', () => {
    const t = fresh();
    const m = t.mirror;
    m.close();
    expect(m.isClosed).toBe(true);
    expect(() => m.nodeCount()).toThrow(VaultMirrorError);
    expect(() => m.getNode('a')).toThrow(VaultMirrorError);
    expect(m.ingestTreePage('{}')).rejects.toBeInstanceOf(VaultMirrorError);
  });
});

describe('media listing', () => {
  test('pages fill the listing newest first; the walk position is stored with each page', async () => {
    const t = fresh();
    const m = t.mirror;
    expect(m.mediaState()).toEqual({ complete: false, rows: 0, fetchedAt: null, version: null, walk: null });
    m.beginMediaWalk(10);
    const first = await m.ingestMediaPage(
      mediaPage([mediaRow('p3', '2026-03-01T00:00:00+00:00'), mediaRow('p2', '2026-02-01T00:00:00+00:00')], 'c1', 41),
    );
    expect(first).toMatchObject({ rows: 2, nextCursor: 'c1', version: 41 });
    expect(m.mediaState()).toMatchObject({ complete: false, rows: 2, walk: { cursor: 'c1', rows: 2, pages: 1, version: 41 } });
    await m.ingestMediaPage(mediaPage([mediaRow('p1', '2026-01-01T00:00:00+00:00')], null, 42));
    expect(m.finishMediaWalk(99)).toBe(3);
    expect(m.mediaState()).toEqual({ complete: true, rows: 3, fetchedAt: 99, version: 41, walk: null });
    expect(allMedia(m).map((r) => r.id)).toEqual(['p3', 'p2', 'p1']);
    // Slices: storage order, a rowid to continue from, empty at the end.
    const one = m.mediaRowsSlice(2, 0);
    expect(one.rows).toHaveLength(2);
    const two = m.mediaRowsSlice(2, one.lastRowid);
    expect(two.rows).toHaveLength(1);
    expect(m.mediaRowsSlice(2, two.lastRowid)).toEqual({ rows: [], lastRowid: two.lastRowid });
    expect(new Set([...one.rows, ...two.rows].map((r) => r.id))).toEqual(new Set(['p1', 'p2', 'p3']));
    expect(allMedia(m)[0]).toMatchObject({ is_media: true, thumbnail_bytes: 4000, parent_id: 'camera-roll' });
    // The first screen: the newest rows, newest first.
    expect(m.mediaNewest(2).map((r) => r.id)).toEqual(['p3', 'p2']);
  });

  test('slices cover every row once, whatever their dates', async () => {
    const t = fresh();
    const m = t.mirror;
    m.beginMediaWalk(1);
    const same = '2026-05-05T10:00:00+00:00';
    await m.ingestMediaPage(mediaPage(['a', 'b', 'c', 'd', 'e'].map((id) => mediaRow(id, same)), null));
    m.finishMediaWalk(2);
    const seen: string[] = [];
    let after = 0;
    for (;;) {
      const slice = m.mediaRowsSlice(2, after);
      for (const r of slice.rows) seen.push(r.id);
      if (slice.rows.length < 2) break;
      after = slice.lastRowid;
    }
    expect(seen.sort()).toEqual(['a', 'b', 'c', 'd', 'e']);
    expect(m.mediaNewest(10).map((r) => r.id)).toEqual(['e', 'd', 'c', 'b', 'a']);
  });

  test('a second walk keeps the rows on screen and removes what the server no longer lists', async () => {
    const t = fresh();
    const m = t.mirror;
    m.beginMediaWalk(1);
    await m.ingestMediaPage(
      mediaPage([mediaRow('keep', '2026-02-01T00:00:00+00:00'), mediaRow('gone', '2026-01-01T00:00:00+00:00')], null),
    );
    m.finishMediaWalk(2);

    m.beginMediaWalk(3);
    // While the second walk runs, the first walk's rows are all still there.
    expect(m.mediaCount()).toBe(2);
    expect(m.mediaState()).toMatchObject({ complete: true, rows: 2 });
    await m.ingestMediaPage(
      mediaPage([mediaRow('new', '2026-03-01T00:00:00+00:00'), mediaRow('keep', '2026-02-01T00:00:00+00:00', { size_bytes: 7 })], null),
    );
    expect(m.mediaCount()).toBe(3);
    expect(m.finishMediaWalk(4)).toBe(2);
    expect(allMedia(m).map((r) => r.id)).toEqual(['new', 'keep']);
    expect(allMedia(m)[1].size_bytes).toBe(7);
  });

  test('an abandoned walk removes nothing and does not mark the listing complete', async () => {
    const t = fresh();
    const m = t.mirror;
    m.beginMediaWalk(1);
    await m.ingestMediaPage(mediaPage([mediaRow('p1', '2026-01-01T00:00:00+00:00')], 'more'));
    m.abandonMediaWalk();
    expect(m.mediaState()).toMatchObject({ complete: false, rows: 1, walk: null });
  });

  test('streamed batches (a server without paging) go in the same way', async () => {
    const t = fresh();
    const m = t.mirror;
    m.beginMediaWalk(1);
    await m.ingestMediaRows(JSON.stringify([mediaRow('p2', '2026-02-01T00:00:00+00:00'), mediaRow('p1', '2026-01-01T00:00:00+00:00')]));
    const walk = await m.ingestMediaRows(JSON.stringify([mediaRow('p0', '2025-12-01T00:00:00+00:00')]));
    expect(walk).toMatchObject({ rows: 3, pages: 2 });
    m.finishMediaWalk(5);
    expect(m.mediaState()).toMatchObject({ complete: true, rows: 3, version: null });
  });

  test('single-row edits and the change counter', async () => {
    const t = fresh();
    const m = t.mirror;
    m.beginMediaWalk(1);
    await m.ingestMediaPage(mediaPage([mediaRow('p1', '2026-01-01T00:00:00+00:00')], null));
    m.finishMediaWalk(2);
    const before = m.mediaChangeCount;
    m.putMediaRow(mediaRow('mine', '2026-06-01T00:00:00+00:00'));
    m.patchMediaRow('p1', { has_thumbnail: false });
    m.patchMediaRow('unknown', { has_thumbnail: false });
    expect(m.mediaChangeCount).toBe(before + 2);
    expect(m.hasMedia('mine')).toBe(true);
    expect(allMedia(m).map((r) => [r.id, r.has_thumbnail])).toEqual([
      ['mine', true],
      ['p1', false],
    ]);
    m.removeMedia(['p1', 'nope']);
    expect(m.mediaCount()).toBe(1);
    m.removeMedia(['nope']);
    expect(m.mediaChangeCount).toBe(before + 3);
    // A row added by hand survives the next walk only if the server lists it.
    m.beginMediaWalk(3);
    await m.ingestMediaPage(mediaPage([], null));
    expect(m.finishMediaWalk(4)).toBe(0);
  });

  test('a listing row takes its key path and version from the tree when the file is there', async () => {
    const t = fresh();
    const m = t.mirror;
    m.beginMediaWalk(1);
    await m.ingestMediaPage(
      mediaPage([mediaRow('requested', '2026-02-01T00:00:00+00:00'), mediaRow('plain', '2026-01-01T00:00:00+00:00')], null),
    );
    m.finishMediaWalk(2);
    // Before the tree knows the files: the rows as the listing sent them.
    expect(allMedia(m)[0].file_request_id).toBeUndefined();
    m.beginTreeWalk(1);
    await m.ingestTreePage(
      snapshotPage(
        [
          mirrorNode('requested', { file_request_id: 'req-1', sender_ephemeral_pubkey: 'pub', wrapped_content_key: 'wrapped', version_number: 4, storage_pool_id: 'pool-1' }),
          mirrorNode('plain', { version_number: 2 }),
        ],
        null,
      ),
    );
    m.finishTreeWalk();
    const [requested, plain] = allMedia(m);
    expect(requested).toMatchObject({ id: 'requested', file_request_id: 'req-1', sender_ephemeral_pubkey: 'pub', wrapped_content_key: 'wrapped', version_number: 4, storage_pool_id: 'pool-1', is_media: true });
    expect(plain).toMatchObject({ id: 'plain', version_number: 2 });
    expect(plain.file_request_id).toBeUndefined();
    // A node written by an op (not by a page) carries the same columns.
    m.putNode(mirrorNode('plain', { version_number: 9, storage_pool_id: 'pool-9' }));
    expect(allMedia(m)[1]).toMatchObject({ id: 'plain', version_number: 9, storage_pool_id: 'pool-9' });
  });

  test('stale and touched', async () => {
    const t = fresh();
    const m = t.mirror;
    m.touchMedia(5, 1);
    expect(m.mediaState().complete).toBe(false);
    m.beginMediaWalk(1);
    await m.ingestMediaPage(mediaPage([], null, 9));
    m.finishMediaWalk(100);
    m.touchMedia(200, null);
    expect(m.mediaState()).toMatchObject({ complete: true, fetchedAt: 200, version: 9 });
    m.markMediaStale();
    expect(m.mediaState()).toMatchObject({ complete: true, fetchedAt: 0, version: null });
  });
});

describe('scale', () => {
  test('60 pages of 5,000 nodes: 300,000 rows, queries stay narrow', async () => {
    const t = fresh();
    const m = t.mirror;
    m.beginTreeWalk(1);
    const PAGES = 60;
    const PER = 5_000;
    const name = 'x'.repeat(560);
    let id = 0;
    const started = Date.now();
    for (let page = 0; page < PAGES; page += 1) {
      const nodes = [];
      for (let i = 0; i < PER; i += 1) {
        const n = id;
        id += 1;
        // Folder every 12th row; children hang under the latest folder.
        const isFolder = n % 12 === 0;
        nodes.push(
          mirrorNode(`id-${String(n).padStart(7, '0')}`, {
            is_folder: isFolder,
            parent_id: isFolder ? null : `id-${String(n - (n % 12)).padStart(7, '0')}`,
            name_encrypted: name,
          }),
        );
      }
      await m.ingestTreePage(snapshotPage(nodes, page === PAGES - 1 ? null : `c-${page}`));
    }
    m.finishTreeWalk();
    const ingestMs = Date.now() - started;
    expect(m.nodeCount()).toBe(PAGES * PER);
    const q = Date.now();
    expect(m.childrenOf('id-0000120')).toHaveLength(11);
    expect(m.getNode('id-0299999')?.parent_id).toBe('id-0299988');
    expect(m.folderParents().size).toBe((PAGES * PER) / 12);
    expect(m.liveFileCount()).toBe(PAGES * PER - (PAGES * PER) / 12);
    const queryMs = Date.now() - q;
    console.log(`vault-mirror scale: ingest ${ingestMs} ms for ${PAGES * PER} rows, 4 queries ${queryMs} ms`);
    expect(queryMs).toBeLessThan(5_000);
  }, 180_000);
});
