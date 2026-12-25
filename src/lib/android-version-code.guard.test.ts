// @ts-nocheck — Bun's isolated test runtime types are not part of the app TypeScript project.
import { expect, test } from 'bun:test';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';

const root = resolve(import.meta.dir, '../..');

test('the Android versionCode is higher than the last one Google Play has', () => {
  const source = readFileSync(resolve(root, 'native-android/app/build.gradle.kts'), 'utf8');
  const match = source.match(/\bversionCode\s*=\s*(\d+)\b/);
  expect(match).not.toBeNull();
  // app.json still names the last build of the React Native app.
  const last = JSON.parse(readFileSync(resolve(root, 'app.json'), 'utf8')).expo?.android?.versionCode ?? 12;
  expect(Number(match[1])).toBeGreaterThan(last);
});
