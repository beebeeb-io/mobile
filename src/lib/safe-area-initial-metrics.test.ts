// @ts-nocheck
/**
 * ir-08 (App Review rejection: white window after Sign in -> Login on a fresh install).
 *
 * react-native-safe-area-context's SafeAreaProvider renders NO children until its native
 * view sends onInsetsChange, unless it gets initialMetrics. On sign-in App.tsx's provider
 * remounts (CryptoProvider key) and Fabric hands it a recycled native view with the same
 * frame: no layout pass, no event, an empty provider, a white window until the app is
 * backgrounded. Every SafeAreaProvider in App.tsx must start from initialWindowMetrics.
 */
import { describe, expect, test } from 'bun:test';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';

const APP = readFileSync(join(import.meta.dir, '../App.tsx'), 'utf8');

describe('App.tsx SafeAreaProvider', () => {
  test('every SafeAreaProvider passes initialMetrics={initialWindowMetrics}', () => {
    const opens = APP.match(/<SafeAreaProvider\b[^>]*>/g) ?? [];
    expect(opens.length).toBeGreaterThanOrEqual(2);
    for (const tag of opens) expect(tag).toContain('initialMetrics={initialWindowMetrics}');
  });
});
