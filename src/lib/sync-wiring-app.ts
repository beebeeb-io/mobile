/**
 * sync-wiring-app — the app's sync wiring (sync-wiring.ts): the vault mirror
 * for the sync client, and the Photos listing and shared-folder attribution as
 * followers of its events. Imported once, by App.tsx; importing it installs it.
 */
import { subscribeFilesDeleted } from './delete-cascade';
import { mediaLibrary } from './media-library-app';
import { setTreeFallback } from './shared-folder-tree';
import { openSyncMirror } from './sync-mirror';
import { installSyncWiring } from './sync-wiring';
import { setVaultMirrorOwner } from './vault-mirror-native';

// Trashed or deleted, here or on another device: gone from the Photos listing at once.
subscribeFilesDeleted((ids) => mediaLibrary.noteFilesDeleted(ids));

installSyncWiring({
  setMirrorOwner: setVaultMirrorOwner,
  openMirror: openSyncMirror,
  clientStarted(client) {
    if (!client.isMirrored()) return () => {};
    // Shared-folder attribution reads rows the whole-index load never gave it from this tree.
    setTreeFallback({
      node: (id) => client.getNode(id),
      children: (parentId) => client.getChildren(parentId),
    });
    return () => setTreeFallback(null);
  },
  // The Photos listing is kept current from the same ops as the tree.
  remoteOp: (op) => mediaLibrary.noteRemoteOp(op),
  syncCurrent: () => mediaLibrary.noteSyncCurrent(),
  syncLost: () => mediaLibrary.noteSyncLost(),
  treeReady: () => mediaLibrary.noteTreeReady(),
});
