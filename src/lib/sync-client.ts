/**
 * CRDT sync client (React Native).
 *
 * Mirrors the web `sync-client.ts` (see repos/web/src/lib/sync-client.ts) but
 * uses React Native primitives:
 *   - `react-native-sse` for the SSE connection (web's native EventSource is
 *     unavailable; on Platform.OS === 'web' we still use globalThis.EventSource).
 *   - `expo-secure-store` for last_seq / pending_ops / device_id persistence,
 *     with a localStorage fallback for the web preview.
 *
 * Protocol: docs/superpowers/specs/2026-05-02-crdt-sync-engine-design.md
 */

import { AppState, Platform } from 'react-native';
import * as SecureStore from 'expo-secure-store';
// react-native-sse exports a class that mirrors the web EventSource API.
// Cast to a minimal interface so we can swap in window.EventSource on web.
// eslint-disable-next-line @typescript-eslint/no-var-requires
import RNEventSource from 'react-native-sse';

import {
  getApiUrl,
  getSnapshot,
  getSyncOps,
  submitSyncOps,
  getStreamToken,
  getToken,
} from './api';
import type { SyncOp, SyncNode, FileEntry } from './api';
import { isSyncOp } from './sync-op-guard';
import { FOREGROUND_MIN_BACKGROUND_MS } from './drive-freshness';
import { fileIndexCacheWriteScope, loadCachedFileIndex, saveCachedFileIndex } from './file-index-cache';
import { accountEpoch, isCurrentAccountEpoch } from './account-epoch';
import { syncDecryptedEntriesToFileProvider } from './file-provider-mount';
import { getDeviceId } from './device-identity';
import { settleWithDeadline } from './fetch-deadline';
import {
  MemoryTreeStore,
  MirrorTreeStore,
  type SyncMirror,
  type SyncTreeStore,
} from './sync-tree-store';
import { SnapshotWalkCancelledError, walkSnapshotIntoMirror } from './snapshot-walk';

const LAST_SEQ_KEY = 'bb_sync_last_seq';
const PENDING_OPS_KEY = 'bb_sync_pending_ops';

// Task 1686 — exported for the reconnect-property tests (RED-first); the
// values are unchanged from the pre-1686 ladder.
export const RECONNECT_DELAY_MS = 1500;
export const RECONNECT_MAX_DELAY_MS = 30_000;
// Task 1686 — deterministic ±20% band around the exponential curve. The band
// de-synchronizes reconnect storms across devices (thundering herd) while
// keeping every delay within [curve × 0.8, curve × 1.2] — never below 80% of
// the honest backoff, and the cap is asserted against the top of the band.
const RECONNECT_JITTER = 0.2;

// Debounce window for persisting the live tree to the on-disk index cache (and
// the iOS File Provider cache) after remote ops. A burst of ops (e.g. catch-up
// after reconnect, or a multi-file web trash) collapses into one disk write.
const CACHE_PERSIST_DEBOUNCE_MS = 800;
/**
 * fix-all 2026-12-14: a folder with more children than this is not written to
 * the File Provider whole when files were only added to it or updated in it;
 * just those files are. A camera-roll backup adds a file every second to a
 * folder of thousands, and the whole folder was read, parsed and written on
 * the JS thread after every burst (a third of the thread, in the real test).
 */
export const LARGE_FOLDER_CHILDREN = 500;

// Replaying a large missed-op window must give native input and timers a turn.
// Per-op work is intentionally silent; the settled tree is published once.
const REPLAY_OPS_PER_TURN = 50;
const REPLAY_TURN_BUDGET_MS = 8;

// A native SSE callback can deliver hundreds of frames in one JS turn (bulk
// restore/trash is the common case). Apply them in ordered, yielding batches
// and publish at most once per large burst so React never re-derives the whole
// vault once per frame. The cap also guarantees a continuously busy stream
// eventually publishes instead of waiting forever for a quiet period.
const LIVE_OPS_PER_PUBLISH = 1_000;
// Fixed (not trailing) window: isolated remote changes stay prompt, while a
// moderate REST-driven SSE stream cannot trigger one full React render per op.
const LIVE_COALESCE_MS = 50;

// Local storage normally settles in milliseconds. Keep a generous ceiling so
// a wedged Keychain or filesystem bridge cannot hold startup/catch-up forever.
export const SYNC_STORAGE_DEADLINE_MS = 2_000;

const STORAGE_STILL_PENDING = Symbol('sync-storage-pending');

async function settleSyncStorage<T>(work: () => Promise<T>): Promise<T> {
  const operation = work();
  const immediate = await Promise.race([
    operation,
    Promise.resolve(STORAGE_STILL_PENDING),
  ]);
  if (immediate !== STORAGE_STILL_PENDING) return immediate as T;
  return settleWithDeadline(() => operation, SYNC_STORAGE_DEADLINE_MS);
}

export type ConnectionStatus =
  | 'idle'
  | 'connecting'
  | 'connected'
  | 'reconnecting'
  | 'disconnected';

export interface PendingOp {
  client_op_id: string;
  op_type: string;
  payload: Record<string, unknown>;
  /** Snapshot of the affected node before the op was applied (for rollback). */
  rollback?: SyncNode | null;
  /** Logical id the op affects, used to look up the node. */
  target_id?: string;
}

interface SyncEvent {
  type: 'snapshot' | 'ready' | 'op' | 'status' | 'error' | 'caught-up' | 'progress';
  status?: ConnectionStatus;
  /** For `progress`: rows of the first tree read stored so far (on-disk mirror only). */
  rows?: number;
  error?: Error;
  op?: SyncOp;
  /** For a trash/delete op: the affected file ids — the SUBTREE (node +
   *  descendants) for a 0816 cascade-tagged folder op, or just the node for a
   *  plain file. Captured BEFORE the op is applied (a delete removes the rows),
   *  so the delete-cascade dispatcher (0818) can fan out to every derived store. */
  deletedIds?: string[];
  /** A caught-up event can be freshness-only when no new op was applied. */
  treeChanged?: boolean;
}

type Listener = (event: SyncEvent) => void;

interface ReplayResult {
  completed: boolean;
  treeChanged: boolean;
  deletedIds: string[];
}

function nextEventLoopTurn(): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, 0));
}

// ---------------------------------------------------------------------------
// Storage abstraction — SecureStore on native, localStorage on web.
// SecureStore values are <= ~2 KB on iOS, which is fine for our small payloads.
// ---------------------------------------------------------------------------

const storage = {
  async get(key: string): Promise<string | null> {
    if (Platform.OS === 'web') {
      return typeof window === 'undefined' ? null : window.localStorage.getItem(key);
    }
    try {
      return await settleSyncStorage(() => SecureStore.getItemAsync(key));
    } catch {
      return null;
    }
  },
  async set(key: string, value: string): Promise<void> {
    if (Platform.OS === 'web') {
      if (typeof window !== 'undefined') window.localStorage.setItem(key, value);
      return;
    }
    try {
      await settleSyncStorage(() => SecureStore.setItemAsync(key, value));
    } catch {
      // SecureStore can fail on devices without secure enclave — silently skip.
    }
  },
};

// ---------------------------------------------------------------------------
// UUID — used only for `client_op_id` (uniqueness, not secrecy required).
// crypto.getRandomValues is not guaranteed in React Native, so use Math.random.
// ---------------------------------------------------------------------------

function uuid(): string {
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    const v = c === 'x' ? r : (r & 0x3) | 0x8;
    return v.toString(16);
  });
}

// Device identity is now owned by the canonical `device-identity` module
// (task 0863). Re-export it here so existing importers (api.ts and this file's
// SyncClient) keep working — the value is the same `bb_sync_device_id` this
// engine has always used, so there is no PhotoKit-dedup churn or op-origin
// discontinuity for already-synced devices.
export { getDeviceId };

async function loadLastSeq(): Promise<number> {
  const raw = await storage.get(LAST_SEQ_KEY);
  if (!raw) return 0;
  const n = parseInt(raw, 10);
  return Number.isFinite(n) && n >= 0 ? n : 0;
}

async function saveLastSeq(seq: number): Promise<void> {
  await storage.set(LAST_SEQ_KEY, String(seq));
}

async function loadPendingOps(): Promise<PendingOp[]> {
  try {
    const raw = await storage.get(PENDING_OPS_KEY);
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? (parsed as PendingOp[]) : [];
  } catch {
    return [];
  }
}

async function savePendingOps(ops: PendingOp[]): Promise<void> {
  await storage.set(PENDING_OPS_KEY, JSON.stringify(ops));
}

/** A missing/unreadable cache is never authoritative; startup uses a snapshot. */
async function loadCachedSyncBase() {
  try {
    return await settleSyncStorage(() => loadCachedFileIndex());
  } catch {
    return null;
  }
}

/** Cache persistence is an optimization; the in-memory tree stays authoritative. */
async function saveCachedSyncBase(
  hash: string,
  files: FileEntry[],
  storedAt: number,
  seq: number,
  scope: ReturnType<typeof fileIndexCacheWriteScope>,
): Promise<void> {
  try {
    await settleSyncStorage(
      () => saveCachedFileIndex(hash, files, storedAt, seq, scope),
    );
  } catch {
    // Best-effort. A later full listing or tree mutation retries the cache.
  }
}

// ---------------------------------------------------------------------------
// EventSource shim — react-native-sse on native, window.EventSource on web.
// Both expose .addEventListener('open' | 'message' | 'error', cb) and .close().
// ---------------------------------------------------------------------------

interface ESLike {
  close(): void;
  addEventListener(type: string, listener: (event: { data?: string }) => void): void;
}

const RESYNC_DEBOUNCE_MS = 250;

/**
 * Stream liveness. A stream can die with no event at all (the server's
 * keepalive is an SSE comment the library never surfaces), so while the app is
 * active a light catch-up (ops since lastSeq) runs once a minute. Ops the
 * stream never delivered mean it is dead: it is reopened. Failures back the
 * check off (x2 up to x8) instead of looping.
 */
export const LIVENESS_INTERVAL_MS = 60_000;
const LIVENESS_MAX_BACKOFF_FACTOR = 8;
/** An op this fresh may simply still be in flight on the stream (or be our own echo). */
const LIVENESS_GRACE_MS = 20_000;

type SyncTraceSink = (name: string, fields: Record<string, string | number | boolean>) => void;
let syncTraceSink: SyncTraceSink | null = null;
/** Wire runtime tracing in from the app shell (kept out of this module's imports). */
export function setSyncTraceSink(sink: SyncTraceSink | null): void {
  syncTraceSink = sink;
}

function createEventSource(url: string, headers: Record<string, string>): ESLike {
  if (Platform.OS === 'web') {
    if (typeof globalThis === 'undefined' || typeof globalThis.EventSource === 'undefined') {
      throw new Error('EventSource not available in this web runtime');
    }
    // Browser EventSource doesn't support headers — auth piggybacks on the
    // ?token= query param exchanged via /sync/stream-token.
    return new globalThis.EventSource(url) as unknown as ESLike;
  }
  // react-native-sse supports custom headers, but we use the same query-token
  // approach as web for parity with the spec.
  const ES = RNEventSource as unknown as new (
    url: string,
    options?: { headers?: Record<string, string> },
  ) => ESLike;
  return new ES(url, { headers });
}

// ---------------------------------------------------------------------------
// Task 1686 — app-state pause for the reconnect loop.
//
// RN's setTimeout keeps firing while the app is backgrounded (iOS suspends
// the JS clock only some of the time; timers fire in bursts on wake), so a
// signed-in app in a pocket re-issued stream-token POSTs + SSE handshakes
// forever. `setSyncClientAppState` records the current AppState; every
// reconnect schedule is skipped while it is `background`/`inactive`, and the
// single most recent deferred reconnect is replayed on foreground. The
// module-level registry is deliberate: SyncClient instances are created per
// signed-in user by sync-context.tsx, but the app has exactly one UI app
// state.
// ---------------------------------------------------------------------------

type SyncClientAppState = 'active' | 'backgrounded';

let syncClientAppState: SyncClientAppState = 'active';
const foregroundResumeListeners = new Set<() => void>();

/**
 * Test/AppState seam — feed the current RN AppState here. RN's AppStateStatus
 * also covers 'extension' (and older 'unknown') — anything that is not
 * 'active' counts as backgrounded for the pause decision. 'inactive' is the
 * iOS app switcher / control center / incoming-call banner: the screen is
 * not really usable, so the stream is not needed.
 */
export function setSyncClientAppState(state: string): void {
  const wasBackgrounded = syncClientAppState !== 'active';
  syncClientAppState = state === 'active' ? 'active' : 'backgrounded';
  if (wasBackgrounded && syncClientAppState === 'active') {
    const listeners = [...foregroundResumeListeners];
    foregroundResumeListeners.clear();
    for (const fn of listeners) {
      try {
        fn();
      } catch (err) {
        console.error('[SyncClient] foreground-resume listener error:', err);
      }
    }
  }
}

function isSyncClientBackgrounded(): boolean {
  return syncClientAppState !== 'active';
}

/**
 * Reconnect delay for attempt `n` (0-based): the existing exponential curve
 * (1.5 s × 2ⁿ) drawn into a ±20% band — [curve × 0.8, curve × 1.2], still
 * capped so the TOP of the band never exceeds
 * `RECONNECT_MAX_DELAY_MS × 1.2`. Extracted as a pure function so the
 * cap/jitter/monotonicity properties are unit-testable (task 1686 RED-first).
 * `random` is injectable; production passes Math.random().
 */
export function reconnectDelayMs(attempts: number, random: () => number = Math.random): number {
  const curve = Math.min(RECONNECT_DELAY_MS * 2 ** Math.max(0, attempts), RECONNECT_MAX_DELAY_MS);
  const jitter = 1 - RECONNECT_JITTER + random() * 2 * RECONNECT_JITTER;
  return Math.max(1, Math.floor(curve * jitter));
}

// ---------------------------------------------------------------------------
// SyncClient
// ---------------------------------------------------------------------------

/**
 * SyncClient owns the in-memory tree, the SSE connection, and the
 * pending-ops queue. UI layers subscribe via `subscribe()` to be notified
 * of tree changes.
 *
 * Lifecycle:
 *   const c = new SyncClient()
 *   await c.start()        // boot: snapshot or catch-up + open stream
 *   c.stop()               // close stream, keep last_seq in storage
 */
export interface SyncClientOptions {
  /**
   * The on-disk tree (vault-mirror.ts). With it the client keeps no tree in
   * the JS heap: it reads the snapshot in pages straight into the mirror,
   * continues a cut read where it stopped, and starts the next launch from the
   * mirror instead of a new snapshot. Without it (web, tests of the original
   * path, a device whose database would not open) the tree is a Map and the
   * snapshot is one response.
   */
  mirror?: SyncMirror | null;
  /** Test seam: the wait between tries of a snapshot page. */
  sleep?: (ms: number) => Promise<void>;
  /**
   * Called for every remote op the client applied (stream, catch-up or
   * replay), in order, after the tree holds its result. Other stores that are
   * kept current from ops hang here (the Photos listing). Must not throw.
   */
  onRemoteOp?: (op: SyncOp) => void;
}

export class SyncClient {
  private readonly mirror: SyncMirror | null;
  /** The Map behind `tree` when there is no mirror (the cache write-through walks it). */
  private readonly memoryTree: MemoryTreeStore | null;
  private readonly tree: SyncTreeStore;
  private lastSeq = 0;
  private pendingOps: PendingOp[] = [];
  private deviceId = '';
  private eventSource: ESLike | null = null;
  private status: ConnectionStatus = 'idle';
  private reconnectAttempts = 0;
  private reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  private resyncTimer: ReturnType<typeof setTimeout> | null = null;
  private catchUpInFlight: Promise<boolean> | null = null;
  private livenessTimer: ReturnType<typeof setTimeout> | null = null;
  private livenessFailures = 0;
  /** Ops the last cursor pull returned that were newer than lastSeq AND old enough that
   *  the stream should have delivered them. */
  private lastPullCount = 0;
  private catchUpStreamOps: SyncOp[] | null = null;
  private liveStreamOps: SyncOp[] = [];
  private liveDrainTimer: ReturnType<typeof setTimeout> | null = null;
  private liveDrainInFlight: Promise<void> | null = null;
  // Task 1686 — reconnect scheduled while the app was backgrounded. The timer
  // is cleared immediately; this flag remembers that a reconnect was DUE so
  // the foreground hook can replay exactly one reconnect (never one per
  // skipped background tick).
  private reconnectDeferredWhileBackgrounded = false;
  // Task 1686 — the AppState listener registered in start(); removed in stop()
  // so a stopped client never leaks it.
  private appStateSub: { remove(): void } | null = null;
  private listeners = new Set<Listener>();
  private started = false;
  // Startup can replay ops yet still require a snapshot (e.g. a restored
  // tombstone). Until the complete base is known, preserve the old checkpoint.
  private startupComplete = false;
  private destroyed = false;
  // Write-through persistence (debounced). `cachePersistTimer` coalesces a burst
  // of remote ops; `dirtyParents` accumulates the parent folders whose listing
  // changed so we can signal exactly those File Provider enumerators.
  private cachePersistTimer: ReturnType<typeof setTimeout> | null = null;
  private dirtyParents = new Set<string | null>();
  // Mirrored tree only: folders that, since the last write-through, only had
  // files created or updated in them (nothing left them), with those files.
  private grownParents = new Map<string | null, Set<string>>();
  // Task 1959 round 2: the account this client's tree belongs to. SyncProvider
  // creates the client after sign-in (setToken moved the epoch) and stops it
  // when `user` goes null, which is AFTER logout() -> clearToken() cleared the
  // index cache. The write-through must not put this account's tree back on
  // disk (or into the File Provider) once that account is gone.
  private readonly accountEpoch = accountEpoch();
  // Task 1959 round 3: the index-cache write scope (this epoch + the cache
  // generation), captured with it. Every write-through writes under it.
  private readonly cacheWriteScope = fileIndexCacheWriteScope();
  /** Rows of the first tree read stored so far (mirror only); 0 when none is running. */
  private walkRows = 0;

  private readonly walkSleep: (ms: number) => Promise<void>;
  private readonly onRemoteOp: ((op: SyncOp) => void) | null;

  constructor(options: SyncClientOptions = {}) {
    this.walkSleep = options.sleep ?? ((ms) => new Promise((resolve) => setTimeout(resolve, ms)));
    this.onRemoteOp = options.onRemoteOp ?? null;
    this.mirror = options.mirror ?? null;
    if (this.mirror) {
      this.memoryTree = null;
      this.tree = new MirrorTreeStore(this.mirror);
    } else {
      this.memoryTree = new MemoryTreeStore();
      this.tree = this.memoryTree;
    }
  }

  /** True when the tree lives on disk (reads are queries; nothing is held in memory). */
  isMirrored(): boolean {
    return this.mirror !== null;
  }

  /** Rows of the first tree read stored so far; 0 when none is running. */
  getWalkRows(): number {
    return this.walkRows;
  }

  getStatus(): ConnectionStatus {
    return this.status;
  }

  getLastSeq(): number {
    return this.lastSeq;
  }

  getNode(id: string): SyncNode | undefined {
    return this.tree.get(id);
  }

  /**
   * Every node. On a mirrored tree this reads the whole vault into memory:
   * ask a narrower question (`getChildren`, `getFolderNodes`,
   * `forEachNodeBatch`, `getNodeCount`) wherever one will do.
   */
  getAllNodes(): SyncNode[] {
    return this.tree.all();
  }

  /** Children of a folder. `null`/`undefined` returns root nodes. */
  getChildren(parentId: string | null | undefined): SyncNode[] {
    return this.tree.childrenOf(parentId ?? null);
  }

  /** Every folder that is not trashed (the folder skeleton, no files). */
  getFolderNodes(): SyncNode[] {
    return this.tree.folders();
  }

  getNodeCount(): number {
    return this.tree.size();
  }

  /** Visit every node, `batchSize` at a time; return `false` from `visit` to stop. */
  forEachNodeBatch(batchSize: number, visit: (nodes: SyncNode[]) => boolean | void): void {
    this.tree.forEachBatch(batchSize, visit);
  }

  /**
   * Expand a set of node ids to include every descendant in the in-memory tree
   * (BFS over parent_id). Used by the delete-cascade dispatcher (0818) so a
   * folder delete fans out to ALL of its contents across the derived stores,
   * and by the recursive cascade-apply below. Cycle-safe via a visited set.
   */
  collectSubtreeIds(rootIds: string[]): string[] {
    return this.tree.subtreeIds(rootIds);
  }

  /** Ids a trash/delete op removes from the live view: the SUBTREE for a 0816
   *  cascade-tagged folder op, else just the node. Must be called BEFORE the op
   *  is applied (delete drops the rows). Empty for non-delete ops. */
  private deletedIdsForOp(opType: string, payload: Record<string, unknown>): string[] {
    if (opType !== 'file_trash' && opType !== 'file_delete') return [];
    const id = payload.id as string | undefined;
    if (!id) return [];
    return payload.cascade === true ? this.collectSubtreeIds([id]) : [id];
  }

  subscribe(listener: Listener): () => void {
    this.listeners.add(listener);
    // Subscribers can mount after the stream handshake (native-stack folder
    // screens do). Replay the owned state so they do not wait for another
    // transition while showing a stale "Reconnecting…" line.
    try {
      listener({ type: 'status', status: this.status });
    } catch (err) {
      console.error('[SyncClient] Listener error:', err);
    }
    return () => {
      this.listeners.delete(listener);
    };
  }

  private emit(event: SyncEvent): void {
    for (const listener of this.listeners) {
      try {
        listener(event);
      } catch (err) {
        console.error('[SyncClient] Listener error:', err);
      }
    }
  }

  private setStatus(status: ConnectionStatus): void {
    if (this.status === status) return;
    this.status = status;
    this.emit({ type: 'status', status });
  }

  /** Boot. Idempotent — calling twice is a no-op. */
  async start(): Promise<void> {
    if (this.started || this.destroyed) return;
    this.started = true;
    this.startupComplete = false;
    this.setStatus('connecting');

      // Task 1686 — replay a reconnect that came due while the app was
      // backgrounded. iOS delivers AppState 'change' on foreground even for
      // the single-scene app (see the UIScene note in repos/mobile/CLAUDE.md:
      // RCTAppState observes UIApplication-level notifications, which UIKit
      // still posts), so this is the resume path for the paused loop. Exactly
      // one reconnect per foreground — never one per skipped tick.
      setSyncClientAppState(AppState.currentState);
      let leftTheAppAt: number | null = null;
      this.appStateSub ??= AppState.addEventListener('change', (next) => {
        setSyncClientAppState(next);
        // Only a real background period counts: 'inactive' alone is the Face ID
        // sheet, Control Center or the app switcher peek, and the socket is fine.
        if (next === 'background' && leftTheAppAt === null) leftTheAppAt = Date.now();
        // Only a real, long-enough background period re-opens the stream.
        const returned =
          next === 'active' && leftTheAppAt !== null && Date.now() - leftTheAppAt >= FOREGROUND_MIN_BACKGROUND_MS;
        if (next === 'active') leftTheAppAt = null;
        // No liveness timer while backgrounded, inactive or locked.
        if (next === 'active') this.scheduleLiveness();
        else this.clearLiveness();
        // iOS drops a backgrounded app's sockets without telling us, so a
        // stream that still reads `connected` may be dead. Every foreground
        // pulls the missed ops and opens a fresh stream (reconnect() does
        // both), whether or not a reconnect was already pending.
        if (next === 'active' && (this.reconnectDeferredWhileBackgrounded || (returned && this.startupComplete))) {
          this.reconnectDeferredWhileBackgrounded = false;
          if (!this.reconnectTimer) {
            this.reconnectTimer = setTimeout(() => {
              this.reconnectTimer = null;
              void this.reconnect();
            }, 0);
          }
        }
      });


    try {
      // Async load of persisted state — RN storage is async, unlike the web's
      // synchronous localStorage. Done here so the constructor stays cheap.
      // Task 1667 round 13 (review item 1): a keychain that cannot be read
      // (device locked at a background launch) no longer mints a throwaway
      // id; the id stays unknown and is read again before any op is sent.
      await this.ensureDeviceId();
      this.lastSeq = await loadLastSeq();
      this.pendingOps = await loadPendingOps();

      if (this.mirror) {
        // The tree is on disk: continue from it (or from the read that was
        // filling it) instead of asking for the whole tree in one response.
        if (!(await this.startFromMirror(this.mirror))) return;
      } else if (this.lastSeq === 0) {
        // Fresh device — load full snapshot.
        const snap = await getSnapshot();
        this.applySnapshot(snap);
      } else {
        // Returning device — catch up on missed ops.
        //
        // 1302 — the mobile tree is in-memory only (never persisted across
        // process restarts, unlike the SQLite-backed tree the design doc
        // assumes), so `this.tree` starts EMPTY here on every launch.
        // Replaying only the ops since `lastSeq` onto an empty tree can
        // reconstruct nodes an op actually TOUCHED, but silently drops every
        // pre-existing file/folder that no op referenced since lastSeq — e.g.
        // a device that relaunches and immediately uploads a file ends up
        // with a tree containing EXACTLY that one new file, which
        // FilesScreen then renders as if it were the complete folder
        // (`sync.ready` + non-empty `sync.children()` were treated as
        // authoritative). Seed the tree from the on-disk file-index cache —
        // the last known-good FULL listing — before replaying ops, so
        // catch-up applies its deltas on top of a real base instead of
        // nothing.
        //
        // Task 1990: a stamped cache is a complete base AT ITS OWN cursor.
        // Replay from that cursor when the per-op Keychain checkpoint is newer
        // (the cache write is debounced). An un-stamped cache cannot prove its
        // base and still requires a snapshot. Missing restored tombstones also
        // need a snapshot because /files/index excludes trashed rows.
        {
          const cachedIndex = await loadCachedSyncBase();
          const seededFromCache =
            !!cachedIndex && Number.isSafeInteger(cachedIndex.seq) &&
            cachedIndex.seq! >= 0 && cachedIndex.seq! <= this.lastSeq;

          let needsSnapshot = !seededFromCache;
          if (cachedIndex && seededFromCache) {
            this.tree.clear();
            this.seedTreeFromCachedIndex(cachedIndex.files);
            this.lastSeq = cachedIndex.seq!;
            const ops = await getSyncOps(this.lastSeq);
            const replay = await this.replayRemoteOps(ops, false, (op) => {
              if (!needsSnapshot && opTargetsNodeMissingFromTree(op, this.tree)) needsSnapshot = true;
            });
            if (!replay.completed) return;
            await this.persistSeq();

            // A fallback snapshot publishes the final tree itself. The replay's
            // delete ids still need one delivery so derived stores are purged.
            if (!needsSnapshot) {
              this.emit({
                type: 'caught-up',
                treeChanged: replay.treeChanged,
                deletedIds: replay.deletedIds.length > 0 ? replay.deletedIds : undefined,
              });
            } else if (replay.deletedIds.length > 0) {
              this.emit({ type: 'caught-up', treeChanged: false, deletedIds: replay.deletedIds });
            }
          }

          if (needsSnapshot) {
            const snap = await getSnapshot();
            this.tree.clear();
            this.applySnapshot(snap);
          }
        }
      }

      this.startupComplete = true;
      this.scheduleLiveness();
      if (this.hasDirtyFolders()) this.scheduleCachePersist();
      // The provider's original start promise may already have rejected.
      this.emit({ type: 'ready' });
      void this.openStream();

      // Flush any locally-queued ops from a prior session.
      if (this.pendingOps.length > 0) {
        void this.flushPending();
      }
    } catch (err) {
      this.started = false;
      this.scheduleReconnect();
      this.setStatus('disconnected');
      this.emit({ type: 'error', error: err instanceof Error ? err : new Error(String(err)) });
      throw err;
    }
  }

  /** Tear down. Stream closed, last_seq persisted, pending ops kept. */
  stop(): void {
    this.destroyed = true;
    this.started = false;
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.resyncTimer) {
      clearTimeout(this.resyncTimer);
      this.resyncTimer = null;
    }
    if (this.liveDrainTimer) {
      clearTimeout(this.liveDrainTimer);
      this.liveDrainTimer = null;
    }
    // Unapplied ops remain behind the durable cursor and will be returned by
    // the next launch's catch-up. Never let a queued callback mutate a stopped
    // client's tree.
    this.liveStreamOps = [];
    this.reconnectDeferredWhileBackgrounded = false;
    this.clearLiveness();
    if (this.appStateSub) {
      this.appStateSub.remove();
      this.appStateSub = null;
    }
    if (this.cachePersistTimer) {
      clearTimeout(this.cachePersistTimer);
      this.cachePersistTimer = null;
      // Flush any pending write-through so a stop right after a remote trash
      // doesn't leave the on-disk index stale for the next cold launch.
      if (this.hasDirtyFolders()) void this.persistCacheNow();
    }
    if (this.eventSource) {
      const prev = this.eventSource;
      this.eventSource = null;
      this.closeStream(prev);
    }
    this.setStatus('idle');
    this.listeners.clear();
  }

  private applySnapshot(snap: SyncSnapshotLike): void {
    for (const node of snap.nodes) {
      this.tree.set(node.id, node);
    }
    this.lastSeq = snap.seq_id;
    this.dirtyParents.add(null);
    this.scheduleCachePersist();
    void saveLastSeq(this.lastSeq);
    this.emit({ type: 'snapshot' });
  }

  /**
   * The cursor, made durable. The Keychain copy is what the original path
   * reads at launch; a mirrored tree carries its own copy, written after the
   * rows it describes (a crash in between replays a few ops, which is safe;
   * the other order would lose them).
   */
  private async persistSeq(): Promise<void> {
    if (this.mirror) {
      try {
        this.mirror.setTreeSeq(this.lastSeq);
      } catch {
        // The mirror was closed (sign-out) or failed: the next start reads what it holds.
      }
    }
    await saveLastSeq(this.lastSeq);
  }

  /**
   * Boot on the on-disk tree. Returns false when the client was stopped on the way.
   *
   *   - A complete tree: it is the base, at its own cursor. Replay the ops
   *     recorded since. No snapshot.
   *   - No tree, or a first read that did not finish: read (or continue
   *     reading) the snapshot in pages into the mirror, then replay the ops
   *     recorded while that ran.
   */
  private async startFromMirror(mirror: SyncMirror): Promise<boolean> {
    const state = mirror.treeState();
    if (state.complete) {
      this.lastSeq = state.seq;
      const ops = await getSyncOps(this.lastSeq);
      const replay = await this.replayRemoteOps(ops, false);
      if (!replay.completed) return false;
      await this.persistSeq();
      this.emit({
        type: 'caught-up',
        treeChanged: replay.treeChanged,
        deletedIds: replay.deletedIds.length > 0 ? replay.deletedIds : undefined,
      });
      return true;
    }
    return this.walkSnapshot(mirror);
  }

  /** Read the whole tree into the mirror in pages; see snapshot-walk.ts. */
  private async walkSnapshot(mirror: SyncMirror): Promise<boolean> {
    const startedAt = Date.now();
    this.walkRows = mirror.treeState().walk?.rows ?? 0;
    let result;
    try {
      result = await walkSnapshotIntoMirror({
        mirror,
        now: () => Date.now(),
        sleep: this.walkSleep,
        // The mirror is this account's: it closes at sign-out, which is what ends the walk.
        isCancelled: () => this.destroyed || mirror.isClosed(),
        onPage: (walk) => {
          this.walkRows = walk.rows;
          this.emit({ type: 'progress', rows: walk.rows });
        },
      });
    } catch (err) {
      if (err instanceof SnapshotWalkCancelledError && this.destroyed) return false;
      throw err;
    } finally {
      this.walkRows = 0;
    }
    this.lastSeq = result.seq;
    await saveLastSeq(this.lastSeq);
    syncTraceSink?.('sync.snapshot_walk', {
      rows: result.rows,
      pages: result.pages,
      resumed: result.resumed,
      retries: result.retries,
      ms: Date.now() - startedAt,
    });
    this.dirtyParents.add(null);
    this.emit({ type: 'snapshot' });
    if (this.destroyed) return false;
    // Rows changed while the pages were read arrive as ops above the walk's heads.
    const ops = await getSyncOps(this.lastSeq);
    const replay = await this.replayRemoteOps(ops, false);
    if (!replay.completed) return false;
    await this.persistSeq();
    if (replay.treeChanged || replay.deletedIds.length > 0) {
      this.emit({
        type: 'caught-up',
        treeChanged: replay.treeChanged,
        deletedIds: replay.deletedIds.length > 0 ? replay.deletedIds : undefined,
      });
    }
    return true;
  }

  /**
   * A `file_restore` named a node the mirrored tree does not hold. One file or
   * folder is fetched and put back. A cascade restore (a folder with its
   * contents) cannot be rebuilt from one row: the tree is marked incomplete, so
   * the next start reads it again; until then the folder shows from the server
   * listing like any folder the tree does not know.
   */
  private noteRestoreOfUnknownNode(id: string, cascade: boolean): void {
    const mirror = this.mirror;
    if (!mirror) return;
    void (async () => {
      try {
        const node = await mirror.fetchNode(id);
        if (this.destroyed || mirror.isClosed()) return;
        if (node) {
          this.tree.set(node.id, node);
          this.dirtyParents.add(node.parent_id ?? null);
          this.scheduleCachePersist();
          this.emit({ type: 'op' });
        }
        if (cascade) mirror.invalidateTree();
      } catch {
        // Could not fetch it now: read the tree again at the next start.
        try {
          mirror.invalidateTree();
        } catch {
          // closed
        }
      }
    })();
  }

  /**
   * Write-through for a mirrored tree. The rows are already on disk; what is
   * left is the cursor and, on iOS, the File Provider's copy of what changed:
   *
   *   - a folder something may have LEFT (`parents`): its complete live child
   *     set, with pruning;
   *   - a folder that only GREW (`grown`: files created or updated in it):
   *     the same when it is small; when it is large, only those files, added
   *     or rewritten in place, nothing pruned.
   */
  private async persistFromMirror(
    mirror: SyncMirror,
    seq: number,
    parents: Set<string | null>,
    grown: Map<string | null, Set<string>> = new Map(),
  ): Promise<void> {
    let entries: FileEntry[] = [];
    let added: FileEntry[] = [];
    let pruneParents: (string | null)[] = [];
    try {
      mirror.setTreeSeq(seq);
      if (Platform.OS !== 'ios') return;
      for (const [parent, ids] of grown) {
        if (parents.has(parent)) continue; // written whole below
        if (!mirror.hasMoreChildrenThan(parent, LARGE_FOLDER_CHILDREN)) {
          parents.add(parent);
          continue;
        }
        if (parent !== null && mirror.isTrashedOrUnderTrashed(parent)) continue;
        for (const id of ids) {
          const node = mirror.getNode(id);
          // Gone or moved since: the op that did that marked its folders for a whole write.
          if (node && !node.is_trashed && (node.parent_id ?? null) === parent) added.push(syncNodeToFileEntry(node));
        }
      }
      for (const parent of parents) {
        // Everything under a trashed folder is gone from the live view.
        if (parent !== null && mirror.isTrashedOrUnderTrashed(parent)) continue;
        for (const node of mirror.childrenOf(parent)) {
          if (!node.is_trashed) entries.push(syncNodeToFileEntry(node));
        }
      }
      if (parents.size > 0) pruneParents = [...parents, ...mirror.trashedFolderIds()];
    } catch {
      // The mirror was closed under us (sign-out): nothing of this account is written.
      return;
    }
    if (!isCurrentAccountEpoch(this.accountEpoch)) return;
    try {
      if (parents.size > 0) {
        await syncDecryptedEntriesToFileProvider(entries, {}, null, { prune: true, pruneParents });
      }
      if (added.length > 0 && isCurrentAccountEpoch(this.accountEpoch)) {
        await syncDecryptedEntriesToFileProvider(added, {}, null, { prune: false });
      }
    } catch {
      // best-effort; the next folder enumeration reconciles
    }
    entries = [];
    added = [];
  }

  /**
   * 1302 — seed the in-memory tree from the on-disk file-index cache (the
   * last known-good FULL folder listing, maintained by FilesScreen's
   * `fetchFiles` and by this class's own `persistCacheNow` write-through).
   * Used only on a returning-device catch-up (`start()`), so replaying the
   * ops since `lastSeq` lands on a real base instead of an empty Map. Does
   * NOT bump `lastSeq` or emit — it's a pre-catch-up seed, not a sync event.
   */
  private seedTreeFromCachedIndex(files: FileEntry[]): void {
    for (const entry of files) {
      this.tree.set(entry.id, fileEntryToSyncNode(entry));
    }
  }

  private async openStream(): Promise<void> {
    if (this.destroyed) return;
    if (this.eventSource) {
      const prev = this.eventSource;
      this.eventSource = null;
      this.closeStream(prev);
    }

    let token: string;
    try {
      const tokenResp = await getStreamToken();
      token = tokenResp.stream_token;
    } catch (err) {
      this.scheduleReconnect();
      this.emit({ type: 'error', error: err instanceof Error ? err : new Error(String(err)) });
      return;
    }

    const url = `${getApiUrl()}/api/v1/sync/stream?token=${encodeURIComponent(token)}`;
    const sessionToken = (await getToken()) ?? '';

    let es: ESLike;
    try {
      es = createEventSource(url, sessionToken ? { Authorization: `Bearer ${sessionToken}` } : {});
    } catch (err) {
      this.scheduleReconnect();
      this.emit({ type: 'error', error: err instanceof Error ? err : new Error(String(err)) });
      return;
    }
    this.eventSource = es;

    let opened = false;
    es.addEventListener('open', () => {
      // Task 2096 — the server signals "events were dropped, resync" (task
      // 1987) by ENDING the SSE stream cleanly (HTTP 200, body completes; no
      // event name, no data frame, Last-Event-ID ignored). react-native-sse
      // dispatches NOTHING for that: on XHR DONE it silently re-polls after
      // pollingInterval and fires 'open' AGAIN on the same instance
      // (node_modules/react-native-sse/src/EventSource.js:117-120 -> 60-63
      // -> 109-111). A second 'open' on one instance is therefore the only
      // signal of a clean end; run our own catch-up (debounced, once).
      // A stream we already closed can still 'open': after an HTTP error the
      // library schedules its own re-poll AFTER dispatching 'error' (so after
      // our close()), and that zombie re-open would flip us to 'connected'.
      if (this.eventSource !== es) {
        this.closeStream(es);
        return;
      }
      if (opened) this.requestCatchUp();
      opened = true;
      // Task 1686 — the handshake was accepted AND the stream came up: a
      // long-lived connection from here on resets the ladder (a later drop
      // after real connectivity is a NEW outage, not a continuation).
      this.reconnectAttempts = 0;
      this.setStatus('connected');
    });

    es.addEventListener('message', (event: { data?: string }) => {
      const data = event.data;
      if (!data) return;
      try {
        const msg = JSON.parse(data) as unknown;
        // The server multiplexes event-bus notifications (`{type: "file.created", …}`
        // — no seq_id / op_type / payload) onto the same SSE stream as sync ops and
        // documents that "the client can ignore non-sync events". Applying one as
        // an op threw `payload.id` on undefined for every folder the backup
        // reconcile created (1305 — RN 0.86 surfaces the rejection as an error).
        if (!isSyncOp(msg)) return;
        if (this.catchUpStreamOps) this.catchUpStreamOps.push(msg);
        else this.enqueueLiveRemoteOp(msg);
      } catch (err) {
        console.error('[SyncClient] Failed to parse SSE message', err);
      }
    });

    const onStreamEnd = () => {
      // Both EventSource implementations auto-reconnect, but we manage backoff
      // and token refresh explicitly so closes here are deliberate. A 'close'
      // we caused ourselves is ignored (selfClosing): react-native-sse dispatches 'close' from its own close(), which we
      // call ourselves, so acting on it unguarded would re-schedule forever.
      if (this.selfClosing) return;
      if (this.eventSource === es) this.eventSource = null;
      this.closeStream(es);
      if (this.destroyed) return;
      // reconnect() pulls the missed ops (catch-up) before re-opening.
      this.scheduleReconnect();
    };
    es.addEventListener('error', onStreamEnd);
    es.addEventListener('close', onStreamEnd);
  }

  private clearLiveness(): void {
    if (this.livenessTimer) {
      clearTimeout(this.livenessTimer);
      this.livenessTimer = null;
    }
  }

  private scheduleLiveness(): void {
    this.clearLiveness();
    if (this.destroyed || !this.startupComplete || isSyncClientBackgrounded()) return;
    const factor = Math.min(2 ** this.livenessFailures, LIVENESS_MAX_BACKOFF_FACTOR);
    this.livenessTimer = setTimeout(() => {
      this.livenessTimer = null;
      void this.livenessTick();
    }, LIVENESS_INTERVAL_MS * factor);
  }

  private async livenessTick(): Promise<void> {
    if (this.destroyed || isSyncClientBackgrounded()) return;
    if (this.catchUpInFlight || this.reconnectTimer) {
      this.scheduleLiveness();
      return;
    }
    const ok = await this.catchUp('liveness');
    if (this.destroyed) return;
    if (!ok) {
      // A failed probe leaves the stream alone; it only slows the next probe down.
      this.livenessFailures += 1;
    } else {
      this.livenessFailures = 0;
      if (this.lastPullCount > 0) {
        syncTraceSink?.('sync.stream_reopen', { reason: 'missed-ops' });
        this.setStatus('reconnecting');
        void this.openStream();
      }
    }
    this.scheduleLiveness();
  }

  /** Our own close(): react-native-sse dispatches 'close' synchronously from it. */
  private selfClosing = false;
  private closeStream(es: ESLike): void {
    this.selfClosing = true;
    try {
      es.close();
    } finally {
      this.selfClosing = false;
    }
  }

  private scheduleReconnect(): void {
    if (this.destroyed) return;
    if (this.reconnectTimer) return;

    // Startup, token and stream failures share one outage ladder. Only a
    // successful stream open resets it; failing before a token is still a retry.
    this.reconnectAttempts += 1;

    const delay = reconnectDelayMs(this.reconnectAttempts - 1);

    // Task 1686 — pause the whole loop while the app is backgrounded/locked.
    // RN timers keep (intermittently) firing in the background, so without
    // this the signed-in app in a pocket kept issuing stream-token POSTs +
    // SSE handshakes all night. The reconnect is remembered (one flag, not
    // one per tick) and replayed on foreground via the AppState listener
    // registered in start().
    if (isSyncClientBackgrounded()) {
      this.reconnectDeferredWhileBackgrounded = true;
      this.setStatus('reconnecting');
      return;
    }

    this.setStatus('reconnecting');
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      void this.reconnect();
    }, delay);
  }

  private async reconnect(): Promise<void> {
    if (this.destroyed) return;
    // After a long disconnect, fetch any ops we missed before re-opening
    // the stream — gapless resume.
    if (!this.started) {
      await this.start().catch(() => {});
      return;
    }
    if (await this.catchUp('reconnect')) void this.openStream();
  }

  /** The /sync/ops cursor pull. Concurrent callers share one in-flight pull. */
  private catchUp(label: string): Promise<boolean> {
    if (this.catchUpInFlight) return this.catchUpInFlight;
    this.catchUpStreamOps ??= [];
    // A live burst waiting for its next-turn drain now belongs behind this
    // cursor pull. If a drain already started, wait for its ordered batch and
    // durable cursor before asking the server for the remainder.
    if (this.liveDrainTimer) {
      clearTimeout(this.liveDrainTimer);
      this.liveDrainTimer = null;
    }
    if (this.liveStreamOps.length > 0) {
      this.catchUpStreamOps.push(...this.liveStreamOps.splice(0));
    }
    const liveDrain = this.liveDrainInFlight;
    // Keep the currently-spliced buffered batch reachable until replay
    // succeeds. If replay throws, entries above lastSeq must return to the live
    // queue instead of disappearing with the catch-up buffer.
    let replayingBufferedOps: SyncOp[] = [];
    const run = (async () => {
      try {
        if (liveDrain) await liveDrain;
        if (this.destroyed) return false;
        const ops = await getSyncOps(this.lastSeq);
        const graceCutoff = Date.now() - LIVENESS_GRACE_MS;
        this.lastPullCount = ops.filter((o) => {
          if (o.seq_id <= this.lastSeq) return false;
          const at = Date.parse(o.created_at);
          return Number.isNaN(at) || at < graceCutoff;
        }).length;
        let treeChanged = false;
        const deletedIds = new Set<string>();
        const mergeReplay = (replay: ReplayResult): boolean => {
          treeChanged ||= replay.treeChanged;
          for (const id of replay.deletedIds) deletedIds.add(id);
          return replay.completed;
        };
        if (!mergeReplay(await this.replayRemoteOps(ops, true))) return false;
        // Keep live events behind the cursor pull, including events arriving
        // while an earlier buffered op awaits its pending-queue write.
        do {
          while (this.catchUpStreamOps?.length) {
            const buffered = this.catchUpStreamOps.splice(0).sort((a, b) => a.seq_id - b.seq_id);
            replayingBufferedOps = buffered;
            if (!mergeReplay(await this.replayRemoteOps(buffered, true))) return false;
            replayingBufferedOps = [];
          }
          if (this.destroyed) return false;
          await this.persistSeq();
        } while (this.catchUpStreamOps?.length);
        this.emit({
          type: 'caught-up',
          treeChanged,
          deletedIds: deletedIds.size > 0 ? [...deletedIds] : undefined,
        });
        return true;
      } catch (err) {
        console.warn(`[SyncClient] ${label} catch-up failed`, err);
        // The liveness check is a probe: a transient failure of its own request says
        // nothing about the stream, so it only backs off (see livenessTick).
        if (label === 'liveness') return false;
        if (this.eventSource) {
          const stream = this.eventSource;
          this.eventSource = null;
          this.closeStream(stream);
        }
        this.scheduleReconnect();
        return false;
      }
    })().finally(() => {
      const strandedOps = [
        ...replayingBufferedOps,
        ...(this.catchUpStreamOps ?? []),
      ];
      this.catchUpStreamOps = null;
      this.catchUpInFlight = null;
      this.requeueLiveRemoteOps(strandedOps);
      this.scheduleLiveDrain();
    });
    this.catchUpInFlight = run;
    return run;
  }

  /**
   * Task 2096 — the server dropped events and ended the stream cleanly (1987);
   * the library re-opened it silently. One debounced catch-up per re-open; the
   * stream itself stays open.
   */
  private requestCatchUp(): void {
    if (this.destroyed || this.resyncTimer) return;
    this.catchUpStreamOps ??= [];
    this.resyncTimer = setTimeout(() => {
      this.resyncTimer = null;
      if (this.destroyed) return;
      void this.catchUp('resync');
    }, RESYNC_DEBOUNCE_MS);
  }

  /**
   * Defer native SSE work for one bounded coalescence window, then drain it in
   * receive order. This keeps frame callbacks short enough for taps/timers and
   * gives React one settled notification for both synchronous and moderately
   * paced bursts, without an unbounded trailing debounce.
   */
  private enqueueLiveRemoteOp(op: SyncOp): void {
    if (this.destroyed) return;
    this.liveStreamOps.push(op);
    this.scheduleLiveDrain();
  }

  /** Return validated SSE frames from an unsuccessful catch-up to live work. */
  private requeueLiveRemoteOps(ops: SyncOp[]): void {
    if (this.destroyed || ops.length === 0) return;
    const bySeq = new Map<number, SyncOp>();
    for (const op of [...this.liveStreamOps, ...ops]) {
      if (op.seq_id > this.lastSeq && !bySeq.has(op.seq_id)) bySeq.set(op.seq_id, op);
    }
    this.liveStreamOps = [...bySeq.values()].sort((a, b) => a.seq_id - b.seq_id);
  }

  private scheduleLiveDrain(): void {
    if (
      this.destroyed ||
      this.catchUpStreamOps ||
      this.liveStreamOps.length === 0 ||
      this.liveDrainTimer ||
      this.liveDrainInFlight
    ) {
      return;
    }
    this.liveDrainTimer = setTimeout(() => {
      this.liveDrainTimer = null;
      if (this.destroyed || this.catchUpStreamOps) return;

      const drain = this.drainLiveRemoteOps();
      this.liveDrainInFlight = drain;
      void drain
        .catch((err) => {
          if (!this.destroyed) {
            this.emit({ type: 'error', error: err instanceof Error ? err : new Error(String(err)) });
          }
        })
        .finally(() => {
          if (this.liveDrainInFlight === drain) this.liveDrainInFlight = null;
          this.scheduleLiveDrain();
        });
    }, LIVE_COALESCE_MS);
  }

  private async drainLiveRemoteOps(): Promise<void> {
    let remaining = LIVE_OPS_PER_PUBLISH;
    let treeChanged = false;
    const deletedIds = new Set<string>();

    // Include events that arrive while replayRemoteOps yields, up to the cap.
    // A sustained stream continues in a fresh next-turn drain after publishing.
    while (!this.destroyed && !this.catchUpStreamOps && remaining > 0 && this.liveStreamOps.length > 0) {
      const batch = this.liveStreamOps.splice(0, remaining);
      remaining -= batch.length;
      const replay = await this.replayRemoteOps(batch, true);
      if (!replay.completed) return;
      treeChanged ||= replay.treeChanged;
      for (const id of replay.deletedIds) deletedIds.add(id);
    }

    if (this.destroyed || !treeChanged) return;
    // All operations in this publication share one durable cursor write. A
    // crash before it settles merely causes idempotent replay on next launch.
    await this.persistSeq();
    if (this.destroyed) return;
    this.emit({
      type: 'caught-up',
      treeChanged: true,
      deletedIds: deletedIds.size > 0 ? [...deletedIds] : undefined,
    });
  }

  /** Apply a replay without publishing every intermediate tree to React. */
  private async replayRemoteOps(
    ops: SyncOp[],
    suppressEcho: boolean,
    beforeApply?: (op: SyncOp) => void,
  ): Promise<ReplayResult> {
    let treeChanged = false;
    const deletedIds = new Set<string>();
    let turnStartedAt = Date.now();

    for (let index = 0; index < ops.length; index += 1) {
      if (this.destroyed) return { completed: false, treeChanged, deletedIds: [...deletedIds] };
      const op = ops[index]!;
      beforeApply?.(op);
      const seqBefore = this.lastSeq;
      const deleted = await this.applyRemoteOp(op, false, suppressEcho, false);
      if (this.lastSeq !== seqBefore) treeChanged = true;
      for (const id of deleted) deletedIds.add(id);

      const completed = index + 1;
      const turnBudgetUsed = Date.now() - turnStartedAt >= REPLAY_TURN_BUDGET_MS;
      if (
        completed < ops.length &&
        (completed % REPLAY_OPS_PER_TURN === 0 || turnBudgetUsed)
      ) {
        await nextEventLoopTurn();
        turnStartedAt = Date.now();
      }
    }

    return { completed: true, treeChanged, deletedIds: [...deletedIds] };
  }

  /**
   * Apply a remote op (from SSE or catch-up) to the tree. If the op was
   * originally submitted by this client (echo), the optimistic update is
   * already in place — we just confirm it.
   */
  private async applyRemoteOp(
    op: SyncOp,
    persistCursor = true,
    suppressEcho = true,
    publish = true,
  ): Promise<string[]> {
    if (!isSyncOp(op)) return []; // defensive: catch-up / snapshot paths share this entry
    if (op.seq_id <= this.lastSeq) return []; // already applied

    // Echo suppression.
    if (op.client_op_id) {
      const idx = this.pendingOps.findIndex((p) => p.client_op_id === op.client_op_id);
      if (idx !== -1) {
        this.pendingOps.splice(idx, 1);
        await savePendingOps(this.pendingOps);
        // A rebuilt cache has no optimistic updates: apply the echo below.
        if (suppressEcho) {
          // Tree already reflects the change locally — only update seq.
          this.lastSeq = op.seq_id;
          this.observeRemoteOp(op);
          if (persistCursor) await this.persistSeq();
          this.markFoldersDirty(op.op_type, op.payload, this.affectedParentsForOp(op.op_type, op.payload));
          this.scheduleCachePersist();
          if (publish) this.emit({ type: 'op', op });
          return [];
        }
      }
    }

    // Capture the affected parents BEFORE applying — a delete removes the node
    // and a move rewrites its parent_id, so the pre-op parent would otherwise be
    // lost. We persist the live tree (and prune the File Provider cache) for
    // these folders after the op lands.
    const affectedParents = this.affectedParentsForOp(op.op_type, op.payload);
    // 0818 — capture the deleted subtree BEFORE applying (a cascade delete drops
    // the descendant rows) so the dispatcher can invalidate every store.
    const deletedIds = this.deletedIdsForOp(op.op_type, op.payload);

    // A restore of a node the on-disk tree never held (it was already in the
    // Trash when the tree was read): the op carries no row to put back.
    const restoresUnknown =
      this.mirror !== null && op.op_type === 'file_restore' && typeof op.payload?.id === 'string'
        && !this.tree.has(op.payload.id as string);

    this.applyOpToTree(op.op_type, op.payload);
    this.lastSeq = op.seq_id;
    this.observeRemoteOp(op);
    if (persistCursor) await this.persistSeq();
    if (publish) this.emit({ type: 'op', op, deletedIds: deletedIds.length > 0 ? deletedIds : undefined });
    if (restoresUnknown) this.noteRestoreOfUnknownNode(op.payload.id as string, op.payload.cascade === true);

    this.markFoldersDirty(op.op_type, op.payload, affectedParents);
    this.scheduleCachePersist();
    return deletedIds;
  }

  private hasDirtyFolders(): boolean {
    return this.dirtyParents.size > 0 || this.grownParents.size > 0;
  }

  /**
   * Note which folders the write-through has to bring to the File Provider.
   * A create or an update only adds or rewrites one row of its folder; on a
   * mirrored tree that row is remembered, so a large folder is not written
   * whole for it. Anything else (a move, a rename, a trash, a delete) can take
   * a row out of a folder: that folder is written whole, with pruning.
   */
  private markFoldersDirty(
    opType: string,
    payload: Record<string, unknown>,
    affectedParents: Set<string | null> | null,
  ): void {
    const id = typeof payload.id === 'string' ? payload.id : null;
    const grows = this.mirror !== null && id !== null && (opType === 'file_create' || opType === 'file_update');
    for (const parent of affectedParents ?? [null]) {
      if (!grows || id === null) {
        this.dirtyParents.add(parent);
        continue;
      }
      let ids = this.grownParents.get(parent);
      if (!ids) {
        ids = new Set<string>();
        this.grownParents.set(parent, ids);
      }
      ids.add(id);
    }
  }

  private observeRemoteOp(op: SyncOp): void {
    if (!this.onRemoteOp) return;
    try {
      this.onRemoteOp(op);
    } catch (err) {
      console.error('[SyncClient] remote-op observer error:', err);
    }
  }

  /**
   * Parents whose child listing this op changes, or `null` when the op does not
   * affect any folder listing (e.g. share notifications, file_update which only
   * mutates metadata in place). Returns the OLD parent for trash/delete and BOTH
   * old + new parents for a move so the source folder is reconciled too.
   */
  private affectedParentsForOp(
    opType: string,
    payload: Record<string, unknown>,
  ): Set<string | null> | null {
    const id = payload.id as string | undefined;
    switch (opType) {
      case 'file_create':
      case 'folder_create': {
        const parent = (payload.parent_id as string | null | undefined) ?? null;
        return new Set<string | null>([parent]);
      }
      case 'file_trash':
      case 'file_restore':
      case 'file_delete': {
        if (!id) return null;
        const existing = this.tree.get(id);
        return new Set<string | null>([existing?.parent_id ?? null]);
      }
      case 'file_move':
      case 'folder_move': {
        const parents = new Set<string | null>();
        if (id) {
          const existing = this.tree.get(id);
          parents.add(existing?.parent_id ?? null);
        }
        parents.add((payload.new_parent_id as string | null | undefined) ?? null);
        return parents;
      }
      case 'file_update':
      case 'file_rename':
      case 'folder_rename': {
        // Rename changes the displayed name but not which folder it lives in;
        // still reconcile the parent so the File Provider picks up the new name.
        if (!id) return null;
        const existing = this.tree.get(id);
        return new Set<string | null>([existing?.parent_id ?? null]);
      }
      default:
        // Share notifications / unknown ops still advance the persisted cursor.
        return null;
    }
  }

  /**
   * Debounced write-through. Persists the live (non-trashed) tree to the on-disk
   * index cache so a cold launch never resurrects a remotely-trashed file, and
   * on iOS re-syncs the affected folders into the File Provider SQLite cache
   * (which now prunes vanished rows). Best-effort — failures are swallowed.
   */
  private scheduleCachePersist(): void {
    if (this.destroyed) return;
    if (this.cachePersistTimer) return;
    this.cachePersistTimer = setTimeout(() => {
      this.cachePersistTimer = null;
      void this.persistCacheNow();
    }, CACHE_PERSIST_DEBOUNCE_MS);
  }

  private async persistCacheNow(): Promise<void> {
    // Also covers the stop() flush after a failed startup. Leave dirty parents
    // queued so a successful retry can publish the recovered complete tree.
    if (!this.startupComplete) return;
    const seq = this.lastSeq;
    const parents = this.dirtyParents;
    this.dirtyParents = new Set<string | null>();
    const grown = this.grownParents;
    this.grownParents = new Map<string | null, Set<string>>();
    if (parents.size === 0 && grown.size === 0) return;
    // Task 1959 round 2: signed out (or switched) since this client started:
    // the next account's cache and File Provider are not ours to write.
    if (!isCurrentAccountEpoch(this.accountEpoch)) return;

    if (this.mirror) {
      await this.persistFromMirror(this.mirror, seq, parents, grown);
      return;
    }

    // Trashed-ancestor closure: the set of node ids that are themselves trashed
    // OR live under a folder that is trashed. The server has no recursive trash
    // — trashing a folder leaves its descendants with is_trashed=false — so a
    // plain `!node.is_trashed` filter would keep those descendants "live" and
    // resurrect them on a cold launch (index cache) or strand them in Files.app
    // (File Provider rows under an already-removed folder). Walking ancestors
    // once collapses the whole subtree. `trashedFolderIds` are the roots of
    // those collapsed subtrees, whose descendant rows we must explicitly prune.
    const { closure, trashedFolderIds } = this.computeTrashedClosure();

    // Live view = nodes not in the trashed-ancestor closure.
    const liveNodes: SyncNode[] = [];
    for (const node of this.tree.all()) {
      if (!closure.has(node.id)) liveNodes.push(node);
    }

    // Persist the on-disk index cache (FileEntry-shaped). Reuse the existing
    // cache hash when present so the next getFileIndex() conditional fetch still
    // short-circuits; fall back to a sentinel that forces a refetch otherwise.
    //
    // Capture the cursor with this tree view before any await. A later op may
    // replace tree entries while the previous cache hash is being read.
    try {
      const existing = await loadCachedSyncBase();
      const hash = existing?.hash ?? 'live-writethrough';
      const files = liveNodes.map(syncNodeToFileEntry);
      // The write re-checks the epoch at its turn in the cache's write queue
      // (the `loadCachedFileIndex` await above is a window for a sign-out).
      await saveCachedSyncBase(hash, files, Date.now(), seq, this.cacheWriteScope);
    } catch {
      // disk write best-effort; the next full fetch reconciles
    }
    // Round 2: the awaits above are a window for a sign-out.
    if (!isCurrentAccountEpoch(this.accountEpoch)) return;

    // iOS File Provider write-through. Push each affected folder's COMPLETE
    // non-trashed child set with prune enabled so vanished rows are deleted and
    // Files.app re-enumerates. Names already cached in SQLite are preserved
    // (the upsert COALESCEs name_decrypted), so we pass an empty name map.
    if (Platform.OS !== 'ios') return;

    // Build the complete entry set for every dirty parent (using the live view,
    // so trashed-folder descendants are excluded), plus the explicit pruneParents
    // list. pruneParents must include:
    //   - every dirty parent (so an EMPTY folder — last child trashed remotely —
    //     still seeds an empty keep-set in Swift and gets its surviving row
    //     pruned + signaled, the BLOCKER fix), and
    //   - every trashed FOLDER id (so descendant rows whose parent_id == that
    //     folder are cleared even though the folder's own parent was the only
    //     thing affectedParentsForOp reported — the HIGH fix).
    const entries = liveNodes
      .filter((n) => parents.has(n.parent_id ?? null))
      .map(syncNodeToFileEntry);
    const pruneParents: (string | null)[] = [
      ...parents,
      ...trashedFolderIds,
    ];
    try {
      await syncDecryptedEntriesToFileProvider(entries, {}, null, {
        prune: true,
        pruneParents,
      });
    } catch {
      // best-effort; the next folder enumeration reconciles
    }
  }

  /**
   * Walk the in-memory tree to find every node that is trashed or has a trashed
   * ancestor folder. Because the server does not recursively trash, a trashed
   * folder's children keep is_trashed=false; this closure treats the whole
   * subtree under any trashed folder as gone. Returns the id closure plus the
   * set of trashed folder ids (the subtree roots whose descendant rows need
   * pruning from the persisted caches).
   */
  private computeTrashedClosure(): {
    closure: Set<string>;
    trashedFolderIds: Set<string>;
  } {
    const closure = new Set<string>();
    const trashedFolderIds = new Set<string>();

    // Memoized ancestor-trashed check. A node is in the closure if it is itself
    // trashed or any ancestor folder is trashed. Cache results per id to keep
    // the walk linear even for deep trees.
    const memo = new Map<string, boolean>();
    const isTrashedOrUnderTrashed = (id: string): boolean => {
      const cached = memo.get(id);
      if (cached !== undefined) return cached;
      const node = this.tree.get(id);
      if (!node) {
        memo.set(id, false);
        return false;
      }
      // Mark visiting to break any (malformed) parent cycle.
      memo.set(id, false);
      const result =
        node.is_trashed ||
        (node.parent_id != null && isTrashedOrUnderTrashed(node.parent_id));
      memo.set(id, result);
      return result;
    };

    for (const node of this.tree.all()) {
      if (node.is_trashed && node.is_folder) trashedFolderIds.add(node.id);
      if (isTrashedOrUnderTrashed(node.id)) closure.add(node.id);
    }

    return { closure, trashedFolderIds };
  }

  /** Mutate the in-memory tree based on op type + payload. */
  private applyOpToTree(opType: string, payload: Record<string, unknown>): void {
    switch (opType) {
      case 'file_create':
      case 'folder_create': {
        const node = payloadToNode(payload, opType === 'folder_create');
        if (node) this.tree.set(node.id, node);
        break;
      }
      case 'file_update': {
        const id = payload.id as string | undefined;
        if (!id) return;
        const existing = this.tree.get(id);
        if (!existing) return;
        this.tree.set(id, {
          ...existing,
          size_bytes: (payload.size_bytes as number | undefined) ?? existing.size_bytes,
          version_number:
            (payload.version_number as number | undefined) ?? existing.version_number,
          mime_type:
            (payload.mime_type as string | null | undefined) ?? existing.mime_type,
          has_thumbnail:
            (payload.has_thumbnail as boolean | undefined) ?? existing.has_thumbnail,
          content_hash:
            (payload.content_hash as string | undefined) ?? existing.content_hash,
          // Photo preview PUT/DELETE: the op carries all four fields (explicit
          // nulls after a delete). An op without them leaves them as they were.
          ...previewFieldsFromPayload(payload),
          updated_at: new Date().toISOString(),
        });
        break;
      }
      case 'file_move':
      case 'folder_move': {
        const id = payload.id as string | undefined;
        if (!id) return;
        const existing = this.tree.get(id);
        if (!existing) return;
        this.tree.set(id, {
          ...existing,
          parent_id: (payload.new_parent_id as string | null | undefined) ?? null,
          updated_at: new Date().toISOString(),
        });
        break;
      }
      case 'file_rename':
      case 'folder_rename': {
        const id = payload.id as string | undefined;
        if (!id) return;
        const existing = this.tree.get(id);
        if (!existing) return;
        this.tree.set(id, {
          ...existing,
          name_encrypted:
            (payload.new_name_encrypted as string | undefined) ?? existing.name_encrypted,
          updated_at: new Date().toISOString(),
        });
        break;
      }
      case 'file_trash': {
        const id = payload.id as string | undefined;
        if (!id) return;
        // 0816/0818 — a cascade-tagged folder trash recursively trashes the
        // whole subtree, so descendants don't linger "live" in the in-memory
        // tree (which previously left stale rows under a web-deleted folder).
        const ids = payload.cascade === true ? this.collectSubtreeIds([id]) : [id];
        this.tree.setTrashed(ids, true);
        break;
      }
      case 'file_restore': {
        const id = payload.id as string | undefined;
        if (!id) return;
        // Symmetric with cascade trash: un-trash the subtree for a cascade op.
        const ids = payload.cascade === true ? this.collectSubtreeIds([id]) : [id];
        this.tree.setTrashed(ids, false);
        break;
      }
      case 'file_delete': {
        const id = payload.id as string | undefined;
        if (!id) return;
        // Cascade-tagged folder delete removes the whole subtree from the tree.
        const ids = payload.cascade === true ? this.collectSubtreeIds([id]) : [id];
        this.tree.deleteMany(ids);
        break;
      }
      case 'share_create':
      case 'share_revoke':
        // Notification-only — UI listens for these to refresh share state.
        break;
      case 'preference_update':
        // Not a tree change. A handled key (photo_previews) is mirrored by its
        // owner; any other key is ignored.
        notifyPreferenceUpdate(payload);
        break;
      default:
        // Unknown op type — ignore for forward compatibility.
        break;
    }
  }

  /**
   * Submit a local op. Applies optimistically, queues for the server,
   * rolls back on rejection.
   */
  async submitOp(
    opType: string,
    payload: Record<string, unknown>,
  ): Promise<{ accepted: boolean; reason?: string }> {
    const clientOpId = uuid();
    const targetId = (payload.id as string | undefined) ?? null;
    const rollback = targetId ? this.tree.get(targetId) ?? null : null;

    // Optimistic local apply.
    this.applyOpToTree(opType, payload);

    const pending: PendingOp = {
      client_op_id: clientOpId,
      op_type: opType,
      payload,
      rollback,
      target_id: targetId ?? undefined,
    };
    this.pendingOps.push(pending);
    await savePendingOps(this.pendingOps);
    this.emit({ type: 'op' });

    // Round 13: no device id yet (keychain unreadable): the op stays pending
    // and is flushed later, like after a network error.
    if (!(await this.ensureDeviceId())) return { accepted: true };

    try {
      const result = await submitSyncOps([
        {
          client_op_id: clientOpId,
          op_type: opType,
          payload,
          device_id: this.deviceId,
        },
      ]);

      const rejected = result.rejected.find((r) => r.client_op_id === clientOpId);
      if (rejected) {
        // Remove from pending and roll back the local change.
        const idx = this.pendingOps.findIndex((p) => p.client_op_id === clientOpId);
        if (idx !== -1) {
          this.pendingOps.splice(idx, 1);
          await savePendingOps(this.pendingOps);
        }
        if (targetId) {
          if (rollback) this.tree.set(targetId, rollback);
          else this.tree.delete(targetId);
        }
        // Apply the winning op if present.
        if (rejected.winning_op) {
          this.applyOpToTree(rejected.winning_op.op_type, rejected.winning_op.payload);
        }
        this.emit({ type: 'op' });
        return { accepted: false, reason: rejected.reason ?? 'rejected' };
      }
      // Accepted ops stay in pending until echoed via SSE — that confirms the
      // server's seq_id assignment.
      return { accepted: true };
    } catch (err) {
      // Network error — leave it in pending; we'll flush on reconnect.
      this.emit({ type: 'error', error: err instanceof Error ? err : new Error(String(err)) });
      return { accepted: true }; // optimistic state stays
    }
  }

  /**
   * Task 1667 round 13 (review item 1): the canonical device id (CRDT op
   * origin), read lazily. `getDeviceId()` rejects while secure storage cannot
   * be read; then no op is sent (it stays pending, flushed on the next
   * reconnect or op) instead of carrying a made-up origin.
   */
  private async ensureDeviceId(): Promise<boolean> {
    if (this.deviceId) return true;
    try {
      this.deviceId = await getDeviceId();
      return this.deviceId.length > 0;
    } catch {
      return false;
    }
  }

  private async flushPending(): Promise<void> {
    if (this.pendingOps.length === 0) return;
    if (!(await this.ensureDeviceId())) return;
    const batch = this.pendingOps.map((p) => ({
      client_op_id: p.client_op_id,
      op_type: p.op_type,
      payload: p.payload,
      device_id: this.deviceId,
    }));
    try {
      const result = await submitSyncOps(batch);
      for (const rej of result.rejected) {
        const idx = this.pendingOps.findIndex((p) => p.client_op_id === rej.client_op_id);
        if (idx === -1) continue;
        const [pending] = this.pendingOps.splice(idx, 1);
        if (pending.target_id) {
          if (pending.rollback) this.tree.set(pending.target_id, pending.rollback);
          else this.tree.delete(pending.target_id);
        }
        if (rej.winning_op) {
          this.applyOpToTree(rej.winning_op.op_type, rej.winning_op.payload);
        }
      }
      await savePendingOps(this.pendingOps);
      this.emit({ type: 'op' });
    } catch (err) {
      console.warn('[SyncClient] Failed to flush pending ops', err);
    }
  }

  /**
   * R13 — optimistically mirror a LOCAL move/rename into the in-memory tree
   * WITHOUT posting it. The authoritative write already went out over the REST
   * file API (`moveFile`/`renameFile`); the server emits the matching sync op,
   * which echoes back over SSE and re-applies the SAME absolute change
   * idempotently. Without this, an optimistic move/rename lived only in the
   * screen's `setFiles` state and was reverted the instant the list re-derived
   * from `getChildren()` (focus / treeVersion re-render) before the echo
   * arrived — and, while the stream is disconnected, until the next snapshot.
   * No-op until the node is loaded (the legacy index path covers that case).
   */
  applyLocalOp(opType: string, payload: Record<string, unknown>): void {
    const id = payload.id as string | undefined;
    if (!id || !this.tree.has(id)) return;
    const affectedParents = this.affectedParentsForOp(opType, payload);
    this.applyOpToTree(opType, payload);
    this.emit({ type: 'op' });
    if (affectedParents) {
      for (const parent of affectedParents) this.dirtyParents.add(parent);
      this.scheduleCachePersist();
    }
  }
}

interface SyncSnapshotLike {
  seq_id: number;
  nodes: SyncNode[];
}

/**
 * Project a sync-tree node onto the FileEntry shape the on-disk index cache and
 * File Provider sync expect. `chunk_count` defaults to 0 (SyncNode may omit it);
 * the index cache's validator requires it to be a number, and a cold-launch
 * render only needs name/size/folder fields — the real chunk_count arrives with
 * the next full fetch.
 */
function syncNodeToFileEntry(node: SyncNode): FileEntry {
  return {
    id: node.id,
    name_encrypted: node.name_encrypted,
    file_request_id: node.file_request_id,
    sender_ephemeral_pubkey: node.sender_ephemeral_pubkey,
    wrapped_content_key: node.wrapped_content_key,
    parent_id: node.parent_id ?? null,
    is_folder: node.is_folder,
    size_bytes: node.size_bytes,
    mime_type: node.mime_type ?? null,
    chunk_count: node.chunk_count ?? 0,
    created_at: node.created_at,
    updated_at: node.updated_at,
    version_number: node.version_number,
    storage_pool_id: node.storage_pool_id ?? null,
    has_thumbnail: node.has_thumbnail,
    is_starred: node.is_starred,
    // Left undefined when the tree does not know them, so the loader restores
    // the server's value instead of a guessed "no preview".
    has_preview: node.has_preview,
    preview_format: node.preview_format,
    preview_px: node.preview_px,
    preview_bytes: node.preview_bytes,
  };
}

/**
 * Reverse of `syncNodeToFileEntry` — project a cached FileEntry (from the
 * on-disk file-index cache) onto the sync tree's SyncNode shape, so a
 * returning-device catch-up (task 1302) can seed the in-memory tree from a
 * known-good local base before replaying the ops it missed. Fields the
 * cache doesn't carry get the same safe defaults `payloadToNode` below uses
 * for a freshly-created node: `content_hash` is metadata-only and unused by
 * any op-application path a seeded node needs; `is_trashed` is always false
 * because the server's `/files/index` (the cache's source) already excludes
 * trashed rows.
 */
export function fileEntryToSyncNode(entry: FileEntry): SyncNode {
  return {
    id: entry.id,
    name_encrypted: entry.name_encrypted,
    file_request_id: entry.file_request_id,
    sender_ephemeral_pubkey: entry.sender_ephemeral_pubkey,
    wrapped_content_key: entry.wrapped_content_key,
    parent_id: entry.parent_id ?? null,
    is_folder: entry.is_folder,
    is_uploading: entry.is_uploading,
    size_bytes: entry.size_bytes,
    mime_type: entry.mime_type ?? null,
    content_hash: null,
    version_number: entry.version_number ?? 1,
    has_thumbnail: entry.has_thumbnail ?? false,
    storage_pool_id: entry.storage_pool_id ?? null,
    is_trashed: false,
    is_starred: entry.is_starred ?? false,
    chunk_count: entry.chunk_count,
    created_at: entry.created_at,
    updated_at: entry.updated_at,
    has_preview: entry.has_preview,
    preview_format: entry.preview_format,
    preview_px: entry.preview_px,
    preview_bytes: entry.preview_bytes,
  };
}

const PREVIEW_FORMATS = new Set(['heic', 'jpeg']);

/**
 * The photo preview fields an op payload carries, only those present. A field set
 * to null (preview removed) is carried as null so it overrides a stale value.
 */
export function previewFieldsFromPayload(
  payload: Record<string, unknown>,
): Pick<SyncNode, 'has_preview' | 'preview_format' | 'preview_px' | 'preview_bytes'> {
  const out: Pick<SyncNode, 'has_preview' | 'preview_format' | 'preview_px' | 'preview_bytes'> = {};
  if (typeof payload.has_preview === 'boolean') out.has_preview = payload.has_preview;
  if ('preview_format' in payload) {
    const f = payload.preview_format;
    if (f === null) out.preview_format = null;
    else if (typeof f === 'string' && PREVIEW_FORMATS.has(f)) out.preview_format = f as 'heic' | 'jpeg';
  }
  for (const key of ['preview_px', 'preview_bytes'] as const) {
    if (!(key in payload)) continue;
    const v = payload[key];
    if (v === null) out[key] = null;
    else if (typeof v === 'number' && Number.isFinite(v)) out[key] = v;
  }
  return out;
}

type PreferenceUpdateHandler = (payload: Record<string, unknown>) => void;
const preferenceUpdateHandlers = new Set<PreferenceUpdateHandler>();

/**
 * Register a handler for `preference_update` sync ops (payload `{key, value}`).
 * Each handler checks the key it owns. Returns an unregister function.
 */
export function onPreferenceUpdateOp(handler: PreferenceUpdateHandler): () => void {
  preferenceUpdateHandlers.add(handler);
  return () => {
    preferenceUpdateHandlers.delete(handler);
  };
}

function notifyPreferenceUpdate(payload: Record<string, unknown>): void {
  if (typeof payload.key !== 'string') return;
  for (const handler of [...preferenceUpdateHandlers]) {
    try {
      handler(payload);
    } catch {
      // A preference handler never breaks op application.
    }
  }
}

/**
 * 1302 follow-up (Codex review, "Retain tombstones when using the index as a
 * replay base") — true when `op` mutates an EXISTING node (move/rename/
 * trash/restore/update/delete) that isn't present in `tree`.
 * `applyOpToTree`'s branches for these op types look up
 * `existing = this.tree.get(id)` and silently no-op when it's missing —
 * exactly wrong for a tree seeded from the on-disk file-index cache, which
 * excludes trashed rows: a node already trashed as of the cache's snapshot
 * has no tombstone to update, so e.g. a `file_restore` on it would
 * otherwise vanish instead of reappearing. `file_create`/`folder_create`
 * (which ADD a node) and the notification-only `share_create`/
 * `share_revoke` never need an existing node, so they're excluded.
 *
 * Deliberately coarse: it doesn't replay `applyRemoteOp`'s own seq/echo
 * filtering, so it can occasionally flag an op that would have been a
 * no-op anyway. That only costs one extra (but always safe and correct)
 * snapshot fetch — never an incomplete tree — which is the right tradeoff
 * for keeping this check small.
 */
function opTargetsNodeMissingFromTree(
  op: SyncOp,
  tree: { has(id: string): boolean },
): boolean {
  switch (op.op_type) {
    case 'file_update':
    case 'file_move':
    case 'folder_move':
    case 'file_rename':
    case 'folder_rename':
    case 'file_trash':
    case 'file_restore':
    case 'file_delete': {
      const id = op.payload?.id as string | undefined;
      return !!id && !tree.has(id);
    }
    default:
      return false;
  }
}

function payloadToNode(
  payload: Record<string, unknown>,
  isFolder: boolean,
): SyncNode | null {
  const id = payload.id as string | undefined;
  if (!id) return null;
  const now = new Date().toISOString();
  return {
    id,
    name_encrypted: (payload.name_encrypted as string | undefined) ?? '',
    file_request_id: (payload.file_request_id as string | null | undefined) ?? null,
    sender_ephemeral_pubkey: (payload.sender_ephemeral_pubkey as string | null | undefined) ?? null,
    wrapped_content_key: (payload.wrapped_content_key as string | null | undefined) ?? null,
    parent_id: (payload.parent_id as string | null | undefined) ?? null,
    is_folder: isFolder,
    size_bytes: (payload.size_bytes as number | undefined) ?? 0,
    mime_type: (payload.mime_type as string | null | undefined) ?? null,
    content_hash: (payload.content_hash as string | null | undefined) ?? null,
    version_number: (payload.version_number as number | undefined) ?? 1,
    has_thumbnail: (payload.has_thumbnail as boolean | undefined) ?? false,
    storage_pool_id: (payload.storage_pool_id as string | null | undefined) ?? null,
    is_trashed: false,
    is_starred: false,
    chunk_count: (payload.chunk_count as number | undefined) ?? 1,
    created_at: now,
    updated_at: now,
    ...previewFieldsFromPayload(payload),
  };
}
