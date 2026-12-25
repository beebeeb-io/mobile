// @ts-nocheck — Bun's isolated test runtime types are not part of the app TypeScript project.
import { expect, test } from 'bun:test';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
import { join, resolve } from 'node:path';
import { tmpdir } from 'node:os';

const root = resolve(import.meta.dir, '../..');
const git = process.env.GIT_BIN ?? 'git';
test('tracked native image assets are included in EAS archives', () => {
  const assets = execFileSync(git, [
    'ls-files',
    'ios/Beebeeb/Images.xcassets/',
  ], { cwd: root, encoding: 'utf8' }).trim().split('\n');
  const proofRoot = mkdtempSync(join(tmpdir(), 'bb-easignore-'));
  writeFileSync(join(proofRoot, '.easignore'), readFileSync(resolve(root, '.easignore')));
  execFileSync(git, ['init', '--quiet'], { cwd: proofRoot });

  try {
    for (const path of assets) {
      let excluded = false;
      try {
        const match = execFileSync(git, [
          '-c', `core.excludesFile=${join(proofRoot, '.easignore')}`,
          'check-ignore', '-v', '--no-index', path,
        ], { cwd: proofRoot, encoding: 'utf8' });
        excluded = !match.includes(':!');
      } catch (error: any) {
        expect(error.status).toBe(1);
      }
      expect(excluded).toBe(false);
    }
  } finally {
    rmSync(proofRoot, { recursive: true, force: true });
  }
});

test('committed manifest blocks advertising ID from dependency manifest merges', () => {
  const xml = readFileSync(resolve(root, 'native-android/app/src/main/AndroidManifest.xml'), 'utf8');
  expect(xml).toMatch(/<uses-permission android:name="com\.google\.android\.gms\.permission\.AD_ID" tools:node="remove"\s*\/>/);
});

test('prebuild blocks advertising ID even when a dependency already declares it', () => {
  // Capture and execute the real plugin callback without applying other Expo mods.
  const { createRequire } = require('node:module');
  const isolatedRequire = createRequire(resolve(root, 'package.json'));
  const plugins = isolatedRequire('@expo/config-plugins');
  const original = plugins.withAndroidManifest;
  let callback: any;
  plugins.withAndroidManifest = (config: any, mod: any) => { callback = mod; return config; };
  try {
    isolatedRequire('./plugins/android-security/withAndroidSecurity.js')({});
  } finally {
    plugins.withAndroidManifest = original;
  }
  const config = { modResults: { manifest: {
    application: [{ $: { 'android:allowBackup': 'true' } }],
    'uses-permission': [{ $: { 'android:name': 'com.google.android.gms.permission.AD_ID' } }],
  } } };
  const manifest = callback(config).modResults.manifest;
  expect(manifest['uses-permission'].filter((p: any) => p.$['android:name'] === 'com.google.android.gms.permission.AD_ID'))
    .toEqual([{ $: { 'android:name': 'com.google.android.gms.permission.AD_ID', 'tools:node': 'remove' } }]);
});
