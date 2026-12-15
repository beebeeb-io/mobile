/**
 * photo-index-source — where the Photos tab gets its row list from (task 1959).
 *
 * Extracted from PhotosScreen.tsx (`getPhotoCandidates`) so the network
 * behaviour of the Photos tab's focus refresh is unit-testable without
 * rendering the screen. It reads the vault index through
 * `file-index-loader.ts`, which coalesces the per-focus requests (in-flight
 * dedupe + a revalidation window + the hash path). Before task 1959 this
 * called GET /files/index on every focus of the Photos tab.
 */

import { ApiError, getAllImages } from './api';
import type { FileEntry } from './api';
import type { CachedFileIndex } from './file-index-cache';
import { loadFileIndex } from './file-index-loader';
import { activeMediaLibrary } from './media-library';
import { photoCandidatesFromIndex } from './photo-candidates';

export interface PhotoCandidatesOptions {
  /** Explicit refresh (pull-to-refresh, retry after a bulk action found
   *  missing rows): ask the server even inside the revalidation window. */
  force?: boolean;
}

/** The Photos tab's raw material: the media rows, and the folder rows that place them. */
export interface PhotoLibrary {
  candidates: FileEntry[];
  /** Every live folder row of the index, for source membership. Null on the
   *  legacy media endpoint, which has no folder tree, and while the on-disk
   *  tree is still being read for the first time. */
  folders: FileEntry[] | null;
  /**
   * Present when the rows come from the on-disk media listing
   * (media-library.ts): whether that listing is whole, still loading, and why
   * its last walk stopped. Absent on the whole-index path, whose answer is
   * always whole.
   */
  listing?: { complete: boolean; loading: boolean; error: unknown | null };
}

export async function getPhotoLibrary(
  cachedIndex?: CachedFileIndex | null,
  options: PhotoCandidatesOptions = {},
): Promise<PhotoLibrary> {
  // fix-all M2: with a vault mirror the Photos tab reads the media listing
  // (media rows only, in pages, stored on disk), never the whole-account index.
  const library = activeMediaLibrary();
  if (library) {
    const snapshot = await library.load({ force: options.force });
    if (snapshot) {
      return {
        candidates: photoCandidatesFromIndex(snapshot.rows),
        folders: library.folderRows() as unknown as FileEntry[] | null,
        listing: { complete: snapshot.complete, loading: snapshot.loading, error: snapshot.error },
      };
    }
  }
  try {
    const { files } = await loadFileIndex({
      force: options.force,
      // Round 4: a photo uploaded inside the window must show on the next
      // focus. Rows the sync write-through added carry no `is_media`; ones
      // this device uploaded are classified locally, any other forces a
      // revalidation (file-index-loader.ts).
      revalidateUnclassified: true,
      ...(cachedIndex !== undefined ? { cached: cachedIndex } : {}),
    });
    if (files) {
      return {
        candidates: photoCandidatesFromIndex(files),
        folders: files.filter((f) => f.is_folder),
      };
    }
  } catch (err) {
    // Older API builds do not have /files/index yet. Because /files/{id}
    // also exists, those builds may treat "index" as a UUID and return 400
    // instead of 404. Fall back to the media endpoint in all unsupported-route
    // cases, but keep auth/network/server errors visible.
    if (!(err instanceof ApiError) || (err.status !== 400 && err.status !== 404 && err.status !== 405)) {
      throw err;
    }
  }

  // Legacy /files/media path has no folder tree: no source filtering is possible.
  return { candidates: await getAllImages(), folders: null };
}

export async function getPhotoCandidates(
  cachedIndex?: CachedFileIndex | null,
  options: PhotoCandidatesOptions = {},
): Promise<FileEntry[]> {
  return (await getPhotoLibrary(cachedIndex, options)).candidates;
}
