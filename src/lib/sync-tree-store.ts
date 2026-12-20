/**
 * sync-tree-store — where the sync client keeps its tree.
 *
 * Two implementations behind one interface:
 *   - `MemoryTreeStore`: a Map in the JS heap. The original behaviour; still
 *     used when no on-disk mirror is available (web preview, a device whose
 *     database could not be opened) and by the unit tests of that path.
 *   - `MirrorTreeStore`: the on-disk vault mirror (`vault-mirror.ts`). Nothing
 *     of the tree stays in the JS heap; a read returns what was asked for.
 *
 * `SyncMirror` is everything the client needs from the mirror, including the
 * two requests it cannot make itself without importing `api.ts` (the client's
 * tests replace that module wholesale). `sync-mirror.ts` builds one.
 */

import type { SyncNode } from './api';

export interface SyncWalkState {
  cursor: string | null;
  seqId: number;
  rows: number;
  pages: number;
  startedAt: number;
}

export interface SyncMirror {
  getNode(id: string): SyncNode | undefined;
  hasNode(id: string): boolean;
  putNode(node: SyncNode): void;
  deleteNodes(ids: string[]): void;
  setTrashed(ids: string[], trashed: boolean): void;
  childrenOf(parentId: string | null): SyncNode[];
  /** True when the folder has more than `count` direct children (it stops counting there). */
  hasMoreChildrenThan(parentId: string | null, count: number): boolean;
  subtreeIds(rootIds: string[]): string[];
  isTrashedOrUnderTrashed(id: string): boolean;
  trashedFolderIds(): string[];
  folderNodes(): SyncNode[];
  nodeCount(): number;
  forEachNodeBatch(batchSize: number, visit: (nodes: SyncNode[]) => boolean | void): void;
  clearTree(): void;
  /** Mark the tree as not whole: the next start reads the snapshot again. */
  invalidateTree(): void;
  /** True once the mirror was closed (sign-out): nothing more can be read or written. */
  isClosed(): boolean;
  treeState(): { complete: boolean; seq: number; walk: SyncWalkState | null };
  setTreeSeq(seq: number): void;
  beginTreeWalk(now: number): SyncWalkState;
  ingestTreePage(body: string): Promise<{ rows: number; nextCursor: string | null | undefined; walk: SyncWalkState }>;
  finishTreeWalk(): number;
  /** `GET /sync/snapshot?limit=<limit>[&cursor=<cursor>]`: the response body as text. */
  fetchSnapshotPage(cursor: string | null, limit: number): Promise<string>;
  /** One live node by id, null when the server has none (gone or trashed). */
  fetchNode(id: string): Promise<SyncNode | null>;
}

export interface SyncTreeStore {
  get(id: string): SyncNode | undefined;
  has(id: string): boolean;
  set(id: string, node: SyncNode): void;
  delete(id: string): void;
  deleteMany(ids: string[]): void;
  /** Flag every id that is in the tree; ids that are not are skipped. */
  setTrashed(ids: string[], trashed: boolean): void;
  clear(): void;
  size(): number;
  /** Every node. On a large mirror this is the whole vault: callers that can ask a narrower question do. */
  all(): SyncNode[];
  childrenOf(parentId: string | null): SyncNode[];
  /** `rootIds` plus every descendant. */
  subtreeIds(rootIds: string[]): string[];
  folders(): SyncNode[];
  forEachBatch(batchSize: number, visit: (nodes: SyncNode[]) => boolean | void): void;
}

export class MemoryTreeStore implements SyncTreeStore {
  private readonly map = new Map<string, SyncNode>();

  get(id: string): SyncNode | undefined {
    return this.map.get(id);
  }

  has(id: string): boolean {
    return this.map.has(id);
  }

  set(id: string, node: SyncNode): void {
    this.map.set(id, node);
  }

  delete(id: string): void {
    this.map.delete(id);
  }

  deleteMany(ids: string[]): void {
    for (const id of ids) this.map.delete(id);
  }

  setTrashed(ids: string[], trashed: boolean): void {
    for (const id of ids) {
      const existing = this.map.get(id);
      if (existing) this.map.set(id, { ...existing, is_trashed: trashed });
    }
  }

  clear(): void {
    this.map.clear();
  }

  size(): number {
    return this.map.size;
  }

  all(): SyncNode[] {
    return Array.from(this.map.values());
  }

  childrenOf(parentId: string | null): SyncNode[] {
    const out: SyncNode[] = [];
    for (const node of this.map.values()) {
      if ((node.parent_id ?? null) === parentId) out.push(node);
    }
    return out;
  }

  /** BFS over parent_id. Cycle-safe via a visited set. */
  subtreeIds(rootIds: string[]): string[] {
    const childrenByParent = new Map<string | null, string[]>();
    for (const node of this.map.values()) {
      const p = node.parent_id ?? null;
      const list = childrenByParent.get(p);
      if (list) list.push(node.id);
      else childrenByParent.set(p, [node.id]);
    }
    const result = new Set<string>();
    const stack: string[] = [];
    for (const id of rootIds) {
      if (!result.has(id)) {
        result.add(id);
        stack.push(id);
      }
    }
    while (stack.length > 0) {
      const cur = stack.pop()!;
      for (const childId of childrenByParent.get(cur) ?? []) {
        if (!result.has(childId)) {
          result.add(childId);
          stack.push(childId);
        }
      }
    }
    return [...result];
  }

  folders(): SyncNode[] {
    const out: SyncNode[] = [];
    for (const node of this.map.values()) {
      if (node.is_folder && !node.is_trashed) out.push(node);
    }
    return out;
  }

  forEachBatch(batchSize: number, visit: (nodes: SyncNode[]) => boolean | void): void {
    let batch: SyncNode[] = [];
    for (const node of this.map.values()) {
      batch.push(node);
      if (batch.length >= batchSize) {
        if (visit(batch) === false) return;
        batch = [];
      }
    }
    if (batch.length > 0) visit(batch);
  }

  /** The Map itself, for the code that needs a `ReadonlyMap` (the legacy cache write-through). */
  entries(): ReadonlyMap<string, SyncNode> {
    return this.map;
  }
}

/**
 * The mirror as a tree store. It can be closed under a running client (the
 * mirror closes at the start of a sign-out; the client is stopped a moment
 * later), and a query can fail. Neither may throw into a render or abandon an
 * op half applied: a read then answers "nothing", and a write that fails marks
 * the tree as not whole, so the next start reads it again from the server.
 */
export class MirrorTreeStore implements SyncTreeStore {
  constructor(private readonly mirror: SyncMirror) {}

  private read<T>(work: () => T, fallback: T): T {
    try {
      return work();
    } catch {
      return fallback;
    }
  }

  private write(work: () => void): void {
    try {
      work();
    } catch {
      try {
        this.mirror.invalidateTree();
      } catch {
        // Closed: nothing of this tree will be read again.
      }
    }
  }

  get(id: string): SyncNode | undefined {
    return this.read(() => this.mirror.getNode(id), undefined);
  }

  has(id: string): boolean {
    return this.read(() => this.mirror.hasNode(id), false);
  }

  set(_id: string, node: SyncNode): void {
    this.write(() => this.mirror.putNode(node));
  }

  delete(id: string): void {
    this.write(() => this.mirror.deleteNodes([id]));
  }

  deleteMany(ids: string[]): void {
    this.write(() => this.mirror.deleteNodes(ids));
  }

  setTrashed(ids: string[], trashed: boolean): void {
    this.write(() => this.mirror.setTrashed(ids, trashed));
  }

  clear(): void {
    this.write(() => this.mirror.clearTree());
  }

  size(): number {
    return this.read(() => this.mirror.nodeCount(), 0);
  }

  all(): SyncNode[] {
    return this.read(() => {
      const out: SyncNode[] = [];
      this.mirror.forEachNodeBatch(2_000, (nodes) => {
        for (const node of nodes) out.push(node);
      });
      return out;
    }, []);
  }

  childrenOf(parentId: string | null): SyncNode[] {
    return this.read(() => this.mirror.childrenOf(parentId), []);
  }

  subtreeIds(rootIds: string[]): string[] {
    // The roots themselves are always part of the answer.
    return this.read(() => this.mirror.subtreeIds(rootIds), [...new Set(rootIds)]);
  }

  folders(): SyncNode[] {
    return this.read(() => this.mirror.folderNodes(), []);
  }

  forEachBatch(batchSize: number, visit: (nodes: SyncNode[]) => boolean | void): void {
    try {
      this.mirror.forEachNodeBatch(batchSize, visit);
    } catch {
      // Closed or failed mid-walk: the visitor has seen what there was.
    }
  }
}
