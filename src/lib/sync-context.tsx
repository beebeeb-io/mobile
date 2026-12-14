/**
 * Sync context (React Native).
 *
 * Provides the in-memory file tree + op submission to React components.
 * The underlying SyncClient owns the SSE connection and pending-ops queue;
 * this context is a thin adapter that re-renders subscribers on every
 * tree-affecting event. Mirrors the web `sync-context.tsx`.
 */

import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react';
import type { ReactNode } from 'react';
import { SyncClient, type ConnectionStatus } from './sync-client';
import type { SyncNode } from './api';
import { useAuth } from './auth';
import { onFilesDeleted, subscribeFilesDeleted } from './delete-cascade';
// Importing it installs the app's media library (the Photos listing on disk).
import { mediaLibrary } from './media-library-app';
import { setTreeFallback } from './shared-folder-tree';
import { openSyncMirror } from './sync-mirror';
import { setVaultMirrorOwner } from './vault-mirror-native';

interface SyncContextValue {
  /** Connection state — `connected` once SSE handshake succeeds. */
  status: ConnectionStatus;
  /** True before the initial snapshot/catch-up resolves. */
  loading: boolean;
  /** Last error from the engine (snapshot fetch, stream open, op submit). */
  error: Error | null;
  /** Epoch ms of the last moment the tree was known current (snapshot, op, catch-up, stream open). */
  lastSyncAt: number | null;
  /** True when sync is actively backing the UI (snapshot loaded). */
  ready: boolean;
  /**
   * Monotonic counter bumped on every op-induced tree mutation. Include in
   * effect deps to re-derive UI state when the tree changes.
   */
  treeVersion: number;
  /** All nodes belonging to a folder. */
  children: (parentId: string | null | undefined) => SyncNode[];
  /** Look up a single node by id. */
  getNode: (id: string) => SyncNode | undefined;
  /**
   * All nodes. On a large vault this reads the whole tree into memory: use
   * `folderNodes`, `children`, `forEachNodeBatch` or `nodeCount` when one of
   * them answers the question.
   */
  allNodes: () => SyncNode[];
  /** Every folder that is not trashed (the folder skeleton, no files). */
  folderNodes: () => SyncNode[];
  /** How many nodes the tree holds. */
  nodeCount: () => number;
  /** Visit every node a batch at a time; return false from `visit` to stop. */
  forEachNodeBatch: (batchSize: number, visit: (nodes: SyncNode[]) => boolean | void) => void;
  /** Rows of the first tree read stored so far; 0 when none is running. */
  walkRows: number;
  /** Expand ids to include all descendants in the in-memory tree (for the
   *  delete-cascade dispatcher — folder deletes must fan out to their contents). */
  collectSubtreeIds: (ids: string[]) => string[];
  /** Submit a local op (optimistic apply + POST). */
  submitOp: (
    opType: string,
    payload: Record<string, unknown>,
  ) => Promise<{ accepted: boolean; reason?: string }>;
  /**
   * R13 — optimistically mirror a mutation already written via the REST file
   * API into the in-memory tree (no POST). The server echo re-applies it
   * idempotently over SSE.
   */
  applyLocalOp: (opType: string, payload: Record<string, unknown>) => void;
}

const SyncContext = createContext<SyncContextValue | null>(null);

export function SyncProvider({ children }: { children: ReactNode }) {
  const { user } = useAuth();
  const clientRef = useRef<SyncClient | null>(null);
  const [treeVersion, setTreeVersion] = useState(0);
  const [status, setStatus] = useState<ConnectionStatus>('idle');
  const [loading, setLoading] = useState(true);
  const [ready, setReady] = useState(false);
  const [error, setError] = useState<Error | null>(null);
  const [lastSyncAt, setLastSyncAt] = useState<number | null>(null);
  const [walkRows, setWalkRows] = useState(0);
  // Updated silently on every sync event; copied into state only when the status changes,
  // so the once-a-minute catch-up does not re-render every consumer.
  const lastSyncAtRef = useRef<number | null>(null);

  // Whose rows the on-disk mirror holds (vault-mirror-native.ts). Named in the
  // render phase on purpose: a screen reads the mirror in its first effect, and
  // a child's effects run before this provider's. Idempotent; on sign-out it
  // closes and deletes the signed-out account's mirror.
  const mirrorOwnerId = user?.user_id ?? null;
  const mirrorOwnerRef = useRef<string | null | undefined>(undefined);
  if (mirrorOwnerRef.current !== mirrorOwnerId) {
    mirrorOwnerRef.current = mirrorOwnerId;
    setVaultMirrorOwner(mirrorOwnerId);
  }

  useEffect(() => {
    if (!user) {
      // Logged out — tear down any active client.
      clientRef.current?.stop();
      clientRef.current = null;
      setStatus('idle');
      setLoading(true);
      setReady(false);
      setWalkRows(0);
      return;
    }

    // The tree lives on disk, bound to this account (named above). No mirror
    // this session (web, a database that would not open): the client keeps
    // its tree in memory as before.
    const client = new SyncClient({
      mirror: openSyncMirror(),
      // The Photos listing is kept current from the same ops as the tree.
      onRemoteOp: (op) => mediaLibrary.noteRemoteOp(op),
    });
    clientRef.current = client;
    // Shared-folder attribution reads rows the whole-index load never gave it from this tree.
    if (client.isMirrored()) {
      setTreeFallback({ node: (id) => client.getNode(id), children: (parentId) => client.getChildren(parentId) });
    }
    // Trashed or deleted here or elsewhere: gone from the Photos listing at once.
    const unsubscribeDeleted = subscribeFilesDeleted((ids) => mediaLibrary.noteFilesDeleted(ids));
    setLoading(true);
    setReady(false);
    setError(null);

    const unsubscribe = client.subscribe((event) => {
      if (event.type === 'status' && event.status) {
        if (event.status === 'connected') {
          lastSyncAtRef.current = Date.now();
          mediaLibrary.noteSyncCurrent();
        } else if (event.status === 'reconnecting' || event.status === 'disconnected') {
          // Ops are not arriving: the listing goes back to checking by age.
          mediaLibrary.noteSyncLost();
        }
        setStatus(event.status);
        setLastSyncAt(lastSyncAtRef.current);
      } else if (event.type === 'caught-up') {
        lastSyncAtRef.current = Date.now();
        mediaLibrary.noteSyncCurrent();
        if (event.treeChanged) {
          setLastSyncAt(lastSyncAtRef.current);
          setTreeVersion((n) => n + 1);
        }
      } else if (event.type === 'progress') {
        // At most one render per page of the first tree read.
        setWalkRows(event.rows ?? 0);
      } else if (event.type === 'snapshot') {
        // The tree is whole: Photos can now place its rows in their folders.
        mediaLibrary.noteTreeReady();
        setError(null);
        setReady(true);
        setLoading(false);
        setWalkRows(0);
        lastSyncAtRef.current = Date.now();
        setLastSyncAt(lastSyncAtRef.current);
        setTreeVersion((n) => n + 1);
      } else if (event.type === 'ready') {
        // Snapshot or replay already published the tree once. `ready` only
        // changes lifecycle state; bumping the tree again repeats vault-wide
        // derivations in every mounted folder screen.
        setError(null);
        setReady(true);
        setLoading(false);
        lastSyncAtRef.current = Date.now();
        setLastSyncAt(lastSyncAtRef.current);
      } else if (event.type === 'op') {
        lastSyncAtRef.current = Date.now();
        setLastSyncAt(lastSyncAtRef.current);
        setTreeVersion((n) => n + 1);
      } else if (event.type === 'error' && event.error) {
        setError(event.error);
      }

      // A replay coalesces all delete ids into its single caught-up event; a
      // live op carries its own. The cascade is idempotent and stays async.
      if (event.deletedIds && event.deletedIds.length > 0) {
        void onFilesDeleted(event.deletedIds, { subtree: true });
      }
    });

    client
      .start()
      .then(() => {
        // Snapshot/catch-up complete — for catch-up the snapshot event
        // doesn't fire, so flip ready here too.
        setReady(true);
        setLoading(false);
      })
      .catch((err) => {
        // Sync engine couldn't start — likely the server doesn't yet expose
        // the sync endpoints. The app falls back to legacy listing.
        setError(err instanceof Error ? err : new Error(String(err)));
        setLoading(false);
      });

    return () => {
      unsubscribe();
      unsubscribeDeleted();
      setTreeFallback(null);
      client.stop();
      clientRef.current = null;
    };
  }, [user]);

  const children_ = useCallback(
    (parentId: string | null | undefined): SyncNode[] => {
      return clientRef.current?.getChildren(parentId) ?? [];
    },
    [],
  );

  const getNode = useCallback((id: string): SyncNode | undefined => {
    return clientRef.current?.getNode(id);
  }, []);

  const allNodes = useCallback((): SyncNode[] => {
    return clientRef.current?.getAllNodes() ?? [];
  }, []);

  const collectSubtreeIds = useCallback((ids: string[]): string[] => {
    return clientRef.current?.collectSubtreeIds(ids) ?? ids;
  }, []);

  const folderNodes = useCallback((): SyncNode[] => {
    return clientRef.current?.getFolderNodes() ?? [];
  }, []);

  const nodeCount = useCallback((): number => {
    return clientRef.current?.getNodeCount() ?? 0;
  }, []);

  const forEachNodeBatch = useCallback(
    (batchSize: number, visit: (nodes: SyncNode[]) => boolean | void): void => {
      clientRef.current?.forEachNodeBatch(batchSize, visit);
    },
    [],
  );

  const submitOp = useCallback(
    async (
      opType: string,
      payload: Record<string, unknown>,
    ): Promise<{ accepted: boolean; reason?: string }> => {
      if (!clientRef.current) {
        return { accepted: false, reason: 'sync_not_started' };
      }
      return clientRef.current.submitOp(opType, payload);
    },
    [],
  );

  const applyLocalOp = useCallback(
    (opType: string, payload: Record<string, unknown>): void => {
      clientRef.current?.applyLocalOp(opType, payload);
    },
    [],
  );

  const value = useMemo<SyncContextValue>(
    () => ({
      status,
      lastSyncAt,
      loading,
      error,
      ready,
      treeVersion,
      children: children_,
      getNode,
      allNodes,
      folderNodes,
      nodeCount,
      forEachNodeBatch,
      walkRows,
      collectSubtreeIds,
      submitOp,
      applyLocalOp,
    }),
    [status, lastSyncAt, loading, error, ready, treeVersion, children_, getNode, allNodes, folderNodes, nodeCount, forEachNodeBatch, walkRows, collectSubtreeIds, submitOp, applyLocalOp],
  );

  return <SyncContext.Provider value={value}>{children}</SyncContext.Provider>;
}

export function useSync(): SyncContextValue {
  const ctx = useContext(SyncContext);
  if (!ctx) {
    throw new Error('useSync must be used within a SyncProvider');
  }
  return ctx;
}

/** Optional variant — returns null when no provider is mounted. */
export function useSyncOptional(): SyncContextValue | null {
  return useContext(SyncContext);
}
