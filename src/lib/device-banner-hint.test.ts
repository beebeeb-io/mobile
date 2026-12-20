// @ts-nocheck
import { describe, expect, test } from 'bun:test';

import { deviceBannerHint } from './device-banner-hint';

const base = { completed: 0, pending: 0, inProgress: 0, state: 'scanning' };

describe('deviceBannerHint (fixall M1)', () => {
  test('a paused server check shows why instead of an endless "Checking backup…"', () => {
    const paused = 'Backup paused: Beebeeb could not check with the server which photos are already backed up. Retrying automatically.';
    expect(deviceBannerHint({ ...base, pending: 11_654 }, paused)).toBe("Can't check backup, retrying");
    // Also once some photos are known: the count would read as "all is well".
    expect(deviceBannerHint({ ...base, completed: 1_798, pending: 9_856 }, paused)).toBe("Can't check backup, retrying");
  });

  test('no pause: checking while nothing is known yet, then the count', () => {
    expect(deviceBannerHint({ ...base, pending: 12 }, null)).toBe('Checking backup…');
    expect(deviceBannerHint({ ...base, state: 'idle' }, null)).toBe('Checking backup…');
    expect(deviceBannerHint({ ...base, state: 'complete' }, null)).toBe('0 backed up');
    expect(deviceBannerHint({ ...base, completed: 1_798, pending: 3 }, null)).toBe(`${(1_798).toLocaleString()} backed up`);
    expect(deviceBannerHint({ ...base, completed: 5 }, '')).toBe('5 backed up');
  });
});
