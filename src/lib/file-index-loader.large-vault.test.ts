// @ts-nocheck
// fix-all 2026-12-14: the whole-index loader does not run on a vault above the
// size line. It asks nothing when the mirror already knows the size, and after
// the server's answer refused it once it does not ask again in that session.
import { describe, expect, mock, test } from 'bun:test';

mock.module('./api', () => ({ getFileIndex: async () => { throw new Error('not used: deps are injected'); } }));
mock.module('./file-index-cache', () => ({
  loadCachedFileIndex: async () => null,
  saveCachedFileIndex: async () => {},
  fileIndexCacheGeneration: () => 0,
  cachedFileIndexEpoch: () => undefined,
}));
mock.module('../services/BackupDatabase', () => ({ getBackupMediaFlags: async () => new Map() }));

const { createFileIndexLoader, VaultTooLargeError, isVaultTooLargeError } = await import('./file-index-loader');
const { LARGE_VAULT_ROWS, VAULT_TOO_LARGE } = await import('./vault-size');

function loader(over = {}) {
  const calls: Array<string | undefined> = [];
  let epoch = { generation: 1, accountId: 'user-a' };
  const made = createFileIndexLoader({
    fetchIndex: async (hash) => {
      calls.push(hash);
      return { hash: 'h1', changed: true, count: 1, files: [{ id: 'a', name_encrypted: 'n', size_bytes: 1, is_folder: false, chunk_count: 1, created_at: '', updated_at: '' }] };
    },
    loadCache: async () => null,
    saveCache: async () => {},
    cacheGeneration: () => 0,
    accountEpoch: () => epoch,
    now: () => 1_000,
    revalidateMs: 300_000,
    ...over,
  });
  return { made, calls, setEpoch: (next) => { epoch = next; } };
}

describe('whole-index loader on a large vault', () => {
  test('the mirror knows the vault is large: no request, a typed error', async () => {
    const l = loader({ knownVaultRows: () => LARGE_VAULT_ROWS + 1 });
    const err = await l.made.load().catch((e) => e);
    expect(err).toBeInstanceOf(VaultTooLargeError);
    expect(err).toMatchObject({ status: 0, code: VAULT_TOO_LARGE });
    expect(isVaultTooLargeError(err)).toBe(true);
    await expect(l.made.load({ force: true })).rejects.toBeInstanceOf(VaultTooLargeError);
    expect(l.calls).toEqual([]);
  });

  test('at or below the line, or unknown: it loads as before', async () => {
    for (const rows of [LARGE_VAULT_ROWS, 0, null]) {
      const l = loader({ knownVaultRows: () => rows });
      const result = await l.made.load();
      expect(result.files).toHaveLength(1);
      expect(l.calls).toHaveLength(1);
    }
    const none = loader();
    expect((await none.made.load()).files).toHaveLength(1);
  });

  test('refused by the server\'s answer once: not asked again in that session, asked again for another account', async () => {
    let refuse = true;
    const tooLarge = Object.assign(new Error('too large'), { status: 0, code: VAULT_TOO_LARGE });
    const l = loader({
      fetchIndex: async () => {
        l.calls.push('asked');
        if (refuse) throw tooLarge;
        return { hash: 'h', changed: true, count: 0, files: [] };
      },
    });
    await expect(l.made.load()).rejects.toBe(tooLarge);
    await expect(l.made.load()).rejects.toBeInstanceOf(VaultTooLargeError);
    await expect(l.made.load({ force: true })).rejects.toBeInstanceOf(VaultTooLargeError);
    expect(l.calls).toEqual(['asked']);
    // Another account signs in.
    refuse = false;
    l.setEpoch({ generation: 2, accountId: 'user-b' });
    expect((await l.made.load()).files).toEqual([]);
    expect(l.calls).toEqual(['asked', 'asked']);
  });

  test('a probe that throws is treated as unknown', async () => {
    const l = loader({ knownVaultRows: () => { throw new Error('closed'); } });
    expect((await l.made.load()).files).toHaveLength(1);
  });
});
