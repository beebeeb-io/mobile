// @ts-nocheck — this file runs in its own Bun process, per the mobile test contract.
import { beforeEach, describe, expect, mock, test } from 'bun:test';

globalThis.__DEV__ = false;
const calls: string[] = [];
let registered: any = null;
const platform = { OS: 'ios' };

mock.module('react-native', () => ({ Platform: platform }));
mock.module('expo-device', () => ({ isDevice: true }));
mock.module('expo-constants', () => ({ default: { expoConfig: { extra: { eas: { projectId: 'p' } } } } }));
mock.module('expo-secure-store', () => ({
  getItemAsync: async (key: string) => (key === 'beebeeb_notifications_opt_out' ? null : 'true'),
  setItemAsync: async () => {},
}));
mock.module('./device-identity', () => ({ getDeviceId: async () => 'test-device' }));
mock.module('./api', () => ({
  registerDeviceToken: async (p: unknown) => { registered = p; },
  unregisterDeviceToken: async () => {},
}));
mock.module('expo-notifications', () => ({
  getPermissionsAsync: async () => ({ status: 'granted' }),
  requestPermissionsAsync: async () => ({ status: 'granted' }),
  getExpoPushTokenAsync: async () => { calls.push('expo'); return { data: 'ExponentPushToken[x]' }; },
  getDevicePushTokenAsync: async () => { calls.push('apns'); return { type: 'ios', data: 'ab'.repeat(32) }; },
}));

const { registerForPushNotifications } = await import('./push-notifications');

beforeEach(() => { calls.length = 0; registered = null; });

describe('iOS push registration', () => {
  test('registers the native APNs token and never asks Expo', async () => {
    await registerForPushNotifications('client-1');
    expect(calls).toEqual(['apns']);
    expect(registered.token_kind).toBe('apns');
    expect(registered.apns_env).toBe('production');
    expect(registered.platform).toBe('ios');
    expect(registered.token).toMatch(/^[0-9a-f]{64,}$/);
    expect(registered.device_id).toBe('test-device');
    expect(registered.client_device_id).toBe('client-1');
  });
});
