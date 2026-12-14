/**
 * fixall M1 — the right-hand hint of the Photos screen's "N photos on device"
 * banner.
 *
 * Production, 2026-12-14: the native engine could not ask the server which
 * photos this iPhone already backed up, retried every 30 s for good, and the
 * banner showed nothing but a count that never moved. Native already reports
 * that pause (`serverCheckPausedReason`, shown in full in Settings); the
 * banner now says so too, in its own short words.
 */
export interface DeviceBannerProgress {
  completed: number;
  pending: number;
  inProgress: number;
  state: string;
}

export const DEVICE_BANNER_CHECK_PAUSED = "Can't check backup, retrying";

export function deviceBannerHint(
  progress: DeviceBannerProgress,
  serverCheckPausedReason: string | null | undefined,
): string {
  if (serverCheckPausedReason) return DEVICE_BANNER_CHECK_PAUSED;
  if (progress.completed === 0 && (progress.pending > 0 || progress.inProgress > 0 || progress.state !== 'complete')) {
    return 'Checking backup…';
  }
  return `${progress.completed.toLocaleString()} backed up`;
}
