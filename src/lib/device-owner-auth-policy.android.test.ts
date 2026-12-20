// @ts-nocheck
import { expect, test } from 'bun:test';
import { deviceOwnerAuthState, indeterminateDeviceOwnerAuthState } from './device-owner-auth-policy';

const sig = { biometric: 'fingerprint', hardwareAvailable: true, security: 'biometric', enrolled: false, hasAttempted: true };
test('Android copy never mentions iOS, iPhone, Face ID or Touch ID', () => {
  const states = [
    deviceOwnerAuthState(sig, 'android'),
    deviceOwnerAuthState({ ...sig, biometric: 'face', enrolled: true }, 'android'),
    deviceOwnerAuthState({ ...sig, lastError: 'lockout' }, 'android'),
    deviceOwnerAuthState({ ...sig, biometric: 'none', security: 'none' }, 'android'),
    deviceOwnerAuthState({ ...sig, lastError: 'passcode_not_set' }, 'android'),
    indeterminateDeviceOwnerAuthState('android'),
  ];
  for (const s of states) expect(s.message).not.toMatch(/iOS|iPhone|Face ID|Touch ID/);
  expect(states[0].message).toBe('Set up fingerprint unlock in Android Settings, then come back to Beebeeb.');
});
