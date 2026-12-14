/**
 * vault-mirror-native — the device's one vault mirror (vault-mirror.ts), opened
 * with expo-sqlite in Library/Caches.
 *
 * Whose rows: the mirror belongs to ONE signed-in account. The app shell names
 * it (`setVaultMirrorOwner`, called by SyncProvider with the session's user id
 * and with null on sign-out); everything else asks `currentVaultMirror()`.
 *   - Sign-out (owner -> null): both connections are closed and the database
 *     files are deleted. The sign-out purge of Library/Caches
 *     (caches-plaintext-registry.ts) removes the directory as well.
 *   - Another account signs in: the file found on disk names another owner and
 *     is deleted before it is opened for use (and `VaultMirror.open` empties a
 *     foreign file again, should that ever be skipped).
 *   - The same account, next launch: the file is reused. That is the point:
 *     no snapshot, no listing walk from zero.
 *
 * Why Caches: it is a copy of server state (names still ciphertext), it can be
 * rebuilt at any time, it must not go into a device backup, and iOS may reclaim
 * it under storage pressure while the app is not running.
 *
 * The sign-out purge gate (plaintext-gate.ts): while the gate is closed (a
 * purge is running, or it ran and no new session has opened it yet) the mirror
 * is not opened, so nothing can recreate the database behind the sweep.
 *
 * When SQLite cannot be opened (no native module, a corrupt file that will not
 * delete) there is no mirror for this session: callers fall back to their
 * in-memory behaviour.
 */
import * as FileSystem from 'expo-file-system/legacy';
import { Platform } from 'react-native';

import { plaintextGate } from './plaintext-gate';
import { VAULT_MIRROR_SCHEMA, VaultMirror, type MirrorConnection, type MirrorConnections } from './vault-mirror';

/** Registered in caches-plaintext-registry.ts. */
const MIRROR_DIRECTORY = `${FileSystem.cacheDirectory}beebeeb-vault-mirror/`;
const MIRROR_DB_NAME = 'vault-mirror.db';

interface SqliteModule {
  openDatabaseSync(name: string, options: { useNewConnection?: boolean }, directory: string): MirrorConnection;
  deleteDatabaseSync(name: string, directory: string): void;
}

let owner: string | null = null;
let mirror: VaultMirror | null = null;
/** The owner an open already failed for: not tried again until the owner changes. */
let failedOwner: string | null = null;
const listeners = new Set<() => void>();

function directoryPath(): string | null {
  if (!FileSystem.cacheDirectory) return null;
  // expo-sqlite takes a file system path, not a file:// URI.
  return decodeURI(MIRROR_DIRECTORY.replace(/^file:\/\//, '')).replace(/\/+$/, '');
}

function sqlite(): SqliteModule | null {
  try {
    // Required here, not imported: a bundle or test that never opens the
    // mirror never loads the native module.
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    return require('expo-sqlite') as SqliteModule;
  } catch {
    return null;
  }
}

function deleteFiles(module: SqliteModule, directory: string): void {
  try {
    module.deleteDatabaseSync(MIRROR_DB_NAME, directory);
  } catch {
    // Not there, or still open elsewhere: `VaultMirror.open` empties a foreign file itself.
  }
}

function storedOwner(connection: MirrorConnection): string | null | undefined {
  try {
    const row = connection.getFirstSync<{ v: string }>("SELECT v FROM meta WHERE k = 'owner'", []);
    return row ? (JSON.parse(row.v) as string) : null;
  } catch {
    // No meta table yet (a new file), or not a database we wrote.
    return undefined;
  }
}

/** The schema number the file was written with; 0 for a new file, undefined when it cannot be read. */
function storedSchema(connection: MirrorConnection): number | undefined {
  try {
    return connection.getFirstSync<{ user_version: number }>('PRAGMA user_version', [])?.user_version ?? 0;
  } catch {
    return undefined;
  }
}

function openConnections(module: SqliteModule, directory: string): MirrorConnections {
  const main = module.openDatabaseSync(MIRROR_DB_NAME, { useNewConnection: true }, directory);
  try {
    const bulk = module.openDatabaseSync(MIRROR_DB_NAME, { useNewConnection: true }, directory);
    return { main, bulk };
  } catch (err) {
    try {
      main.closeSync();
    } catch {
      // ignore
    }
    throw err;
  }
}

function closeConnections(connections: MirrorConnections): void {
  for (const connection of [connections.bulk, connections.main]) {
    try {
      connection.closeSync();
    } catch {
      // ignore
    }
  }
}

function open(accountId: string): VaultMirror | null {
  if (Platform.OS !== 'ios' && Platform.OS !== 'android') return null;
  const directory = directoryPath();
  const module = sqlite();
  if (!directory || !module || typeof module.openDatabaseSync !== 'function') return null;
  // Two tries: the second after deleting a file that is another account's or would not open.
  for (let attempt = 0; attempt < 2; attempt += 1) {
    let connections: MirrorConnections | null = null;
    try {
      connections = openConnections(module, directory);
      const found = storedOwner(connections.main);
      const schema = storedSchema(connections.main);
      const foreign = typeof found === 'string' && found !== accountId;
      const outdated = schema !== undefined && schema !== 0 && schema !== VAULT_MIRROR_SCHEMA;
      if (attempt === 0 && (foreign || outdated)) {
        // Another account's mirror, or one written by another version of this
        // code: delete the file (immediate, and it gives the disk space back)
        // instead of emptying several hundred MB in place on the JS thread.
        closeConnections(connections);
        connections = null;
        deleteFiles(module, directory);
        continue;
      }
      return VaultMirror.open(connections, accountId);
    } catch (err) {
      if (connections) closeConnections(connections);
      deleteFiles(module, directory);
      if (attempt === 1) {
        console.warn('[vault-mirror] unavailable for this session', err instanceof Error ? err.message : String(err));
      }
    }
  }
  return null;
}

function notify(): void {
  for (const listener of [...listeners]) {
    try {
      listener();
    } catch {
      // A listener never breaks sign-in or sign-out.
    }
  }
}

/**
 * Name the signed-in account (or null after sign-out). A change closes the
 * previous account's mirror; null also deletes its files.
 */
export function setVaultMirrorOwner(accountId: string | null): void {
  if (accountId === owner) return;
  const previous = mirror;
  mirror = null;
  failedOwner = null;
  owner = accountId;
  if (previous) previous.close();
  if (accountId === null) {
    const directory = directoryPath();
    const module = sqlite();
    if (directory && module) deleteFiles(module, directory);
  }
  notify();
}

/** The signed-in account's mirror, opened on first use; null when there is none this session. */
export function currentVaultMirror(): VaultMirror | null {
  if (owner === null) return null;
  if (mirror && !mirror.isClosed && mirror.owner === owner) return mirror;
  if (failedOwner === owner) return null;
  // Between a sign-out's sweep and the next session nothing writes here (not a
  // failure: asked again once the gate is open).
  if (!plaintextGate.isOpen()) return null;
  mirror = open(owner);
  if (!mirror) failedOwner = owner;
  return mirror;
}

export function vaultMirrorOwner(): string | null {
  return owner;
}

/** Called when the owner changes (sign-in, sign-out). Returns an unsubscribe function. */
export function onVaultMirrorOwnerChange(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** Test seam: install a mirror opened elsewhere (bun:sqlite) as the current one. */
export function setVaultMirrorForTests(accountId: string | null, opened: VaultMirror | null): void {
  owner = accountId;
  mirror = opened;
  failedOwner = null;
  notify();
}
