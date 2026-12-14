// @ts-nocheck
// fixall C2 (2026-12-14) — a failed GET /sync/snapshot backs off on its own,
// slower ladder. iOS build 262, on a 341k-row vault whose snapshot body was cut
// off every time, asked again 1.5 s later (and got a 429 from the server's
// heavy-route gate), then again inside the 1.5-30 s reconnect ladder.
// Harness derived from sync-client.2096-resync.test.ts (same isolation rules).
import { beforeEach, describe, expect, jest, mock, test } from 'bun:test';

const secureStore = new Map<string, string>();
let lastSeqWrites = 0;

mock.module('expo-secure-store', () => ({
  getItemAsync: async (key: string) => secureStore.get(key) ?? null,
  setItemAsync: async (key: string, value: string) => {
    secureStore.set(key, value);
    if (key === 'bb_sync_last_seq') lastSeqWrites += 1;
  },
  deleteItemAsync: async (key: string) => { secureStore.delete(key); },
}));

// Controllable fake AppState — sync-client imports AppState from
// 'react-native' for the foreground-resume wiring in start().
let currentState = 'active';
type AppStateListener = (state: string) => void;
const appStateListeners = new Set<AppStateListener>();

mock.module('react-native', () => ({
  Platform: { OS: 'android' },
  AppState: {
    get currentState() {
      return currentState;
    },
    addEventListener: (_type: string, listener: AppStateListener) => {
      appStateListeners.add(listener);
      return { remove: () => appStateListeners.delete(listener) };
    },
  },
}));

// Fake EventSource that records its listeners so tests can fire 'open' /
// 'error' explicitly. Constructed fresh per openStream() call; all instances
// are kept so tests can reach the most recent one.
type ESListener = (event?: { data?: string }) => void;
let lastFakeES: { listeners: Map<string, ESListener> } | null = null;
mock.module('react-native-sse', () => ({
  default: class FakeEventSource {
    listeners = new Map<string, ESListener>();
    constructor() {
      lastFakeES = this;
    }
    addEventListener(type: string, listener: ESListener) {
      this.listeners.set(type, listener);
    }
    close() {}
    fire(type: string, event?: { data?: string }) {
      this.listeners.get(type)?.(event);
    }
  },
}));

let getSnapshotCalls = 0;
let getSnapshotImpl = async () => ({ seq_id: 0, nodes: [] });
let getStreamTokenCalls = 0;
let getSyncOpsCalls = 0;
let getSyncOpsImpl = async () => [];
mock.module('./api', () => ({
  getApiUrl: () => 'https://api.test',
  getToken: async () => 'session-token',
  getStreamToken: async () => {
    getStreamTokenCalls += 1;
    return { stream_token: 'tok', expires_at: '2099-01-01T00:00:00Z' };
  },
  submitSyncOps: async () => ({ applied: [], rejected: [] }),
  getSnapshot: async () => { getSnapshotCalls += 1; return getSnapshotImpl(); },
  getSyncOps: async () => { getSyncOpsCalls += 1; return getSyncOpsImpl(); },
}));

mock.module('./file-index-cache', () => ({
  loadCachedFileIndex: async () => null,
  saveCachedFileIndex: async () => {},
  clearCachedFileIndex: async () => {},
  fileIndexCacheWriteScope: () => ({ epoch: { generation: 0, accountId: null }, generation: 0 }),
}));

mock.module('./file-provider-mount', () => ({
  syncDecryptedEntriesToFileProvider: async () => {},
}));

mock.module('./device-identity', () => ({
  getDeviceId: async () => 'device-1',
}));

const { SyncClient, setSyncClientAppState } = await import('./sync-client');


let capturedTimers: Array<{ fn: () => void; ms: number }> = [];
const realSetTimeout = globalThis.setTimeout;
function withCapturedTimers<T>(fn: () => T): T {
  capturedTimers = [];
  globalThis.setTimeout = ((inner: () => void, ms?: number) => {
    // The 60 s stream-liveness check is covered by sync-client.liveness.test.ts.
    if ((ms ?? 0) !== 60_000) capturedTimers.push({ fn: inner, ms: ms ?? 0 });
    return capturedTimers.length as unknown as ReturnType<typeof setTimeout>;
  }) as typeof setTimeout;
  try {
    return fn();
  } finally {
    globalThis.setTimeout = realSetTimeout;
  }
}
async function drain(times = 20) {
  for (let i = 0; i < times; i++) await Promise.resolve();
}
async function runTimers() {
  const timers = capturedTimers;
  capturedTimers = [];
  for (const t of timers) t.fn();
  await drain();
}


const {
  SNAPSHOT_RETRY_DELAY_MS,
  SNAPSHOT_RETRY_MAX_DELAY_MS,
  snapshotRetryFloorMs,
} = await import('./sync-client');

async function failedStart(client) {
  await withCapturedTimersAsync(async () => {
    await client.start().catch(() => {});
    await drain();
  });
}

async function withCapturedTimersAsync(fn) {
  capturedTimers = [];
  globalThis.setTimeout = ((inner, ms) => {
    if ((ms ?? 0) !== 60_000) capturedTimers.push({ fn: inner, ms: ms ?? 0 });
    return capturedTimers.length;
  });
  try {
    return await fn();
  } finally {
    globalThis.setTimeout = realSetTimeout;
  }
}

/** Fire the one captured reconnect timer and capture what it schedules. */
async function fireReconnect() {
  const timers = capturedTimers;
  await withCapturedTimersAsync(async () => {
    for (const t of timers) t.fn();
    await drain(50);
  });
}

describe('SyncClient snapshot failure backoff (fixall C2)', () => {
  beforeEach(() => {
    secureStore.clear();
    getSnapshotCalls = 0;
    getSnapshotImpl = async () => ({ seq_id: 0, nodes: [] });
    getStreamTokenCalls = 0;
    getSyncOpsCalls = 0;
    getSyncOpsImpl = async () => [];
    appStateListeners.clear();
    lastFakeES = null;
    currentState = 'active';
    setSyncClientAppState('active');
  });

  test('the floor doubles from 5 s and is capped at 5 minutes', () => {
    expect(SNAPSHOT_RETRY_DELAY_MS).toBe(5_000);
    expect(SNAPSHOT_RETRY_MAX_DELAY_MS).toBe(300_000);
    expect([1, 2, 3, 4, 5, 6, 7, 8, 20].map((n) => snapshotRetryFloorMs(n))).toEqual([
      5_000, 10_000, 20_000, 40_000, 80_000, 160_000, 300_000, 300_000, 300_000,
    ]);
    expect(snapshotRetryFloorMs(0)).toBe(0);
  });

  test('a cut-off snapshot is not asked for again 1.5 s later: each retry waits at least its floor', async () => {
    getSnapshotImpl = async () => { throw new Error('Could not reach the server.'); };
    const client = new SyncClient();
    await failedStart(client);
    expect(getSnapshotCalls).toBe(1);
    expect(capturedTimers.length).toBe(1);
    expect(capturedTimers[0].ms).toBeGreaterThanOrEqual(5_000);

    const floors = [10_000, 20_000, 40_000, 80_000, 160_000, 300_000, 300_000];
    for (const [i, floor] of floors.entries()) {
      await fireReconnect();
      expect(getSnapshotCalls).toBe(i + 2);
      expect(capturedTimers.length).toBe(1);
      expect(capturedTimers[0].ms).toBeGreaterThanOrEqual(floor);
      expect(capturedTimers[0].ms).toBeLessThanOrEqual(300_000);
    }
    client.stop();
  });

  test("a 429's Retry-After is waited out before the next snapshot", async () => {
    getSnapshotImpl = async () => {
      throw Object.assign(new Error('Too many requests'), { status: 429, retryAfterSeconds: 90 });
    };
    const client = new SyncClient();
    await failedStart(client);
    expect(capturedTimers.length).toBe(1);
    // 90 s, not 60: this harness drops 60 000 ms timers (the liveness check).
    expect(capturedTimers[0].ms).toBe(90_000);
    client.stop();
  });

  test('a snapshot that succeeds ends the ladder', async () => {
    let fail = true;
    getSnapshotImpl = async () => {
      if (fail) throw new Error('cut off');
      return { seq_id: 0, nodes: [] };
    };
    const client = new SyncClient();
    await failedStart(client);
    await fireReconnect();
    expect(capturedTimers[0].ms).toBeGreaterThanOrEqual(10_000);
    fail = false;
    await fireReconnect();
    expect(getSnapshotCalls).toBe(3);
    expect(client.getStatus()).not.toBe('reconnecting');
    client.stop();
  });

  test('returning to the foreground does not jump the wait', async () => {
    getSnapshotImpl = async () => { throw new Error('cut off'); };
    const client = new SyncClient();
    await failedStart(client);
    await fireReconnect(); // 2nd failure: floor 10 s
    // The app goes to the background before the 3rd attempt; that attempt
    // fails there, so its reconnect is deferred (floor 20 s).
    currentState = 'background';
    for (const l of [...appStateListeners]) l('background');
    await fireReconnect();
    expect(getSnapshotCalls).toBe(3);
    expect(capturedTimers.length).toBe(0);
    await withCapturedTimersAsync(async () => {
      currentState = 'active';
      for (const l of [...appStateListeners]) l('active');
      await drain();
    });
    expect(capturedTimers.length).toBe(1);
    expect(capturedTimers[0].ms).toBeGreaterThan(15_000);
    client.stop();
  });
});
