/**
 * ir-14 — keep Photos from rebuilding and re-sending the whole photo list to
 * the native grid many times while it opens.
 *
 * 1. Sorting by created_at parsed each date inside the comparator, about
 *    N*log N parses (1.5M at 50,000 photos). The sort helpers here compute
 *    each key once and sort on that, with the same comparator values, so the
 *    order is identical.
 * 2. The grid items depend on maps that fill in many small steps on open
 *    (decrypted names and mime types, thumbnail uris, PhotoKit ids).
 *    `useDebouncedSnapshot` hands those maps on after a quiet trailing
 *    window, so a burst of updates becomes one rebuild.
 */
import { useEffect, useRef, useState } from 'react';

export function parseCreatedAt(value: string | null | undefined): Date | null {
  if (!value) return null;
  const trimmed = value.trim();
  const numeric = Number(trimmed);
  if (Number.isFinite(numeric)) {
    const seconds = numeric > 10_000_000_000 ? numeric / 1000 : numeric;
    return new Date(seconds * 1000);
  }
  const date = new Date(trimmed);
  return Number.isNaN(date.getTime()) ? null : date;
}

/**
 * Sort newest first on a key computed once per item. Equivalent to
 * `items.slice().sort((a, b) => key(b) - key(a))` (same comparator values,
 * same stable sort), with `key` called exactly `items.length` times.
 */
export function sortDescByKey<T>(items: readonly T[], key: (item: T) => number): T[] {
  const keyed = items.map((item) => ({ item, key: key(item) }));
  keyed.sort((a, b) => b.key - a.key);
  return keyed.map((entry) => entry.item);
}

/** The Photos grid order: created_at newest first, unparsable dates as 0. */
export function sortByCreatedAtDesc<T extends { created_at: string }>(
  photos: readonly T[],
  parse: (value: string | null | undefined) => Date | null = parseCreatedAt,
): T[] {
  return sortDescByKey(photos, (photo) => parse(photo.created_at)?.getTime() ?? 0);
}

export const GRID_FEED_DEBOUNCE_MS = 250;
/** A steady stream (thumbnails landing while scrolling) still flushes this often. */
export const GRID_FEED_MAX_WAIT_MS = 1000;

function sameValues<T extends Record<string, unknown>>(a: T, b: T): boolean {
  for (const key of Object.keys(a)) {
    if (!Object.is(a[key], b[key])) return false;
  }
  return true;
}

/**
 * Trailing debounce of a fixed-key record of values (compared by identity).
 * Returns the last snapshot; a change is handed on once no further change
 * arrived for `delayMs`, or `maxWaitMs` after the first unsent change,
 * whichever is first. A re-render with unchanged values does not restart
 * the window.
 */
export function useDebouncedSnapshot<T extends Record<string, unknown>>(
  values: T,
  delayMs: number = GRID_FEED_DEBOUNCE_MS,
  maxWaitMs: number = GRID_FEED_MAX_WAIT_MS,
): T {
  const [snapshot, setSnapshot] = useState<T>(values);
  const latestRef = useRef(values);
  const seenRef = useRef(values);
  const snapshotRef = useRef(snapshot);
  const timerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const firstPendingAtRef = useRef<number | null>(null);
  latestRef.current = values;
  snapshotRef.current = snapshot;

  useEffect(() => {
    if (sameValues(values, seenRef.current)) return;
    seenRef.current = values;
    if (timerRef.current) {
      clearTimeout(timerRef.current);
      timerRef.current = null;
    }
    if (sameValues(values, snapshotRef.current)) {
      firstPendingAtRef.current = null;
      return;
    }
    const now = Date.now();
    if (firstPendingAtRef.current === null) firstPendingAtRef.current = now;
    const wait = Math.max(0, Math.min(delayMs, firstPendingAtRef.current + maxWaitMs - now));
    timerRef.current = setTimeout(() => {
      timerRef.current = null;
      firstPendingAtRef.current = null;
      setSnapshot(latestRef.current);
    }, wait);
  });

  useEffect(() => () => {
    if (timerRef.current) clearTimeout(timerRef.current);
  }, []);

  return snapshot;
}
