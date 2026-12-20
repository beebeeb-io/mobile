// @ts-nocheck
/**
 * client-version-commitment 16: backup name fixes seal FILE names through the context's
 * `sealRenameName` (from the row's current name_encrypted); folders stay plain; an unreadable
 * name is skipped with no PATCH. Drives the real `ensureBackupFolders` self-heal.
 */
import { beforeEach, describe, expect, mock, test } from 'bun:test';

mock.module('expo-constants', () => ({ default: { expoConfig: { version: '0.9.0' } } }));
mock.module('expo-application', () => ({ nativeApplicationVersion: '1.0.1', nativeBuildVersion: '8' }));

type Entry = {
  id: string; parent_id: string | null; is_folder: boolean; name_encrypted: string; created_at: string; size_bytes?: number;
};
const listings = new Map<string, Entry[]>();
const readable = new Map<string, string>();
const freshName = new Map<string, string>();
let freshFail = false;
const listedName = JSON.stringify({ nonce: 'AAAAAAAAAAAAAAAA', ciphertext: 'QUFBQUFBQUFBQUFBQUFBQUFBQUE=' });
const renames: Array<{ id: string; nameEncrypted: string }> = [];
const created: Array<{ id: string }> = [];

function sealed(id: string, parent: string | null, isFolder = true): Entry {
  return {
    id, parent_id: parent, is_folder: isFolder,
    name_encrypted: JSON.stringify({ nonce: 'AAAAAAAAAAAAAAAA', ciphertext: 'QUFBQUFBQUFBQUFBQUFBQUFBQUE=' }),
    created_at: '2026-09-26T11:05:57Z', size_bytes: 10,
  };
}

mock.module('@react-native-async-storage/async-storage', () => ({
  default: {
    getItem: async () => null,
    setItem: async () => {},
    removeItem: async () => {},
    multiRemove: async () => {},
    getAllKeys: async () => [],
  },
}));
mock.module('expo-file-system/legacy', () => ({ documentDirectory: 'file:///tmp/docs/', cacheDirectory: 'file:///tmp/cache/' }));
const secure = new Map<string, string>();
mock.module('expo-secure-store', () => ({
  getItemAsync: async (k: string) => secure.get(k) ?? null,
  setItemAsync: async (k: string, v: string) => { secure.set(k, v); },
  deleteItemAsync: async (k: string) => { secure.delete(k); },
}));
mock.module('react-native', () => ({ Platform: { OS: 'ios' } }));
mock.module('expo-device', () => ({ deviceName: 'bb-ios27', modelName: 'iPhone 17 Pro', osName: 'iOS', osVersion: '27.0' }));

mock.module('../lib/api', () => ({
  createFolder: async (_nameEncrypted: string, parentId: string | undefined, folderId: string) => {
    created.push({ parentId, id: folderId });
    return { id: folderId };
  },
  deleteFile: async () => {},
  downloadFile: async () => { throw new Error('not used'); },
  listAllFiles: async (parentId?: string) => listings.get(parentId ?? 'root') ?? [],
  findFile: async (parentId: string | undefined, match: (f: Entry) => boolean | Promise<boolean>) => {
    for (const f of listings.get(parentId ?? 'root') ?? []) {
      if (await match(f)) return f;
    }
    return undefined;
  },
  moveFile: async () => {},
  renameFile: async (id: string, nameEncrypted: string) => { renames.push({ id, nameEncrypted }); },
  trashFiles: async () => {},
  getFileIndex: async () => ({ changed: false }),
  getFile: async (id: string) => { if (freshFail) throw new Error('offline'); return { name_encrypted: freshName.get(id) ?? listedName }; },
}));
// Task 1959: the reconcile reads the index through file-index-loader, whose
// cache module writes to the documents directory — keep it in memory here.
mock.module('../lib/file-index-cache', () => ({
  loadCachedFileIndex: async () => null,
  saveCachedFileIndex: async () => {},
  clearCachedFileIndex: async () => {},
  fileIndexCacheGeneration: () => 0,
  cachedFileIndexEpoch: () => undefined,
}));
mock.module('../../modules/beebeeb-crypto', () => ({
  getContactsBackupStatus: async () => ({ hasKnownBackupState: false }),
  getCalendarBackupStatus: async () => ({ hasKnownBackupState: false }),
  resetContactsBackup: async () => {},
  resetCalendarBackup: async () => {},
  wakePhotoBackupDrain: async () => {},
}));
mock.module('../lib/encrypted-upload', () => ({
  encryptedUpload: async () => ({ id: 'manifest' }),
  generateFileId: async () => `new-${created.length + 1}`,
}));
mock.module('./BackupDatabase', () => ({
  getAllUploadedRemoteIds: async () => new Set(),
  resetUploadedState: async () => 0,
}));
mock.module('../lib/offline-manager', () => ({
  offlineManager: { offlineFileIds: () => [], offlineFolderIds: () => [], removeFile: async () => {}, removeFolder: async () => {} },
}));
mock.module('../lib/thumbnail-cache', () => ({
  pruneThumbnailsForRemoteFiles: async () => {},
  invalidateCachedThumbnails: async () => {},
  invalidateNativeThumbnailCache: async () => {},
}));
mock.module('../lib/name-cache', () => ({ loadNameCache: async () => ({}), pruneNameCache: async () => {} }));
mock.module('../lib/device-identity', () => ({ getDeviceId: async () => 'device-1' }));
const traces: Array<{ name: string; fields: Record<string, unknown> }> = [];
mock.module('../lib/file-provider-mount', () => ({
  syncDecryptedEntriesToFileProvider: async () => 0,
  removeFromFileProviderCache: async () => {},
  setFileProviderProtectedBackupsRoot: async () => {},
}));
mock.module('../lib/runtime-trace', () => ({
  recordRuntimeTrace: (name: string, fields: Record<string, unknown> = {}) => { traces.push({ name, fields }); return null; },
}));


const { ensureBackupFolders, setBackupEncryption } = await import('./BackupService');
const { VersionUnreadableError } = await import('../lib/versioned-upload-crypto');

const sealCalls: Array<{ fileId: string; current: string; name: string; mime: string | null }> = [];
const legacyBare = new Set<string>();
let sealImpl: () => Promise<string>;

function tree(contactsChildren: Entry[]) {
  listings.set('root', [sealed('backups-real', null)]);
  readable.set('backups-real', 'Backups');
  listings.set('backups-real', [sealed('device-a', 'backups-real')]);
  readable.set('device-a', 'bb-ios27');
  listings.set('device-a', [sealed('cam', 'device-a'), sealed('con', 'device-a'), sealed('cal', 'device-a')]);
  readable.set('cam', 'Camera Roll');
  readable.set('con', 'Contacts');
  readable.set('cal', 'Calendar');
  listings.set('con', contactsChildren);
}

beforeEach(() => {
  freshName.clear(); freshFail = false; listings.clear(); readable.clear(); renames.length = 0; legacyBare.clear(); sealCalls.length = 0; created.length = 0; secure.clear();
  sealImpl = async () => 'SEALED-ENVELOPE';
  setBackupEncryption({
    encryptChunkFn: async () => ({ nonce: new Uint8Array(12), ciphertext: new Uint8Array(16) }),
    decryptChunkFn: async () => new Uint8Array(),
    encryptMetadataFn: async () => ({ nonce: new Uint8Array(12), ciphertext: new Uint8Array(16), cipherSuite: 'aes-256-gcm' }),
    decryptMetadataFn: async (fileId: string) => {
      const name = readable.get(fileId);
      if (name == null) throw new Error('decryption failed: ciphertext is invalid or key is wrong');
      return legacyBare.has(fileId) ? name : JSON.stringify({ name, mime_type: null });
    },
    sealRenameName: async (fileId, current, name, mime) => {
      sealCalls.push({ fileId, current, name, mime });
      return sealImpl();
    },
  });
});

describe('cvc 16 — backup renames carry the version commitment', () => {
  test('normalising a protected file name calls sealRenameName with its current name', async () => {
    const file = sealed('vcf-1', 'con', false);
    // Readable but non-canonical (bare-string metadata): the heal rewrites it.
    tree([file]);
    const enc = JSON.stringify({ nonce: 'AAAAAAAAAAAAAAAA', ciphertext: 'QUFBQUFBQUFBQUFBQUFBQUFBQUE=' });
    setBackupEncryption({
      encryptChunkFn: async () => ({ nonce: new Uint8Array(12), ciphertext: new Uint8Array(16) }),
      decryptChunkFn: async () => new Uint8Array(),
      encryptMetadataFn: async () => ({ nonce: new Uint8Array(12), ciphertext: new Uint8Array(16), cipherSuite: 'aes-256-gcm' }),
      decryptMetadataFn: async (id: string) => (id === 'vcf-1' ? 'contacts.vcf' : JSON.stringify({ name: readable.get(id), mime_type: null })),
      sealRenameName: async (fileId, current, name, mime) => { sealCalls.push({ fileId, current, name, mime }); return 'SEALED-ENVELOPE'; },
    });
    await ensureBackupFolders('contacts');
    expect(sealCalls).toHaveLength(1);
    expect(sealCalls[0].fileId).toBe('vcf-1');
    expect(sealCalls[0].current).toBe(enc);
    expect(sealCalls[0].name).toBe('contacts.vcf');
    expect(renames).toEqual([{ id: 'vcf-1', nameEncrypted: 'SEALED-ENVELOPE' }]);
  });

  test('seals from the freshly read name, not the stale list copy', async () => {
    tree([sealed('vcf-1', 'con', false)]);
    legacyBare.add('vcf-1');
    readable.set('vcf-1', 'contacts.vcf');
    freshName.set('vcf-1', 'FRESH-NAME-NEWER-COUNTER');
    await ensureBackupFolders('contacts');
    expect(sealCalls).toHaveLength(1);
    expect(sealCalls[0].current).toBe('FRESH-NAME-NEWER-COUNTER');
  });

  test('a failed fresh read sends no rename PATCH', async () => {
    tree([sealed('vcf-1', 'con', false)]);
    legacyBare.add('vcf-1');
    readable.set('vcf-1', 'contacts.vcf');
    freshFail = true;
    await ensureBackupFolders('contacts').catch(() => {});
    expect(sealCalls).toEqual([]);
    expect(renames.filter((r) => r.id === 'vcf-1')).toEqual([]);
  });

  test('a folder name stays a plain seal (no sealRenameName)', async () => {
    tree([]);
    // A legacy plaintext category folder name is rewritten as a plain folder envelope.
    listings.set('device-a', [
      { ...sealed('cam', 'device-a'), name_encrypted: 'Camera Roll' },
      sealed('con', 'device-a'), sealed('cal', 'device-a'),
    ]);
    await ensureBackupFolders('contacts');
    expect(sealCalls).toEqual([]);
    expect(renames.some((r) => r.id === 'cam')).toBe(true);
  });

  test('an unreadable name (VersionUnreadableError) is skipped: no PATCH, backup continues', async () => {
    tree([sealed('vcf-1', 'con', false)]);
    legacyBare.add('vcf-1');
    readable.set('vcf-1', 'contacts.vcf');
    sealImpl = async () => { throw new VersionUnreadableError(); };
    const warns: string[] = [];
    const orig = console.warn;
    console.warn = (...a) => { warns.push(a.map(String).join(' ')); };
    try {
      await expect(ensureBackupFolders('contacts')).resolves.toBeDefined();
    } finally { console.warn = orig; }
    expect(sealCalls).toHaveLength(1);
    expect(renames.filter((r) => r.id === 'vcf-1')).toEqual([]);
    expect(warns.join('\n')).not.toContain('contacts.vcf');
  });
});
