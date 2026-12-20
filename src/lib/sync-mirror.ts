/**
 * sync-mirror — the vault mirror as the sync client sees it: the tree on disk
 * plus the two requests the client needs for it (a snapshot page, one node).
 *
 * Kept out of sync-client.ts so that file imports nothing new from api.ts.
 */
import { ApiError, getFile, getSnapshotPageText } from './api';
import type { FileEntry, SyncNode } from './api';
import type { SyncMirror } from './sync-tree-store';
import type { VaultMirror } from './vault-mirror';
import { currentVaultMirror } from './vault-mirror-native';

/** `GET /files/{id}` row -> tree node (same projection the cached-index seed used). */
function nodeFromFile(entry: FileEntry): SyncNode {
  return {
    id: entry.id,
    name_encrypted: entry.name_encrypted,
    file_request_id: entry.file_request_id,
    sender_ephemeral_pubkey: entry.sender_ephemeral_pubkey,
    wrapped_content_key: entry.wrapped_content_key,
    parent_id: entry.parent_id ?? null,
    is_folder: entry.is_folder,
    is_uploading: entry.is_uploading,
    size_bytes: entry.size_bytes,
    mime_type: entry.mime_type ?? null,
    content_hash: null,
    version_number: entry.version_number ?? 1,
    has_thumbnail: entry.has_thumbnail ?? false,
    storage_pool_id: entry.storage_pool_id ?? null,
    is_trashed: false,
    is_starred: entry.is_starred ?? false,
    chunk_count: entry.chunk_count,
    created_at: entry.created_at,
    updated_at: entry.updated_at,
    has_preview: entry.has_preview,
    preview_format: entry.preview_format,
    preview_px: entry.preview_px,
    preview_bytes: entry.preview_bytes,
  };
}

export interface SyncMirrorRequests {
  fetchSnapshotPage: (cursor: string | null, limit: number) => Promise<string>;
  fetchFile: (id: string) => Promise<FileEntry>;
}

const apiRequests: SyncMirrorRequests = {
  fetchSnapshotPage: getSnapshotPageText,
  fetchFile: getFile,
};

/** Wrap an open mirror for the sync client. */
export function syncMirrorOver(mirror: VaultMirror, requests: SyncMirrorRequests = apiRequests): SyncMirror {
  return {
    getNode: (id) => mirror.getNode(id),
    hasNode: (id) => mirror.hasNode(id),
    putNode: (node) => mirror.putNode(node),
    deleteNodes: (ids) => mirror.deleteNodes(ids),
    setTrashed: (ids, trashed) => mirror.setTrashed(ids, trashed),
    childrenOf: (parentId) => mirror.childrenOf(parentId),
    hasMoreChildrenThan: (parentId, count) => mirror.hasMoreChildrenThan(parentId, count),
    subtreeIds: (rootIds) => mirror.subtreeIds(rootIds),
    isTrashedOrUnderTrashed: (id) => mirror.isTrashedOrUnderTrashed(id),
    trashedFolderIds: () => mirror.trashedFolderIds(),
    folderNodes: () => mirror.folderNodes(),
    nodeCount: () => mirror.nodeCount(),
    forEachNodeBatch: (batchSize, visit) => mirror.forEachNodeBatch(batchSize, visit),
    clearTree: () => mirror.clearTree(),
    invalidateTree: () => mirror.invalidateTree(),
    isClosed: () => mirror.isClosed,
    treeState: () => mirror.treeState(),
    setTreeSeq: (seq) => mirror.setTreeSeq(seq),
    beginTreeWalk: (now) => mirror.beginTreeWalk(now),
    ingestTreePage: (body) => mirror.ingestTreePage(body),
    finishTreeWalk: () => mirror.finishTreeWalk(),
    fetchSnapshotPage: requests.fetchSnapshotPage,
    fetchNode: async (id) => {
      try {
        return nodeFromFile(await requests.fetchFile(id));
      } catch (err) {
        // Gone (or in the Trash again): nothing to put back.
        if (err instanceof ApiError && err.status === 404) return null;
        throw err;
      }
    },
  };
}

/** The signed-in account's mirror for a new sync client; null when this session has none. */
export function openSyncMirror(): SyncMirror | null {
  const mirror = currentVaultMirror();
  return mirror ? syncMirrorOver(mirror) : null;
}
