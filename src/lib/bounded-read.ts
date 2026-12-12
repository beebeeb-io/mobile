/**
 * Bounded whole-file string reads (ir-16, build 259 crash class).
 *
 * Expo resolves a native String into JS on the JS scheduler with no
 * try/catch: Hermes throws RangeError "String length exceeds limit" above
 * 268,435,456 characters, the jsi conversion throws a C++ exception and the
 * app traps instead of rejecting the promise. So no whole-file string read may
 * produce a string near that size. Every `readAsStringAsync` of a file whose
 * size the app does not control goes through here: the file size is checked
 * first (getInfoAsync, or a size the caller already knows) and a file above the
 * limit throws a normal JS Error without ever reaching `readAsStringAsync`.
 *
 * A file of unknown size is refused too: the guard fails closed.
 */
import * as FileSystem from 'expo-file-system/legacy';

/** JSON caches written by the app itself (name cache, preview index, identifier map). */
export const JSON_CACHE_LIMIT_BYTES = 8 * 1024 * 1024;
/** UTF-8 text, SVG and HTML shown inline in the preview. */
export const TEXT_PREVIEW_LIMIT_BYTES = 5 * 1024 * 1024;
/**
 * Whole-file base64 reads. Base64 with line feeds is ~1.352 x the file size, so
 * 150 MB of file stays under 203 M characters: under 200 MB and well under the
 * 268,435,456 Hermes limit.
 */
export const BASE64_READ_LIMIT_BYTES = 150_000_000;

export const TOO_LARGE_TO_PREVIEW_MESSAGE = 'This file is too large to preview here. Save it to open it in another app.';

/** A file above the read limit (or of unknown size). Never reaches readAsStringAsync. */
export class FileTooLargeError extends Error {
  constructor(
    public readonly sizeBytes: number | null,
    public readonly limitBytes: number,
  ) {
    super(TOO_LARGE_TO_PREVIEW_MESSAGE);
    this.name = 'FileTooLargeError';
  }
}

export function isFileTooLargeError(err: unknown): err is FileTooLargeError {
  return err instanceof FileTooLargeError;
}

/** Throws FileTooLargeError unless `size` is a known byte count at or under `limitBytes`. */
export function assertReadableSize(size: unknown, limitBytes: number): asserts size is number {
  if (typeof size !== 'number' || !Number.isFinite(size) || size < 0) {
    throw new FileTooLargeError(null, limitBytes);
  }
  if (size > limitBytes) throw new FileTooLargeError(size, limitBytes);
}

export interface BoundedReadOptions {
  limitBytes: number;
  encoding?: FileSystem.EncodingType | 'utf8' | 'base64';
  /** The file size when the caller already knows it; skips the getInfoAsync call. */
  knownSize?: number;
}

/**
 * Read a whole file as a string, refusing one above `limitBytes`.
 * Throws FileTooLargeError (a normal Error) for an over-limit or unsized file,
 * and the normal FileSystem error for a missing one.
 */
export async function readBoundedString(uri: string, options: BoundedReadOptions): Promise<string> {
  let size: unknown = options.knownSize;
  if (size === undefined) {
    const info = await FileSystem.getInfoAsync(uri);
    if (!info.exists) throw new Error('File is missing.');
    size = (info as { size?: unknown }).size;
  }
  assertReadableSize(size, options.limitBytes);
  return options.encoding === undefined
    ? FileSystem.readAsStringAsync(uri)
    : FileSystem.readAsStringAsync(uri, { encoding: options.encoding });
}

/**
 * Read an app-written JSON cache file. Returns null when it is missing; an
 * over-limit (or unsized) file is deleted and read as empty (null), so the
 * caller rebuilds it. Other read errors propagate.
 */
export async function readBoundedCacheFile(
  uri: string,
  limitBytes: number = JSON_CACHE_LIMIT_BYTES,
): Promise<string | null> {
  const info = await FileSystem.getInfoAsync(uri);
  if (!info.exists) return null;
  try {
    return await readBoundedString(uri, { limitBytes, knownSize: sizeOf(info) });
  } catch (err) {
    if (!isFileTooLargeError(err)) throw err;
    await FileSystem.deleteAsync(uri, { idempotent: true }).catch(() => {});
    return null;
  }
}

function sizeOf(info: FileSystem.FileInfo): number {
  const size = (info as { size?: unknown }).size;
  // An unknown size maps to NaN, which assertReadableSize refuses.
  return typeof size === 'number' ? size : Number.NaN;
}

/** Photos multi-select ZIP share: total bytes across the selection (ir-16: was 250,000,000). */
export const SHARE_ZIP_TOTAL_LIMIT_BYTES = 150_000_000;
export const SHARE_ZIP_MAX_PHOTOS = 50;

/** True when a ZIP share selection is over the photo count or the total byte cap. */
export function shareSelectionTooLarge(photos: ReadonlyArray<{ size_bytes?: number | null }>): boolean {
  const total = photos.reduce((sum, photo) => sum + (photo.size_bytes ?? 0), 0);
  return photos.length > SHARE_ZIP_MAX_PHOTOS || total > SHARE_ZIP_TOTAL_LIMIT_BYTES;
}
