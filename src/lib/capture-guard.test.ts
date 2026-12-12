// @ts-nocheck
import { beforeEach, expect, mock, test } from 'bun:test';

const calls: string[] = [];
mock.module('expo-screen-capture', () => ({
  preventScreenCaptureAsync: async () => { calls.push('prevent'); },
  allowScreenCaptureAsync: async () => { calls.push('allow'); },
}));

const { acquireCaptureHold, releaseAllCaptureHolds } = await import('./capture-guard');

beforeEach(() => { releaseAllCaptureHolds(); calls.length = 0; });

test('two holders -> one prevent; both leave -> one allow', () => {
  const a = acquireCaptureHold();
  const b = acquireCaptureHold();
  expect(calls).toEqual(['prevent']);
  a();
  expect(calls).toEqual(['prevent']);
  b();
  expect(calls).toEqual(['prevent', 'allow']);
});

test('release is idempotent', () => {
  const a = acquireCaptureHold();
  a(); a();
  expect(calls).toEqual(['prevent', 'allow']);
});

test('unmount while held (releaseAll) -> allow', () => {
  acquireCaptureHold();
  acquireCaptureHold();
  releaseAllCaptureHolds();
  expect(calls).toEqual(['prevent', 'allow']);
});
