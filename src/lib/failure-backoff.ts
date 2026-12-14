/**
 * failure-backoff — how long to leave the server alone after a read failed.
 *
 * fixall C2 (2026-12-14). iOS build 262, on a 341k-row vault whose answers
 * were cut off mid-body, asked again within seconds: GET /sync/snapshot 1.5 s
 * later (a 429 from the heavy-route gate), GET /files/photo-backup/identifiers
 * three times in five seconds, GET /files/index four times in nine minutes
 * (each a 4 s walk of the vault in the database). Every caller of those three
 * reads now waits this long after a failure before it asks again:
 *
 *     base, 2 x base, 4 x base, ... capped at `maxMs`
 *
 * and never less than a 429's `Retry-After` (`ApiError.retryAfterSeconds`),
 * even when that is longer than the cap.
 */

export interface FailureBackoffPolicy {
  /** The wait after the first failure. */
  baseMs: number;
  /** The longest wait of the ladder itself. */
  maxMs: number;
}

/** The server's `Retry-After` on a failed request, in ms; 0 when it sent none. */
export function retryAfterMsOf(error: unknown): number {
  const seconds = (error as { retryAfterSeconds?: unknown } | null | undefined)?.retryAfterSeconds;
  return typeof seconds === 'number' && Number.isFinite(seconds) && seconds > 0 ? Math.ceil(seconds * 1000) : 0;
}

/** The ladder alone, for the `consecutiveFailures`-th failure in a row (1-based); 0 for none. */
export function failureLadderMs(consecutiveFailures: number, policy: FailureBackoffPolicy): number {
  if (!(consecutiveFailures >= 1)) return 0;
  // 2 ** 30 x base is far past any cap; the clamp keeps the power finite.
  const doublings = Math.min(Math.floor(consecutiveFailures) - 1, 30);
  return Math.min(policy.baseMs * 2 ** doublings, policy.maxMs);
}

/** The wait after `error`, the `consecutiveFailures`-th failure in a row. */
export function failureBackoffMs(consecutiveFailures: number, error: unknown, policy: FailureBackoffPolicy): number {
  return Math.max(failureLadderMs(consecutiveFailures, policy), retryAfterMsOf(error));
}
