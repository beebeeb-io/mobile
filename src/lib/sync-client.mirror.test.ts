// @ts-nocheck
// The sync client on the on-disk vault mirror (fix-all 2026-12-14, M3): the
// snapshot is read in pages into SQLite, a cut read continues where it was, a
// relaunch starts from the mirror, and nothing of the tree is cached as one
// array. The mirror is the real one (bun's SQLite); the server is a fake.
import { afterEach, beforeEach, describe, expect, mock, test } from 'bun:test';

const secureStore = new Map<string, string>();
mock.module('expo-secure-store', () => ({
  getItemAsync: async (key: string) => secureStore.get(key) ?? null,
  setItemAsync: async (key: string, value: string) => { secureStore.set(key, value); },
  deleteItemAsync: async (key: string) => { secureStore.delete(key); },
}));

mock.module('react-native', () => ({
  Platform: { OS: 'ios' },
  AppState: { currentState: 'active', addEventListener: () => ({ remove: () => {} }) },
}));

mock.module('react-native-sse', () => ({
  default: class FakeEventSource {
    addEventListener() {}
    close() {}
  },
}));

let getSnapshotCalls = 0;
let getSyncOpsCalls: number[] = [];
let getSyncOpsImpl: (since: number) => Promise<unknown[]> = async () => [];
mock.module('./api', () => ({
  getApiUrl: () => 'https://api.test',
  getToken: async () => 'session-token',
  getStreamToken: async () => ({ stream_token: 'tok', expires_at: '2099-01-01T00:00:00Z' }),
  submitSyncOps: async () => ({ applied: [], rejected: [] }),
  getSnapshot: async () => {
    getSnapshotCalls += 1;
    throw new Error('the unpaged snapshot must not be asked for on a mirrored tree');
  },
  getSyncOps: async (since: number) => {
    getSyncOpsCalls.push(since);
    return getSyncOpsImpl(since);
  },
}));

const savedIndexCalls: unknown[] = [];
let loadCachedIndexCalls = 0;
mock.module('./file-index-cache', () => ({
  loadCachedFileIndex: async () => {
    loadCachedIndexCalls += 1;
    return null;
  },
  saveCachedFileIndex: async (...args: unknown[]) => { savedIndexCalls.push(args); },
  clearCachedFileIndex: async () => {},
  fileIndexCacheWriteScope: () => ({ epoch: { generation: 0, accountId: null }, generation: 0 }),
}));

const fileProviderWrites: Array<{ ids: string[]; pruneParents?: unknown[]; prune?: boolean }> = [];
mock.module('./file-provider-mount', () => ({
  syncDecryptedEntriesToFileProvider: async (entries: Array<{ id: string }>, _names: unknown, _parent: unknown, options: { prune?: boolean; pruneParents?: unknown[] }) => {
    // A whole-folder write is recorded as before; a write of single files says it prunes nothing.
    if (options.prune === false) fileProviderWrites.push({ ids: entries.map((e) => e.id).sort(), prune: false });
    else fileProviderWrites.push({ ids: entries.map((e) => e.id).sort(), pruneParents: options.pruneParents });
  },
}));

mock.module('./device-identity', () => ({ getDeviceId: async () => 'device-1' }));

const { SyncClient } = await import('./sync-client');
const { mirrorNode, openTestMirror, snapshotPage } = await import('./vault-mirror.testing');

let open: Array<{ cleanup: () => void }> = [];
let clients: Array<{ stop: () => void }> = [];

beforeEach(() => {
  secureStore.clear();
  getSnapshotCalls = 0;
  getSyncOpsCalls = [];
  getSyncOpsImpl = async () => [];
  savedIndexCalls.length = 0;
  loadCachedIndexCalls = 0;
  fileProviderWrites.length = 0;
});
afterEach(() => {
  for (const c of clients) c.stop();
  clients = [];
  for (const t of open) t.cleanup();
  open = [];
});

/** A server tree of `total` nodes under one folder, paged `pageSize` at a time. */
function serverTree(total: number, pageSize: number, heads = 500) {
  const nodes = [mirrorNode('folder', { is_folder: true })];
  for (let i = 0; i < total - 1; i += 1) nodes.push(mirrorNode(`f-${String(i).padStart(5, '0')}`, { parent_id: 'folder' }));
  nodes.sort((a, b) => (a.id < b.id ? -1 : 1));
  const calls: Array<string | null> = [];
  let failures: Array<() => unknown> = [];
  return {
    calls,
    failNext: (...f: Array<() => unknown>) => { failures.push(...f); },
    fetchSnapshotPage: async (cursor: string | null, limit: number) => {
      calls.push(cursor);
      const failure = failures.shift();
      if (failure) throw failure();
      const start = cursor === null ? 0 : Number(cursor) + 1;
      const slice = nodes.slice(start, start + Math.min(pageSize, limit));
      const end = start + slice.length;
      return snapshotPage(slice, end >= nodes.length ? null : String(end - 1), heads, 9);
    },
  };
}

function mirrorFor(t, server, extra = {}) {
  const m = t.mirror;
  return {
    getNode: (id) => m.getNode(id),
    hasNode: (id) => m.hasNode(id),
    putNode: (node) => m.putNode(node),
    deleteNodes: (ids) => m.deleteNodes(ids),
    setTrashed: (ids, trashed) => m.setTrashed(ids, trashed),
    childrenOf: (parentId) => m.childrenOf(parentId),
    hasMoreChildrenThan: (parentId, count) => m.hasMoreChildrenThan(parentId, count),
    subtreeIds: (rootIds) => m.subtreeIds(rootIds),
    isTrashedOrUnderTrashed: (id) => m.isTrashedOrUnderTrashed(id),
    trashedFolderIds: () => m.trashedFolderIds(),
    folderNodes: () => m.folderNodes(),
    nodeCount: () => m.nodeCount(),
    forEachNodeBatch: (n, visit) => m.forEachNodeBatch(n, visit),
    clearTree: () => m.clearTree(),
    invalidateTree: () => m.invalidateTree(),
    isClosed: () => m.isClosed,
    treeState: () => m.treeState(),
    setTreeSeq: (seq) => m.setTreeSeq(seq),
    beginTreeWalk: (now) => m.beginTreeWalk(now),
    ingestTreePage: (body) => m.ingestTreePage(body),
    finishTreeWalk: () => m.finishTreeWalk(),
    fetchSnapshotPage: server.fetchSnapshotPage,
    fetchNode: async () => null,
    ...extra,
  };
}

function start(t, server, extra = {}) {
  const events: Array<{ type: string; rows?: number }> = [];
  const client = new SyncClient({ mirror: mirrorFor(t, server, extra), sleep: async () => {} });
  clients.push(client);
  client.subscribe((e) => events.push({ type: e.type, rows: e.rows }));
  return { client, events };
}

function op(seq: number, type: string, payload: Record<string, unknown>) {
  return { seq_id: seq, op_type: type, payload, created_at: '2026-01-01T00:00:00Z' };
}

const flush = () => new Promise((resolve) => setTimeout(resolve, 900));

describe('first start: the snapshot is read in pages into the mirror', () => {
  test('three pages, then the ops recorded since the walk began', async () => {
    const t = openTestMirror();
    open.push(t);
    const server = serverTree(25, 10);
    getSyncOpsImpl = async (since) => (since === 500 ? [op(501, 'file_create', { id: 'new', parent_id: 'folder', name_encrypted: 'n' })] : []);
    const { client, events } = start(t, server);
    await client.start();

    expect(server.calls).toEqual([null, '9', '19']);
    expect(getSnapshotCalls).toBe(0);
    expect(getSyncOpsCalls).toEqual([500]);
    expect(client.getLastSeq()).toBe(501);
    expect(client.isMirrored()).toBe(true);
    expect(client.getNodeCount()).toBe(26);
    expect(client.getChildren('folder')).toHaveLength(25);
    expect(client.getChildren(null).map((n) => n.id)).toEqual(['folder']);
    expect(client.getNode('new')).toMatchObject({ id: 'new', parent_id: 'folder' });
    expect(t.mirror.treeState()).toEqual({ complete: true, seq: 501, walk: null });
    expect(secureStore.get('bb_sync_last_seq')).toBe('501');

    const types = events.map((e) => e.type);
    expect(types.filter((x) => x === 'progress')).toHaveLength(3);
    expect(events.filter((e) => e.type === 'progress').map((e) => e.rows)).toEqual([10, 20, 25]);
    expect(types.indexOf('snapshot')).toBeGreaterThan(types.lastIndexOf('progress'));
    expect(types.indexOf('ready')).toBeGreaterThan(types.indexOf('snapshot'));
  });

  test('nothing of the tree is written to the index cache; the File Provider gets the changed folders', async () => {
    const t = openTestMirror();
    open.push(t);
    const { client } = start(t, serverTree(5, 10));
    await client.start();
    await flush();
    expect(savedIndexCalls).toEqual([]);
    expect(loadCachedIndexCalls).toBe(0);
    // The root listing after the first read.
    expect(fileProviderWrites).toEqual([{ ids: ['folder'], pruneParents: [null] }]);
  });
});

describe('a cut read continues, a relaunch starts from the mirror', () => {
  test('a page that keeps failing fails the start; the next start continues at that page', async () => {
    const t = openTestMirror();
    open.push(t);
    const server = serverTree(25, 10);
    const down = () => Object.assign(new Error('offline'), { status: 0 });
    // Page 1 arrives, then the network is gone for 7 tries of page 2.
    const first = start(t, server);
    const real = server.fetchSnapshotPage;
    let offline = false;
    first.client.mirror.fetchSnapshotPage = async (cursor, limit) => {
      if (offline) {
        server.calls.push(cursor);
        throw down();
      }
      const body = await real(cursor, limit);
      offline = true;
      return body;
    };
    await expect(first.client.start()).rejects.toMatchObject({ name: 'SnapshotWalkPausedError' });
    expect(server.calls.filter((c) => c === null)).toHaveLength(1);
    expect(t.mirror.treeState()).toMatchObject({ complete: false, walk: { cursor: '9', rows: 10 } });
    first.client.stop();

    // Relaunch: a new client on the same file.
    server.calls.length = 0;
    const second = start(t, server);
    await second.client.start();
    expect(server.calls).toEqual(['9', '19']);
    expect(second.client.getNodeCount()).toBe(25);
    expect(t.mirror.treeState()).toMatchObject({ complete: true, seq: 500 });
  });

  test('a later launch asks for no snapshot page: the mirror is the base, ops replay from its cursor', async () => {
    const t = openTestMirror();
    open.push(t);
    const server = serverTree(12, 10);
    const first = start(t, server);
    await first.client.start();
    first.client.stop();

    server.calls.length = 0;
    getSyncOpsCalls = [];
    getSyncOpsImpl = async (since) =>
      since === 500
        ? [
            op(510, 'file_rename', { id: 'f-00000', new_name_encrypted: 'renamed' }),
            op(511, 'file_trash', { id: 'f-00001' }),
            op(512, 'file_delete', { id: 'f-00002' }),
          ]
        : [];
    const again = t.reopen();
    const second = start({ mirror: again }, server);
    await second.client.start();

    expect(server.calls).toEqual([]);
    expect(getSnapshotCalls).toBe(0);
    expect(getSyncOpsCalls).toEqual([500]);
    expect(second.client.getLastSeq()).toBe(512);
    expect(second.client.getNode('f-00000')?.name_encrypted).toBe('renamed');
    expect(second.client.getNode('f-00001')?.is_trashed).toBe(true);
    expect(second.client.getNode('f-00002')).toBeUndefined();
    expect(again.treeState()).toEqual({ complete: true, seq: 512, walk: null });
  });
});

describe('ops on a mirrored tree', () => {
  async function ready() {
    const t = openTestMirror();
    open.push(t);
    const m = t.mirror;
    m.beginTreeWalk(1);
    await m.ingestTreePage(
      snapshotPage(
        [
          mirrorNode('a', { is_folder: true }),
          mirrorNode('b', { is_folder: true, parent_id: 'a' }),
          mirrorNode('c', { parent_id: 'b' }),
          mirrorNode('d', { parent_id: 'a' }),
          mirrorNode('other', { is_folder: true }),
        ],
        null,
        100,
      ),
    );
    m.finishTreeWalk();
    const server = serverTree(1, 10);
    const s = start(t, server);
    await s.client.start();
    return { t, ...s };
  }

  test('create, update, move, cascade trash and restore, delete', async () => {
    const { client, t } = await ready();
    const apply = (o) => client.applyRemoteOp(o);
    await apply(op(101, 'file_create', { id: 'e', parent_id: 'a', name_encrypted: 'e', size_bytes: 5 }));
    await apply(op(102, 'file_update', { id: 'e', size_bytes: 77, has_thumbnail: true }));
    await apply(op(103, 'file_move', { id: 'd', new_parent_id: 'other' }));
    expect(client.getNode('e')).toMatchObject({ size_bytes: 77, has_thumbnail: true, parent_id: 'a' });
    expect(client.getChildren('other').map((n) => n.id)).toEqual(['d']);
    expect(client.collectSubtreeIds(['a']).sort()).toEqual(['a', 'b', 'c', 'e']);

    await apply(op(104, 'file_trash', { id: 'a', cascade: true }));
    expect(['a', 'b', 'c', 'e'].map((id) => client.getNode(id)?.is_trashed)).toEqual([true, true, true, true]);
    expect(client.getNode('d')?.is_trashed).toBe(false);
    expect(client.getFolderNodes().map((n) => n.id)).toEqual(['other']);

    await apply(op(105, 'file_restore', { id: 'a', cascade: true }));
    expect(client.getNode('c')?.is_trashed).toBe(false);

    await apply(op(106, 'file_delete', { id: 'b', cascade: true }));
    expect(client.getNode('b')).toBeUndefined();
    expect(client.getNode('c')).toBeUndefined();
    expect(client.getNodeCount()).toBe(4);
    expect(client.getLastSeq()).toBe(106);
    expect(t.mirror.treeState().seq).toBe(106);
  });

  test('the File Provider write-through is the live children of the folders an op touched', async () => {
    const { client } = await ready();
    await flush();
    fileProviderWrites.length = 0;
    await client.applyRemoteOp(op(101, 'file_trash', { id: 'c' }));
    await flush();
    expect(fileProviderWrites).toEqual([{ ids: [], pruneParents: ['b'] }]);
    fileProviderWrites.length = 0;
    await client.applyRemoteOp(op(102, 'file_trash', { id: 'b' }));
    await client.applyRemoteOp(op(103, 'file_create', { id: 'z', parent_id: 'a', name_encrypted: 'z' }));
    await flush();
    expect(fileProviderWrites).toEqual([{ ids: ['d', 'z'], pruneParents: ['a', 'b'] }]);
  });

  test('a backup into a large folder writes through the new files, not the whole folder', async () => {
    const { client, t } = await ready();
    // 'other' holds 2,000 photos already (a camera-roll folder).
    for (let i = 0; i < 2_000; i += 1) t.mirror.putNode(mirrorNode(`old-${String(i).padStart(4, '0')}`, { parent_id: 'other' }));
    await flush();
    fileProviderWrites.length = 0;
    let wholeReads = 0;
    const realChildrenOf = t.mirror.childrenOf.bind(t.mirror);
    t.mirror.childrenOf = (parentId) => {
      if (parentId === 'other') wholeReads += 1;
      return realChildrenOf(parentId);
    };
    // Three uploads land, each with its thumbnail update.
    for (let i = 0; i < 3; i += 1) {
      await client.applyRemoteOp(op(101 + i * 2, 'file_create', { id: `new-${i}`, parent_id: 'other', name_encrypted: `n${i}` }));
      await client.applyRemoteOp(op(102 + i * 2, 'file_update', { id: `new-${i}`, has_thumbnail: true }));
    }
    await flush();
    expect(fileProviderWrites).toEqual([{ ids: ['new-0', 'new-1', 'new-2'], prune: false }]);
    expect(wholeReads).toBe(0);
    // Something leaves the folder: now it is written whole, with pruning.
    fileProviderWrites.length = 0;
    await client.applyRemoteOp(op(120, 'file_trash', { id: 'old-0007' }));
    await client.applyRemoteOp(op(121, 'file_create', { id: 'new-9', parent_id: 'other', name_encrypted: 'n9' }));
    await flush();
    expect(fileProviderWrites).toHaveLength(1);
    expect(fileProviderWrites[0].pruneParents).toEqual(['other']);
    expect(fileProviderWrites[0].ids).toHaveLength(2_003);
    expect(fileProviderWrites[0].ids).not.toContain('old-0007');
    expect(wholeReads).toBe(1);
  });

  test('a file created and deleted again before the write-through is not written', async () => {
    const { client, t } = await ready();
    for (let i = 0; i < 600; i += 1) t.mirror.putNode(mirrorNode(`old-${String(i).padStart(4, '0')}`, { parent_id: 'other' }));
    await flush();
    fileProviderWrites.length = 0;
    await client.applyRemoteOp(op(101, 'file_create', { id: 'kept', parent_id: 'other', name_encrypted: 'k' }));
    await client.applyRemoteOp(op(102, 'file_create', { id: 'brief', parent_id: 'other', name_encrypted: 'b' }));
    await client.applyRemoteOp(op(103, 'file_delete', { id: 'brief' }));
    await flush();
    // The delete marks the folder for a whole write: 'brief' is not in it, 'kept' is.
    expect(fileProviderWrites).toHaveLength(1);
    expect(fileProviderWrites[0].pruneParents).toEqual(['other']);
    expect(fileProviderWrites[0].ids).toContain('kept');
    expect(fileProviderWrites[0].ids).not.toContain('brief');
  });

  test('a restore of a node the tree never held fetches that one node', async () => {
    const t = openTestMirror();
    open.push(t);
    t.mirror.beginTreeWalk(1);
    await t.mirror.ingestTreePage(snapshotPage([mirrorNode('a', { is_folder: true })], null, 100));
    t.mirror.finishTreeWalk();
    const fetched: string[] = [];
    const { client } = start(t, serverTree(1, 10), {
      fetchNode: async (id) => {
        fetched.push(id);
        return mirrorNode(id, { parent_id: 'a' });
      },
    });
    await client.start();
    await client.applyRemoteOp(op(101, 'file_restore', { id: 'was-trashed' }));
    await new Promise((r) => setTimeout(r, 20));
    expect(fetched).toEqual(['was-trashed']);
    expect(client.getNode('was-trashed')).toMatchObject({ parent_id: 'a', is_trashed: false });
    expect(t.mirror.treeState().complete).toBe(true);
  });

  test('a cascade restore of an unknown folder marks the tree for a new read at the next start', async () => {
    const t = openTestMirror();
    open.push(t);
    t.mirror.beginTreeWalk(1);
    await t.mirror.ingestTreePage(snapshotPage([mirrorNode('a', { is_folder: true })], null, 100));
    t.mirror.finishTreeWalk();
    const { client } = start(t, serverTree(1, 10), {
      fetchNode: async (id) => mirrorNode(id, { is_folder: true }),
    });
    await client.start();
    await client.applyRemoteOp(op(101, 'file_restore', { id: 'old-folder', cascade: true }));
    await new Promise((r) => setTimeout(r, 20));
    expect(client.getNode('old-folder')).toBeDefined();
    expect(t.mirror.treeState().complete).toBe(false);
  });

  test('a closed mirror answers nothing and throws nothing', async () => {
    const { client, t } = await ready();
    t.mirror.close();
    expect(client.getChildren('a')).toEqual([]);
    expect(client.getNode('a')).toBeUndefined();
    expect(client.getNodeCount()).toBe(0);
    expect(client.collectSubtreeIds(['a'])).toEqual(['a']);
    await client.applyRemoteOp(op(200, 'file_create', { id: 'late', parent_id: 'a', name_encrypted: 'x' }));
    client.applyLocalOp('file_rename', { id: 'a', new_name_encrypted: 'y' });
  });
});
