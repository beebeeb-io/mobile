/**
 * The ONE owner of the whole-window screenshot block (expo-screen-capture).
 *
 * expo-screen-capture moves the key window's layer into a secure text field, so
 * a block left on shows a white/black window to App Review and users. The block
 * is only for screens where the 12 recovery words are SHOWN (SignupFlow phrase
 * step); never for screens where the user types a secret or that sign-in passes.
 *
 * One native prevent while at least one holder is active, one allow when the
 * last leaves (also on unmount; releaseAllCaptureHolds is a safety net no sign-out path calls yet).
 */
import { useEffect } from 'react';
import { allowScreenCaptureAsync, preventScreenCaptureAsync } from 'expo-screen-capture';

const KEY = 'beebeeb-capture-guard';
const holders = new Set<symbol>();

function native(call: (key: string) => Promise<unknown>): void {
  try {
    call(KEY).catch(() => {});
  } catch {
    // best effort: a native failure must never break the screen
  }
}

/** Take a hold; returns its release (idempotent). */
export function acquireCaptureHold(): () => void {
  const token = Symbol('capture-hold');
  holders.add(token);
  if (holders.size === 1) native(preventScreenCaptureAsync);
  return () => {
    if (!holders.delete(token)) return;
    if (holders.size === 0) native(allowScreenCaptureAsync);
  };
}

/** Drop every hold (sign-out safety net). */
export function releaseAllCaptureHolds(): void {
  if (holders.size === 0) return;
  holders.clear();
  native(allowScreenCaptureAsync);
}

/** Block capture while mounted and `active`. */
export function useCaptureBlock(active: boolean = true): void {
  useEffect(() => {
    if (!active) return undefined;
    return acquireCaptureHold();
  }, [active]);
}
