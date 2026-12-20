/**
 * vault-size — the line above which a vault is not held in memory as one list
 * (fix-all 2026-12-14).
 *
 * The whole-index path (GET /files/index into one array, cached as one list)
 * worked on vaults of a few tens of thousands of rows and broke the app on one
 * of 341,379: each copy is several hundred MB of JS heap. Above this many rows
 * that path refuses to run; the screens that matter (Files, Photos, sync, the
 * folder pickers) read the on-disk vault mirror instead and have no limit.
 */
export const LARGE_VAULT_ROWS = 50_000;

/** ApiError.code of a whole-index read refused because the vault is above `LARGE_VAULT_ROWS`. */
export const VAULT_TOO_LARGE = 'vault_too_large';

export const VAULT_TOO_LARGE_MESSAGE =
  'This account has too many files to list in one go. This view is not available for it yet.';
