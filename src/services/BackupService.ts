import { appVersion } from '../lib/app-version';
import { VersionUnreadableError } from '../lib/versioned-upload-crypto';
/**
 * BackupService — manages the backup folder hierarchy and the per-device
 * `.device.json` manifest.
 *
 * The folder layout (see spec 010):
 *
 *   /Backups/
 *     {Device Name}/
 *       .device.json
 *       Camera Roll/
 *       Contacts/
 *       Calendar/
 *
 * Backups are just regular encrypted files — the server has no special
 * backup endpoints. This module only handles folder bookkeeping and the
 * manifest; the upload/scan workers live in separate modules.
 */

import AsyncStorage from '@react-native-async-storage/async-storage';
import * as FileSystem from 'expo-file-system/legacy';
import { gatedPlaintextWrite } from '../lib/plaintext-gate';
import * as SecureStore from 'expo-secure-store';
import { Platform } from 'react-native';
import { recordRuntimeTrace } from '../lib/runtime-trace';

let Device: { deviceName: string | null; modelName: string | null; osName: string | null; osVersion: string | null } = {
  deviceName: null, modelName: null, osName: null, osVersion: null,
};
try {
  Device = require('expo-device');
} catch {
  // expo-device not available in Expo Go — use defaults
}
import {
  createFolder,
  deleteFile,
  downloadFile,
  listAllFiles,
  findFile,
  moveFile,
  renameFile,
  trashFiles,
  getFile,
  type FileEntry,
} from '../lib/api';import { FILE_INDEX_REVALIDATE_MS, loadFileIndex } from '../lib/file-index-loader';
import {
  accountEpoch,
  isCurrentAccountEpoch,
  isStaleAccountError,
  sameAccountEpoch,
  StaleAccountError,
  type AccountEpoch,
} from '../lib/account-epoch';
import type { EncryptedData } from '../../modules/beebeeb-crypto';
import {
  getContactsBackupStatus,
  getCalendarBackupStatus,
  resetContactsBackup,
  resetCalendarBackup,
  wakePhotoBackupDrain,
} from '../../modules/beebeeb-crypto';
import { encryptedMetadataToJson, encryptedMetadataPayloadToBytes, fileMetadataPlaintext } from '../lib/encrypted-metadata';
import { encryptedUpload, generateFileId } from '../lib/encrypted-upload';
import { guessMimeType } from '../lib/media';
// 0817 — reconcile derived state against /files/index (server truth).
import { getAllUploadedRemoteIds, resetUploadedState } from './BackupDatabase';
import { backupWriteTicket } from '../lib/backup-write-ticket';
import { offlineManager } from '../lib/offline-manager';
import {
  pruneThumbnailsForRemoteFiles,
  invalidateCachedThumbnails,
  invalidateNativeThumbnailCache,
} from '../lib/thumbnail-cache';
import { loadNameCache, pruneNameCache } from '../lib/name-cache';
import { getDeviceId } from '../lib/device-identity';
import { BACKUP_FOLDER_CACHE_KEY } from '../lib/backup-folder-cache';
import {
  removeFromFileProviderCache,
  setFileProviderProtectedBackupsRoot,
  syncDecryptedEntriesToFileProvider,
} from '../lib/file-provider-mount';
import { getProtectedBackupsRootId, setProtectedBackupsRootId } from '../lib/protected-folders';
import { DEVICE_MANIFEST_NAME } from '../lib/hidden-system-files';
// Task 1594: stop (never fork the tree) when this key can't read the names.
import { VaultKeyMismatchError } from './vault-key-mismatch';

// ---------------------------------------------------------------------------
// Public types
// ---------------------------------------------------------------------------

export type BackupCategory = 'camera_roll' | 'contacts' | 'calendar';

export interface BackupCategoryState {
  enabled: boolean;
  last_sync: string | null;
  items_synced: number;
  // Camera roll specific
  include_videos?: boolean;
  wifi_only?: boolean;
  background_enabled?: boolean;
  // Contacts specific
  contact_count?: number;
  // Calendar specific
  calendar_count?: number;
  // Files/folders moved from pre-category backup layouts.
  legacy_items_migrated?: number;
}

export interface DeviceManifest {
  version: number;
  device_id: string;
  device_name: string;
  device_model: string;
  os_version: string;
  app_version: string;
  created_at: string;
  deletion_behavior?: 'keep' | 'trash';
  keep_vault_unlocked?: boolean;
  backups: {
    camera_roll: BackupCategoryState;
    contacts: BackupCategoryState;
    calendar: BackupCategoryState;
  };
}

export interface BackupProgress {
  category: BackupCategory;
  state: 'idle' | 'scanning' | 'uploading' | 'paused' | 'complete' | 'error';
  itemsSynced: number;
  itemsTotal: number;
  bytesSynced: number;
  bytesTotal: number;
  currentFile?: string;
  avgSpeedBps: number;
  estimatedSecondsRemaining?: number;
  pauseReason?: 'no_wifi' | 'low_battery' | 'no_network' | 'server_error';
  lastSyncAt?: string;
  error?: string;
}

/** Encryption functions needed by the backup folder machinery. */
export interface BackupEncryption {
  encryptChunkFn: (fileId: string, plaintext: Uint8Array) => Promise<EncryptedData>;
  decryptChunkFn: (fileId: string, nonce: Uint8Array, ciphertext: Uint8Array) => Promise<Uint8Array>;
  /** File content frame through the pinned reader (opens v2); used with the row's sealed name. */
  decryptContentFrameFn?: (fileId: string, nameEncrypted: string, index: number, isLast: boolean, frame: Uint8Array) => Promise<Uint8Array>;
  encryptMetadataFn: (fileId: string, metadata: string) => Promise<EncryptedData>;
  decryptMetadataFn: (fileId: string, nonce: Uint8Array, ciphertext: Uint8Array) => Promise<string>;
  /** Crypto context `sealRenameName`: seals a file name carrying the version commitment of the row's current name. */
  sealRenameName?: (fileId: string, currentNameEncrypted: string, newName: string, mime: string | null) => Promise<string>;
}

// Module-level encryption handle set by callers via setBackupEncryption().
// This avoids threading encryption through every internal helper while still
// ensuring all folder/file operations go through the crypto context.
let _encryption: BackupEncryption | null = null;

/**
 * Register the crypto functions that BackupService uses to encrypt/decrypt
 * folder and file names. Must be called once after the vault is unlocked and
 * before any ensureBackupFolders / manifest operations.
 */
export function setBackupEncryption(enc: BackupEncryption | null): void {
  _encryption = enc;
}

function requireEncryption(): BackupEncryption {
  if (!_encryption) {
    throw new Error('[BackupService] Encryption not configured — call setBackupEncryption() after vault unlock');
  }
  return _encryption;
}

function isEncryptionUnavailableError(err: unknown): boolean {
  return err instanceof Error && err.message.includes('Encryption not configured');
}

// ---------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------

// Task 1962 Bug 4: cleared at sign-out by account-cleanup.ts.
const FOLDER_CACHE_KEY = BACKUP_FOLDER_CACHE_KEY;
/**
 * Task 1667 round 13 (review of mobile#182 at a19037f9, item 2): the
 * once-per-DEVICE "legacy root backups migrated" record. It used to live in
 * the folder cache (`legacyMigration.completedAt`), which sign-out clears
 * since this PR (1962 Bug 4), so every sign-in ran the migration again and
 * moved the user's own root "Photos" folder and contacts.vcf / calendar.ics.
 * Its own key, never cleared by sign-out or account deletion: it holds no
 * account data (a timestamp and three counts).
 */
export const LEGACY_MIGRATION_DONE_KEY = 'beebeeb_backup_legacy_migration';
/**
 * The root "Photos" folder id the May 2026 JS photo runner stored
 * (PhotoBackupRunner, commits 8ca1047..b082fef, which created that folder
 * with an ENCRYPTED name). Read only, as a legacy marker.
 */
const LEGACY_PHOTOS_FOLDER_ID_KEY = 'beebeeb_photos_folder_id';
/** The plaintext names the pre-category backup code wrote at the vault root. */
const LEGACY_ROOT_NAMES = { photosFolder: 'Photos', contacts: 'contacts.vcf', calendar: 'calendar.ics' } as const;
const MANIFEST_FILENAME = DEVICE_MANIFEST_NAME;
const MANIFEST_VERSION = 1;
const FALLBACK_CHUNK_SIZE = 4 * 1024 * 1024;
const NONCE_LENGTH = 12;
const GCM_TAG_LENGTH = 16;
const BROKEN_MANIFEST_MAX_BYTES = 8 * 1024;

const ROOT_FOLDER_NAME = 'Backups';

const CATEGORY_FOLDERS: Record<BackupCategory, string> = {
  camera_roll: 'Camera Roll',
  contacts: 'Contacts',
  calendar: 'Calendar',
};

type NameDecryptResult = {
  name: string;
  mimeType: string | null;
  canonical: boolean;
  /**
   * Task 1594 round 6 (Codex P1, BackupService.ts:440): true only when this
   * name was proven readable by an actual master-key decryption. A legacy
   * PLAINTEXT `name_encrypted` value (the early-return path in
   * `decryptNameDetails` below, taken when the value isn't even a
   * `{nonce,ciphertext}` envelope) never touches the key at all — it is not
   * evidence the loaded key belongs to this account, and must never count
   * toward the "the key decrypts fine at this level" proof `findChildFolder`
   * uses to bypass `VaultKeyMismatchError`. Without this flag, one unrelated
   * plaintext legacy folder next to a wrong-key `Backups` tree was enough to
   * make the wrong-key tree look "foreign but the key otherwise works here"
   * and get silently forked, instead of blocking with a mismatch error.
   */
  cryptographicallyVerified: boolean;
};

// ---------------------------------------------------------------------------
// SecureStore helpers (web fallback to localStorage so dev preview works)
// ---------------------------------------------------------------------------

async function storeGet(key: string): Promise<string | null> {
  if (Platform.OS === 'web') {
    return typeof window === 'undefined' ? null : window.localStorage.getItem(key);
  }
  try {
    return await SecureStore.getItemAsync(key);
  } catch {
    return null;
  }
}

async function storeSet(key: string, value: string): Promise<void> {
  if (Platform.OS === 'web') {
    if (typeof window !== 'undefined') window.localStorage.setItem(key, value);
    return;
  }
  try {
    await SecureStore.setItemAsync(key, value);
  } catch {
    // SecureStore fails in background/locked state — non-critical for backup state
  }
}

// ---------------------------------------------------------------------------
// Device identity
// ---------------------------------------------------------------------------

interface DeviceInfo {
  device_id: string;
  device_name: string;
  device_model: string;
  os_version: string;
  app_version: string;
}

function deviceName(): string {
  return Device.deviceName ?? 'Unknown Device';
}

/**
 * Round 13 (review item 1): rejects with `DeviceIdUnavailableError` while the
 * keychain cannot be read. Its callers write the encrypted device manifest
 * (`.device.json`); a rejected write is retried by the next run, instead of
 * writing a made-up id into the manifest. Every UI caller catches it.
 */
async function getDeviceInfo(): Promise<DeviceInfo> {
  return {
    // Canonical device id (task 0863). The manifest's device_id is write-only
    // metadata — backup folders are keyed by device_name and uploaded-state by
    // file id — so adopting the canonical id here is re-upload-safe. For an
    // existing install the canonical module carries forward the old
    // `beebeeb_device_id` value (when no sync id exists) so the manifest stays
    // byte-identical across the upgrade.
    device_id: await getDeviceId(),
    device_name: deviceName(),
    device_model: Device.modelName ?? 'Unknown Model',
    os_version: `${Device.osName ?? Platform.OS} ${Device.osVersion ?? ''}`.trim(),
    app_version: appVersion().version,
  };
}

// ---------------------------------------------------------------------------
// Folder cache
// ---------------------------------------------------------------------------

interface FolderCache {
  rootId?: string;
  deviceId?: string;
  categoryIds?: Partial<Record<BackupCategory, string>>;
  legacyMigration?: Partial<Record<BackupCategory, number>> & { completedAt?: string };
}

async function readFolderCache(): Promise<FolderCache> {
  const raw = await storeGet(FOLDER_CACHE_KEY);
  if (!raw) return {};
  try {
    return JSON.parse(raw) as FolderCache;
  } catch {
    return {};
  }
}

/**
 * Task 1959 round 3: `epoch` is REQUIRED — the account epoch the writer
 * started under (captured before its first await). Every writer awaits the
 * network or SecureStore before it writes; a write whose account has signed
 * out since is dropped instead of landing in the next account's cache.
 */
async function writeFolderCache(cache: FolderCache, epoch: AccountEpoch): Promise<void> {
  if (!isCurrentAccountEpoch(epoch)) return;
  await storeSet(FOLDER_CACHE_KEY, JSON.stringify(cache));
}

function mergeLegacyMigration(
  manifest: DeviceManifest,
  migration?: FolderCache['legacyMigration'],
): DeviceManifest {
  if (!migration) return manifest;
  return {
    ...manifest,
    backups: {
      camera_roll: {
        ...manifest.backups.camera_roll,
        legacy_items_migrated: migration.camera_roll ?? manifest.backups.camera_roll.legacy_items_migrated,
      },
      contacts: {
        ...manifest.backups.contacts,
        legacy_items_migrated: migration.contacts ?? manifest.backups.contacts.legacy_items_migrated,
      },
      calendar: {
        ...manifest.backups.calendar,
        legacy_items_migrated: migration.calendar ?? manifest.backups.calendar.legacy_items_migrated,
      },
    },
  };
}

// ---------------------------------------------------------------------------
// Name encryption helpers
// ---------------------------------------------------------------------------

/** Encrypt a folder name into the canonical JSON envelope the server expects. */
async function encryptFolderName(folderId: string, name: string): Promise<string> {
  const enc = requireEncryption();
  const metadataPlain = fileMetadataPlaintext(name, null);
  const encrypted = await enc.encryptMetadataFn(folderId, metadataPlain);
  return encryptedMetadataToJson(encrypted);
}

/**
 * Seal a file's new name through the version commitment, from the row's current `name_encrypted`.
 * Returns null when the current name is unreadable (VersionUnreadableError) or the seam is absent:
 * the caller skips the item. The log line never carries a name.
 */
async function sealFileRename(entry: FileEntry, newName: string, mime: string | null): Promise<string | null> {
  const seal = requireEncryption().sealRenameName;
  if (!seal) {
    console.warn('[BackupService] rename skipped: sealRenameName not available');
    return null;
  }
  try {
    return await seal(entry.id, (await getFile(entry.id)).name_encrypted, newName, mime);
  } catch (err) {
    if (err instanceof VersionUnreadableError) {
      console.warn('[BackupService] rename skipped: current name unreadable');
      return null;
    }
    throw err;
  }
}

function parseNameMetadata(plaintext: string): { name: string; mimeType: string | null; canonical: boolean } {
  try {
    const metadata = JSON.parse(plaintext) as { name?: unknown; mime_type?: unknown };
    if (metadata && typeof metadata === 'object' && typeof metadata.name === 'string' && metadata.name.trim()) {
      return {
        name: metadata.name,
        mimeType: typeof metadata.mime_type === 'string' ? metadata.mime_type : null,
        canonical: true,
      };
    }
  } catch {
    // Legacy encrypted payloads were bare filename strings.
  }
  return { name: plaintext, mimeType: null, canonical: false };
}

/**
 * Task 1594 round 2 (F2): does `err` prove the key is wrong for this entry
 * (a deterministic AEAD authentication failure), or is it some OTHER native
 * exception that says nothing about the key? Core's decrypt is a single
 * `Result<String, CoreError>` with exactly one decryption-failure variant —
 * `CoreError::Decryption` / UniFFI `CryptoError::Decryption`, message
 * `"decryption failed: ciphertext is invalid or key is wrong"`
 * (`repos/core/beebeeb-core/src/error.rs`, `beebeeb-uniffi/src/lib.rs`) — so
 * that message IS the "the API allows distinguishing it" case. Anything else
 * (e.g. `BeebeebCryptoModule.getHandle`'s "Invalid master key handle ID",
 * thrown if a handle was released mid-flight) is a bridge/lifecycle fault,
 * not proof of a wrong key, and gets the retry-once fallback instead.
 */
function isDefiniteDecryptAuthFailure(err: unknown): boolean {
  const message = err instanceof Error ? err.message : String(err);
  return /decryption failed|ciphertext is invalid|key is wrong/i.test(message);
}

/**
 * Decrypt a name_encrypted value to its plaintext name. Plaintext legacy
 * values are accepted, but undecryptable encrypted envelopes return null.
 *
 * Task 1594 round 2 (F2): a single native exception that is NOT a definite
 * decryption-auth failure (see `isDefiniteDecryptAuthFailure`) is retried
 * ONCE before this folder counts as undecryptable/foreign — the native API
 * gives no other way to distinguish a transient bridge fault from a real
 * wrong-key failure, so a lone non-decryption exception must not be treated
 * as proof of a foreign key (`findChildFolder` below would otherwise be able
 * to mistake a released-handle race for a foreign folder).
 */
async function decryptNameDetails(entry: FileEntry): Promise<NameDecryptResult | null> {
  const enc = requireEncryption();
  const parsed = encryptedMetadataPayloadToBytes(entry.name_encrypted);
  if (!parsed) {
    return {
      name: entry.name_encrypted,
      mimeType: entry.is_folder ? null : guessMimeType(entry.name_encrypted),
      canonical: false,
      cryptographicallyVerified: false,
    };
  }
  const attemptDecrypt = () => enc.decryptMetadataFn(entry.id, parsed.nonce, parsed.ciphertext);
  let plaintext: string;
  try {
    plaintext = await attemptDecrypt();
  } catch (err) {
    if (isDefiniteDecryptAuthFailure(err)) return null;
    try {
      recordRuntimeTrace('backup.name_decrypt_transient_retry', {});
      plaintext = await attemptDecrypt();
    } catch {
      return null;
    }
  }
  const metadata = parseNameMetadata(plaintext);
  return {
    name: metadata.name,
    mimeType: metadata.mimeType ?? (entry.is_folder ? null : guessMimeType(metadata.name)),
    canonical: metadata.canonical,
    cryptographicallyVerified: true,
  };
}

async function decryptName(entry: FileEntry): Promise<string | null> {
  return (await decryptNameDetails(entry))?.name ?? null;
}

async function normalizeBackupNameMetadata(entry: FileEntry, expectedName?: string): Promise<boolean> {
  const details = await decryptNameDetails(entry);
  if (!details) return false;
  const nextName = expectedName ?? details.name;
  if (!nextName) return false;
  const nextMimeType = entry.is_folder ? undefined : (details.mimeType ?? guessMimeType(nextName) ?? undefined);
  if (details.canonical && details.name === nextName && (entry.is_folder || details.mimeType === (nextMimeType ?? null))) {
    return false;
  }

  const nameEncrypted = entry.is_folder
    ? await encryptFolderName(entry.id, nextName)
    : await sealFileRename(entry, nextName, nextMimeType ?? null);
  if (nameEncrypted === null) return false;
  await renameFile(entry.id, nameEncrypted);
  return true;
}

// ---------------------------------------------------------------------------
// Folder management
// ---------------------------------------------------------------------------

async function findChildFolder(parentId: string | undefined, name: string): Promise<FileEntry | null> {
  // Early-exit cursor walk: stop at the first matching folder but never miss one
  // past page 1. A capped single page here let ensureFolder create DUPLICATE
  // backup folder trees when a parent had >200 children (task 0755).
  let decryptableFolders = 0;
  let cryptographicallyDecryptedFolders = 0;
  let undecryptableFolders = 0;
  const match = await findFile(parentId, async (f) => {
    if (!f.is_folder) return false;
    const details = await decryptNameDetails(f);
    if (details === null) {
      undecryptableFolders += 1;
      return false;
    }
    decryptableFolders += 1;
    // Task 1594 round 6 (Codex P1): a legacy PLAINTEXT name never exercised
    // the key — it must not count as proof the key works at this level.
    if (details.cryptographicallyVerified) cryptographicallyDecryptedFolders += 1;
    return details.name === name;
  });
  if (match) return match;
  // Task 1594: "no match" is only trustworthy when the key has been proven to
  // work AT THIS LEVEL. Round 2 (F2): the round-1 rule ("any undecryptable
  // sibling → stop") blocked backup FOREVER for an account already hit by the
  // original 1594 bug — its own real folders decrypt fine, but the wrong-key
  // leftover tree sitting alongside them never will, so every future run hit
  // this same wall with advice ("sign out, sign in, enter your phrase") that
  // cannot fix a problem that isn't in this session's key. Once at least one
  // sibling at this level was CRYPTOGRAPHICALLY decrypted (round 6: not
  // merely a legacy plaintext name that never touched the key — see
  // `cryptographicallyVerified` on `NameDecryptResult`), the key is proven to
  // work here — any undecryptable one left is provably a FOREIGN key's folder,
  // not possibly "ours but unreadable right now" (that ambiguity is exactly
  // what a transient exception is retried once for, in decryptNameDetails,
  // before it ever reaches this count). Only when NO folder here was actually
  // decrypted with this key do we not know whether the wanted folder is one of
  // the unreadable ones — stop, same as before.
  if (undecryptableFolders > 0) {
    if (cryptographicallyDecryptedFolders === 0) throw new VaultKeyMismatchError(undecryptableFolders);
    // No file/folder names are logged — only the count, at this parent level.
    recordRuntimeTrace('backup.foreign_folder_skipped', {
      parentId: parentId ?? 'root',
      undecryptableFolders,
      decryptableFolders,
    });
  }
  return null;
}

// In-flight find-or-create coalescing (0811). The find-then-create in
// ensureFolder is not atomic: concurrent callers for the same (parent, name)
// could each find nothing and then each create, producing duplicate folders.
// The founder hit exactly this — three backup categories enabling at once each
// created a "Backups" root (6 duplicates accrued via repeated runs). Keying by
// parent + name and sharing ONE promise makes find-or-create effectively atomic
// within the process. The entry is cleared on settle so a later call re-runs
// (and so re-validates / self-heals if the folder was deleted out-of-band).
const _ensureFolderInFlight = new Map<string, Promise<string>>();

async function ensureFolder(parentId: string | undefined, name: string): Promise<string> {
  const key = `${parentId ?? 'root'}/${name}`;
  const pending = _ensureFolderInFlight.get(key);
  if (pending) return pending;

  const promise = (async (): Promise<string> => {
    const existing = await findChildFolder(parentId, name);
    if (existing) return existing.id;
    const folderId = await generateFileId();
    const nameEncrypted = await encryptFolderName(folderId, name);
    // Task SF-0001 (2275 L13/A8): `createFolder` aborts when the answer names
    // another folder — nothing is ever written into an id we did not mint.
    const created = await createFolder(nameEncrypted, parentId, folderId);
    // The app knows this name; hand it to the Files app cache with the row, so it never lists
    // the new folder as "Encrypted item" while it waits for the extension to decrypt it.
    void syncDecryptedEntriesToFileProvider(
      [{ ...created, id: folderId, parent_id: created.parent_id ?? parentId ?? null, is_folder: true, name_encrypted: created.name_encrypted ?? nameEncrypted }],
      { [folderId]: name },
      parentId ?? null,
    ).catch(() => {});
    return folderId;
  })();

  _ensureFolderInFlight.set(key, promise);
  try {
    return await promise;
  } finally {
    _ensureFolderInFlight.delete(key);
  }
}

async function moveLegacyItem(item: FileEntry, parentId: string, newPlaintextName?: string): Promise<boolean> {
  try {
    await moveFile(item.id, parentId);
    if (newPlaintextName) {
      const decrypted = await decryptName(item);
      if (decrypted !== newPlaintextName) {
        const nameEncrypted = item.is_folder
          ? await encryptFolderName(item.id, newPlaintextName)
          : await sealFileRename(item, newPlaintextName, null);
        if (nameEncrypted !== null) await renameFile(item.id, nameEncrypted);
      }
    }
    return true;
  } catch (err) {
    console.warn('[BackupService] legacy backup migration failed:', err);
    return false;
  }
}

type LegacyMigration = NonNullable<FolderCache['legacyMigration']>;

/**
 * Round 13 (item 2): the device's migration record. Its own key first; else
 * a record an earlier build left in the folder cache, copied to the key so a
 * later sign-out (which clears the cache) cannot re-arm the migration.
 */
async function readLegacyMigration(cache: FolderCache): Promise<LegacyMigration | undefined> {
  const raw = await storeGet(LEGACY_MIGRATION_DONE_KEY);
  if (raw) {
    try {
      const parsed = JSON.parse(raw) as LegacyMigration;
      if (parsed && typeof parsed === 'object') return parsed;
    } catch {
      // An unreadable record still says "done": never run twice.
      return { completedAt: 'unknown' };
    }
  }
  if (cache.legacyMigration?.completedAt) {
    await storeSet(LEGACY_MIGRATION_DONE_KEY, JSON.stringify(cache.legacyMigration));
    return cache.legacyMigration;
  }
  return undefined;
}

/**
 * Round 13 (item 2): which legacy layout item a root entry is, by a marker
 * only the pre-category backup code (May 2026, before names were encrypted)
 * left, never by its decrypted name:
 * - a folder whose RAW `name_encrypted` is the plaintext "Photos" (the JS
 *   photo runner before 8ca1047), or whose id is the one that runner stored
 *   in `beebeeb_photos_folder_id` (8ca1047..b082fef, encrypted name);
 * - a file whose RAW `name_encrypted` is "contacts.vcf" / "calendar.ics" (the
 *   native contacts/calendar uploads before 6f1d007 sent no parent and a
 *   plaintext name).
 * Since 60a941f every client encrypts names and the server rejects a
 * plaintext one, so a folder or file the user made (web, app) never has a
 * plaintext name and is never moved. Before round 13 the check compared the
 * DECRYPTED name, so a user's own root "Photos" folder matched.
 */
function legacyRootItemKind(
  f: FileEntry,
  legacyPhotosFolderId: string | null,
): 'camera_roll' | 'contacts' | 'calendar' | null {
  if (f.is_folder) {
    if (f.name_encrypted === LEGACY_ROOT_NAMES.photosFolder) return 'camera_roll';
    if (legacyPhotosFolderId && f.id === legacyPhotosFolderId) return 'camera_roll';
    return null;
  }
  if (f.name_encrypted === LEGACY_ROOT_NAMES.contacts) return 'contacts';
  if (f.name_encrypted === LEGACY_ROOT_NAMES.calendar) return 'calendar';
  return null;
}

async function migrateLegacyRootBackups(
  cache: FolderCache,
  categoryIds: Record<BackupCategory, string>,
): Promise<FolderCache> {
  // Round 13 (item 2): once per DEVICE, recorded in its own key (main's
  // semantics; the folder cache this used is cleared at every sign-out now).
  const done = await readLegacyMigration(cache);
  if (done?.completedAt) return { ...cache, legacyMigration: done };

  const summary: Record<BackupCategory, number> = {
    camera_roll: 0,
    contacts: 0,
    calendar: 0,
  };

  let rootChildren: FileEntry[];
  try {
    rootChildren = await listAllFiles(undefined);
  } catch (err) {
    console.warn('[BackupService] could not inspect root for legacy backups:', err);
    return cache;
  }

  const legacyPhotosFolderId = await storeGet(LEGACY_PHOTOS_FOLDER_ID_KEY);
  const targets: Record<BackupCategory, { parent: string; name: string }> = {
    camera_roll: { parent: categoryIds.camera_roll, name: 'Photos (legacy)' },
    contacts: { parent: categoryIds.contacts, name: 'contacts.legacy.vcf' },
    calendar: { parent: categoryIds.calendar, name: 'calendar.legacy.ics' },
  };
  for (const f of rootChildren) {
    const kind = legacyRootItemKind(f, legacyPhotosFolderId);
    if (!kind) continue;
    if (await moveLegacyItem(f, targets[kind].parent, targets[kind].name)) {
      summary[kind] += 1;
    }
  }

  const legacyMigration: LegacyMigration = {
    completedAt: new Date().toISOString(),
    camera_roll: summary.camera_roll,
    contacts: summary.contacts,
    calendar: summary.calendar,
  };
  // Device-level, so not epoch-gated: the moves above already happened.
  await storeSet(LEGACY_MIGRATION_DONE_KEY, JSON.stringify(legacyMigration));
  recordRuntimeTrace('backup.legacy_root_migration.done', { ...summary });
  return { ...cache, legacyMigration };
}

async function selfHealKnownBackupMetadata(
  rootId: string,
  deviceFolderId: string,
  categoryIds: Record<BackupCategory, string>,
  deviceName: string,
): Promise<void> {
  if (!_encryption) return;
  let healed = 0;

  const normalize = async (entry: FileEntry | undefined, expectedName?: string): Promise<void> => {
    if (!entry) return;
    if (!_encryption) return;
    try {
      if (await normalizeBackupNameMetadata(entry, expectedName)) healed += 1;
    } catch (err) {
      if (isEncryptionUnavailableError(err)) return;
      console.warn('[BackupService] backup metadata self-heal failed:', err);
    }
  };

  try {
    const rootChildren = await listAllFiles(undefined);
    await normalize(rootChildren.find((entry) => entry.id === rootId), ROOT_FOLDER_NAME);
  } catch (err) {
    console.warn('[BackupService] could not self-heal backup root metadata:', err);
  }

  try {
    const backupRootChildren = await listAllFiles(rootId);
    await normalize(backupRootChildren.find((entry) => entry.id === deviceFolderId), deviceName);
  } catch (err) {
    console.warn('[BackupService] could not self-heal backup device metadata:', err);
  }

  try {
    await cleanupBrokenManifestCopies(deviceFolderId);

    const expectedCategoryById = new Map<string, string>(
      (Object.entries(CATEGORY_FOLDERS) as Array<[BackupCategory, string]>)
        .map(([category, name]) => [categoryIds[category], name]),
    );

    const deviceChildren = await listAllFiles(deviceFolderId);
    await Promise.all(deviceChildren.map(async (entry) => {
      const expectedCategoryName = expectedCategoryById.get(entry.id);
      if (expectedCategoryName) {
        await normalize(entry, expectedCategoryName);
        return;
      }

      // Repair small backup-owned files in the device folder, especially
      // old manifest copies. Avoid touching arbitrary large uploads here.
      if (!entry.is_folder && (entry.size_bytes ?? 0) <= 64 * 1024) {
        await normalize(entry);
      }
    }));
  } catch (err) {
    console.warn('[BackupService] could not self-heal backup device children:', err);
  }

  for (const category of ['contacts', 'calendar'] as const) {
    try {
      const children = await listAllFiles(categoryIds[category]);
      await Promise.all(children.map(async (entry) => {
        if (!entry.is_folder) await normalize(entry);
      }));
    } catch (err) {
      console.warn(`[BackupService] could not self-heal ${category} backup metadata:`, err);
    }
  }

  if (healed > 0) {
    console.info(`[BackupService] self-healed ${healed} backup metadata entr${healed === 1 ? 'y' : 'ies'}`);
  }
}

// ---------------------------------------------------------------------------
// 0813 / 0814 — self-heal: merge duplicate backup folders into one
// ---------------------------------------------------------------------------
//
// The pre-0811 find-then-create race duplicated every folder ensureFolder
// creates by fixed name: the "Backups" ROOT (0813 — the founder hit 6), and one
// level deeper the per-DEVICE folders ("Backups/iPhone" ×N) and per-CATEGORY
// folders. 0811 stops new duplicates; this flattens the existing ones by walking
// the Backups subtree (root -> device -> category) and, at each parent, merging
// same-named sibling folders: keep the OLDEST, reparent the others' children
// into it, trash the now-empty duplicates.
//
// Safety — this mutates the real vault, so it is deliberately conservative:
//   - Candidates at a level come only from `listAllFiles(parentId)`, so every
//     group member is a CONFIRMED sibling (same parent). It never merges across
//     parents; `listAllFiles` walks all pages (no missed sibling) and excludes
//     trashed entries (already-merged dups stay merged).
//   - At the vault ROOT only the byte-identical "Backups" name group is touched
//     (never arbitrary user folders). Below the root we are already INSIDE the
//     Backups subtree, so every folder is backup-owned — bounded by construction.
//   - A child is never moved into itself, nor is a member of the same-named group
//     relocated. The survivor sits one level ABOVE the moved children (it is a
//     sibling of their parent), so it can never be in a moved child's subtree —
//     reparenting cannot create a cycle (the "move into self/descendant" hazard
//     is structurally impossible at every level).
//   - A duplicate is trashed ONLY after a fresh listing confirms it is empty; a
//     failed move leaves it untouched for the next (idempotent) run. Trash (not
//     hard-delete) keeps it recoverable.
//   - Idempotent + deterministic: a clean tree is a no-op; survivors are picked
//     by oldest `created_at` (id tie-break for the race's same-millisecond
//     folders), so repeated runs converge.
//   - Depth-bounded to root/device/category — the only levels the race created
//     folders at. We deliberately do NOT descend into category CONTENTS (photos,
//     vCards, ICS were never folder-duplicated and listing them would be costly).
//   - Coalesced: concurrent callers share one in-flight pass; a fully-clean pass
//     sets a session flag so later warm-ups skip the round-trips.

/** Levels of same-named-folder merging below the vault root: device, category. */
const MAX_MERGE_DEPTH = 2;

interface MergeLevelResult {
  /** The deduplicated child folders at this parent (recurse into these). */
  survivors: FileEntry[];
  /** True when every group resolved with no deferred (still-non-empty) dup. */
  fullyClean: boolean;
}

function pickOldest(group: FileEntry[]): FileEntry {
  return group.reduce((best, c) => {
    const tBest = Date.parse(best.created_at);
    const tC = Date.parse(c.created_at);
    if (Number.isNaN(tC)) return best;
    if (Number.isNaN(tBest) || tC < tBest) return c;
    if (tC > tBest) return best;
    return c.id < best.id ? c : best;
  });
}

/**
 * Merge same-named sibling CHILD FOLDERS under `parentId`. When `onlyName` is
 * given, only that one decrypted-name group is considered (used at the vault
 * root to touch ONLY the "Backups" group). Returns the surviving folders so the
 * caller can recurse, plus whether everything resolved cleanly.
 */
async function mergeSameNamedChildFolders(
  parentId: string | undefined,
  onlyName?: string,
): Promise<MergeLevelResult> {
  const children = await listAllFiles(parentId);

  // Group child folders by decrypted name.
  const groups = new Map<string, FileEntry[]>();
  for (const f of children) {
    if (!f.is_folder) continue;
    const name = await decryptName(f);
    if (name == null) continue; // undecryptable — leave it alone
    if (onlyName != null && name !== onlyName) continue;
    const list = groups.get(name) ?? [];
    list.push(f);
    groups.set(name, list);
  }

  const survivors: FileEntry[] = [];
  let fullyClean = true;

  for (const [name, group] of groups) {
    if (group.length === 1) {
      survivors.push(group[0]);
      continue;
    }

    const survivor = pickOldest(group);
    const groupIds = new Set(group.map((g) => g.id));
    const dups = group.filter((g) => g.id !== survivor.id);

    let moved = 0;
    let trashed = 0;
    let deferred = 0;

    for (const dup of dups) {
      const dupChildren = await listAllFiles(dup.id);
      for (const child of dupChildren) {
        // Never move a folder into itself; never relocate a member of this
        // same-named group. The survivor is a sibling of `dup` (one level above
        // these children), so it cannot be inside a moved child's subtree → no
        // cycle is possible.
        if (child.id === survivor.id || groupIds.has(child.id)) continue;
        try {
          await moveFile(child.id, survivor.id);
          moved += 1;
        } catch (err) {
          console.warn('[BackupService] 0814 merge: could not move child', child.id, err);
        }
      }

      // Trash ONLY once a fresh listing confirms the duplicate is empty.
      const remaining = await listAllFiles(dup.id);
      if (remaining.length === 0) {
        try {
          const result = await trashFiles([dup.id]);
          if (result.trashed.includes(dup.id) || result.already_trashed.includes(dup.id)) {
            void removeFromFileProviderCache([dup.id]);
            trashed += 1;
          } else {
            deferred += 1;
          }
        } catch (err) {
          deferred += 1;
          console.warn('[BackupService] 0814 merge: could not trash empty duplicate', dup.id, err);
        }
      } else {
        deferred += 1;
        console.warn(
          `[BackupService] 0814 merge: "${name}" duplicate ${dup.id} still has ${remaining.length} child(ren) after move — leaving it for the next run`,
        );
      }
    }

    console.info(
      `[BackupService] 0814 merged ${dups.length} "${name}" sibling folder(s) under ${parentId ?? 'root'} into ${survivor.id}: ` +
        `moved ${moved} child(ren), trashed ${trashed}, deferred ${deferred}`,
    );

    if (deferred > 0) fullyClean = false;
    survivors.push(survivor);
  }

  return { survivors, fullyClean };
}

/** Recurse into a Backups subtree folder, merging same-named child folders at
 *  each level down to MAX_MERGE_DEPTH (device, then category). */
async function mergeBackupSubtree(folderId: string, depth: number): Promise<boolean> {
  const level = await mergeSameNamedChildFolders(folderId);
  let clean = level.fullyClean;
  if (depth < MAX_MERGE_DEPTH) {
    for (const survivor of level.survivors) {
      clean = (await mergeBackupSubtree(survivor.id, depth + 1)) && clean;
    }
  }
  return clean;
}

let _backupTreeFlattened = false;
let _flattenInFlight: Promise<void> | null = null;

/** Self-heal entry point: flatten duplicate Backups root/device/category folders
 *  created by the pre-0811 race. Idempotent, coalesced, recoverable. */
async function flattenDuplicateBackupFolders(): Promise<void> {
  if (_backupTreeFlattened) return;
  if (_flattenInFlight) return _flattenInFlight;

  _flattenInFlight = (async () => {
    try {
      // Depth 0 — the vault root: ONLY the "Backups" name group (0813 behaviour).
      const rootLevel = await mergeSameNamedChildFolders(undefined, ROOT_FOLDER_NAME);
      let clean = rootLevel.fullyClean;

      // Recurse into each surviving Backups root (normally exactly one) to merge
      // duplicate device folders, then category folders one level deeper.
      for (const backupsRoot of rootLevel.survivors) {
        clean = (await mergeBackupSubtree(backupsRoot.id, 1)) && clean;
      }

      // Only latch done when the whole subtree resolved with no deferrals; else
      // the next warm-up retries the stragglers (idempotent).
      if (clean) _backupTreeFlattened = true;
    } catch (err) {
      console.warn('[BackupService] 0814 recursive self-heal failed (will retry):', err);
    } finally {
      _flattenInFlight = null;
    }
  })();

  return _flattenInFlight;
}

// ---------------------------------------------------------------------------
// 0817 — reconcile derived state against server truth (/files/index)
// ---------------------------------------------------------------------------
//
// Six derived stores are 100% client-side and never cross-checked against the
// server, so a delete (especially from web — which doesn't cascade a content
// signal through sync) orphans them all: the camera-roll manifest still shows
// "X of Y uploaded", thumbnails/offline copies linger, search keeps stale hits.
// This is the safety net + past-damage repair (the founder deleted "Backups" on
// web; mobile still showed "Uploading 6,398 of 9,464").
//
// Server truth = GET /files/index (whole-vault non-trashed ids, with a HASH
// short-circuit so it's ~free when nothing changed). We diff every reachable
// store's ids against it and demote/remove orphans via the per-store primitives.
// CONSERVATIVE: the backup manifest is RE-QUEUED (pending_upload), never wiped —
// so re-upload is automatic and nothing is lost if the index call was briefly
// wrong.

const RECONCILE_HASH_KEY = 'beebeeb_reconcile_index_hash';
/** Task 1959 round 2: the running reconcile and the account epoch it belongs
 *  to. A caller of another epoch never joins it. */
let _reconcileInFlight: { epoch: AccountEpoch; promise: Promise<void> } | null = null;

/**
 * Task 1959: the reconcile asks the server at most once per this interval.
 *
 * It is reached from `ensureBackupFolders()`, and that runs on every
 * `getDeviceManifest()`. SettingsScreen's `refreshBackupStats` effect calls
 * `getDeviceManifest()` every time `backupProgress.completed` changes, i.e.
 * once per backed-up item, and the AppState listener in backup-context runs it
 * on every return to the foreground. The hash gate below did not help during
 * a backup: each completed item changes the vault, so every call came back
 * `changed: true` with the whole index (39,783 rows for Guus), and the server
 * walks the whole vault either way (~2.4 s). That is how one upload produced
 * 18 GET /files/index in 10 minutes.
 *
 * A server-side delete (0817's case) is still picked up: on the next call
 * after the interval, and on the next foreground after it. ensureBackupFolders
 * is find-or-create, so a deleted Backups root is recreated regardless.
 */
export const RECONCILE_MIN_INTERVAL_MS = FILE_INDEX_REVALIDATE_MS;
/** When the last successful server check ran, and for which account epoch:
 *  account A's reconcile never throttles account B's. */
let _lastReconcile: { epoch: AccountEpoch; at: number } | null = null;

/** Test hook: forget the reconcile throttle. */
export function resetReconcileThrottleForTests(): void {
  _lastReconcile = null;
  _reconcileInFlight = null;
}

/** Reset the persisted backup folder cache so ensureBackupFolders rebuilds the
 *  tree from scratch (used when the whole Backups root is gone). */
async function clearFolderCache(epoch: AccountEpoch): Promise<void> {
  await writeFolderCache({}, epoch);
  // The cached root is gone; ensureBackupFolders publishes the recreated one.
  if (isCurrentAccountEpoch(epoch)) publishBackupsRoot(null);
}

/**
 * The root "Backups" folder is a protected system folder (see lib/protected-folders): remember
 * its id for the app's screens and publish it to the Files app extension.
 */
function publishBackupsRoot(rootId: string | null): void {
  setProtectedBackupsRootId(rootId);
  void setFileProviderProtectedBackupsRoot(rootId);
}

const PROTECTED_ROOT_VERIFY_INTERVAL_MS = 10 * 60 * 1000;
let protectedRootVerifiedAt = 0;

/**
 * Make the protected root known without creating anything: from the persisted folder cache at
 * once, then confirmed by the same find logic ensureFolder uses (so a new device, or a root
 * recreated elsewhere, is covered). With the vault locked, offline, or on a key mismatch the
 * last known id stays. Returns the id, or null when the account has no Backups folder.
 */
export async function resolveProtectedBackupsRoot(): Promise<string | null> {
  const epoch = accountEpoch();
  const cachedRootId = (await readFolderCache()).rootId ?? null;
  if (!isCurrentAccountEpoch(epoch)) return null;
  if (cachedRootId) publishBackupsRoot(cachedRootId);
  if (!_encryption) return getProtectedBackupsRootId();
  // The find walks and decrypts the root's folders; a cached id confirmed a moment ago is enough.
  if (cachedRootId && Date.now() - protectedRootVerifiedAt < PROTECTED_ROOT_VERIFY_INTERVAL_MS) return cachedRootId;
  try {
    const found = await findChildFolder(undefined, ROOT_FOLDER_NAME);
    if (!isCurrentAccountEpoch(epoch)) return null;
    publishBackupsRoot(found?.id ?? null);
    protectedRootVerifiedAt = Date.now();
    return found?.id ?? null;
  } catch {
    return getProtectedBackupsRootId();
  }
}

/** 0818 — if any deleted id is a cached backup folder (root/device/category),
 *  drop the folder cache so ensureBackupFolders rebuilds the tree instead of
 *  reusing a now-deleted folder. Called by the delete-cascade dispatcher. */
export async function invalidateBackupFolderCacheIfDeleted(deletedIds: Set<string>): Promise<void> {
  if (deletedIds.size === 0) return;
  // Round 3: the delete happened in this account; the read below is a window
  // for a sign-out after which the cache is the next account's.
  const epoch = accountEpoch();
  const cache = await readFolderCache();
  const backupFolderIds = [
    cache.rootId,
    cache.deviceId,
    ...Object.values(cache.categoryIds ?? {}),
  ].filter((id): id is string => typeof id === 'string');
  if (backupFolderIds.some((id) => deletedIds.has(id))) {
    await clearFolderCache(epoch);
    console.info('[BackupService] delete-cascade: a backup folder was deleted — cleared folder cache');
  }
}

/**
 * Task 0819: contacts/calendar self-heal. Their backup state lives in native
 * UserDefaults (scan/upload timestamps + a SHA-256 dedup digest) and writes NO
 * SQLite rows, so the camera-roll reconcile above can't see it. Worse, the dedup
 * REFUSES to re-upload after the server copy is deleted (a silent backup failure,
 * not just a stale tile). When the category folder is gone from `/files/index`
 * (or the whole Backups root is gone), clear that native state so the NEXT run
 * re-uploads (not SHA-suppressed) and the "Last backup · N" tile resets.
 * Data-safe: only local bookkeeping is cleared — contacts/calendars and the
 * configured folder are untouched.
 */
async function selfHealCategoryBackup(
  category: 'contacts' | 'calendar',
  indexIds: Set<string>,
  rootGone: boolean,
  live: () => void = () => {},
): Promise<void> {
  try {
    const status =
      category === 'contacts'
        ? await getContactsBackupStatus()
        : await getCalendarBackupStatus();
    // Task 1959 round 2: the account may have changed during the read above.
    live();
    // Never backed up → nothing to heal (don't reset a fresh install).
    if (!status.hasKnownBackupState) return;
    const folderId = status.parentFolderId ?? null;
    // Gone when the whole Backups root is gone, or this category's folder
    // (Contacts//Calendar/) is absent from the live index.
    const folderGone = rootGone || (folderId != null && !indexIds.has(folderId));
    if (!folderGone) return;
    if (category === 'contacts') await resetContactsBackup();
    else await resetCalendarBackup();
    console.info(
      `[BackupService] reconcile: ${category} backup folder gone server-side — cleared native dedup/state so the next run re-uploads`,
    );
  } catch (err) {
    if (isStaleAccountError(err)) throw err;
    // Best-effort — a failed self-heal must never break the reconcile.
    console.warn(`[BackupService] reconcile: ${category} self-heal skipped`, err);
  }
}

/**
 * Reconcile every reachable derived store against `/files/index`. Idempotent,
 * hash-gated (near-free when the vault is unchanged), and coalesced so concurrent
 * callers share one pass. Safe to call on backup warm-up and app foreground.
 */
export async function reconcileDerivedStateAgainstServer(): Promise<void> {
  // Task 1959 round 2 (Codex P1 on PR #181): everything below compares and
  // prunes LOCAL state against the ids /files/index returned. It belongs to
  // the account epoch it started under, and stops at the first await after
  // that account is gone, before the next read or write of local state.
  const epoch = accountEpoch();
  // Task 1667 round 8: the manifest re-queue below runs behind a write ticket
  // taken here (account epoch + storage-purge generation).
  const writeTicket = backupWriteTicket();
  if (_reconcileInFlight && sameAccountEpoch(_reconcileInFlight.epoch, epoch)) {
    return _reconcileInFlight.promise;
  }
  // Task 1959: throttle — see RECONCILE_MIN_INTERVAL_MS.
  if (
    _lastReconcile
    && sameAccountEpoch(_lastReconcile.epoch, epoch)
    && Date.now() - _lastReconcile.at < RECONCILE_MIN_INTERVAL_MS
  ) {
    return;
  }

  const live = (): void => {
    if (!isCurrentAccountEpoch(epoch)) throw new StaleAccountError('backup reconcile');
  };

  const promise: Promise<void> = (async () => {
    try {
      const lastHash = (await storeGet(RECONCILE_HASH_KEY)) ?? undefined;
      live();
      let resp;
      try {
        // Forced: orphan detection needs the server's CURRENT list (a stale
        // list would miss a file uploaded since and re-queue it as an orphan).
        // Through the shared loader so it joins any /files/index request a
        // screen already has in flight, and refreshes the index cache.
        resp = await loadFileIndex({ force: true });
      } catch (err) {
        if (isStaleAccountError(err)) throw err;
        // Network/auth blip — leave state as-is and retry next warm-up. NEVER
        // demote on an absent index we couldn't fetch.
        console.warn('[BackupService] reconcile: /files/index fetch failed, skipping', err);
        return;
      }
      // The loader only resolves with rows of the epoch it was called under,
      // which `live()` just above proved is this reconcile's.
      live();
      _lastReconcile = { epoch, at: Date.now() };

      if (!resp.files || !resp.hash) {
        return;
      }

      const indexIds = new Set(resp.files.map((f) => f.id));
      if (resp.hash === lastHash) return;

      // --- Backup manifest (camera roll) -------------------------------------
      const cache = await readFolderCache();
      live();
      const uploadedRemote = await getAllUploadedRemoteIds();
      live();
      // Production's index excludes Trash, which is exactly the backup
      // contract: a trashed copy does not count and the local photo must be
      // requeued while the old Trash copy is left alone.
      const rootGone = cache.rootId != null && !indexIds.has(cache.rootId);
      const backupOrphans = rootGone
        ? [...uploadedRemote]
        : [...uploadedRemote].filter((id) => !indexIds.has(id));

      if (rootGone) {
        // The founder's exact case: the entire Backups tree was deleted
        // server-side. Re-queue ALL uploaded assets (so re-enabling backup
        // re-uploads them) and drop the stale folder cache so the tree rebuilds.
        const requeued = await resetUploadedState(undefined, writeTicket);
        live();
        if (requeued > 0) {
          await wakePhotoBackupDrain().catch(() => {});
          live();
        }
        await clearFolderCache(epoch);
        console.info(`[BackupService] reconcile: Backups root gone — re-queued ${requeued} asset(s), cleared folder cache`);
      } else if (backupOrphans.length > 0) {
        const requeued = await resetUploadedState(backupOrphans, writeTicket);
        live();
        if (requeued > 0) {
          await wakePhotoBackupDrain().catch(() => {});
          live();
        }
        console.info(`[BackupService] reconcile: re-queued ${requeued} orphaned backup asset(s)`);
      }

      // --- Contacts / calendar self-heal (0819) ------------------------------
      // These derive from native UserDefaults (not SQLite/the folder cache), so
      // they're reconciled separately: a gone category folder (or a gone root)
      // clears the native scan/upload state + SHA dedup so the next run
      // re-uploads instead of silently skipping as "unchanged".
      live();
      await selfHealCategoryBackup('contacts', indexIds, rootGone, live);
      live();
      await selfHealCategoryBackup('calendar', indexIds, rootGone, live);
      live();

      // --- Offline-pinned copies --------------------------------------------
      const offlineFileOrphans = offlineManager.offlineFileIds().filter((id) => !indexIds.has(id));
      for (const id of offlineFileOrphans) {
        live();
        await offlineManager.removeFile(id);
      }
      live();
      const offlineFolderOrphans = offlineManager.offlineFolderIds().filter((id) => !indexIds.has(id));
      for (const id of offlineFolderOrphans) {
        live();
        await offlineManager.removeFolder(id, []);
      }

      // --- Name cache (0807) -------------------------------------------------
      live();
      const nameCache = await loadNameCache();
      live();
      const nameOrphans = Object.keys(nameCache).filter((id) => !indexIds.has(id));
      if (nameOrphans.length > 0) await pruneNameCache(nameOrphans, epoch);

      // --- Thumbnails --------------------------------------------------------
      // Disk: drop any cached thumbnail whose file isn't in the index.
      live();
      await pruneThumbnailsForRemoteFiles(indexIds);
      // Memory (JS) + native FSM/cache: invalidate the union of orphans we found
      // (covers the founder's deleted backup files + any deleted offline/named
      // file) so a warm cache can't keep serving a stale image.
      const orphanUnion = [
        ...new Set([...backupOrphans, ...offlineFileOrphans, ...nameOrphans]),
      ];
      if (orphanUnion.length > 0) {
        live();
        await invalidateCachedThumbnails(orphanUnion);
        live();
        await invalidateNativeThumbnailCache(orphanUnion);
      }

      // --- Search index ------------------------------------------------------
      // SEAM: the search index is held in the useSearchIndex hook (it owns the
      // HKDF-derived index key + the in-memory blob), which this plain module
      // can't reach. The 0818 dispatcher — wired into React — reconciles it via
      // getIndexedIds() + unindexFile() against this same indexIds set.

      live();
      await storeSet(RECONCILE_HASH_KEY, resp.hash);
      console.info(`[BackupService] reconcile complete (index hash ${resp.hash.slice(0, 8)}…, ${indexIds.size} live files)`);
    } catch (err) {
      if (isStaleAccountError(err)) {
        console.info('[BackupService] reconcile abandoned: the account changed while it ran');
        return;
      }
      console.warn('[BackupService] reconcile failed (will retry next warm-up):', err);
    } finally {
      // Only clear our own entry (`epoch` is this call's object): a reconcile
      // of the next account may already be registered.
      if (_reconcileInFlight?.epoch === epoch) _reconcileInFlight = null;
    }
  })();
  _reconcileInFlight = { epoch, promise };

  return promise;
}

/** Ensure `Backups/{deviceName}/{category}/` exists. Returns the device folder
 *  ID and the category folder ID. Each folder is resolved via ensureFolder
 *  (find-or-create, in-flight-coalesced so concurrent callers can't create
 *  duplicates — 0811); the resolved ids are persisted to SecureStore for
 *  diagnostics / future validated reuse. */
export async function ensureBackupFolders(
  category: BackupCategory,
): Promise<{ deviceFolderId: string; categoryFolderId: string }> {
  // Task 1959 round 3: the folder ids resolved below belong to the account
  // signed in NOW; the cache write at the end is dropped if it signed out.
  const epoch = accountEpoch();
  let cache = await readFolderCache();

  // 0813/0814 — before resolving the tree, flatten any pre-existing duplicate
  // backup folders from the pre-0811 race: the "Backups" ROOT (0813) plus the
  // duplicate device + category folders one/two levels deeper (0814). Running it
  // FIRST means the resolve below targets the single survivor at each level, so
  // we never cache or configure a folder that's about to be emptied/trashed.
  // Best-effort + idempotent.
  await flattenDuplicateBackupFolders();

  // 0817 — reconcile derived state against /files/index (hash-gated, ~free when
  // unchanged). If the Backups root is gone server-side this clears the stale
  // folder cache below + re-queues the manifest, so the resolve rebuilds the
  // tree and the camera-roll count self-corrects. Best-effort.
  await reconcileDerivedStateAgainstServer();

  // NOTE: the previous `cache.rootId`/`deviceId`/`categoryIds` reads here were
  // dead — each was overwritten by the ensureFolder call on the next line. We
  // intentionally keep ensureFolder authoritative (find-or-create) rather than
  // short-circuiting on the cache: a cached id can point at a folder deleted
  // out-of-band, and find-or-create self-heals by recreating it. The race that
  // produced duplicates is closed by ensureFolder's in-flight coalescing above
  // plus sequencing the enables, not by trusting a possibly-stale cache. The
  // cache is still written below for diagnostics / future validated reuse.
  // Task 1667 round 13 (review item 1): the folders need the device NAME
  // only. `getDeviceInfo()` also reads the device id, which now rejects
  // while the keychain cannot be read (it never mints one), and that must
  // not stop the folder resolve.
  const info = { device_name: deviceName() };
  const rootId = await ensureFolder(undefined, ROOT_FOLDER_NAME);
  if (isCurrentAccountEpoch(epoch)) publishBackupsRoot(rootId);
  const deviceFolderId = await ensureFolder(rootId, info.device_name);

  const categoryFolderName = CATEGORY_FOLDERS[category];
  const categoryFolderId = await ensureFolder(deviceFolderId, categoryFolderName);

  const categoryIds: Record<BackupCategory, string> = {
    camera_roll: category === 'camera_roll'
      ? categoryFolderId
      : await ensureFolder(deviceFolderId, CATEGORY_FOLDERS.camera_roll),
    contacts: category === 'contacts'
      ? categoryFolderId
      : await ensureFolder(deviceFolderId, CATEGORY_FOLDERS.contacts),
    calendar: category === 'calendar'
      ? categoryFolderId
      : await ensureFolder(deviceFolderId, CATEGORY_FOLDERS.calendar),
  };

  cache = await migrateLegacyRootBackups(cache, categoryIds);
  await selfHealKnownBackupMetadata(rootId, deviceFolderId, categoryIds, info.device_name);

  await writeFolderCache({
    ...cache,
    rootId,
    deviceId: deviceFolderId,
    categoryIds,
  }, epoch);

  return { deviceFolderId, categoryFolderId };
}

/**
 * The `Backups › <appName>` folder for files an app exports to Beebeeb (a shared WhatsApp chat).
 * One per account, not per device: found or created inside the protected Backups root with a
 * normal folder name. It uses the same find-or-create as the device folders (concurrent callers
 * share one creation), and a copy another device created at the same moment is merged into the
 * oldest one before the id is returned, so every device ends with the same single folder.
 */
export async function ensureAppBackupFolder(appName: string): Promise<string> {
  const epoch = accountEpoch();
  await flattenDuplicateBackupFolders();
  const rootId = await ensureFolder(undefined, ROOT_FOLDER_NAME);
  if (isCurrentAccountEpoch(epoch)) publishBackupsRoot(rootId);
  const folderId = await ensureFolder(rootId, appName);
  const merged = await mergeSameNamedChildFolders(rootId, appName);
  return merged.survivors[0]?.id ?? folderId;
}

// ---------------------------------------------------------------------------
// Manifest read/write
// ---------------------------------------------------------------------------

function buildDefaultManifest(info: DeviceInfo): DeviceManifest {
  const now = new Date().toISOString();
  return {
    version: MANIFEST_VERSION,
    device_id: info.device_id,
    device_name: info.device_name,
    device_model: info.device_model,
    os_version: info.os_version,
    app_version: info.app_version,
    created_at: now,
    backups: {
      camera_roll: {
        enabled: false,
        last_sync: null,
        items_synced: 0,
        include_videos: true,
        wifi_only: true,
        background_enabled: false,
      },
      contacts: {
        enabled: false,
        last_sync: null,
        items_synced: 0,
        contact_count: 0,
      },
      calendar: {
        enabled: false,
        last_sync: null,
        items_synced: 0,
        calendar_count: 0,
      },
    },
  };
}

async function findManifestFile(deviceFolderId: string): Promise<FileEntry | null> {
  // Early-exit cursor walk: a capped single page let a device folder with >200
  // entries hide the manifest, making the backup look fresh → duplicate manifest
  // / re-upload (task 0755).
  const match = await findFile(
    deviceFolderId,
    async (f) => !f.is_folder && (await decryptName(f)) === MANIFEST_FILENAME,
  );
  return match ?? null;
}

// Old and broken manifest copies go to Trash with `deleteFile`: a permanent delete needs a
// device-owner confirmation token (the user's Face ID / passcode), which a background cleanup cannot
// ask for. They are hidden everywhere (lib/hidden-system-files) and "Empty Trash" purges them.
async function cleanupBrokenManifestCopies(deviceFolderId: string): Promise<void> {
  let children: FileEntry[];
  try {
    children = await listAllFiles(deviceFolderId);
  } catch (err) {
    console.warn('[BackupService] could not inspect device folder for broken manifests:', err);
    return;
  }

  await Promise.all(children.map(async (f) => {
    if (f.is_folder) return;
    if ((f.size_bytes ?? 0) > BROKEN_MANIFEST_MAX_BYTES) return;
    const decrypted = await decryptName(f);
    if (decrypted !== null) return;

    try {
      await deleteFile(f.id);
      void removeFromFileProviderCache([f.id]);
    } catch (err) {
      console.warn('[BackupService] could not remove broken manifest copy:', err);
    }
  }));
}

function readHeaderInt(headers: Headers, key: string): number | null {
  const value = headers.get(key) ?? headers.get(key.toLowerCase());
  if (!value) return null;
  const parsed = Number.parseInt(value, 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : null;
}

async function decryptDownloadedText(entry: FileEntry): Promise<string> {
  const enc = requireEncryption();
  const res = await downloadFile(entry.id);
  const encrypted = new Uint8Array(await res.arrayBuffer());
  const plaintextSize = entry.size_bytes;
  const chunkCount = readHeaderInt(res.headers, 'X-Chunk-Count') ?? entry.chunk_count ?? 1;
  const chunkSize = readHeaderInt(res.headers, 'X-Chunk-Size') ?? FALLBACK_CHUNK_SIZE;

  try {
    const parts: Uint8Array[] = [];
    let offset = 0;
    for (let i = 0; i < chunkCount; i += 1) {
      const isLast = i === chunkCount - 1;
      const chunkPlaintextSize = chunkCount === 1
        ? plaintextSize
        : isLast
          ? plaintextSize - i * chunkSize
          : chunkSize;
      const encryptedChunkSize = NONCE_LENGTH + chunkPlaintextSize + GCM_TAG_LENGTH;
      const nonce = encrypted.slice(offset, offset + NONCE_LENGTH);
      const ciphertext = encrypted.slice(offset + NONCE_LENGTH, offset + encryptedChunkSize);
      parts.push(
        enc.decryptContentFrameFn && entry.name_encrypted
          ? await enc.decryptContentFrameFn(entry.id, entry.name_encrypted, i, isLast, encrypted.slice(offset, offset + encryptedChunkSize))
          : await enc.decryptChunkFn(entry.id, nonce, ciphertext),
      );
      offset += encryptedChunkSize;
    }

    const total = parts.reduce((sum, part) => sum + part.length, 0);
    const plaintext = new Uint8Array(total);
    let writeOffset = 0;
    for (const part of parts) {
      plaintext.set(part, writeOffset);
      writeOffset += part.length;
    }
    return new TextDecoder().decode(plaintext);
  } catch (err) {
    const legacyPlaintext = new TextDecoder().decode(encrypted);
    if (legacyPlaintext.trim().startsWith('{')) return legacyPlaintext;
    throw err;
  }
}

async function ensureDeviceFolderId(): Promise<string> {
  // Use camera_roll as the seed category — ensureBackupFolders only differs
  // in which category subfolder it creates, and we don't need that here.
  const { deviceFolderId } = await ensureBackupFolders('camera_roll');
  return deviceFolderId;
}

export async function getDeviceManifest(): Promise<DeviceManifest | null> {
  const deviceFolderId = await ensureDeviceFolderId();
  const cache = await readFolderCache();

  const manifestFile = await findManifestFile(deviceFolderId);
  if (!manifestFile) return null;

  const text = await decryptDownloadedText(manifestFile);
  try {
    return mergeLegacyMigration(JSON.parse(text) as DeviceManifest, await readLegacyMigration(cache));
  } catch {
    return null;
  }
}

async function writeManifest(manifest: DeviceManifest, deviceFolderId: string): Promise<void> {
  const json = JSON.stringify(manifest);
  if (!FileSystem.cacheDirectory) throw new Error('File cache unavailable');
  await cleanupBrokenManifestCopies(deviceFolderId);
  const existing = await findManifestFile(deviceFolderId);
  if (existing) {
    await deleteFile(existing.id);
    void removeFromFileProviderCache([existing.id]);
  }

  const fileId = await generateFileId();
  const uri = `${FileSystem.cacheDirectory}device_manifest_${fileId}.json`;
  const enc = requireEncryption();

  // Task 1593 round 3 — plaintext writer, gated by the sign-out purge.
  await gatedPlaintextWrite('device manifest', uri, FileSystem, () =>
    FileSystem.writeAsStringAsync(uri, json),
  );
  try {
    await encryptedUpload({
      fileId,
      uri,
      name: MANIFEST_FILENAME,
      parentId: deviceFolderId,
      mimeType: 'application/json',
      encryptChunkFn: enc.encryptChunkFn,
      encryptMetadataFn: enc.encryptMetadataFn,
    });
  } finally {
    await FileSystem.deleteAsync(uri, { idempotent: true }).catch(() => {});
  }
}

export async function updateDeviceManifest(updates: Partial<DeviceManifest>): Promise<void> {
  const deviceFolderId = await ensureDeviceFolderId();

  const cache = await readFolderCache();
  const current = (await getDeviceManifest()) ?? mergeLegacyMigration(
    buildDefaultManifest(await getDeviceInfo()),
    await readLegacyMigration(cache),
  );
  const next: DeviceManifest = {
    ...current,
    ...updates,
    backups: {
      ...current.backups,
      ...(updates.backups ?? {}),
    },
  };

  await writeManifest(next, deviceFolderId);
}

export async function updateBackupCategoryState(
  category: BackupCategory,
  updates: Partial<BackupCategoryState>,
): Promise<void> {
  const { deviceFolderId } = await ensureBackupFolders(category);
  const info = await getDeviceInfo();
  const cache = await readFolderCache();
  const current = (await getDeviceManifest()) ?? mergeLegacyMigration(
    buildDefaultManifest(info),
    await readLegacyMigration(cache),
  );

  const next: DeviceManifest = {
    ...current,
    device_name: info.device_name,
    device_model: info.device_model,
    os_version: info.os_version,
    app_version: info.app_version,
    backups: {
      ...current.backups,
      [category]: {
        ...current.backups[category],
        ...updates,
      },
    },
  };

  await writeManifest(next, deviceFolderId);
}

// ---------------------------------------------------------------------------
// Lifecycle: enable / disable a backup category
// ---------------------------------------------------------------------------

export async function initializeBackup(
  category: BackupCategory,
): Promise<void> {
  const { deviceFolderId } = await ensureBackupFolders(category);

  const info = await getDeviceInfo();
  const cache = await readFolderCache();
  const current = (await getDeviceManifest()) ?? mergeLegacyMigration(
    buildDefaultManifest(info),
    await readLegacyMigration(cache),
  );

  const categoryState: BackupCategoryState = {
    ...current.backups[category],
    enabled: true,
  };

  const next: DeviceManifest = {
    ...current,
    device_name: info.device_name,
    device_model: info.device_model,
    os_version: info.os_version,
    app_version: info.app_version,
    backups: {
      ...current.backups,
      [category]: categoryState,
    },
  };

  await writeManifest(next, deviceFolderId);
}

export async function disableBackup(category: BackupCategory): Promise<void> {
  const deviceFolderId = await ensureDeviceFolderId();

  const current = await getDeviceManifest();
  // Nothing to disable if there's no manifest yet — the category was never enabled.
  if (!current) return;

  const next: DeviceManifest = {
    ...current,
    backups: {
      ...current.backups,
      [category]: {
        ...current.backups[category],
        enabled: false,
      },
    },
  };

  await writeManifest(next, deviceFolderId);
}

// ---------------------------------------------------------------------------
// Deletion behavior preference
// ---------------------------------------------------------------------------

/**
 * Read the user's deletion behavior preference from the device manifest.
 * Defaults to 'keep' (keep server copy when photo is removed from camera roll).
 */
export async function getDeletionBehavior(): Promise<'keep' | 'trash'> {
  const manifest = await getDeviceManifest();
  return manifest?.deletion_behavior ?? 'keep';
}

/**
 * Persist the user's deletion behavior preference to the device manifest.
 *   - 'keep'  — when a photo is deleted from the camera roll, the server copy remains
 *   - 'trash' — when a photo is deleted from the camera roll, queue server copy for deletion
 */
export async function setDeletionBehavior(behavior: 'keep' | 'trash'): Promise<void> {
  await updateDeviceManifest({ deletion_behavior: behavior });
}

// ---------------------------------------------------------------------------
// Keep vault unlocked for background backup
// ---------------------------------------------------------------------------

const KEEP_VAULT_UNLOCKED_KEY = 'bb_keep_vault_unlocked';

/**
 * Read the user's "keep vault unlocked for backup" preference.
 * When enabled, the backup bridge can re-load the master key from the iOS
 * Keychain without user interaction so uploads continue in the background.
 *
 * Stored in AsyncStorage (always readable, even when vault is locked) to
 * break the circular dependency: tryBackgroundUnlock() needs this value
 * BEFORE the vault is unlocked, but the encrypted manifest requires unlock.
 */
export async function getKeepVaultUnlocked(): Promise<boolean> {
  try {
    const value = await AsyncStorage.getItem(KEEP_VAULT_UNLOCKED_KEY);
    return value === 'true';
  } catch {
    return false;
  }
}

/**
 * Persist the user's "keep vault unlocked for backup" preference.
 * Writes to AsyncStorage first (source of truth, always readable), then
 * best-effort updates the encrypted manifest for cross-device sync.
 */
export async function setKeepVaultUnlocked(enabled: boolean): Promise<void> {
  // Always write to local storage (readable when vault is locked)
  await AsyncStorage.setItem(KEEP_VAULT_UNLOCKED_KEY, enabled ? 'true' : 'false');

  // Also write to manifest if encryption is available (for cross-device sync)
  try {
    await updateDeviceManifest({ keep_vault_unlocked: enabled });
  } catch {
    // Manifest update is best-effort — local storage is the source of truth
  }
}
