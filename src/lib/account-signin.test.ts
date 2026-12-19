// @ts-nocheck
import { describe, expect, test } from 'bun:test';

// The native bridge is not loaded in unit tests.
import { mock } from 'bun:test';
mock.module('../../modules/beebeeb-crypto/src/BeebeebCrypto', () => ({
  accountApprovalApprove: async () => ({}),
  accountApprovalBegin: async () => ({}),
  accountApprovalClose: async () => {},
  accountApprovalDeny: async () => ({}),
  accountApprovalPoll: async () => ({}),
  accountSignInBrowser: async () => ({}),
  accountSignInCancel: async () => {},
  accountSignInQrPoll: async () => ({}),
  accountSignInQrStart: async () => ({}),
}));

const {
  adoptSignedIn,
  endReasonMessage,
  isDeviceRevokedError,
  isScanPayload,
  isTypedCodeComplete,
  normalizeTypedCode,
  restartsAtOnce,
  reviewSummary,
} = await import('./account-signin');

describe('typed code', () => {
  test('groups by four, upper-cases and drops separators', () => {
    expect(normalizeTypedCode('abcd efgh-jklm')).toBe('ABCD-EFGH-JKLM');
    expect(normalizeTypedCode('abcdefghjklmnpq')).toBe('ABCD-EFGH-JKLM');
  });
  test('complete at 12, or 8 for a Station code', () => {
    expect(isTypedCodeComplete('ABCD-EFGH-JKLM')).toBe(true);
    expect(isTypedCodeComplete('ABCD-EFGH')).toBe(true);
    expect(isTypedCodeComplete('ABCD-EFG')).toBe(false);
    expect(isTypedCodeComplete('ABCD-EFGH-JK')).toBe(false);
  });
});

describe('scan text', () => {
  test('only the v3 prefix is a QR text; a web address or ?code= is not', () => {
    expect(isScanPayload('beebeeb-link:v3:AAAA')).toBe(true);
    expect(isScanPayload('https://account.beebeeb.io/device?code=ABCD')).toBe(false);
    expect(isScanPayload('beebeeb-link:v2:AAAA')).toBe(false);
  });
});

describe('device_revoked', () => {
  test('only the explicit error name counts', () => {
    expect(isDeviceRevokedError(new Error('device_revoked'))).toBe(true);
    expect(isDeviceRevokedError(new Error('Call rejected: device_revoked'))).toBe(true);
    expect(isDeviceRevokedError(new Error('401 Unauthorized'))).toBe(false);
    expect(isDeviceRevokedError(new Error('network request failed'))).toBe(false);
    expect(isDeviceRevokedError(null)).toBe(false);
  });
});

describe('ends', () => {
  test('wrong_code starts a new code at once, nothing else does', () => {
    expect(restartsAtOnce('wrong_code')).toBe(true);
    for (const r of ['denied', 'expired', 'failed'] as const) expect(restartsAtOnce(r)).toBe(false);
  });
  test('every reason has copy for both roles', () => {
    for (const r of ['denied', 'wrong_code', 'expired', 'failed'] as const) {
      expect(endReasonMessage(r, 'new-device').length).toBeGreaterThan(5);
      expect(endReasonMessage(r, 'approver').length).toBeGreaterThan(5);
    }
  });
});

describe('review', () => {
  const facts = (sameNetwork: boolean | null) => ({
    requestId: 'r1', clientLabel: 'Pass extension', via: 'scan', deviceName: "Anna's MacBook Pro",
    deviceKind: 'browser', version: '1.0',
    measured: { at: '2026-12-18T09:41:00Z', country: 'Netherlands', address: '203.0.113.x', sameNetwork },
    expiresIn: 600,
  });
  test('keeps measured facts apart from what the device says', () => {
    const s = reviewSummary(facts(true), () => '09:41');
    expect(s.title).toBe("Sign in Anna's MacBook Pro?");
    expect(s.measured.map((r) => r.label)).toEqual(['Approximate place', 'Network', 'Network address', 'Asked at']);
    expect(s.said).toEqual([{ label: 'Name', value: "Anna's MacBook Pro" }, { label: 'App', value: 'Pass extension 1.0' }]);
    expect(s.networkWarning).toBeNull();
  });
  test('warns when the network differs', () => {
    expect(reviewSummary(facts(false), () => '').networkWarning).not.toBeNull();
    expect(reviewSummary(facts(null), () => '').networkWarning).toBeNull();
  });
});

describe('adoptSignedIn', () => {
  const done = (token: string | null) => ({
    sessionToken: token, sessionId: 's', accountId: 'a', email: 'as-plain@beebeeb.io', masterKey: new Uint8Array(32).fill(7),
  });
  test('key first, then session, then refresh; the key buffer is zeroed', async () => {
    const calls: string[] = [];
    const d = done('tok');
    const r = await adoptSignedIn(d, {
      adoptKey: async () => { calls.push('key'); return true; },
      setToken: async () => { calls.push('token'); },
      markUnlocked: () => { calls.push('unlocked'); },
      refreshAuth: async () => { calls.push('refresh'); },
    });
    expect(r).toEqual({ ok: true, email: 'as-plain@beebeeb.io' });
    expect(calls).toEqual(['key', 'token', 'unlocked', 'refresh']);
    expect(d.masterKey.every((b) => b === 0)).toBe(true);
  });
  test('a refused key stores no session', async () => {
    const calls: string[] = [];
    const d = done('tok');
    const r = await adoptSignedIn(d, {
      adoptKey: async () => false,
      setToken: async () => { calls.push('token'); },
      markUnlocked: () => {},
      refreshAuth: async () => { calls.push('refresh'); },
    });
    expect(r).toEqual({ ok: false, reason: 'key_refused' });
    expect(calls).toEqual([]);
    expect(d.masterKey.every((b) => b === 0)).toBe(true);
  });
  test('no session token: nothing adopted, key zeroed', async () => {
    const d = done(null);
    let adopted = false;
    const r = await adoptSignedIn(d, {
      adoptKey: async () => { adopted = true; return true; },
      setToken: async () => {}, markUnlocked: () => {}, refreshAuth: async () => {},
    });
    expect(r).toEqual({ ok: false, reason: 'no_session' });
    expect(adopted).toBe(false);
    expect(d.masterKey.every((b) => b === 0)).toBe(true);
  });
});
