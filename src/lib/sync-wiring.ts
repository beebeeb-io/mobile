/**
 * sync-wiring — what the SyncProvider is given by the app shell: the on-disk
 * vault mirror for its client, and the stores that follow the same sync events
 * (the Photos listing, shared-folder attribution).
 *
 * A registry with no imports of its own, so `sync-context.tsx` stays loadable
 * anywhere (its tests replace `api.ts` and the caches wholesale). The app
 * installs the real wiring once (`sync-wiring-app.ts`, imported by App.tsx).
 * With nothing installed the provider behaves as it always did: an in-memory
 * tree and no followers.
 */
import type { SyncNode, SyncOp } from './api';
import type { SyncMirror } from './sync-tree-store';

/** The part of a running sync client the wiring may read. */
export interface WiredSyncClient {
  isMirrored(): boolean;
  getNode(id: string): SyncNode | undefined;
  getChildren(parentId: string | null | undefined): SyncNode[];
}

export interface SyncWiring {
  /**
   * Name the signed-in account (null: signed out). Called in the provider's
   * render phase, before any screen of that account renders.
   */
  setMirrorOwner(accountId: string | null): void;
  /** The account's on-disk tree for a new client; null when this session has none. */
  openMirror(): SyncMirror | null;
  /** A client was created. Returns what to undo when it is stopped. */
  clientStarted(client: WiredSyncClient): () => void;
  /** Every remote op the client applied, in order. */
  remoteOp(op: SyncOp): void;
  /** Sync showed a sign of life (stream open, a catch-up). */
  syncCurrent(): void;
  /** The stream is gone; ops are not arriving. */
  syncLost(): void;
  /** The tree became whole. */
  treeReady(): void;
}

let installed: SyncWiring | null = null;

export function installSyncWiring(wiring: SyncWiring | null): void {
  installed = wiring;
}

export function syncWiring(): SyncWiring | null {
  return installed;
}
