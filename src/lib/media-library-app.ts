/**
 * media-library-app — the app's media library (media-library.ts), wired to the
 * real mirror, API and upload record. Imported once by the app shell
 * (sync-context.tsx); importing it installs the instance.
 */
import { getFile, readMediaListing } from './api';
import { setKnownVaultRowsProbe } from './file-index-loader';
import { createMediaLibrary, installMediaLibrary } from './media-library';
import { recordRuntimeTrace } from './runtime-trace';
import { classifyOwnUploads } from './upload-classification';
import { currentVaultMirror } from './vault-mirror-native';

export const mediaLibrary = createMediaLibrary({
  mirror: currentVaultMirror,
  readListing: readMediaListing,
  classifyOwn: (fileIds) => classifyOwnUploads(fileIds),
  ownTakenAt: async (fileIds) => {
    // Lazy: BackupDatabase opens SQLite; only a load with own uploads pays for it.
    const { getRemoteCreatedAtMap } = await import('../services/BackupDatabase');
    const all = await getRemoteCreatedAtMap();
    const wanted = new Map<string, string>();
    for (const id of fileIds) {
      const at = all.get(id);
      if (at) wanted.set(id, at);
    }
    return wanted;
  },
  fetchFile: getFile,
  now: () => Date.now(),
  sleep: (ms) => new Promise((resolve) => setTimeout(resolve, ms)),
  trace: (name, fields) => {
    recordRuntimeTrace(name, fields);
  },
});

installMediaLibrary(mediaLibrary);

/**
 * How many files (not folders, not trashed) the account has, from the on-disk
 * tree. Null until that tree is whole (or when there is no mirror).
 */
export function knownLiveFileCount(): number | null {
  const mirror = currentVaultMirror();
  if (!mirror) return null;
  try {
    return mirror.treeState().complete ? mirror.liveFileCount() : null;
  } catch {
    return null;
  }
}

// The whole-index loader asks how large the vault is before it downloads it:
// the tree's row count, or how far its first read has come.
setKnownVaultRowsProbe(() => {
  const mirror = currentVaultMirror();
  if (!mirror) return null;
  try {
    const tree = mirror.treeState();
    return tree.complete ? mirror.nodeCount() : tree.walk?.rows ?? null;
  } catch {
    return null;
  }
});
