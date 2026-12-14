// @ts-nocheck
/**
 * Test-only: open a `VaultMirror` over bun's built-in SQLite, on a real file
 * with two connections (the same shape as the device: WAL, `main` + `bulk`).
 * Never imported by app code.
 */
import { Database } from 'bun:sqlite';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { VaultMirror, type MirrorConnection } from './vault-mirror';

export function bunConnection(db: Database, counters?: { bound: number[] }): MirrorConnection {
  const note = (params: unknown[]) => {
    if (!counters) return;
    for (const p of params) if (typeof p === 'string') counters.bound.push(p.length);
  };
  return {
    execSync: (source) => {
      db.exec(source);
    },
    runSync: (source, params) => {
      note(params);
      const result = db.query(source).run(...params);
      return { changes: result.changes };
    },
    getFirstSync: (source, params) => {
      note(params);
      return db.query(source).get(...params) ?? null;
    },
    getAllSync: (source, params) => {
      note(params);
      return db.query(source).all(...params);
    },
    execAsync: async (source) => {
      db.exec(source);
    },
    runAsync: async (source, params) => {
      note(params);
      const result = db.query(source).run(...params);
      return { changes: result.changes };
    },
    getAllAsync: async (source, params) => {
      note(params);
      return db.query(source).all(...params);
    },
    closeSync: () => {
      db.close();
    },
  };
}

export interface TestMirror {
  mirror: VaultMirror;
  path: string;
  /** Lengths of every string bound on either connection (to prove what crossed into SQL). */
  bound: number[];
  /** Open the same file again (a relaunch), optionally as another owner. */
  reopen: (owner?: string) => VaultMirror;
  cleanup: () => void;
}

export function openTestMirror(owner = 'user-1'): TestMirror {
  const dir = mkdtempSync(join(tmpdir(), 'bb-vault-mirror-'));
  const path = join(dir, 'vault-mirror.db');
  const counters = { bound: [] as number[] };
  const open = (as: string) =>
    VaultMirror.open(
      { main: bunConnection(new Database(path), counters), bulk: bunConnection(new Database(path), counters) },
      as,
    );
  let current = open(owner);
  return {
    get mirror() {
      return current;
    },
    path,
    bound: counters.bound,
    reopen: (as = owner) => {
      current.close();
      current = open(as);
      return current;
    },
    cleanup: () => {
      try {
        current.close();
      } catch {}
      rmSync(dir, { recursive: true, force: true });
    },
  };
}

/** A server-shaped sync node. */
export function mirrorNode(id: string, overrides: Record<string, unknown> = {}) {
  return {
    id,
    parent_id: null,
    name_encrypted: `{"ct":"${id}"}`,
    file_request_id: null,
    sender_ephemeral_pubkey: null,
    wrapped_content_key: null,
    chunk_count: 1,
    size_bytes: 10,
    is_folder: false,
    is_uploading: false,
    content_hash: null,
    has_thumbnail: false,
    version_number: 1,
    storage_pool_id: null,
    is_trashed: false,
    is_starred: false,
    created_at: '2026-01-01T00:00:00+00:00',
    updated_at: '2026-01-01T00:00:00+00:00',
    ...overrides,
  };
}

/** A paged `/sync/snapshot` body. `nextCursor === undefined` leaves the member out (a server without paging). */
export function snapshotPage(nodes: unknown[], nextCursor: string | null | undefined, seqId = 100, userSeq = 7): string {
  const cursor = nextCursor === undefined ? '' : `,"next_cursor":${JSON.stringify(nextCursor)}`;
  return `{"seq_id":${seqId},"user_seq":${userSeq},"nodes":${JSON.stringify(nodes)}${cursor}}`;
}

export function mediaRow(id: string, createdAt: string, overrides: Record<string, unknown> = {}) {
  return {
    id,
    parent_id: 'camera-roll',
    name_encrypted: `{"ct":"${id}"}`,
    size_bytes: 1000,
    is_folder: false,
    is_uploading: false,
    is_starred: false,
    is_media: true,
    has_thumbnail: true,
    has_large_thumbnail: false,
    thumbnail_bytes: 4000,
    chunk_count: 1,
    share_count: 0,
    created_at: createdAt,
    updated_at: createdAt,
    uploaded_at: createdAt,
    has_preview: false,
    preview_format: null,
    preview_px: null,
    preview_bytes: null,
    storage_location: { country: 'Germany', country_code: 'DE' },
    ...overrides,
  };
}

export function mediaPage(rows: unknown[], nextCursor: string | null | undefined, version: number | undefined = 5): string {
  const head = version === undefined ? '' : `"version":${version},`;
  const cursor = nextCursor === undefined ? '' : `,"next_cursor":${JSON.stringify(nextCursor)}`;
  return `{${head}"files":${JSON.stringify(rows)}${cursor}}`;
}

/** Every listing row, newest first (ties by id), read the way the app reads: in slices. */
export function allMedia(mirror: VaultMirror, sliceRows = 3): any[] {
  const byId = new Map<string, any>();
  let after = 0;
  for (;;) {
    const slice = mirror.mediaRowsSlice(sliceRows, after);
    for (const row of slice.rows) byId.set(row.id, row);
    if (slice.rows.length < sliceRows) break;
    after = slice.lastRowid;
  }
  return [...byId.values()].sort((a, b) => (a.created_at < b.created_at ? 1 : a.created_at > b.created_at ? -1 : a.id < b.id ? 1 : -1));
}
