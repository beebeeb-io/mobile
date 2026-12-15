/**
 * vault-mirror — the account's file tree and media listing, kept on disk (SQLite).
 *
 * Why (2026-12-14): the app held the whole vault in the JS heap, several times
 * over (the sync tree, the /files/index rows, the cache it wrote from them).
 * On an account of 341,379 rows that is several hundred MB per copy and one
 * response body of ~400 MB per load, so sync never started and Photos never
 * listed. The mirror turns that around:
 *
 *   - rows live in SQLite; the JS heap holds what a screen asks for (one
 *     folder's children, the media rows, one node);
 *   - a server page goes into the database as TEXT in one native statement
 *     (`json_each`), so JS never parses or holds a page's rows;
 *   - every page commits together with the position after it, so a dropped
 *     connection, a kill or a relaunch continues at the next page;
 *   - it is a cache of server state: it lives in Library/Caches, is bound to
 *     one account (`owner`), and is thrown away whenever it cannot be trusted.
 *
 * Two tables:
 *   - `nodes`: the sync tree (GET /sync/snapshot pages, then sync ops);
 *   - `media`: the Photos listing (GET /files/media rows).
 *
 * Two connections on the same file (WAL): `main` is used synchronously from
 * the JS thread (point reads, one folder, an op), `bulk` asynchronously for
 * page ingests, so a 5,000-row insert never blocks a render.
 *
 * The one rule between them: a write transaction never stays open across a JS
 * turn. `main` begins and commits inside one synchronous call chain. `bulk`
 * first stages the response body in a temp table (no lock on the database
 * file) and then runs its whole transaction as ONE native call. Measured the
 * hard way: a `bulk` transaction spread over several awaited statements held
 * the write lock while it waited for the JS thread, and the JS thread sat in a
 * synchronous write waiting for that lock, 5 seconds at a time, for every sync
 * op that arrived during a page.
 *
 * This module knows nothing about HTTP or React. `vault-mirror-native.ts`
 * opens it with expo-sqlite; tests open it with bun:sqlite.
 */

import type { FileEntry, SyncNode } from './api';

export type SqlParam = string | number | null;

/** The part of a SQLite connection the mirror uses. expo-sqlite's `SQLiteDatabase` fits as is. */
export interface MirrorConnection {
  execSync(source: string): void;
  runSync(source: string, params: SqlParam[]): { changes: number };
  getFirstSync<T>(source: string, params: SqlParam[]): T | null;
  getAllSync<T>(source: string, params: SqlParam[]): T[];
  execAsync(source: string): Promise<void>;
  runAsync(source: string, params: SqlParam[]): Promise<{ changes: number }>;
  getAllAsync<T>(source: string, params: SqlParam[]): Promise<T[]>;
  closeSync(): void;
}

export interface MirrorConnections {
  main: MirrorConnection;
  bulk: MirrorConnection;
}

/** Bump when a table or a stored shape changes: an older file is dropped, not migrated. */
export const VAULT_MIRROR_SCHEMA = 2;

const SCHEMA_SQL = `
CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS nodes (
  id TEXT PRIMARY KEY,
  parent_id TEXT,
  is_folder INTEGER NOT NULL DEFAULT 0,
  is_trashed INTEGER NOT NULL DEFAULT 0,
  -- Three facts the media listing lacks and a photo needs when it is opened,
  -- kept as columns so joining them costs no JSON parse: the version, the pool,
  -- and whether the file came through a file request (its key path differs).
  version_number INTEGER,
  storage_pool_id TEXT,
  req INTEGER NOT NULL DEFAULT 0,
  data TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS nodes_parent ON nodes(parent_id);
CREATE INDEX IF NOT EXISTS nodes_folder ON nodes(id) WHERE is_folder = 1;
CREATE INDEX IF NOT EXISTS nodes_trashed ON nodes(id) WHERE is_trashed = 1;
CREATE TABLE IF NOT EXISTS media (
  id TEXT PRIMARY KEY,
  created_at TEXT NOT NULL DEFAULT '',
  gen INTEGER NOT NULL DEFAULT 0,
  data TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS media_newest ON media(created_at DESC, id DESC);
`;

/** Page size of a newly created mirror file. */
const MIRROR_PAGE_BYTES = 8_192;

/** How long either connection waits for the other's write before SQLITE_BUSY. */
const BUSY_TIMEOUT_MS = 5_000;

function pragmas(connection: MirrorConnection): void {
  connection.execSync(`PRAGMA busy_timeout = ${BUSY_TIMEOUT_MS};`);
  connection.execSync('PRAGMA journal_mode = WAL;');
  connection.execSync('PRAGMA synchronous = NORMAL;');
}

/**
 * A response body is bound ONCE, into this one-row temp table of the bulk
 * connection; the statements that read it then run inside SQLite. Binding a
 * multi-megabyte string copies it across the JS/native boundary each time.
 */
const PAGE_TABLE_SQL = 'CREATE TEMP TABLE IF NOT EXISTS mirror_page (body TEXT NOT NULL);';

/** The top-level members of the staged body: one row per key. */
const PAGE_MEMBERS_SQL = 'SELECT j.key AS key, j.type AS type, j.atom AS atom FROM temp.mirror_page p, json_each(p.body) j';

interface PageMember {
  key: string;
  type: string;
  atom: string | number | null;
}

function member(members: PageMember[], key: string): PageMember | undefined {
  return members.find((m) => m.key === key);
}

/** `undefined`: no such member (the server does not page). `null`: last page. */
function cursorOf(members: PageMember[]): string | null | undefined {
  const m = member(members, 'next_cursor');
  if (!m) return undefined;
  return m.type === 'text' && typeof m.atom === 'string' ? m.atom : null;
}

function integerOf(members: PageMember[], key: string): number | null {
  const m = member(members, key);
  return m && m.type === 'integer' && typeof m.atom === 'number' ? m.atom : null;
}

// ---------------------------------------------------------------------------
// States
// ---------------------------------------------------------------------------

/** A snapshot walk in progress (persisted with every page). */
export interface TreeWalkState {
  /** The cursor for the next page; null before the first page. */
  cursor: string | null;
  /** The heads the first page answered (every later page repeats them). */
  seqId: number;
  userSeq: number;
  /** Rows written so far. */
  rows: number;
  /** Pages written so far. */
  pages: number;
  /** Epoch ms the walk began. */
  startedAt: number;
}

export interface TreeState {
  /** True once a walk reached its last page: `nodes` is a whole tree as of `seq`. */
  complete: boolean;
  /** The sync cursor `nodes` is current to (ops above it are not applied yet). */
  seq: number;
  walk: TreeWalkState | null;
}

/** What one snapshot page did. */
export interface TreePageResult {
  /** Rows in this page. */
  rows: number;
  /** `undefined`: the server answered without `next_cursor` (it does not page: the body is the whole tree). */
  nextCursor: string | null | undefined;
  walk: TreeWalkState;
}

export interface MediaState {
  /** True once a listing walk reached its end: `media` is the whole listing as of `fetchedAt`. */
  complete: boolean;
  /** Rows in the table right now (also while a walk is filling it). */
  rows: number;
  /** Epoch ms the last complete walk ended; null when there never was one. */
  fetchedAt: number | null;
  /** The server's index version at the last complete walk; null when the server sent none. */
  version: number | null;
  /** The walk in progress: its generation, where it continues, how many rows it wrote. */
  walk: MediaWalkState | null;
}

export interface MediaWalkState {
  gen: number;
  cursor: string | null;
  rows: number;
  pages: number;
  startedAt: number;
  /** The index version of the first page (null: the server sent none). */
  version: number | null;
}

export interface MediaPageResult {
  rows: number;
  nextCursor: string | null | undefined;
  version: number | null;
  walk: MediaWalkState;
}

export class VaultMirrorError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'VaultMirrorError';
  }
}

interface NodeRow {
  id: string;
  parent_id: string | null;
  is_trashed: number;
  data: string;
}

function readMeta<T>(connection: MirrorConnection, key: string): T | null {
  const row = connection.getFirstSync<{ v: string }>('SELECT v FROM meta WHERE k = ?', [key]);
  if (!row) return null;
  try {
    return JSON.parse(row.v) as T;
  } catch {
    return null;
  }
}

function writeMeta(connection: MirrorConnection, key: string, value: unknown): void {
  connection.runSync('INSERT OR REPLACE INTO meta (k, v) VALUES (?, ?)', [key, JSON.stringify(value)]);
}

function deleteMeta(connection: MirrorConnection, key: string): void {
  connection.runSync('DELETE FROM meta WHERE k = ?', [key]);
}

/** The columns are the truth for the two fields ops rewrite in bulk; `data` carries the rest. */
function nodeFromRow(row: NodeRow): SyncNode | undefined {
  try {
    const node = JSON.parse(row.data) as SyncNode;
    node.parent_id = row.parent_id ?? null;
    node.is_trashed = row.is_trashed === 1;
    return node;
  } catch {
    return undefined;
  }
}

const NODE_COLUMNS = 'id, parent_id, is_trashed, data';

/** Ids per statement when a list is passed as JSON text. */
const ID_BATCH = 2_000;

export class VaultMirror {
  private closed = false;
  /** Bulk statements run one at a time, in call order. */
  private bulkTail: Promise<unknown> = Promise.resolve();
  /** Bumped by every write to `media`; readers use it to know a cached read is stale. */
  private mediaRevision = 0;
  /** Bumped by every write that can change which folders exist, their names or their parents. */
  private folderRevision = 0;

  private constructor(
    private readonly main: MirrorConnection,
    private readonly bulk: MirrorConnection,
    readonly owner: string,
  ) {}

  /**
   * Open the mirror for `owner` over two already-open connections. A file of
   * another schema or another account is emptied in place. Throws
   * `VaultMirrorError` when the database cannot be used (the caller then goes
   * without a mirror).
   */
  static open(connections: MirrorConnections, owner: string): VaultMirror {
    const { main, bulk } = connections;
    try {
      // A new file: larger pages before anything is written. A row is about
      // 1.3 KB (a 600-character encrypted name), which packs badly into 4 KB
      // pages (measured: 664 MB on disk for 474 MB of rows).
      const pages = main.getFirstSync<{ page_count: number }>('PRAGMA page_count', [])?.page_count ?? 0;
      if (pages === 0) main.execSync(`PRAGMA page_size = ${MIRROR_PAGE_BYTES};`);
      pragmas(main);
      pragmas(bulk);
      bulk.execSync(PAGE_TABLE_SQL);
      const version = main.getFirstSync<{ user_version: number }>('PRAGMA user_version', [])?.user_version ?? 0;
      if (version !== VAULT_MIRROR_SCHEMA) {
        main.execSync('DROP TABLE IF EXISTS nodes; DROP TABLE IF EXISTS media; DROP TABLE IF EXISTS meta;');
        main.execSync(SCHEMA_SQL);
        main.execSync(`PRAGMA user_version = ${VAULT_MIRROR_SCHEMA};`);
      } else {
        main.execSync(SCHEMA_SQL);
      }
      const stored = readMeta<string>(main, 'owner');
      if (stored !== owner) {
        // Another account's rows (or none): start empty. Dropping is immediate
        // whatever the size; deleting 300,000 rows one by one is not.
        main.execSync('DROP TABLE IF EXISTS nodes; DROP TABLE IF EXISTS media; DROP TABLE IF EXISTS meta;');
        main.execSync(SCHEMA_SQL);
        writeMeta(main, 'owner', owner);
      }
    } catch (err) {
      throw new VaultMirrorError(`vault mirror could not be opened: ${err instanceof Error ? err.message : String(err)}`);
    }
    return new VaultMirror(main, bulk, owner);
  }

  get isClosed(): boolean {
    return this.closed;
  }

  /** Close both connections. Every later call throws `VaultMirrorError`. */
  close(): void {
    if (this.closed) return;
    this.closed = true;
    for (const connection of [this.bulk, this.main]) {
      try {
        connection.closeSync();
      } catch {
        // Already closed, or busy in a statement that will fail on its own.
      }
    }
  }

  private live(): void {
    if (this.closed) throw new VaultMirrorError('vault mirror is closed');
  }

  /** Run `work` on the bulk connection after everything queued before it. */
  private queueBulk<T>(work: () => Promise<T>): Promise<T> {
    const guarded = async (): Promise<T> => {
      this.live();
      return work();
    };
    const run = this.bulkTail.then(guarded, guarded);
    this.bulkTail = run.catch(() => undefined);
    return run;
  }

  /**
   * Put a response body where the bulk statements read it, and list its
   * top-level members. A temp table: nothing in the database file is locked,
   * however long the JS thread takes between these calls. Malformed JSON
   * rejects here, before anything is written.
   */
  private async stagePage(body: string): Promise<PageMember[]> {
    this.live();
    await this.bulk.execAsync('DELETE FROM temp.mirror_page');
    await this.bulk.runAsync('INSERT INTO temp.mirror_page (body) VALUES (?)', [body]);
    return this.bulk.getAllAsync<PageMember>(PAGE_MEMBERS_SQL, []);
  }

  private async unstagePage(): Promise<void> {
    await this.bulk.execAsync('DELETE FROM temp.mirror_page').catch(() => {});
  }

  /**
   * One write transaction over the staged body, as a single native call
   * (`statements` between BEGIN and COMMIT). The write lock is held for as long
   * as SQLite works, never while a JS turn is awaited.
   */
  private async bulkWrite(statements: string): Promise<void> {
    this.live();
    try {
      await this.bulk.execAsync(`BEGIN IMMEDIATE;\n${statements}\nDELETE FROM temp.mirror_page;\nCOMMIT;`);
    } catch (err) {
      // A statement failed mid-way: the transaction is still open. End it now.
      await this.bulk.execAsync('ROLLBACK').catch(() => {});
      throw err;
    }
  }

  /** Several small writes as one commit on the main connection. */
  transaction<T>(work: () => T): T {
    this.live();
    this.main.execSync('BEGIN IMMEDIATE');
    try {
      const result = work();
      this.main.execSync('COMMIT');
      return result;
    } catch (err) {
      try {
        this.main.execSync('ROLLBACK');
      } catch {
        // The failed statement already ended the transaction.
      }
      throw err;
    }
  }

  // -------------------------------------------------------------------------
  // Tree: reads
  // -------------------------------------------------------------------------

  getNode(id: string): SyncNode | undefined {
    this.live();
    const row = this.main.getFirstSync<NodeRow>(`SELECT ${NODE_COLUMNS} FROM nodes WHERE id = ?`, [id]);
    return row ? nodeFromRow(row) : undefined;
  }

  hasNode(id: string): boolean {
    this.live();
    return this.main.getFirstSync<{ x: number }>('SELECT 1 AS x FROM nodes WHERE id = ?', [id]) !== null;
  }

  /** Which of `ids` are in the tree and not trashed. */
  liveIdsAmong(ids: string[]): Set<string> {
    this.live();
    const found = new Set<string>();
    for (let offset = 0; offset < ids.length; offset += ID_BATCH) {
      const batch = JSON.stringify(ids.slice(offset, offset + ID_BATCH));
      const rows = this.main.getAllSync<{ id: string }>(
        'SELECT n.id FROM nodes n JOIN json_each(?1) j ON n.id = j.value WHERE n.is_trashed = 0',
        [batch],
      );
      for (const row of rows) found.add(row.id);
    }
    return found;
  }

  /** Every node whose parent is `parentId` (null: the root), trashed ones included. */
  /** True when the folder has more than `count` direct children. Counts no further than that. */
  hasMoreChildrenThan(parentId: string | null, count: number): boolean {
    this.live();
    const limit = Math.max(0, Math.floor(count)) + 1;
    const row =
      parentId === null
        ? this.main.getFirstSync<{ n: number }>(
            'SELECT COUNT(*) AS n FROM (SELECT 1 FROM nodes WHERE parent_id IS NULL LIMIT ?)',
            [limit],
          )
        : this.main.getFirstSync<{ n: number }>(
            'SELECT COUNT(*) AS n FROM (SELECT 1 FROM nodes WHERE parent_id = ? LIMIT ?)',
            [parentId, limit],
          );
    return (row?.n ?? 0) >= limit;
  }

  childrenOf(parentId: string | null): SyncNode[] {
    this.live();
    const rows =
      parentId === null
        ? this.main.getAllSync<NodeRow>(`SELECT ${NODE_COLUMNS} FROM nodes WHERE parent_id IS NULL`, [])
        : this.main.getAllSync<NodeRow>(`SELECT ${NODE_COLUMNS} FROM nodes WHERE parent_id = ?`, [parentId]);
    const out: SyncNode[] = [];
    for (const row of rows) {
      const node = nodeFromRow(row);
      if (node) out.push(node);
    }
    return out;
  }

  /** `rootIds` and every descendant of them (a cycle ends where it repeats). */
  subtreeIds(rootIds: string[]): string[] {
    this.live();
    if (rootIds.length === 0) return [];
    const rows = this.main.getAllSync<{ id: string }>(
      `WITH RECURSIVE sub(id) AS (
         SELECT value FROM json_each(?1)
         UNION
         SELECT n.id FROM nodes n JOIN sub s ON n.parent_id = s.id
       ) SELECT id FROM sub`,
      [JSON.stringify(rootIds)],
    );
    return rows.map((row) => row.id);
  }

  /** The parent of `id`, `null` for a root node, `undefined` when the node is not in the tree. */
  parentOf(id: string): string | null | undefined {
    this.live();
    const row = this.main.getFirstSync<{ parent_id: string | null }>('SELECT parent_id FROM nodes WHERE id = ?', [id]);
    return row ? row.parent_id ?? null : undefined;
  }

  /** True when the node or any ancestor folder is trashed. A node that is not in the tree is not. */
  isTrashedOrUnderTrashed(id: string): boolean {
    this.live();
    const row = this.main.getFirstSync<{ t: number | null }>(
      `WITH RECURSIVE up(id, parent_id, is_trashed, depth) AS (
         SELECT id, parent_id, is_trashed, 0 FROM nodes WHERE id = ?1
         UNION ALL
         SELECT n.id, n.parent_id, n.is_trashed, up.depth + 1
           FROM nodes n JOIN up ON n.id = up.parent_id WHERE up.depth < 64
       ) SELECT MAX(is_trashed) AS t FROM up`,
      [id],
    );
    return (row?.t ?? 0) === 1;
  }

  trashedFolderIds(): string[] {
    this.live();
    return this.main
      .getAllSync<{ id: string }>('SELECT id FROM nodes WHERE is_trashed = 1 AND is_folder = 1', [])
      .map((row) => row.id);
  }

  nodeCount(): number {
    this.live();
    return this.main.getFirstSync<{ n: number }>('SELECT COUNT(*) AS n FROM nodes', [])?.n ?? 0;
  }

  /** Files (not folders) that are not trashed. Counted from the indexes: no row is read. */
  liveFileCount(): number {
    this.live();
    const row = this.main.getFirstSync<{ n: number }>(
      `SELECT (SELECT COUNT(*) FROM nodes)
            - (SELECT COUNT(*) FROM nodes WHERE is_folder = 1)
            - (SELECT COUNT(*) FROM nodes WHERE is_trashed = 1 AND is_folder = 0) AS n`,
      [],
    );
    return Math.max(0, row?.n ?? 0);
  }

  /**
   * Changes whenever the folders may have (a folder written, anything deleted
   * or trashed, a walk page, the tree emptied). A file written leaves it alone.
   */
  get folderChangeCount(): number {
    return this.folderRevision;
  }

  /** Every folder that is not trashed: the whole folder skeleton, without the files. */
  folderNodes(): SyncNode[] {
    this.live();
    const rows = this.main.getAllSync<NodeRow>(
      `SELECT ${NODE_COLUMNS} FROM nodes WHERE is_folder = 1 AND is_trashed = 0`,
      [],
    );
    const out: SyncNode[] = [];
    for (const row of rows) {
      const node = nodeFromRow(row);
      if (node) out.push(node);
    }
    return out;
  }

  /**
   * Every folder that is not trashed, as the three fields a folder tree needs.
   * The name is cut out by SQLite, so JS parses no row.
   */
  folderRows(): Array<{ id: string; parent_id: string | null; name_encrypted: string; is_folder: true }> {
    this.live();
    const rows = this.main.getAllSync<{ id: string; parent_id: string | null; name_encrypted: string | null }>(
      "SELECT id, parent_id, json_extract(data, '$.name_encrypted') AS name_encrypted FROM nodes WHERE is_folder = 1 AND is_trashed = 0",
      [],
    );
    return rows.map((row) => ({
      id: row.id,
      parent_id: row.parent_id ?? null,
      name_encrypted: row.name_encrypted ?? '',
      is_folder: true as const,
    }));
  }

  /** `id -> parent_id` of every folder that is not trashed (no names, no other fields). */
  folderParents(): Map<string, string | null> {
    this.live();
    const rows = this.main.getAllSync<{ id: string; parent_id: string | null }>(
      'SELECT id, parent_id FROM nodes WHERE is_folder = 1 AND is_trashed = 0',
      [],
    );
    const out = new Map<string, string | null>();
    for (const row of rows) out.set(row.id, row.parent_id ?? null);
    return out;
  }

  /**
   * Every node, `batchSize` at a time in id order. The caller sees one batch at
   * a time, so walking a large tree does not hold it in memory. Stop early by
   * returning `false`.
   */
  forEachNodeBatch(batchSize: number, visit: (nodes: SyncNode[]) => boolean | void): void {
    this.live();
    let after = '';
    for (;;) {
      const rows = this.main.getAllSync<NodeRow>(
        `SELECT ${NODE_COLUMNS} FROM nodes WHERE id > ? ORDER BY id LIMIT ?`,
        [after, batchSize],
      );
      if (rows.length === 0) return;
      after = rows[rows.length - 1].id;
      const nodes: SyncNode[] = [];
      for (const row of rows) {
        const node = nodeFromRow(row);
        if (node) nodes.push(node);
      }
      if (visit(nodes) === false) return;
      if (rows.length < batchSize) return;
    }
  }

  // -------------------------------------------------------------------------
  // Tree: writes (one node, or one op's worth)
  // -------------------------------------------------------------------------

  putNode(node: SyncNode): void {
    this.live();
    if (node.is_folder) this.folderRevision += 1;
    this.main.runSync(
      `INSERT OR REPLACE INTO nodes (id, parent_id, is_folder, is_trashed, version_number, storage_pool_id, req, data)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
      [
        node.id,
        node.parent_id ?? null,
        node.is_folder ? 1 : 0,
        node.is_trashed ? 1 : 0,
        typeof node.version_number === 'number' ? node.version_number : null,
        node.storage_pool_id ?? null,
        typeof node.file_request_id === 'string' && node.file_request_id !== '' ? 1 : 0,
        JSON.stringify(node),
      ],
    );
  }

  deleteNodes(ids: string[]): void {
    this.live();
    this.folderRevision += 1;
    for (let offset = 0; offset < ids.length; offset += ID_BATCH) {
      this.main.runSync('DELETE FROM nodes WHERE id IN (SELECT value FROM json_each(?1))', [
        JSON.stringify(ids.slice(offset, offset + ID_BATCH)),
      ]);
    }
  }

  /** Flag `ids` trashed or not, without rewriting their rows. */
  setTrashed(ids: string[], trashed: boolean): void {
    this.live();
    this.folderRevision += 1;
    for (let offset = 0; offset < ids.length; offset += ID_BATCH) {
      this.main.runSync('UPDATE nodes SET is_trashed = ?1 WHERE id IN (SELECT value FROM json_each(?2))', [
        trashed ? 1 : 0,
        JSON.stringify(ids.slice(offset, offset + ID_BATCH)),
      ]);
    }
  }

  /** Empty the tree and forget its walk and cursor. */
  clearTree(): void {
    this.live();
    this.folderRevision += 1;
    this.transaction(() => {
      this.main.execSync('DELETE FROM nodes;');
      deleteMeta(this.main, 'tree');
      deleteMeta(this.main, 'tree.walk');
    });
  }

  // -------------------------------------------------------------------------
  // Tree: state and the snapshot walk
  // -------------------------------------------------------------------------

  treeState(): TreeState {
    this.live();
    const tree = readMeta<{ complete: boolean; seq: number }>(this.main, 'tree');
    const walk = readMeta<TreeWalkState>(this.main, 'tree.walk');
    return {
      complete: tree?.complete === true,
      seq: typeof tree?.seq === 'number' && Number.isSafeInteger(tree.seq) && tree.seq >= 0 ? tree.seq : 0,
      walk: walk && typeof walk.rows === 'number' ? walk : null,
    };
  }

  /** The cursor the tree is current to. Only meaningful on a complete tree. */
  setTreeSeq(seq: number): void {
    this.live();
    const tree = readMeta<{ complete: boolean; seq: number }>(this.main, 'tree');
    if (!tree?.complete) return;
    if (tree.seq === seq) return;
    writeMeta(this.main, 'tree', { complete: true, seq });
  }

  /**
   * The tree can no longer be trusted as whole (an op could not be applied to
   * it). Its rows stay readable; the next start reads the snapshot again.
   */
  invalidateTree(): void {
    this.live();
    this.folderRevision += 1;
    deleteMeta(this.main, 'tree');
  }

  /** Start a walk from the first page: the tree is emptied and marked incomplete. */
  beginTreeWalk(now: number): TreeWalkState {
    this.live();
    const walk: TreeWalkState = { cursor: null, seqId: 0, userSeq: 0, rows: 0, pages: 0, startedAt: now };
    this.folderRevision += 1;
    this.transaction(() => {
      this.main.execSync('DELETE FROM nodes;');
      deleteMeta(this.main, 'tree');
      writeMeta(this.main, 'tree.walk', walk);
    });
    return walk;
  }

  /**
   * Write one `GET /sync/snapshot?limit=…` body: its nodes and the walk's new
   * position commit together. `body` is the response text as received; it is
   * parsed by SQLite, never by JS. Rejects (and writes nothing) when the text
   * is not a complete snapshot page.
   */
  ingestTreePage(body: string): Promise<TreePageResult> {
    return this.queueBulk(async () => {
      const before = readMeta<TreeWalkState>(this.main, 'tree.walk');
      if (!before) throw new VaultMirrorError('no snapshot walk in progress');
      try {
        const members = await this.stagePage(body);
        if (member(members, 'nodes')?.type !== 'array' || integerOf(members, 'seq_id') === null) {
          throw new VaultMirrorError('not a snapshot page');
        }
        // The rows, then the walk's new position computed from the body and the
        // position before it (`changes()` is the row count of the insert above).
        // Every page of one walk answers the first page's heads; the first is kept.
        await this.bulkWrite(`
          INSERT OR REPLACE INTO nodes (id, parent_id, is_folder, is_trashed, version_number, storage_pool_id, req, data)
            SELECT json_extract(j.value, '$.id'), json_extract(j.value, '$.parent_id'),
                   COALESCE(json_extract(j.value, '$.is_folder'), 0),
                   COALESCE(json_extract(j.value, '$.is_trashed'), 0),
                   json_extract(j.value, '$.version_number'), json_extract(j.value, '$.storage_pool_id'),
                   json_type(j.value, '$.file_request_id') = 'text', j.value
              FROM temp.mirror_page p, json_each(p.body, '$.nodes') j
             WHERE j.type = 'object' AND json_type(j.value, '$.id') = 'text';
          INSERT OR REPLACE INTO meta (k, v)
            SELECT 'tree.walk', json_object(
                     'cursor', json_extract(p.body, '$.next_cursor'),
                     'seqId', CASE WHEN json_extract(w.v, '$.pages') = 0
                                   THEN json_extract(p.body, '$.seq_id') ELSE json_extract(w.v, '$.seqId') END,
                     'userSeq', CASE WHEN json_extract(w.v, '$.pages') = 0
                                     THEN COALESCE(json_extract(p.body, '$.user_seq'), 0) ELSE json_extract(w.v, '$.userSeq') END,
                     'rows', json_extract(w.v, '$.rows') + changes(),
                     'pages', json_extract(w.v, '$.pages') + 1,
                     'startedAt', json_extract(w.v, '$.startedAt'))
              FROM temp.mirror_page p, meta w WHERE w.k = 'tree.walk';`);
        const walk = readMeta<TreeWalkState>(this.main, 'tree.walk');
        if (!walk) throw new VaultMirrorError('the snapshot walk was reset while a page was written');
        this.folderRevision += 1;
        return { rows: walk.rows - before.rows, nextCursor: cursorOf(members), walk };
      } finally {
        await this.unstagePage();
      }
    });
  }

  /** The walk reached its last page: the tree is whole as of the walk's heads. Returns that cursor. */
  finishTreeWalk(): number {
    this.live();
    const walk = readMeta<TreeWalkState>(this.main, 'tree.walk');
    if (!walk || walk.pages === 0) throw new VaultMirrorError('no snapshot walk to finish');
    this.transaction(() => {
      writeMeta(this.main, 'tree', { complete: true, seq: walk.seqId });
      deleteMeta(this.main, 'tree.walk');
    });
    return walk.seqId;
  }

  // -------------------------------------------------------------------------
  // Media listing
  // -------------------------------------------------------------------------

  /** Changes with every write to the listing. */
  get mediaChangeCount(): number {
    return this.mediaRevision;
  }

  mediaState(): MediaState {
    this.live();
    const done = readMeta<{ fetchedAt: number; version: number | null }>(this.main, 'media');
    const walk = readMeta<MediaWalkState>(this.main, 'media.walk');
    return {
      complete: done !== null,
      rows: this.main.getFirstSync<{ n: number }>('SELECT COUNT(*) AS n FROM media', [])?.n ?? 0,
      fetchedAt: done?.fetchedAt ?? null,
      version: done?.version ?? null,
      walk: walk && typeof walk.gen === 'number' ? walk : null,
    };
  }

  /**
   * Start a listing walk. Rows already in the table stay (the screen keeps
   * showing them); rows the walk does not see again are removed when it ends.
   */
  beginMediaWalk(now: number): MediaWalkState {
    this.live();
    const previous = readMeta<number>(this.main, 'media.gen') ?? 0;
    const walk: MediaWalkState = { gen: previous + 1, cursor: null, rows: 0, pages: 0, startedAt: now, version: null };
    this.transaction(() => {
      writeMeta(this.main, 'media.gen', walk.gen);
      writeMeta(this.main, 'media.walk', walk);
    });
    return walk;
  }

  /**
   * Write one paged `GET /files/media?limit=…` body (rows + the walk's new
   * position, one commit). `body` is parsed by SQLite, never by JS.
   */
  ingestMediaPage(body: string): Promise<MediaPageResult> {
    return this.queueBulk(async () => {
      const before = readMeta<MediaWalkState>(this.main, 'media.walk');
      if (!before) throw new VaultMirrorError('no media walk in progress');
      try {
        const members = await this.stagePage(body);
        if (member(members, 'files')?.type !== 'array') throw new VaultMirrorError('not a media page');
        await this.bulkWrite(`
          ${mediaUpsertSql("json_each(p.body, '$.files')")};
          INSERT OR REPLACE INTO meta (k, v)
            SELECT 'media.walk', json_set(w.v,
                     '$.cursor', json_extract(p.body, '$.next_cursor'),
                     '$.rows', json_extract(w.v, '$.rows') + changes(),
                     '$.pages', json_extract(w.v, '$.pages') + 1,
                     '$.version', CASE WHEN json_extract(w.v, '$.pages') = 0
                                       THEN json_extract(p.body, '$.version') ELSE json_extract(w.v, '$.version') END)
              FROM temp.mirror_page p, meta w WHERE w.k = 'media.walk';`);
        const walk = readMeta<MediaWalkState>(this.main, 'media.walk');
        if (!walk) throw new VaultMirrorError('the media walk was reset while a page was written');
        this.mediaRevision += 1;
        return { rows: walk.rows - before.rows, nextCursor: cursorOf(members), version: integerOf(members, 'version'), walk };
      } finally {
        await this.unstagePage();
      }
    });
  }

  /**
   * Write a batch of listing rows that arrived as a stream (a server without
   * the paged form). `rowsJson` is a JSON array of row objects.
   */
  ingestMediaRows(rowsJson: string): Promise<MediaWalkState> {
    return this.queueBulk(async () => {
      if (!readMeta<MediaWalkState>(this.main, 'media.walk')) throw new VaultMirrorError('no media walk in progress');
      try {
        const members = await this.stagePage(rowsJson);
        void members;
        await this.bulkWrite(`
          ${mediaUpsertSql('json_each(p.body)')};
          INSERT OR REPLACE INTO meta (k, v)
            SELECT 'media.walk', json_set(w.v,
                     '$.rows', json_extract(w.v, '$.rows') + changes(),
                     '$.pages', json_extract(w.v, '$.pages') + 1)
              FROM meta w WHERE w.k = 'media.walk';`);
        const walk = readMeta<MediaWalkState>(this.main, 'media.walk');
        if (!walk) throw new VaultMirrorError('the media walk was reset while rows were written');
        this.mediaRevision += 1;
        return walk;
      } finally {
        await this.unstagePage();
      }
    });
  }

  /**
   * A paged body ended: store where the walk continues (`null`: it was the
   * last page) and, from the first page, the index version it answered.
   */
  setMediaWalkCursor(cursor: string | null, version: number | null): MediaWalkState {
    this.live();
    const walk = readMeta<MediaWalkState>(this.main, 'media.walk');
    if (!walk) throw new VaultMirrorError('no media walk in progress');
    const next: MediaWalkState = { ...walk, cursor, version: walk.version ?? version };
    writeMeta(this.main, 'media.walk', next);
    return next;
  }

  /**
   * The walk saw the whole listing: rows it did not see are gone from the
   * server and are removed here. Returns how many rows the listing now has.
   */
  finishMediaWalk(now: number): number {
    this.live();
    const walk = readMeta<MediaWalkState>(this.main, 'media.walk');
    if (!walk) throw new VaultMirrorError('no media walk to finish');
    this.transaction(() => {
      this.main.runSync('DELETE FROM media WHERE gen < ?', [walk.gen]);
      writeMeta(this.main, 'media', { fetchedAt: now, version: walk.version });
      deleteMeta(this.main, 'media.walk');
    });
    this.mediaRevision += 1;
    return this.main.getFirstSync<{ n: number }>('SELECT COUNT(*) AS n FROM media', [])?.n ?? 0;
  }

  /** Give up the walk in progress (its rows stay; nothing is removed, nothing is marked complete). */
  abandonMediaWalk(): void {
    this.live();
    deleteMeta(this.main, 'media.walk');
  }

  /** A complete listing is still current: note when that was checked. */
  touchMedia(now: number, version: number | null): void {
    this.live();
    const done = readMeta<{ fetchedAt: number; version: number | null }>(this.main, 'media');
    if (!done) return;
    writeMeta(this.main, 'media', { fetchedAt: now, version: version ?? done.version });
  }

  /** The listing is known to be out of date (a row of unknown kind arrived): the next read walks again. */
  markMediaStale(): void {
    this.live();
    const done = readMeta<{ fetchedAt: number; version: number | null }>(this.main, 'media');
    if (!done) return;
    writeMeta(this.main, 'media', { fetchedAt: 0, version: null });
  }

  /**
   * One slice of the listing, in storage order (NOT date order: the caller
   * sorts). `afterRowid` is the `lastRowid` of the previous slice, 0 to start;
   * `rows` is empty at the end.
   *
   * Built to be cheap for 40,000 rows: SQLite strings the rows together into
   * one JSON array text per slice (the rows are JSON already, so that is a
   * concatenation, not a parse) and JS parses that text once, instead of one
   * bridged row and one `JSON.parse` per photo.
   *
   * The media listing does not carry the fields that say which version a file
   * is at, where it is stored, or that it came through a file request (its key
   * path then differs). The tree does: when the same file is in the tree those
   * are filled in from it, so a photo opens from the Photos tab as from Files.
   */
  mediaRowsSlice(limit: number, afterRowid: number): { rows: FileEntry[]; lastRowid: number } {
    this.live();
    const slice = this.main.getFirstSync<{
      rows: string | null;
      extras: string | null;
      last: number | null;
    }>(
      `SELECT '[' || group_concat(x.data, ',') || ']' AS rows,
              '[' || group_concat(json_array(x.version_number, x.storage_pool_id, x.req), ',') || ']' AS extras,
              MAX(x.r) AS last
         FROM (SELECT m.rowid AS r, m.data AS data, n.version_number AS version_number,
                      n.storage_pool_id AS storage_pool_id, COALESCE(n.req, 0) AS req
                 FROM media m LEFT JOIN nodes n ON n.id = m.id
                WHERE m.rowid > ?1 ORDER BY m.rowid LIMIT ?2) x`,
      [afterRowid, limit],
    );
    if (!slice || slice.rows === null || slice.last === null) return { rows: [], lastRowid: afterRowid };
    let rows: FileEntry[];
    let extras: Array<[number | null, string | null, number]>;
    try {
      rows = JSON.parse(slice.rows) as FileEntry[];
      extras = JSON.parse(slice.extras ?? '[]') as Array<[number | null, string | null, number]>;
    } catch {
      // One stored row is not JSON: fall back to row-by-row so only that row is lost.
      return this.mediaRowsSliceSlow(limit, afterRowid);
    }
    const requested: FileEntry[] = [];
    for (let i = 0; i < rows.length; i += 1) {
      const row = rows[i];
      const extra = extras[i];
      if (!extra) continue;
      if (typeof extra[0] === 'number' && row.version_number == null) row.version_number = extra[0];
      if (extra[1] != null && row.storage_pool_id == null) row.storage_pool_id = extra[1];
      if (extra[2] === 1 && row.file_request_id == null) requested.push(row);
    }
    // Rare: files that arrived through a file request take their key material from the tree row.
    for (const row of requested) {
      const node = this.getNode(row.id);
      if (!node) continue;
      row.file_request_id = node.file_request_id;
      row.sender_ephemeral_pubkey = node.sender_ephemeral_pubkey;
      row.wrapped_content_key = node.wrapped_content_key;
    }
    return { rows, lastRowid: slice.last };
  }

  private mediaRowsSliceSlow(limit: number, afterRowid: number): { rows: FileEntry[]; lastRowid: number } {
    const stored = this.main.getAllSync<{ r: number; data: string }>(
      'SELECT rowid AS r, data FROM media WHERE rowid > ? ORDER BY rowid LIMIT ?',
      [afterRowid, limit],
    );
    const rows: FileEntry[] = [];
    let lastRowid = afterRowid;
    for (const item of stored) {
      lastRowid = item.r;
      try {
        rows.push(JSON.parse(item.data) as FileEntry);
      } catch {
        // skipped; the next walk rewrites it
      }
    }
    return { rows, lastRowid };
  }

  /** The newest `limit` rows of the listing, newest first (a first screen; no tree fields). */
  mediaNewest(limit: number): FileEntry[] {
    this.live();
    const stored = this.main.getAllSync<{ data: string }>(
      'SELECT data FROM media ORDER BY created_at DESC, id DESC LIMIT ?',
      [limit],
    );
    const rows: FileEntry[] = [];
    for (const item of stored) {
      try {
        rows.push(JSON.parse(item.data) as FileEntry);
      } catch {
        // skipped
      }
    }
    return rows;
  }

  mediaCount(): number {
    this.live();
    return this.main.getFirstSync<{ n: number }>('SELECT COUNT(*) AS n FROM media', [])?.n ?? 0;
  }

  hasMedia(id: string): boolean {
    this.live();
    return this.main.getFirstSync<{ x: number }>('SELECT 1 AS x FROM media WHERE id = ?', [id]) !== null;
  }

  /** Add or replace one listing row (a file this device just uploaded, or one fetched by id). */
  putMediaRow(row: FileEntry): void {
    this.live();
    const gen = readMeta<number>(this.main, 'media.gen') ?? 0;
    this.main.runSync('INSERT OR REPLACE INTO media (id, created_at, gen, data) VALUES (?, ?, ?, ?)', [
      row.id,
      row.created_at ?? '',
      gen,
      JSON.stringify(row),
    ]);
    this.mediaRevision += 1;
  }

  /**
   * Add a listing row only when the listing has none for that id (a row built
   * from a sync op must never replace the server's own, fuller row).
   * Returns true when it was added.
   */
  putMediaRowIfAbsent(row: FileEntry): boolean {
    this.live();
    const gen = readMeta<number>(this.main, 'media.gen') ?? 0;
    const added =
      this.main.runSync('INSERT OR IGNORE INTO media (id, created_at, gen, data) VALUES (?, ?, ?, ?)', [
        row.id,
        row.created_at ?? '',
        gen,
        JSON.stringify(row),
      ]).changes > 0;
    if (added) this.mediaRevision += 1;
    return added;
  }

  removeMedia(ids: string[]): void {
    this.live();
    if (ids.length === 0) return;
    let removed = 0;
    for (let offset = 0; offset < ids.length; offset += ID_BATCH) {
      removed += this.main.runSync('DELETE FROM media WHERE id IN (SELECT value FROM json_each(?1))', [
        JSON.stringify(ids.slice(offset, offset + ID_BATCH)),
      ]).changes;
    }
    if (removed > 0) this.mediaRevision += 1;
  }

  /** Patch fields of a listing row that exists (a rename, a new thumbnail). No-op for an unknown id. */
  patchMediaRow(id: string, fields: Partial<FileEntry>): void {
    this.live();
    const row = this.main.getFirstSync<{ data: string }>('SELECT data FROM media WHERE id = ?', [id]);
    if (!row) return;
    let current: FileEntry;
    try {
      current = JSON.parse(row.data) as FileEntry;
    } catch {
      return;
    }
    const next = { ...current, ...fields, id };
    this.main.runSync('UPDATE media SET data = ?, created_at = ? WHERE id = ?', [
      JSON.stringify(next),
      next.created_at ?? '',
      id,
    ]);
    this.mediaRevision += 1;
  }
}

/** Upsert listing rows from the staged body under the generation of the walk in progress. */
function mediaUpsertSql(source: string): string {
  return `INSERT OR REPLACE INTO media (id, created_at, gen, data)
    SELECT json_extract(j.value, '$.id'), COALESCE(json_extract(j.value, '$.created_at'), ''),
           json_extract(w.v, '$.gen'), j.value
      FROM temp.mirror_page p, meta w, ${source} j
     WHERE w.k = 'media.walk' AND j.type = 'object' AND json_type(j.value, '$.id') = 'text'`;
}
