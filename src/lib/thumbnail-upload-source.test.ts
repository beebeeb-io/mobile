// @ts-nocheck
import { beforeEach, expect, mock, test } from 'bun:test';
const encodedPlaceholders: string[] = [];
const uploads: unknown[][] = [];
const cachedVariants: string[] = [];
const nativeSizes: number[] = [];
mock.module('react-native', () => ({ Platform: { OS: 'ios' } }));
mock.module('react-native-blurhash', () => ({ Blurhash: { encode: async (uri) => { encodedPlaceholders.push(uri); return 'small-hash'; } } }));
mock.module('expo-image-manipulator', () => ({}));
mock.module('expo-media-library/legacy', () => ({}));
mock.module('expo-file-system/legacy', () => ({
  cacheDirectory: 'file:///cache/', documentDirectory: 'file:///docs/',
  readAsStringAsync: async () => btoa('thumbnail'), deleteAsync: async () => {},
  EncodingType: { Base64: 'base64' },
}));
mock.module('../../modules/beebeeb-crypto', () => ({
  encryptChunk: async (_key, bytes) => ({ nonce: new Uint8Array(12), ciphertext: bytes }),
  decryptChunk: async () => new Uint8Array(),
  generateDngThumbnail: async (_uri, size) => { nativeSizes.push(size); return 'file:///small.webp'; },
  generateVideoThumbnail: async () => 'file:///small.webp',
  generateAndUploadPhotoLibraryThumbnailNative: async () => true,
}));
mock.module('./api', () => ({ uploadThumbnail: async (...args) => { uploads.push(args); }, downloadFile: async () => {}, getApiUrl: () => '', getToken: () => '', thumbnailUrl: () => '' }));
mock.module('./rate-limited-fetch', () => ({ rateLimitedFetch: async () => {} }));
mock.module('./encrypted-download', () => ({ decryptEncryptedBytes: async () => {}, inferChunkCountFromEncryptedSize: () => 1 }));
mock.module('./local-identifier-map', () => ({ getLocalIdentifier: () => null }));
mock.module('./thumbnail-cache', () => ({
  forgetCachedThumbnailName: () => {},
  cacheThumbnail: async (_id, _bytes, variant) => {
    cachedVariants.push(variant); return `file:///cache/${variant}.webp`;
  }, enqueueThumbnailLoad: async () => {}, getCachedThumbnail: async () => null,
}));
const { generateAndUploadThumbnail } = await import('./thumbnail');
beforeEach(() => { encodedPlaceholders.length = 0; uploads.length = 0; cachedVariants.length = 0; nativeSizes.length = 0; });
test('a medium thumbnail upload makes and sends no readable placeholder', async () => {
  expect(await generateAndUploadThumbnail('raw', 'file:///57mb.dng', 'image/x-adobe-dng', async () => new Uint8Array(32))).toBe(true);
  expect(encodedPlaceholders).toEqual([]);
  expect(uploads).toEqual([['raw', expect.any(Uint8Array), 'medium']]);
  expect(cachedVariants).toEqual(['medium']);
  expect(nativeSizes).toEqual([768]);
});
test('large DNG thumbnail stays local for immediate preview and requests 1600px', async () => {
  expect(await generateAndUploadThumbnail('raw', 'file:///57mb.dng', 'image/x-adobe-dng', async () => new Uint8Array(32), 'large')).toBe(true);
  expect(cachedVariants).toEqual(['large']);
  expect(encodedPlaceholders).toEqual([]);
  expect(nativeSizes).toEqual([1600]);
});
