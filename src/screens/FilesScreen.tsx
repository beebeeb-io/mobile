import { sharedFileKeyIsLoaded, sharedKeyOutcome, getSharedKeyResolver } from '../lib/shared-folder-keys';
import { sharedOutcomeMessage } from '../lib/preview-load-error';
import { loadFileIndex } from '../lib/file-index-loader';
import { LARGE_VAULT_ROWS } from '../lib/vault-size';
import { bottomAnchorInset } from '../components/glass/tab-bar-inset';
import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  ActivityIndicator,
  Alert,
  AppState,
  FlatList,
  Image,
  KeyboardAvoidingView,
  Modal,
  Platform,
  RefreshControl,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  TouchableOpacity,
  useWindowDimensions,
  View,
  type StyleProp,
  type TextStyle,
} from 'react-native';
import { Swipeable } from 'react-native-gesture-handler';
import { Ionicons } from '@expo/vector-icons';
import { Icon } from '../components/Icon';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { useFocusEffect, useIsFocused, useNavigation, useRoute, type CompositeNavigationProp } from '@react-navigation/native';
import { useAndroidFilesBack } from '../lib/use-android-files-back';
import type { RouteProp } from '@react-navigation/native';
import type { NativeStackNavigationProp } from '@react-navigation/native-stack';
import type { NativeBottomTabNavigationProp } from '@bottom-tabs/react-navigation';
import * as Haptics from 'expo-haptics';
import * as SecureStore from 'expo-secure-store';
import * as LocalAuthentication from 'expo-local-authentication';
import * as DocumentPicker from 'expo-document-picker';
import { lockFile, unlockFile } from '../lib/file-locks';
import { createOpenFilesEntryGuard } from '../lib/open-lock-gate';
import { lockedToastMessage } from '../lib/lock-copy';
import * as ImagePicker from 'expo-image-picker';
import * as FileSystem from 'expo-file-system/legacy';
import { gatedPlaintextWrite } from '../lib/plaintext-gate';
import { prepareExportShareCopy } from '../lib/export-share-copy';
import { plainExtension } from '../lib/export-file-name';
import * as Sharing from 'expo-sharing';
import * as MediaLibrary from 'expo-media-library/legacy';
import * as Clipboard from 'expo-clipboard';
import { fonts, radii, spacing, shadows } from '../theme';
import { useTheme } from '../lib/theme-context';
import {
  GLASS_RADII,
  GlassCapsule,
  GlassCircle,
  GlassSurface,
  SCROLL_EDGE,
  ScrollEdgeBlur,
  cssShadow,
  glassMaterial,
  modalScrim,
  useTabBarBottomInset,
} from '../components/glass';
import { UploadActivityCard } from '../components/UploadActivityCard';
// Task 1685 fix 4 — bounded queue for fire-and-forget thumbnail generation.
import { thumbnailUploadQueue } from '../lib/upload-queue';
import { useDuplicateFile } from '../lib/use-duplicate-file';
// Task 1685 fix 5 — throttled upload-progress state (≈4 Hz, stage transitions always pass).
import { UPLOAD_PROGRESS_MIN_INTERVAL_MS, createProgressThrottle } from '../lib/upload-progress-throttle';
// Task 1685 fix 6 — pre-upload dedupe: pure match/decision logic (unit-tested in upload-conflict.test.ts).
import {
  findDecryptedNameConflict,
  nextAvailableName,
  planBatchResolutions,
  type BatchConflictInput,
  type BatchDecision,
  type ConflictResolution,
} from '../lib/upload-conflict';
// Task 1685 review should-fixes 1+2 — upload loop serialization + Resume-offer rule.
import { canOfferResume } from '../lib/upload-gate';
import type { UploadStage } from '../components/UploadActivityCard';
import { useToast } from '../lib/toast-context';
import SkeletonRow from '../components/SkeletonRow';
import TrustDetailsSheet from '../components/TrustDetailsSheet';
import FolderPickerModal, { type PickerFolder } from '../components/FolderPickerModal';
import ExportProgressBanner, { type ExportProgressBannerHandle } from '../components/ExportProgressBanner';
import { ApiError, listAllFiles, listFilesPage, createFolder, deleteFile, restoreFile, renameFile, moveFile, uploadFile, friendlyError, getStorageUsage, createProofOfExistence, storageLocation, trustLocation, getUploadStatus, getApiUrl, getToken, abortUploadForFile, abandonFileUpload, getUploadResumeForFile, forgetUploadResume, trashFiles as trashFilesApi, trashFiles, resumeUploadFileId, getFile, registerUploadAbort, settleUploadSignal } from '../lib/api';
import type { UploadResumeInfo } from '../lib/api';
import { guessMimeType, fileCategory as fileCategoryFromMime } from '../lib/media';
import { ensurePhotoPermission } from '../lib/photo-permissions';
import { generateAndUploadThumbnail } from '../lib/thumbnail';
import { FileIcon } from '../components/FileIcon';
import { maybeSelfRepairThumbnailFromLocalFile } from '../lib/thumbnail-self-repair';
import { getCachedThumbnail } from '../lib/thumbnail-cache';
import { getLocalIdentifier } from '../lib/local-identifier-map';
import { knownPoolLocation, newPoolLookupState, resolvePoolLocationsShared } from '../lib/sync-storage-locations';
import type { FileEntry, StorageUsage, ProofOfExistence, SyncNode } from '../lib/api';
import { storageLocationLabel, fileStorageCountry } from '../lib/storage-regions';
import { loadFileStorageLocation } from '../lib/file-storage-location';
import { rowNameDisplay } from '../lib/row-name';
import type { FilesStackParamList, RootStackParamList, TabParamList } from '../App';
import { useCrypto } from '../lib/crypto-context';
import { decryptMetadata as decryptMetadataWithKey } from '../../modules/beebeeb-crypto';
import { isRequestUpload } from '../lib/file-request-crypto';
import { encryptedMetadataPayloadToBytes, encryptedMetadataToJson, fileMetadataPlaintext } from '../lib/encrypted-metadata';
import {
  syncDecryptedEntriesToFileProvider,
  removeFromFileProviderCache,
  signalFileProviderTrashChanged,
} from '../lib/file-provider-mount';
import { useAuth } from '../lib/auth';
import { encryptedUpload, generateFileId } from '../lib/encrypted-upload';
import { uploadReplacingOrAdding, readCurrentNameEncrypted, sealRenameFromFresh } from '../lib/replace-or-add';
import { buildAddMenuActions, NEW_FILE_ACTION_ID } from '../lib/new-document';
import { createNewDocumentFile, decryptFolderNames, previewParamsForNewDocument } from '../lib/create-new-document';
import { abandonTextFileUpload } from '../lib/text-file-save';
import NewFileSheet, { type NewFileRequest } from '../components/NewFileSheet';
import { useSync } from '../lib/sync-context';
import { useFilesSharedState, useFilesTabBarVisibility } from '../lib/files-shared-state';
import { decryptNamesInBackground } from '../lib/background-name-decrypt';
import { onFilesDeleted } from '../lib/delete-cascade';
import { itemActionOptions } from '../lib/file-action-options';
import {
  BACKUPS_PROTECTED_MESSAGE,
  BACKUPS_PROTECTED_MOVE_MESSAGE,
  isProtectedBackupsRoot,
  partitionProtectedBackupsRoot,
} from '../lib/protected-folders';
import { useProtectedBackupsRootId } from '../lib/use-protected-backups-root';
import { hideDeviceManifests, isDeviceManifest } from '../lib/hidden-system-files';
import { loadNameCache, scheduleSaveNameCache, type NameCache } from '../lib/name-cache';
import { accountEpoch } from '../lib/account-epoch';
import { recordRuntimeTrace } from '../lib/runtime-trace';
import { beginJsWorkPhase } from '../lib/js-event-loop-monitor';
import { createManualUploadTrace } from '../lib/manual-upload-trace';
import { reconcileCompletedUploadRows } from '../lib/upload-complete';
import { offlineManager, type OfflineStatus } from '../lib/offline-manager';
import NetInfo from '@react-native-community/netinfo';
import {
  computeFreshnessLine,
  onDriveRefreshRequest,
  shouldRunFreshnessRefresh,
  FOREGROUND_MIN_BACKGROUND_MS,
} from '../lib/drive-freshness';
import type { ConnectionStatus } from '../lib/sync-client';
import { useOfflineVersion } from '../lib/use-offline';
import { cacheUploadedPreview, decryptToTempFile, invalidatePreviewCache } from '../lib/native-decrypt';
import { extensionForRaw } from '../lib/raw-format';
import { fileCategory as previewFileCategory } from '../lib/file-category';
import { BBActionSheet, type ActionSheetRow, type ActionSheetFileHeader } from '../components/BBActionSheet';
import { MenuView, type MenuAction, type NativeActionEvent } from '@react-native-menu/menu';
import { useBackup } from '../lib/backup-context';
import type { SearchIndexEntry, SearchResult } from '../lib/search-index';
import { donateSiriShortcut } from '../lib/siri-shortcuts';
import { perfMark } from '../lib/perf-mark';
import { loadCachedFileIndex, type CachedFileIndex } from '../lib/file-index-cache';
import { formatBytes as formatSize } from '../lib/format';
import { useAccountState } from '../lib/account-state-context';
import {
  READ_ONLY_TITLE,
  isAccountRefusalCode,
  lapsedBannerText,
  trialEndedBannerText,
  readOnlyUploadMessage,
  requestAccountStateRefresh,
} from '../lib/account-state';
import {
  appendFolderToBreadcrumbStack,
  buildFolderRouteParams,
  filterSelfChildEntries,
  folderCacheKey,
  loadFolderWithCachedRows,
  shouldApplyFilesForFolderToVisibleRows,
  shouldApplyFolderRequestToVisibleState,
  type BreadcrumbEntry,
} from '../lib/folder-navigation';
import {
  SEARCH_FILTER_KINDS,
  countMatchesElsewhere,
  matchesSearchFilterKind,
  mergeRankedSearchResults,
  splitForHighlight,
  type SearchFilterKind,
} from '../lib/search-filter';
import { computeSearchStackBottomPadding, useKeyboardLayoutAnimation } from '../lib/useKeyboardLayoutAnimation';
import { moveToTrashWithUndo } from '../lib/trash-with-undo';
import {
  hideOptimisticallyTrashed,
  revealConfirmedOptimisticTrash,
  revealOptimisticallyTrashed,
  useOptimisticallyTrashedIds,
} from '../lib/trash-optimistic';
import {
  adjustTrashCount,
  notifyTrashChanged,
  projectVisibleTopLevelTrashItems,
  refreshTrashCount,
  setTrashCounter,
  shouldShowTrashRow,
  trashRowLabel,
  useTrashCount,
} from '../lib/trash-count';
import { fileRowSwipeHitSlop } from '../lib/file-row-swipe';

// Tracks the currently open Swipeable so we can close it when another opens.
let _openSwipeable: Swipeable | null = null;

// 1357 — a fallback height for the bottom search bar's one frame before its
// own onLayout has measured it (same class as `SCROLL_EDGE.chromeFallback`'s
// job for `headerHeight`), not canvas-sourced (see DEVIATIONS.md "Phase 5").
// 1338b's stack had a filter row + hint + input pill to size for; Guus's
// layout ruling moved the filters (and the hint that rides with them) to the
// TOP of the content area (folded into `headerHeight`), so this bar is now
// one row — search icon + input + Cancel — plus the bottom safe-area inset,
// a much shorter estimate than the old 168. Once measured, the real height
// always wins; this only matters for that first frame.
const SEARCH_BAR_FALLBACK_HEIGHT = 70;

// 1394 — the FAB no longer sits at a bare `bottom: 16` (that only worked
// because the in-flow GlassTabBar already excluded itself from the screen's
// own height). It now floats `FAB_BOTTOM_GAP` above the shared
// `useTabBarBottomInset()` value. `LIST_BOTTOM_CLEARANCE` is the same "clear
// the FAB" budget the pre-1394 `80 + insets.bottom` gave the list, kept as
// its own named constant and added on TOP of the tab-bar inset (which is the
// genuinely new space the overlay bar no longer reserves for us).
const FAB_BOTTOM_GAP = 16;
const FAB_SIZE = 56;
const LIST_BOTTOM_CLEARANCE = FAB_BOTTOM_GAP + FAB_SIZE + 16;
/** UploadActivityCard rests just above the FAB, not touching it. */
const UPLOAD_CARD_GAP_ABOVE_FAB = 8;
/** Task 1685 fix 6 — upper bound on waiting for the folder's decrypted names before the dedupe check. */
const FOLDER_NAMES_HYDRATION_WAIT_MS = 2_000;

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

/** Format an ISO date string into a relative or short date. */
function formatDate(iso: string | null | undefined): string {
  if (!iso) return 'just now';
  const date = new Date(iso);
  if (isNaN(date.getTime())) return 'just now';
  const now = new Date();
  const diffMs = now.getTime() - date.getTime();
  const diffMins = Math.floor(diffMs / 60000);

  if (diffMins < 1) return 'just now';
  if (diffMins < 60) return `${diffMins}m ago`;
  const diffHours = Math.floor(diffMins / 60);
  if (diffHours < 24) return `${diffHours}h ago`;
  const diffDays = Math.floor(diffHours / 24);
  if (diffDays < 7) return `${diffDays}d ago`;

  // Older than a week — show short date
  const month = date.toLocaleString('en', { month: 'short' });
  const day = date.getDate();
  const year = date.getFullYear();
  if (year === now.getFullYear()) return `${month} ${day}`;
  return `${month} ${day}, ${year}`;
}

async function copyPhotoAssetToUploadCache(sourceUri: string, fileId: string, name: string): Promise<string> {
  if (!FileSystem.cacheDirectory) return sourceUri;
  const safeName = name.replace(/[^a-zA-Z0-9._()-]/g, '_');
  const targetUri = `${FileSystem.cacheDirectory}upload-${fileId}-${safeName || 'photo.jpg'}`;
  await FileSystem.deleteAsync(targetUri, { idempotent: true }).catch(() => {});
  // Task 1593 round 3 — plaintext writer, gated by the sign-out purge.
  await gatedPlaintextWrite('upload copy', targetUri, FileSystem, () =>
    FileSystem.copyAsync({ from: sourceUri, to: targetUri }),
  );
  return targetUri;
}

/** Task 1593 — delete the upload-* copy (never the picker's own source file). */
async function discardUploadCacheCopy(copyUri: string, sourceUri: string): Promise<void> {
  if (copyUri === sourceUri) return;
  await FileSystem.deleteAsync(copyUri, { idempotent: true }).catch(() => {});
}

async function cacheRawUploadedPreview(
  fileId: string,
  name: string,
  mimeType: string | null | undefined,
  sourceUri: string,
  sizeBytes: number | null | undefined,
): Promise<boolean> {
  const startedAt = Date.now();
  try {
    const cached = await cacheUploadedPreview(fileId, extensionForRaw(name), sourceUri, sizeBytes);
    recordRuntimeTrace('preview.upload_source.seed', {
      fileId,
      outcome: cached ? 'cached' : 'skipped',
      elapsedMs: Date.now() - startedAt,
      sizeBytes: sizeBytes ?? null,
    });
    return cached;
  } catch (err) {
    recordRuntimeTrace('preview.upload_source.seed', {
      fileId,
      outcome: 'failed',
      elapsedMs: Date.now() - startedAt,
      errorName: err instanceof Error ? err.name : typeof err,
      message: err instanceof Error ? err.message : String(err),
      sizeBytes: sizeBytes ?? null,
    });
    return false;
  }
}

function queueRawUploadedPreview(
  fileId: string,
  name: string,
  mimeType: string | null | undefined,
  sourceUri: string,
  sizeBytes: number | null | undefined,
): Promise<boolean> {
  if (previewFileCategory(mimeType ?? undefined, name) !== 'raw') return Promise.resolve(false);
  // Share the upload-side bounded queue with thumbnail work so a large RAW batch
  // cannot start unbounded post-upload plaintext copies.
  return thumbnailUploadQueue.run(() => cacheRawUploadedPreview(fileId, name, mimeType, sourceUri, sizeBytes));
}

/**
 * Fallback display name for an encrypted filename when crypto is unavailable.
 * Returns a friendly label for JSON-encrypted names instead of raw ciphertext.
 */
function displayName(entry: FileEntry): string {
  const raw = entry.name_encrypted;
  if (!raw) return entry.is_folder ? 'Untitled folder' : 'Untitled file';
  if (raw.startsWith('{')) return '';
  if (raw.length > 32) return raw.slice(0, 24) + '...';
  return raw;
}


function toSearchIndexEntry(file: FileEntry, name: string, parent: string | null): SearchIndexEntry {
  return {
    name,
    path: name,
    type: file.is_folder ? 'folder' : (file.mime_type ?? ''),
    size: file.size_bytes ?? 0,
    parent,
    starred: false,
    created: file.created_at,
    modified: file.updated_at,
    tags: [],
  };
}

function searchResultToFileEntry(result: SearchResult): FileEntry {
  const isFolder = result.entry.type === 'folder';
  return {
    id: result.id,
    name_encrypted: result.entry.name,
    mime_type: isFolder ? null : (result.entry.type || null),
    size_bytes: result.entry.size,
    is_folder: isFolder,
    parent_id: result.entry.parent,
    chunk_count: 0,
    created_at: result.entry.created,
    updated_at: result.entry.modified,
  };
}

function parseDecryptedMetadata(plaintext: string): { name: string; mimeType: string | null } {
  try {
    const metadata = JSON.parse(plaintext) as { name?: unknown; mime_type?: unknown };
    if (metadata && typeof metadata === 'object' && typeof metadata.name === 'string') {
      const name = metadata.name.trim();
      if (name) {
        return {
          name,
          mimeType: typeof metadata.mime_type === 'string' ? metadata.mime_type : null,
        };
      }
    }
  } catch {
    // Legacy metadata format: plaintext is the bare filename.
  }
  return { name: plaintext || 'Encrypted file', mimeType: null };
}

// 0777 — map a row-action label to its leading icon for the BBActionSheet.
function rowActionIcon(label: string): React.ComponentProps<typeof Ionicons>['name'] {
  switch (label) {
    case 'Rename': return 'pencil-outline';
    case 'Preview': return 'eye-outline';
    case 'Open': return 'folder-open-outline';
    case 'Share': return 'link-outline';
    case 'Save to Files': return 'download-outline';
    case 'Save to Photos': return 'images-outline';
    case 'Duplicate': return 'copy-outline';
    case 'Move to...': return 'folder-outline';
    case 'Make available offline':
    case 'Remove offline': return 'arrow-down-circle-outline';
    case 'Create proof': return 'shield-checkmark-outline';
    case 'Lock file': return 'lock-closed-outline';
    case 'Unlock file': return 'lock-open-outline';
    case 'Pin to top':
    case 'Unpin': return 'pin-outline';
    case 'Move to Trash':
    case 'Delete': return 'trash-outline';
    case 'Details': return 'information-circle-outline';
    default: return 'ellipsis-horizontal';
  }
}

// 1104 — stable testID for a row-action so Maestro/E2E can tap it by id
// (RN testID → iOS accessibilityIdentifier). Toggle labels collapse to one
// stable id (offline/lock/pin/delete/preview) so a flow doesn't depend on the
// current toggle state.
function sheetActionTestId(label: string): string {
  switch (label) {
    case 'Rename': return 'sheet-action-rename';
    case 'Preview':
    case 'Open': return 'sheet-action-preview';
    case 'Share': return 'sheet-action-share';
    case 'Save to Files': return 'sheet-action-save-files';
    case 'Save to Photos': return 'sheet-action-save-photos';
    case 'Move to...': return 'sheet-action-move';
    case 'Make available offline':
    case 'Remove offline': return 'sheet-action-offline';
    case 'Create proof': return 'sheet-action-proof';
    case 'Lock file':
    case 'Unlock file': return 'sheet-action-lock';
    case 'Pin to top':
    case 'Unpin': return 'sheet-action-pin';
    case 'Move to Trash':
    case 'Delete': return 'sheet-action-delete';
    case 'Details': return 'sheet-action-details';
    default:
      return `sheet-action-${label.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '')}`;
  }
}

/**
 * Project a SyncNode (CRDT tree node) onto the FileEntry shape the rest of
 * the screen consumes. Both shapes already share most fields — this is a
 * narrowing pick so we can swap data sources without changing the UI.
 */
function syncNodeToFileEntry(node: SyncNode): FileEntry {
  return {
    id: node.id,
    name_encrypted: node.name_encrypted,
    file_request_id: node.file_request_id,
    sender_ephemeral_pubkey: node.sender_ephemeral_pubkey,
    wrapped_content_key: node.wrapped_content_key,
    mime_type: node.mime_type,
    size_bytes: node.size_bytes,
    is_folder: node.is_folder,
    is_uploading: node.is_uploading,
    chunk_count: node.chunk_count ?? 1,
    created_at: node.created_at,
    updated_at: node.updated_at,
    storage_pool_id: node.storage_pool_id,
    parent_id: node.parent_id,
    has_thumbnail: node.has_thumbnail,
    is_starred: node.is_starred,
  };
}

function uniqueFileEntries(entries: FileEntry[]): FileEntry[] {
  const seen = new Set<string>();
  const unique: FileEntry[] = [];
  for (const entry of entries) {
    if (seen.has(entry.id)) continue;
    seen.add(entry.id);
    unique.push(entry);
  }
  return unique;
}

function upsertFileEntry(entries: FileEntry[], entry: FileEntry): FileEntry[] {
  return [entry, ...entries.filter((current) => current.id !== entry.id)];
}

function filesForFolderFromIndex(index: CachedFileIndex, parentId: string | null): FileEntry[] {
  return filterSelfChildEntries(
    index.files.filter((entry) => (entry.parent_id ?? null) === parentId),
    parentId,
  );
}

/** Determine a file type category from the mime type. */
function fileCategory(entry: FileEntry): 'folder' | 'image' | 'pdf' | 'audio' | 'video' | 'doc' | 'file' {
  return fileCategoryFromMime(entry.mime_type, entry.is_folder);
}

// ---------------------------------------------------------------------------
// Duplicate-file conflict helpers
// ---------------------------------------------------------------------------

/**
 * Return a unique filename by appending (1), (2), … until there's no
 * collision with `existingNames` (lowercased names of files in the folder).
 * Task 1685: delegates to the shared, unit-tested implementation in
 * upload-conflict.ts so screen and planner can never drift apart.
 */
function getUniqueMobileName(name: string, existingNames: ReadonlySet<string>): string {
  return nextAvailableName(name, existingNames);
}

type ConflictChoice =
  | { action: 'overwrite'; existingId: string }
  | { action: 'keep-both'; finalName: string }
  | { action: 'cancel' };

/**
 * Show a native Alert dialog asking the user what to do when a filename
 * already exists in the current folder.
 * Returns a Promise that resolves with the user's choice.
 *
 * Task 1685: the button is now "Overwrite" (it stores the incoming file as a
 * NEW VERSION of the existing row — the vault is versioned, nothing is
 * destroyed), and the silent auto-version shortcut this prompt used to skip
 * is gone: every single-file conflict asks.
 */
function promptFileConflict(
  filename: string,
  existingId: string,
  uniqueName: string,
): Promise<ConflictChoice> {
  return new Promise((resolve) => {
    Alert.alert(
      `"${filename}" already exists`,
      'Overwrite stores the new file as a new version of the existing one. Keep both stores it under a new name.',
      [
        {
          text: 'Overwrite',
          onPress: () => resolve({ action: 'overwrite', existingId }),
        },
        {
          text: 'Keep both',
          onPress: () => resolve({ action: 'keep-both', finalName: uniqueName }),
        },
        {
          text: 'Cancel',
          style: 'cancel',
          onPress: () => resolve({ action: 'cancel' }),
        },
      ],
    );
  });
}

// Task 1685 fix 6 — batch conflict prompt. Per-file decisions, with an
// "apply to the remaining conflicts" shortcut so a re-upload after a crash
// (where EVERYTHING conflicts) is two taps, not 64.
type BatchConflictChoice = 'overwrite' | 'skip' | 'keep-both' | 'overwrite-rest' | 'skip-rest' | 'cancel';

interface BatchConflictPromptInfo {
  incomingName: string;
  incomingSizeBytes: number | null;
  existingName: string;
  existingSizeBytes: number | null;
}

function sizeLine(incoming: number | null, existing: number | null): string {
  if (incoming != null && existing != null && incoming !== existing) {
    return ` The existing one is ${formatSize(existing)}; the new one is ${formatSize(incoming)}.`;
  }
  return '';
}

function promptBatchConflict(conflict: BatchConflictPromptInfo, remainingAfterThis: number): Promise<BatchConflictChoice> {
  return new Promise((resolve) => {
    const buttons: Array<{ text: string; style?: 'cancel' | 'default' | 'destructive'; onPress: () => void }> = [
      { text: 'Overwrite', onPress: () => resolve('overwrite') },
      { text: 'Keep both', onPress: () => resolve('keep-both') },
      { text: 'Skip', onPress: () => resolve('skip') },
    ];
    if (remainingAfterThis > 0) {
      const total = remainingAfterThis + 1;
      buttons.push({ text: `Overwrite all ${total}`, onPress: () => resolve('overwrite-rest') });
      buttons.push({ text: `Skip all ${total}`, onPress: () => resolve('skip-rest') });
    }
    buttons.push({ text: 'Cancel upload', style: 'cancel', onPress: () => resolve('cancel') });
    Alert.alert(
      `"${conflict.incomingName}" already exists`,
      `This folder already has "${conflict.existingName}".${sizeLine(conflict.incomingSizeBytes, conflict.existingSizeBytes)} Overwrite adds the new file as a new version of it; Skip leaves it out of this upload; Keep both stores it under a new name.`,
      buttons,
    );
  });
}

// ---------------------------------------------------------------------------
// Offline files
// ---------------------------------------------------------------------------

// Offline files + folders are owned by the process-wide `offlineManager`
// (src/lib/offline-manager.ts) — download queue, byte progress, manifest.

// ---------------------------------------------------------------------------
// Offline status indicator (0793) — queued → downloading N% → available
// ---------------------------------------------------------------------------

const OfflineIndicator = React.memo(function OfflineIndicator({
  status,
  variant = 'row',
}: {
  status?: OfflineStatus;
  variant?: 'row' | 'grid';
}) {
  const { colors: c } = useTheme();
  if (!status) return null;
  const iconSize = variant === 'grid' ? 11 : 18;

  if (status.state === 'available') {
    return (
      <Ionicons
        name="arrow-down-circle"
        size={iconSize}
        color={c.amberDeep}
        style={variant === 'grid' ? styles.offlineBadge : styles.offlineIndicator}
        accessibilityLabel="Available offline"
      />
    );
  }
  if (status.state === 'error') {
    return (
      <Ionicons
        name="alert-circle"
        size={iconSize}
        color={c.red}
        style={variant === 'grid' ? styles.offlineBadge : styles.offlineIndicator}
        accessibilityLabel="Offline download failed"
      />
    );
  }
  // queued | downloading
  const pct = Math.round((status.progress ?? 0) * 100);
  if (variant === 'grid') {
    return <ActivityIndicator size="small" color={c.amber} style={styles.offlineBadge} />;
  }
  return (
    <View
      style={styles.offlineIndicator}
      accessibilityLabel={status.state === 'queued' ? 'Queued for offline' : `Downloading, ${pct} percent`}
    >
      <ActivityIndicator size="small" color={c.amber} />
      {status.state === 'downloading' && (
        <Text style={[styles.offlinePct, { color: c.amberDeep }]}>{pct}%</Text>
      )}
    </View>
  );
});


// ---------------------------------------------------------------------------
// Breadcrumb item
// ---------------------------------------------------------------------------

/**
 * 1338b — amber match highlight for a search result row/card. The amber
 * COLOUR wraps only the matched substring; the `search-match` testID sits on
 * the outer name text (see the on-device note inline below for why). Names
 * that don't contain the query (e.g. a vault-index path/tag match) render
 * plain — `splitForHighlight` returns null and this falls back to the bare
 * name, with no `search-match` id at all.
 */
function HighlightedName({
  name,
  query,
  style,
  matchColor,
  numberOfLines,
}: {
  name: string;
  query: string | undefined;
  style: StyleProp<TextStyle>;
  matchColor: string;
  numberOfLines?: number;
}) {
  const split = query ? splitForHighlight(name, query) : null;
  if (!split) {
    return (
      <Text style={style} numberOfLines={numberOfLines}>
        {name}
      </Text>
    );
  }
  // A nested <Text> inside another <Text> renders as ONE flattened native
  // text view on iOS (there is no separate accessibility node for the inline
  // span), so a `testID` on the inner span is not independently queryable by
  // Maestro — confirmed on-device (assertVisible found nothing even though
  // the amber colour range rendered correctly). `search-match` goes on the
  // OUTER text node instead, only for rows that actually have a highlight;
  // the amber colour range itself is unaffected and still wraps ONLY the
  // matched substring.
  return (
    <Text testID="search-match" style={style} numberOfLines={numberOfLines}>
      {split.before}
      <Text style={{ color: matchColor, fontWeight: '700' }}>{split.match}</Text>
      {split.after}
    </Text>
  );
}

// ---------------------------------------------------------------------------
// File row item (memoized to prevent unnecessary re-renders in FlatList)
// ---------------------------------------------------------------------------

interface FileRowItemProps {
  item: FileEntry;
  decryptedName: string | undefined;
  /** Task 1592 — the batch decrypt could not decrypt this row's name. */
  nameUnavailable?: boolean;
  onPress: (item: FileEntry) => void;
  onLongPress: (item: FileEntry) => void;
  onShare: (item: FileEntry) => void;
  onDelete: (item: FileEntry) => void;
  onTrustPress: (item: FileEntry) => void;
  selectMode: boolean;
  isSelected: boolean;
  onToggleSelect: (item: FileEntry) => void;
  sortOrder: SortOrder;
  offlineStatus: OfflineStatus | undefined;
  hasProof: boolean;
  isShared: boolean;
  isLocked: boolean;
  // Flow iOS-core issue 3 — false until the lock list has been read; the
  // thumbnail stays hidden (fail closed) until then.
  lockStateReady: boolean;
  // 1338 step a — set only while showing search results (search-result-<id>);
  // undefined during normal browsing, so this row's testID is unchanged then.
  testID?: string;
  // 1338b — the trimmed search query while showing search results; undefined
  // during normal browsing, so the name renders exactly as before then.
  highlightQuery?: string;
}

const FileRowItem = React.memo(function FileRowItem({
  item,
  decryptedName,
  nameUnavailable = false,
  onPress,
  onLongPress,
  onShare,
  onDelete,
  onTrustPress,
  selectMode,
  isSelected,
  onToggleSelect,
  sortOrder,
  offlineStatus,
  hasProof,
  isShared,
  isLocked,
  lockStateReady,
  testID,
  highlightQuery,
}: FileRowItemProps) {
  const { colors: c } = useTheme();
  const { fontScale } = useWindowDimensions();
  const accessibilityLayout = fontScale >= 1.3;
  const swipeableRef = useRef<Swipeable>(null);
  // The root Backups folder is a system folder: no swipe-to-trash.
  const isProtectedRoot = useProtectedBackupsRootId() === item.id.toLowerCase();
  const category = fileCategory(item);
  const [sharedLabel, setSharedLabel] = useState<string | null>(null);
  useEffect(() => {
    let current = true;
    setSharedLabel(null);
    if (nameUnavailable) void getSharedKeyResolver()?.originLabel(item.id).then(label => { if (current) setSharedLabel(label); });
    return () => { current = false; };
  }, [item.id, nameUnavailable]);
  // Task 1592 — pending → placeholder bar; failed → settled words (never an
  // endless placeholder); otherwise the name.
  const nameDisplay = rowNameDisplay({
    decryptedName,
    fallbackName: displayName(item),
    nameEncrypted: item.name_encrypted,
    isFolder: item.is_folder,
    nameUnavailable,
  });
  const isEncryptedFallback = nameDisplay.kind === 'pending';
  const nameText = nameDisplay.kind === 'pending' ? '' : nameDisplay.text;
  const isPendingUpload = !item.is_folder && item.is_uploading === true;

  const handleSwipeOpen = useCallback((_dir: 'left' | 'right', swipeable: Swipeable) => {
    if (_openSwipeable && _openSwipeable !== swipeable) {
      _openSwipeable.close();
    }
    _openSwipeable = swipeable;
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Medium);
  }, []);

  const handleSwipeClose = useCallback(() => {
    if (_openSwipeable === swipeableRef.current) {
      _openSwipeable = null;
    }
  }, []);

  // Right side (revealed by swiping right-to-left) is the destructive
  // Trash action; left side (swiping left-to-right) is the constructive
  // Share action — matches iOS Mail / Files conventions and the runbook.
  const renderRightActions = useCallback(() => (
    <View style={styles.swipeActions}>
      <TouchableOpacity
        style={[styles.swipeAction, accessibilityLayout && { width: Math.ceil(72 * Math.min(fontScale, 1.5)) }, { backgroundColor: c.red }]}
        activeOpacity={0.8}
        onPress={() => {
          swipeableRef.current?.close();
          onDelete(item);
        }}
        accessibilityRole="button"
        accessibilityLabel={`Move ${nameText} to trash`}
      >
        <Icon name="trash" size={20} color="#fff" />
        <Text style={styles.swipeActionLabel}>Trash</Text>
      </TouchableOpacity>
    </View>
  ), [accessibilityLayout, c.red, fontScale, item, onDelete, nameText]);

  const renderLeftActions = useCallback(() => (
    <View style={styles.swipeActions}>
      <TouchableOpacity
        style={[styles.swipeAction, accessibilityLayout && { width: Math.ceil(72 * Math.min(fontScale, 1.5)) }, { backgroundColor: c.amber }]}
        activeOpacity={0.8}
        onPress={() => {
          swipeableRef.current?.close();
          onShare(item);
        }}
        accessibilityRole="button"
        accessibilityLabel={`Share ${nameText}`}
      >
        <Icon name="share" size={20} color="#fff" />
        <Text style={styles.swipeActionLabel}>Share</Text>
      </TouchableOpacity>
    </View>
  ), [accessibilityLayout, c.amber, fontScale, item, onShare, nameText]);

  const rowContent = (
    <TouchableOpacity
      testID={testID}
      style={[
        styles.fileRow,
        accessibilityLayout && { minHeight: Math.ceil(24 + 42 * fontScale), alignItems: 'flex-start' },
        { borderBottomColor: c.line, backgroundColor: c.paper },
      ]}
      activeOpacity={0.6}
      onPress={() => selectMode ? onToggleSelect(item) : onPress(item)}
      onLongPress={selectMode ? undefined : () => onLongPress(item)}
      delayLongPress={400}
      accessibilityLabel={selectMode ? `${isSelected ? 'Deselect' : 'Select'} ${nameText}` : `${nameText}${isPendingUpload ? ', upload pending' : ''}`}
      accessibilityRole="button"
      accessibilityState={selectMode ? { selected: isSelected } : undefined}
    >
      {selectMode && (
        <View style={[
          styles.checkbox,
          { borderColor: isSelected ? c.amber : c.line2 },
          isSelected && { backgroundColor: c.amber },
        ]}>
          {isSelected && <Icon name="check" size={13} color="#fff" />}
        </View>
      )}
      <FileIcon category={category} fileId={item.id} hasThumbnail={item.has_thumbnail} locked={isLocked} lockStateReady={lockStateReady} />
      <View style={styles.fileInfo}>
        <View style={styles.fileNameRow}>
          {isEncryptedFallback ? (
            <View style={{ height: 14, width: 100 + (item.id.charCodeAt(0) % 100), borderRadius: 4, backgroundColor: c.line }} />
          ) : (
            <HighlightedName
              name={nameText}
              query={highlightQuery}
              style={[styles.fileName, { color: nameDisplay.kind === 'unavailable' ? c.ink3 : c.ink }, nameDisplay.kind === 'unavailable' && styles.nameUnavailable]}
              matchColor={c.amberDeep}
              numberOfLines={accessibilityLayout ? undefined : 2}
            />
          )}
          {isShared && (
            <Ionicons
              name="people-outline"
              size={12}
              color={c.ink3}
              style={styles.sharedBadge}
              accessibilityLabel="Shared folder"
            />
          )}
          {hasProof && (
            <Ionicons
              name="shield-checkmark"
              size={11}
              color={c.amberDeep}
              style={styles.proofBadge}
              accessibilityLabel="Proof of existence"
            />
          )}
          {isLocked && (
            <Icon
              name="lock"
              size={11}
              color={c.ink3}
              style={styles.lockedBadge}
            />
          )}
        </View>
        <Text style={[styles.fileMeta, { color: c.ink3 }]}>
          {(() => {
            const loc = storageLocation(item.storage_pool_id);
            const locSuffix = loc.shortCode ? `  ·  ${loc.shortCode}` : '';
            // A v2 upload row's initial name is temporarily sealed under its
            // client id. Describe that expected state before shared fallback
            // can turn the transient mismatch into "Can't open" copy.
            if (isPendingUpload) return `Upload pending  ·  ${formatSize(item.size_bytes)}  ·  started ${formatDate(item.created_at)}${locSuffix}`;
            const sharedMessage = sharedOutcomeMessage(sharedKeyOutcome(item.id), sharedLabel);
            if (sharedMessage) return sharedMessage;
            if (item.is_folder) return `${formatDate(item.updated_at)}${locSuffix}`;
            if (sortOrder === 'size-desc' || sortOrder === 'size-asc') return `${formatSize(item.size_bytes)}${locSuffix}`;
            return `${formatSize(item.size_bytes)}  ·  ${formatDate(item.updated_at)}${locSuffix}`;
          })()}
        </Text>
        {!item.is_folder && (
          <Text style={[styles.cryptoMeta, { color: c.ink4 }]} numberOfLines={accessibilityLayout ? undefined : 1}>
            {isPendingUpload
              ? 'Waiting for encrypted chunks'
              : `AES-256-GCM · ${storageLocationLabel(fileStorageCountry(item))}`}
          </Text>
        )}
      </View>
      {!selectMode && <OfflineIndicator status={offlineStatus} variant="row" />}
      {!selectMode && !item.is_folder && !isPendingUpload && (
        <TouchableOpacity
          onPress={() => onTrustPress(item)}
          hitSlop={{ top: 8, right: 8, bottom: 8, left: 8 }}
          style={styles.trustLock}
          accessibilityRole="button"
          accessibilityLabel={`Encryption details for ${nameText}`}
        >
          <Icon name="lock" size={13} color={c.amberDeep} />
        </TouchableOpacity>
      )}
      {!selectMode && (
        <TouchableOpacity
          onPress={() => onLongPress(item)}
          hitSlop={{ top: 10, right: 6, bottom: 10, left: 10 }}
          style={styles.moreButton}
          accessibilityRole="button"
          accessibilityLabel={`Actions for ${nameText}`}
          // Maestro/E2E cannot target this by accessibilityLabel — on this app only
          // testID (→ iOS accessibilityIdentifier) matches reliably (see 1284, filed as 1206). Without
          // it, every flow that opens a row menu is stuck with brittle coordinate taps.
          // Keyed by file id so sibling rows are unambiguous.
          testID={`file-row-actions-${item.id}`}
        >
          <Ionicons name="ellipsis-horizontal" size={18} color={c.ink3} />
        </TouchableOpacity>
      )}
    </TouchableOpacity>
  );

  if (selectMode) return rowContent;

  return (
    <Swipeable
      ref={swipeableRef}
      hitSlop={fileRowSwipeHitSlop(Platform.OS)}
      renderLeftActions={renderLeftActions}
      renderRightActions={isProtectedRoot ? undefined : renderRightActions}
      onSwipeableOpen={handleSwipeOpen}
      onSwipeableClose={handleSwipeClose}
      overshootLeft={false}
      overshootRight={false}
      leftThreshold={40}
      rightThreshold={40}
    >
      {rowContent}
    </Swipeable>
  );
});

// ---------------------------------------------------------------------------
// File grid item (memoized)
// ---------------------------------------------------------------------------

interface FileGridItemProps {
  item: FileEntry;
  decryptedName: string | undefined;
  /** Task 1592 — the batch decrypt could not decrypt this row's name. */
  nameUnavailable?: boolean;
  onPress: (item: FileEntry) => void;
  onLongPress: (item: FileEntry) => void;
  onTrustPress: (item: FileEntry) => void;
  selectMode: boolean;
  isSelected: boolean;
  onToggleSelect: (item: FileEntry) => void;
  sortOrder: SortOrder;
  cardWidth: number;
  offlineStatus: OfflineStatus | undefined;
  hasProof: boolean;
  isShared: boolean;
  isLocked: boolean;
  // Flow iOS-core issue 3 — false until the lock list has been read; the
  // thumbnail stays hidden (fail closed) until then.
  lockStateReady: boolean;
  // 1338 step a — set only while showing search results (search-result-<id>);
  // undefined during normal browsing, so this card's testID is unchanged then.
  testID?: string;
  // 1338b — the trimmed search query while showing search results; undefined
  // during normal browsing, so the name renders exactly as before then.
  highlightQuery?: string;
}

const FileGridItem = React.memo(function FileGridItem({
  item,
  decryptedName,
  nameUnavailable = false,
  onPress,
  onLongPress,
  onTrustPress,
  selectMode,
  isSelected,
  onToggleSelect,
  sortOrder,
  cardWidth,
  offlineStatus,
  hasProof,
  isShared,
  isLocked,
  lockStateReady,
  testID,
  highlightQuery,
}: FileGridItemProps) {
  const { colors: c } = useTheme();
  const { fontScale } = useWindowDimensions();
  const accessibilityLayout = fontScale >= 1.3;
  const category = fileCategory(item);
  const [sharedLabel, setSharedLabel] = useState<string | null>(null);
  useEffect(() => {
    let current = true;
    setSharedLabel(null);
    if (nameUnavailable) void getSharedKeyResolver()?.originLabel(item.id).then(label => { if (current) setSharedLabel(label); });
    return () => { current = false; };
  }, [item.id, nameUnavailable]);
  // Task 1592 — pending → placeholder bar; failed → settled words (never an
  // endless placeholder); otherwise the name.
  const nameDisplay = rowNameDisplay({
    decryptedName,
    fallbackName: displayName(item),
    nameEncrypted: item.name_encrypted,
    isFolder: item.is_folder,
    nameUnavailable,
  });
  const isEncryptedFallback = nameDisplay.kind === 'pending';
  const nameText = nameDisplay.kind === 'pending' ? '' : nameDisplay.text;
  const isFolder = item.is_folder;
  const isPendingUpload = !isFolder && item.is_uploading === true;

  const loc = storageLocation(item.storage_pool_id);
  const locSuffix = loc.shortCode ? ` · ${loc.shortCode}` : '';
  const metaText = isPendingUpload
    ? `Upload pending · ${formatSize(item.size_bytes)}${locSuffix}`
    : sharedOutcomeMessage(sharedKeyOutcome(item.id), sharedLabel) ?? (isFolder
      ? `${formatDate(item.updated_at)}${locSuffix}`
      : (sortOrder === 'size-desc' || sortOrder === 'size-asc')
        ? `${formatSize(item.size_bytes)}${locSuffix}`
        : `${formatSize(item.size_bytes)} · ${formatDate(item.updated_at)}${locSuffix}`);

  return (
    <TouchableOpacity
      testID={testID}
      style={[
        styles.gridCard,
        accessibilityLayout && { minHeight: Math.ceil(130 * Math.min(fontScale, 1.7)) },
        {
          width: cardWidth,
          backgroundColor: isFolder ? c.amberBg : c.paper,
          borderColor: isSelected ? c.amber : c.line,
          borderWidth: isSelected ? 2 : StyleSheet.hairlineWidth,
        },
        shadows.sm,
      ]}
      activeOpacity={0.7}
      onPress={() => selectMode ? onToggleSelect(item) : onPress(item)}
      onLongPress={selectMode ? undefined : () => onLongPress(item)}
      delayLongPress={400}
      accessibilityLabel={selectMode ? `${isSelected ? 'Deselect' : 'Select'} ${nameText}` : `${nameText}${isPendingUpload ? ', upload pending' : ''}`}
      accessibilityRole="button"
      accessibilityState={selectMode ? { selected: isSelected } : undefined}
    >
      {selectMode && (
        <View style={[
          styles.gridCheckbox,
          { borderColor: isSelected ? c.amber : c.line2, backgroundColor: isSelected ? c.amber : c.paper },
        ]}>
          {isSelected && <Icon name="check" size={12} color="#fff" />}
        </View>
      )}
      <View style={styles.gridIconWrap}>
        <FileIcon category={category} size={isFolder ? 56 : 48} fileId={item.id} hasThumbnail={item.has_thumbnail} locked={isLocked} lockStateReady={lockStateReady} />
      </View>
      <View style={styles.gridTextWrap}>
        <View style={styles.gridNameRow}>
          {isEncryptedFallback ? (
            <View style={{ height: 12, width: 60 + (item.id.charCodeAt(0) % 40), borderRadius: 3, backgroundColor: c.line }} />
          ) : (
            <HighlightedName
              name={nameText}
              query={highlightQuery}
              style={[styles.gridName, { color: nameDisplay.kind === 'unavailable' ? c.ink3 : c.ink }, nameDisplay.kind === 'unavailable' && styles.nameUnavailable]}
              matchColor={c.amberDeep}
              numberOfLines={accessibilityLayout ? undefined : 2}
            />
          )}
          {isShared && (
            <Ionicons
              name="people-outline"
              size={11}
              color={c.ink3}
              style={styles.sharedBadge}
              accessibilityLabel="Shared folder"
            />
          )}
          <OfflineIndicator status={offlineStatus} variant="grid" />
          {hasProof && (
            <Ionicons
              name="shield-checkmark"
              size={10}
              color={c.amberDeep}
              style={styles.proofBadge}
              accessibilityLabel="Proof of existence"
            />
          )}
          {isLocked && (
            <Icon
              name="lock"
              size={10}
              color={c.ink3}
              style={styles.lockedBadge}
            />
          )}
        </View>
        <Text style={[styles.gridMeta, { color: c.ink3 }]} numberOfLines={accessibilityLayout ? undefined : 1}>
          {metaText}
        </Text>
        {!isFolder && (
          <Text style={[styles.cryptoMetaGrid, { color: c.ink4 }]} numberOfLines={accessibilityLayout ? undefined : 1}>
            {isPendingUpload ? 'Waiting for chunks' : `AES-256-GCM · ${storageLocationLabel(fileStorageCountry(item))}`}
          </Text>
        )}
      </View>
      {!selectMode && !isFolder && !isPendingUpload && (
        <TouchableOpacity
          onPress={() => onTrustPress(item)}
          hitSlop={{ top: 6, right: 6, bottom: 6, left: 6 }}
          style={styles.gridTrustLock}
          accessibilityRole="button"
          accessibilityLabel={`Encryption details for ${nameText}`}
        >
          <Icon name="lock" size={11} color={c.amberDeep} />
        </TouchableOpacity>
      )}
    </TouchableOpacity>
  );
});

// ---------------------------------------------------------------------------
// Sort
// ---------------------------------------------------------------------------

type SortOrder = 'date-desc' | 'date-asc' | 'name-asc' | 'name-desc' | 'size-desc' | 'size-asc';

const SORT_LABELS: Record<SortOrder, string> = {
  'date-desc': 'Newest first',
  'date-asc': 'Oldest first',
  'name-asc': 'Name (A → Z)',
  'name-desc': 'Name (Z → A)',
  'size-desc': 'Largest first',
  'size-asc': 'Smallest first',
};

const SORT_ORDER: SortOrder[] = ['name-asc', 'name-desc', 'date-desc', 'date-asc', 'size-desc', 'size-asc'];

// 0789 — trailing SF Symbol per sort row in the native iOS UIMenu pull-down.
// The symbol names the sort key (name / date / size); the active row also gets
// the system checkmark (MenuAction.state = 'on'). iOS renders SF Symbols on the
// trailing edge of a UIMenu row, exactly the Apple Music pattern Guus asked for.
const SORT_SF_SYMBOL: Record<SortOrder, string> = {
  'name-asc': 'textformat',
  'name-desc': 'textformat',
  'date-desc': 'calendar',
  'date-asc': 'calendar',
  'size-desc': 'arrow.up.arrow.down',
  'size-asc': 'arrow.up.arrow.down',
};

function applySortOrder(
  list: FileEntry[],
  order: SortOrder,
  decryptedNames: Record<string, string>,
): FileEntry[] {
  return [...list].sort((a, b) => {
    // Folders always float to the top regardless of sort order
    if (a.is_folder !== b.is_folder) return a.is_folder ? -1 : 1;
    switch (order) {
      case 'name-asc': {
        const na = (decryptedNames[a.id] ?? a.name_encrypted ?? '').toLowerCase();
        const nb = (decryptedNames[b.id] ?? b.name_encrypted ?? '').toLowerCase();
        return na.localeCompare(nb);
      }
      case 'name-desc': {
        const na = (decryptedNames[a.id] ?? a.name_encrypted ?? '').toLowerCase();
        const nb = (decryptedNames[b.id] ?? b.name_encrypted ?? '').toLowerCase();
        return nb.localeCompare(na);
      }
      case 'date-asc':
        return new Date(a.updated_at).getTime() - new Date(b.updated_at).getTime();
      case 'date-desc':
        return new Date(b.updated_at).getTime() - new Date(a.updated_at).getTime();
      case 'size-desc':
        return (b.size_bytes ?? 0) - (a.size_bytes ?? 0);
      case 'size-asc':
        return (a.size_bytes ?? 0) - (b.size_bytes ?? 0);
    }
  });
}

// ---------------------------------------------------------------------------
// ProofDetailModal — full-screen modal showing a proof of existence
// ---------------------------------------------------------------------------

interface ProofDetailModalProps {
  proof: ProofOfExistence;
  fileName: string;
  onClose: () => void;
  showToast: (opts: { type: 'success' | 'error'; message: string }) => void;
}

function ProofDetailModal({ proof, fileName, onClose, showToast }: ProofDetailModalProps) {
  const { colors: c } = useTheme();
  const insets = useSafeAreaInsets();
  const { fontScale } = useWindowDimensions();
  const accessibilityLayout = fontScale >= 1.3;
  const [sharing, setSharing] = useState(false);

  // ISO timestamp + formatted local time
  const isoTime = proof.timestamp;
  const localTime = (() => {
    try {
      return new Date(isoTime).toLocaleString(undefined, {
        year: 'numeric', month: 'long', day: 'numeric',
        hour: '2-digit', minute: '2-digit', second: '2-digit',
        timeZoneName: 'short',
      });
    } catch {
      return isoTime;
    }
  })();

  const proofText = [
    'Beebeeb Proof of Existence',
    '',
    `File: ${fileName}`,
    `SHA-256: ${proof.hash}`,
    `Timestamp (ISO 8601): ${isoTime}`,
    `Timestamp (local): ${localTime}`,
    `Proof ID: ${proof.proofId}`,
    '',
    'Proof stored on Beebeeb servers. This timestamp proves the file existed at this moment.',
    `Verify: https://beebeeb.io/verify/${proof.proofId}`,
  ].join('\n');

  const handleShare = async () => {
    setSharing(true);
    try {
      if (await Sharing.isAvailableAsync()) {
        // Write to a temp .txt file so the share sheet treats it as a document
        const tmpPath = `${FileSystem.cacheDirectory}beebeeb-proof-${proof.proofId.slice(0, 8)}.txt`;
        await gatedPlaintextWrite('proof export', tmpPath, FileSystem, () =>
          FileSystem.writeAsStringAsync(tmpPath, proofText, { encoding: FileSystem.EncodingType.UTF8 }),
        );
        await Sharing.shareAsync(tmpPath, {
          mimeType: 'text/plain',
          dialogTitle: 'Share proof',
          UTI: 'public.plain-text',
        });
        FileSystem.deleteAsync(tmpPath, { idempotent: true }).catch(() => {});
      } else {
        // Fallback: copy to clipboard
        await Clipboard.setStringAsync(proofText);
        showToast({ type: 'success', message: 'Proof copied to clipboard' });
      }
    } catch {
      showToast({ type: 'error', message: 'Could not share proof' });
    } finally {
      setSharing(false);
    }
  };

  return (
    <View style={[proofStyles.root, { backgroundColor: c.paper }]}>
      {/* Header */}
      <View style={[proofStyles.header, accessibilityLayout && proofStyles.headerAccessibility, { borderBottomColor: c.line, paddingTop: insets.top + 16 }]}>
        <View style={{ flex: 1 }}>
          <Text style={[proofStyles.title, { color: c.ink }]}>Proof of existence</Text>
          <Text style={[proofStyles.subtitle, { color: c.ink3 }]} numberOfLines={accessibilityLayout ? undefined : 1}>{fileName}</Text>
        </View>
        <TouchableOpacity onPress={onClose} accessibilityLabel="Close" style={proofStyles.closeBtn}>
          <Ionicons name="close" size={22} color={c.ink2} />
        </TouchableOpacity>
      </View>

      <ScrollView
        style={proofStyles.scroll}
        contentContainerStyle={[proofStyles.scrollContent, { paddingBottom: insets.bottom + 120 }]}
      >
        {/* SHA-256 hash */}
        <View style={[proofStyles.field, { borderColor: c.line, backgroundColor: c.paper2 }]}>
          <Text style={[proofStyles.fieldLabel, { color: c.ink3 }]}>SHA-256 hash</Text>
          <Text style={[proofStyles.hashText, { color: c.ink, borderColor: c.line }]} selectable>
            {proof.hash}
          </Text>
        </View>

        {/* Timestamps */}
        <View style={[proofStyles.field, { borderColor: c.line, backgroundColor: c.paper2 }]}>
          <Text style={[proofStyles.fieldLabel, { color: c.ink3 }]}>Timestamp</Text>
          <Text style={[proofStyles.monoText, { color: c.ink }]} selectable>{isoTime}</Text>
          <Text style={[proofStyles.localTime, { color: c.ink2 }]}>{localTime}</Text>
        </View>

        {/* Proof ID */}
        <View style={[proofStyles.field, { borderColor: c.line, backgroundColor: c.paper2 }]}>
          <Text style={[proofStyles.fieldLabel, { color: c.ink3 }]}>Proof ID</Text>
          <Text style={[proofStyles.monoText, { color: c.ink }]} selectable>{proof.proofId}</Text>
        </View>

        {/* Explanation */}
        <View style={[proofStyles.notice, { borderColor: c.amberDeep, backgroundColor: c.amberBg }]}>
          <Ionicons name="shield-checkmark-outline" size={16} color={c.amberDeep} />
          <Text style={[proofStyles.noticeText, { color: c.ink2 }]}>
            Proof stored on Beebeeb servers. This timestamp proves the file existed at this moment.
          </Text>
        </View>
      </ScrollView>

      {/* Footer with Share button */}
      <View style={[proofStyles.footer, { borderTopColor: c.line, paddingBottom: bottomAnchorInset(insets.bottom, insets.bottom || 16), backgroundColor: c.paper }]}>
        <TouchableOpacity
          style={[proofStyles.shareBtn, { backgroundColor: c.amber, opacity: sharing ? 0.6 : 1 }]}
          onPress={() => void handleShare()}
          disabled={sharing}
          accessibilityRole="button"
          accessibilityLabel="Share proof"
        >
          {sharing ? (
            <ActivityIndicator color={c.ink} size="small" />
          ) : (
            <Ionicons name="share-outline" size={16} color={c.ink} />
          )}
          <Text style={[proofStyles.shareBtnText, { color: c.ink }]}>
            {sharing ? 'Preparing…' : 'Share proof'}
          </Text>
        </TouchableOpacity>
      </View>
    </View>
  );
}

const proofStyles = StyleSheet.create({
  root: { flex: 1 },
  header: {
    flexDirection: 'row',
    alignItems: 'center',
    paddingHorizontal: spacing.lg,
    paddingBottom: spacing.md,
    borderBottomWidth: StyleSheet.hairlineWidth,
    gap: 8,
  },
  headerAccessibility: { alignItems: 'flex-start' },
  title: { fontSize: 20, fontWeight: '700' },
  subtitle: { fontSize: 12, marginTop: 2 },
  closeBtn: { width: 36, height: 36, borderRadius: 18, alignItems: 'center', justifyContent: 'center' },
  scroll: { flex: 1 },
  scrollContent: { padding: spacing.lg, gap: spacing.md },
  field: {
    borderWidth: 1,
    borderRadius: radii.md,
    padding: spacing.md,
    gap: 6,
  },
  fieldLabel: { fontSize: 11, fontWeight: '700', textTransform: 'uppercase', letterSpacing: 0.5 },
  hashText: {
    fontFamily: fonts.mono,
    fontSize: 10,
    lineHeight: 15,
    padding: 10,
    borderWidth: StyleSheet.hairlineWidth,
    borderRadius: radii.sm,
    marginTop: 2,
  },
  monoText: { fontFamily: fonts.mono, fontSize: 12, lineHeight: 17 },
  localTime: { fontSize: 12, lineHeight: 17, marginTop: 2 },
  notice: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    gap: 8,
    borderWidth: 1,
    borderRadius: radii.md,
    padding: spacing.md,
  },
  noticeText: { flex: 1, fontSize: 13, lineHeight: 18 },
  footer: {
    borderTopWidth: StyleSheet.hairlineWidth,
    paddingHorizontal: spacing.lg,
    paddingTop: spacing.md,
  },
  shareBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    paddingVertical: 14,
    borderRadius: radii.md,
    gap: 8,
  },
  shareBtnText: { fontSize: 15, fontWeight: '600' },
});

// ---------------------------------------------------------------------------
// Screen
// ---------------------------------------------------------------------------

type Nav = CompositeNavigationProp<
  NativeStackNavigationProp<FilesStackParamList>,
  CompositeNavigationProp<
    NativeBottomTabNavigationProp<TabParamList>,
    NativeStackNavigationProp<RootStackParamList>
  >
>;

type FilesRoute =
  | RouteProp<FilesStackParamList, 'Drive'>
  | RouteProp<FilesStackParamList, 'Folder'>;
const DRIVE_ROOT_PATH: BreadcrumbEntry[] = [{ id: null, name: 'Drive' }];

/**
 * "Offline · showing saved list" / "Reconnecting…" / "Updated N min ago": only when
 * the list may not be current. Its own component so the 30 s clock (which only runs
 * while no live stream vouches for the list) and the network listener do not
 * re-render the whole screen.
 */
function FreshnessLine({
  status,
  syncedAt,
  fetchedAt,
  firstReadRows,
}: {
  status: ConnectionStatus;
  syncedAt: number | null;
  fetchedAt: number | null;
  /** Rows of the first tree read stored so far; 0 when none is running. */
  firstReadRows: number;
}) {
  const { colors: c } = useTheme();
  const [online, setOnline] = useState(true);
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    return NetInfo.addEventListener((st) => {
      setOnline(st.isConnected !== false && st.isInternetReachable !== false);
    });
  }, []);
  useEffect(() => {
    if (status === 'connected') return;
    setNow(Date.now());
    const timer = setInterval(() => setNow(Date.now()), 30_000);
    return () => clearInterval(timer);
  }, [status]);
  const line = computeFreshnessLine({
    online,
    syncStatus: status,
    lastFreshAt: Math.max(fetchedAt ?? 0, syncedAt ?? 0) || null,
    now,
    firstReadRows,
  });
  if (!line) return null;
  return (
    <Text
      testID="drive-freshness-line"
      accessibilityLiveRegion="polite"
      style={{ color: c.ink3, fontSize: 12, paddingHorizontal: spacing.lg, paddingBottom: 6 }}
    >
      {line.text}
    </Text>
  );
}

/**
 * After a replace the file's cached preview holds the OLD bytes: drop it so opening the file decrypts the new
 * version (web "stale preview"). The cache is keyed by id + extension, so clear every extension the file could
 * have been opened under: its name's and its mime's.
 */
async function dropPreviewCache(fileId: string, name: string, mime: string | null | undefined): Promise<void> {
  const exts = new Set<string>();
  const nameExt = name.includes('.') ? name.split('.').pop() : undefined;
  if (nameExt) exts.add(nameExt.toLowerCase());
  const sub = mime?.split('/')[1]?.split(';')[0]?.replace(/^x-/, '');
  if (sub) exts.add(sub === 'jpeg' ? 'jpg' : sub === 'quicktime' ? 'mov' : sub);
  if (mime === 'video/mp4') exts.add('mp4');
  await Promise.all([...exts].map((ext) => invalidatePreviewCache(fileId, ext)));
}

export default function FilesScreen() {
  const isFocused = useIsFocused();
  const navigation = useNavigation<Nav>();
  const route = useRoute<FilesRoute>();
  const insets = useSafeAreaInsets();
  const { width: screenWidth, height: screenHeight, fontScale } = useWindowDimensions();
  const accessibilityLayout = fontScale >= 1.3;
  // 1394 — GlassTabBar is now an absolute overlay; this screen's own flex
  // height extends behind it, so the list, FAB, upload card and select-mode
  // action bar all reserve this same shared inset themselves.
  const tabBarBottomInset = useTabBarBottomInset();
  const { colors: c, resolved: themeScheme } = useTheme();
  const { showToast } = useToast();
  const setFilesTabBarHidden = useFilesTabBarVisibility();
  const trashCount = useTrashCount();
  const optimisticallyTrashedIds = useOptimisticallyTrashedIds();
  const { user, phraseVerified } = useAuth();
  const isAuthenticated = user !== null;
  // Task 1037: a needs_plan or lapsed account is read-only (the server
  // refuses upload init with 409 plan_required / account_lapsed). Say so up
  // front instead of starting an upload that fails with a generic error.
  const { gate: accountGate } = useAccountState();
  const blockIfReadOnly = useCallback((): boolean => {
    const message = readOnlyUploadMessage(accountGate);
    if (!message) return false;
    Alert.alert(READ_ONLY_TITLE, message, [{ text: 'OK' }]);
    return true;
  }, [accountGate]);
  const { backupProgress, includeVideos, isPhotoBackupEnabled } = useBackup();
  const {
    ready: searchIndexReady,
    search: searchVault,
    indexFile,
    indexFiles,
    getIndexedIds,
    allEntries,
    pinnedFolders,
    setPinnedFolders,
    upload,
    setUpload,
    uploadGateRef,
    tabAction,
    tabFolderId,
    clearTabAction,
  } = useFilesSharedState();
  const openFilesEntryGuardRef = useRef<ReturnType<typeof createOpenFilesEntryGuard<FileEntry>> | null>(null);
  if (openFilesEntryGuardRef.current === null) {
    openFilesEntryGuardRef.current = createOpenFilesEntryGuard<FileEntry>();
  }

  // Every folder is a native stack route. The path is route data for the
  // breadcrumb only; changing folders never mutates component-local state.
  const folderStack = route.name === 'Folder' ? route.params.path : DRIVE_ROOT_PATH;
  const currentFolder = folderStack[folderStack.length - 1];

  // Breadcrumb collapsed-path popover. A deep path collapses to "Drive … current";
  // tapping "…" opens a CUSTOM popover anchored under the chip that draws the
  // in-between folders as an indented tree (the native UIMenu can't indent).
  const [breadcrumbPopoverOpen, setBreadcrumbPopoverOpen] = useState(false);
  const [breadcrumbAnchor, setBreadcrumbAnchor] =
    useState<{ x: number; y: number; width: number; height: number } | null>(null);
  const breadcrumbChipRef = useRef<View>(null);

  // Data state
  const [files, setFiles] = useState<FileEntry[]>([]);
  const folderFilesCacheRef = useRef<Record<string, FileEntry[]>>({});
  const filesFolderKeyRef = useRef(folderCacheKey(currentFolder.id));
  const filesCountRef = useRef(0);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  // Last successful REST listing (epoch ms); the freshness line combines it with sync.
  const [fetchedAt, setFetchedAt] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [usage, setUsage] = useState<StorageUsage | null>(null);
  // True once a fetch (or a non-empty sync snapshot) has produced an
  // authoritative result for this screen. Gates the empty-state copy so
  // "Upload your first file" never flashes before the first load completes.
  // Per-folder is excessive — login race is the only place this matters.
  const [hasLoadedOnce, setHasLoadedOnce] = useState(false);
  const hasLoadedOnceRef = useRef(false);
  const setHasLoadedOnceTrue = useCallback(() => {
    if (hasLoadedOnceRef.current) return;
    hasLoadedOnceRef.current = true;
    setHasLoadedOnce(true);
  }, []);

  // Search state
  const [searchActive, setSearchActive] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  const searchInputRef = useRef<TextInput>(null);
  // 1338b — the bottom bar's filter capsule row. Resets to 'all' whenever
  // search closes, so re-opening it never surfaces a stale narrower filter.
  const [searchFilterKind, setSearchFilterKind] = useState<SearchFilterKind>('all');
  useEffect(() => {
    if (!searchActive) setSearchFilterKind('all');
  }, [searchActive]);
  // 1338b — the bottom bar keeps its own smooth show/hide, matching the
  // ShareSheetScreen/SignupScreen precedent for a floating element the
  // keyboard must not cover. `keyboardHeight` also feeds the FlatList's
  // paddingBottom below (review MAJOR 2, reopened) — the search stack lifts
  // itself above the keyboard via KeyboardAvoidingView, but the FlatList is
  // a sibling with no visibility into that, so it needs the keyboard's own
  // height added explicitly or the last row(s) stay trapped behind the
  // stack for as long as the keyboard is up.
  const { keyboardHeight } = useKeyboardLayoutAnimation();

  // Sort state
  const [sortOrder, setSortOrder] = useState<SortOrder>('date-desc');

  // View mode (list / grid) — persisted in SecureStore
  const [viewMode, setViewMode] = useState<'list' | 'grid'>('list');

  // Multi-select state
  const [selectMode, setSelectMode] = useState(false);
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());

  // 1357 — Guus's layout ruling: the search bar must "fill the menu bar at
  // the bottom completely", not float above it. `GlassTabBar` renders IN
  // FLOW as a sibling of this whole screen (its own doc comment), so this
  // screen's container only grows to include the tab bar's footprint once
  // that space is actually reclaimed — `tabBarStyle: { display: 'none' }`
  // removes GlassTabBar from the navigator's layout entirely while
  // searching (GlassTabBar checks this option by hand; see its own doc
  // comment on why a custom `tabBar` render prop needs that). `Nav` is typed
  // as the ROOT stack (`FilesScreen.tsx:1214`'s own comment), but at runtime
  // this screen is rendered as a `Tab.Screen`, so `setOptions` here actually
  // reaches the Files route's tab options — the same permissive escape
  // hatch `GlassTabBar.tsx`'s `navigation.navigate as any` already uses for
  // the same static-vs-runtime-type gap.
  //
  // Review fix — the hide condition MUST match the search bar's own render
  // condition (`searchActive && !selectMode`, below), not `searchActive`
  // alone. Reachable today via: enter select mode from plain browsing
  // (`select-mode-enter`, still visible since `!searchActive`) — the tab bar
  // stays up because select-mode-alone doesn't hide it — then tap the still-
  // visible `tab-search` orb. `action:'search'` sets `searchActive` true
  // unconditionally, without touching `selectMode`, so both flags land true
  // together: the search bar's own `!selectMode` gate keeps IT from
  // rendering, but a `searchActive`-only hide condition would still hide
  // `GlassTabBar` too — neither bar on screen, a dead end only escapable by
  // leaving select mode. (`handleRowLongPress`/`enterSelectMode(item.id)` —
  // long-press entering select mode directly — is NOT currently wired to any
  // row's `onLongPress`, reverted back to the `handleLongPress` action sheet
  // by `b6e7d03`; that's a separate, pre-existing loose end, not this
  // task's to fix.) Matching the two conditions means every transition
  // (enter select mode while searching, leave select mode back into search)
  // restores the tab bar exactly when the search bar itself disappears, and
  // hides it again exactly when the search bar reappears.
  useEffect(() => {
    if (!isFocused) return;
    setFilesTabBarHidden(searchActive && !selectMode);
    return () => setFilesTabBarHidden(false);
  }, [searchActive, selectMode, isFocused, setFilesTabBarHidden]);

  // Offline state is owned by the process-wide offlineManager; this subscribes
  // the screen to its version counter so rows re-render on download progress.
  const offlineVersion = useOfflineVersion();

  // Proof of existence — fileId → proof. In-memory only; populated as the user
  // creates proofs. The badge shows for files in this map.
  const [proofs, setProofs] = useState<Record<string, ProofOfExistence>>({});

  // Proof modal — null when closed, populated when showing a created proof.
  const [proofModal, setProofModal] = useState<{ proof: ProofOfExistence; name: string } | null>(null);

  // Recent filter — true when the "Recent Files" quick action is active.
  // Filters the file list to files modified in the last 24 hours.
  const [recentFilterActive, setRecentFilterActive] = useState(false);

  // Per-file Face ID locks — set of file/folder IDs that require an extra
  // biometric confirmation before opening. Persisted in SecureStore via file-locks.ts.
  const [lockedFileIds, setLockedFileIds] = useState<Set<string>>(new Set());
  // Flow iOS-core issue 3 — thumbnails stay hidden until the lock list has
  // been read once, so a locked file's image never flashes on a cold launch.
  const [lockStateReady, setLockStateReady] = useState(false);

  // Crypto
  const { isUnlocked, unlock, unlockAttempted, decryptMetadata, decryptNames, encryptChunk, encryptMetadata, sealRenameName, sealThumbnail, getFileKeyBytes, getRequestContentKey, getMasterKeyHandleId } = useCrypto();
  // Client-version-commitment (task 14): thumbnails are sealed by the context under the pin the file's sealed name
  // records. The name comes from the finished upload's row; an empty one is read fresh.
  const thumbSealer = useCallback(
    (fileId: string, nameEncrypted: string | undefined) => async (plaintext: Uint8Array): Promise<Uint8Array> =>
      sealThumbnail(fileId, nameEncrypted || (await getFile(fileId)).name_encrypted, plaintext),
    [sealThumbnail],
  );
  useEffect(() => { if (isUnlocked) void loadFileIndex().catch(() => {}); }, [isUnlocked]);
  const [decryptedNames, setDecryptedNames] = useState<Record<string, string>>({});
  // Task 1592 — rows whose name the batch decrypt could not decrypt (shown as
  // "Folder — name unavailable" instead of an endless placeholder).
  const [unavailableNameIds, setUnavailableNameIds] = useState<Record<string, true>>({});
  // Task 0807: persistent (fileId,version) name cache + a ref mirror of
  // decryptedNames so the per-folder decrypt effect can read the latest names
  // without re-running on every name update (which would loop).
  const nameCacheRef = useRef<NameCache>({});
  // Task 1959 round 3: the account the names in nameCacheRef belong to,
  // captured when the load below STARTED. Persisting them is dropped once
  // that account has signed out (name-cache.ts saveNameCacheNow).
  const nameCacheEpochRef = useRef(accountEpoch());
  const decryptedNamesRef = useRef<Record<string, string>>({});
  const decryptedMimeTypesRef = useRef<Record<string, string | null>>({});
  const [decryptedMimeTypes, setDecryptedMimeTypes] = useState<Record<string, string | null>>({});

  // Task 0807: keep a ref mirror of decryptedNames so the per-folder decrypt
  // effect can read the latest resolved names WITHOUT listing decryptedNames as
  // a dependency (which would re-fire the effect on every name update → loop).
  useEffect(() => {
    decryptedNamesRef.current = decryptedNames;
  }, [decryptedNames]);

  useEffect(() => {
    decryptedMimeTypesRef.current = decryptedMimeTypes;
  }, [decryptedMimeTypes]);

  // Task 0807 (Pillar 2): load the persistent (fileId,version) name cache from
  // disk ONCE and seed the in-memory maps from it, so a COLD launch renders real
  // names immediately — before the index round-trip and with zero on-device
  // decrypts. The per-folder effect later validates each name by version_number.
  useEffect(() => {
    let cancelled = false;
    void (async () => {
      const epoch = accountEpoch();
      const cache = await loadNameCache();
      if (cancelled) return;
      nameCacheRef.current = cache;
      nameCacheEpochRef.current = epoch;
      const ids = Object.keys(cache);
      if (ids.length === 0) return;
      const seedNames: Record<string, string> = {};
      const seedMimes: Record<string, string | null> = {};
      for (const id of ids) {
        seedNames[id] = cache[id]!.name;
        if (cache[id]!.mime != null) seedMimes[id] = cache[id]!.mime;
      }
      // Existing (fresher) in-memory names win over the disk seed.
      setDecryptedNames((prev) => ({ ...seedNames, ...prev }));
      setDecryptedMimeTypes((prev) => ({ ...seedMimes, ...prev }));
    })();
    return () => { cancelled = true; };
  }, []);

  /** Find a non-folder file in the current folder whose decrypted name matches `filename`. */
  const findConflict = useCallback((filename: string): FileEntry | null => {
    if (!isUnlocked || Object.keys(decryptedNames).length === 0) return null;
    const lower = filename.toLowerCase();
    for (const f of files) {
      if (f.is_folder) continue;
      const decrypted = decryptedNames[f.id];
      if (decrypted?.toLowerCase() === lower) return f;
    }
    return null;
  }, [files, decryptedNames, isUnlocked]);

  /** Set of lowercased decrypted names of non-folder files in the current folder. */
  const folderFileNames = useCallback((): Set<string> => {
    const set = new Set<string>();
    for (const f of files) {
      if (f.is_folder) continue;
      const name = decryptedNames[f.id];
      if (name) set.add(name.toLowerCase());
    }
    return set;
  }, [files, decryptedNames]);

  // CRDT sync — when ready, the file list derives from the in-memory tree
  // and stays live (SSE pushes). Until then we fall back to listFiles().
  const sync = useSync();

  // The encrypted search index lives in FilesSharedProvider, above every
  // native folder route, so pushes do not refetch or fork the vault index.
  const backupsRootId = useProtectedBackupsRootId();

  const countTrashItems = useCallback(
    async () => {
      void backupsRootId;
      const page = await listFilesPage({ trashed: true });
      if (page.next_cursor) return null;
      const indexed = allEntries();
      let namesComplete = true;
      const projection = await projectVisibleTopLevelTrashItems(
        page.files,
        (id) => {
          const node = sync.getNode(id);
          if (node) return node.parent_id;
          return indexed[id]?.parent;
        },
        (entry) => {
          const raw = entry.name_encrypted ?? '';
          if (!raw.startsWith('{')) return raw || null;
          const cached = decryptedNamesRef.current[entry.id] ?? indexed[entry.id]?.name;
          if (!cached) namesComplete = false;
          return cached ?? null;
        },
      );
      return namesComplete ? projection.count : null;
    },
    [allEntries, backupsRootId, sync.getNode],
  );
  useEffect(() => {
    if (currentFolder.id !== null) return;
    setTrashCounter(countTrashItems);
    if (isFocused) void refreshTrashCount(countTrashItems);
  }, [countTrashItems, currentFolder.id, isFocused]);
  useEffect(() => {
    if (!isFocused || currentFolder.id !== null) return;
    // A sync tree update is the authoritative hand-off for a Preview-originated
    // optimistic hide; it also keeps the root count current for other devices.
    revealConfirmedOptimisticTrash();
    const timer = setTimeout(notifyTrashChanged, 250);
    return () => clearTimeout(timer);
  }, [currentFolder.id, isFocused, sync.treeVersion]);
  useEffect(() => {
    if (isFocused && currentFolder.id === null) notifyTrashChanged();
  }, [currentFolder.id, isFocused]);

  // The internal backup manifest never shows (hidden-system-files.ts): a folder's parent comes from
  // the sync tree, else from the search index.
  const getNodeById = sync.getNode; // stable; the whole sync value changes on every sync event
  const parentIdOf = useCallback(
    (id: string): string | null | undefined => getNodeById(id)?.parent_id ?? allEntries()[id]?.parent,
    [getNodeById, allEntries],
  );

  // Task 0807 (Pillar 3): the unlock reconcile already decrypts the whole vault
  // into the search index — so seed decryptedNames from it as soon as it's ready.
  // Most folder opens (and re-opens) then resolve names with ZERO on-device
  // decrypts; only files missing from the index hit the batch decrypt.
  const indexSeededRef = useRef(false);
  useEffect(() => {
    if (!isUnlocked) {
      indexSeededRef.current = false;
      return;
    }
    if (!searchIndexReady || indexSeededRef.current) return;
    indexSeededRef.current = true;
    const entries = allEntries();
    const seedNames: Record<string, string> = {};
    for (const [id, entry] of Object.entries(entries)) {
      if (entry?.name) seedNames[id] = entry.name;
    }
    if (Object.keys(seedNames).length > 0) {
      // Existing (version-validated) in-memory names win over the index seed.
      setDecryptedNames((prev) => ({ ...seedNames, ...prev }));
    }
  }, [isUnlocked, searchIndexReady, allEntries]);

  // 0778A — recursive search. The encrypted index is populated INCREMENTALLY (on
  // upload/rename), so files created on another device/client aren't in it and a
  // term that lives only in a nested folder returns "No results" (IMG_5520). Once
  // per unlock, reconcile the index against the FULL vault tree (sync.allNodes()):
  // decrypt + index every node not already present, so searchVault covers every
  // subtree. The index persists + syncs, so this is a one-time build per vault.
  const searchReconciledRef = useRef(false);
  useEffect(() => {
    if (!isUnlocked) {
      searchReconciledRef.current = false;
      return;
    }
    if (currentFolder.id !== null || !isFocused || loading || !searchIndexReady || !sync.ready || searchReconciledRef.current) return;
    searchReconciledRef.current = true;

    let cancelled = false;
    void (async () => {
      const endScanPhase = beginJsWorkPhase('files.search-reconcile.scan');
      let missing: SyncNode[];
      let byId: Map<string, SyncNode>;
      try {
        const indexed = getIndexedIds();
        const found: SyncNode[] = [];
        // fix-all 2026-12-14: the tree is walked a batch at a time, never as one
        // array. A vault above the size line is not decrypted and indexed as a
        // whole on the phone (341,379 names in one in-memory index): search then
        // covers what was indexed as it was opened, uploaded or renamed.
        if (sync.nodeCount() <= LARGE_VAULT_ROWS) {
          sync.forEachNodeBatch(2_000, (nodes) => {
            for (const n of nodes) {
              if (!n.is_trashed && !indexed.has(n.id) && (n.name_encrypted ?? '').startsWith('{')) found.push(n);
            }
          });
        }
        missing = found;
        byId = new Map(missing.map((node) => [node.id, node]));
      } finally {
        endScanPhase();
      }
      try {
        await folderNamesReadyRef.current;
        const applied = await decryptNamesInBackground(
          missing.map((node) => ({ fileId: node.id, nameEncrypted: node.name_encrypted ?? '' })),
          decryptNames,
          () => {},
          () => cancelled,
          undefined,
          (batch) => {
            const endIndexPhase = beginJsWorkPhase('files.search-reconcile.index');
            try {
              const updates: Array<{ fileId: string; entry: SearchIndexEntry }> = [];
              for (const { item, result: metadata } of batch) {
                const node = byId.get(item.fileId);
                if (!node || !metadata.name) continue;
                if (isDeviceManifest(metadata.name, node.parent_id, node.parent_id ? parentIdOf(node.parent_id) : null)) continue;
                updates.push({
                  fileId: node.id,
                  entry: {
                    name: metadata.name,
                    path: metadata.name,
                    type: node.is_folder ? 'folder' : (metadata.mimeType ?? ''),
                    size: node.size_bytes ?? 0,
                    parent: node.parent_id,
                    starred: false,
                    created: '',
                    modified: '',
                    tags: [],
                  },
                });
              }
              indexFiles(updates);
            } finally {
              endIndexPhase();
            }
          },
        );
        recordRuntimeTrace('files.search_reconcile', { candidates: missing.length, applied, cancelled });
      } catch {
        // Search is best-effort; visible folders resolve their own names.
        if (!cancelled) searchReconciledRef.current = false;
      }
    })();

    return () => {
      cancelled = true;
      searchReconciledRef.current = false;
    };
  }, [isUnlocked, isFocused, loading, currentFolder.id, searchIndexReady, sync.ready, sync.nodeCount, sync.forEachNodeBatch, getIndexedIds, indexFiles, decryptNames, parentIdOf]);

  // 0789 — Sort + "+" add menus are now the real iOS UIMenu pull-down (MenuView),
  // anchored under the button. Only the file-row long-press still routes through the
  // reusable <BBActionSheet> (rowSheet); converting it to a native context menu is a
  // tracked follow-up (dynamic per-row actions + Swipeable gesture interplay).
  const [rowSheet, setRowSheet] = useState<{ header: ActionSheetFileHeader; rows: ActionSheetRow[] } | null>(null);
  const [rowSheetOpen, setRowSheetOpen] = useState(false);

  // 0796 — native nested folder picker for "Move". `null` = closed.
  const [movePicker, setMovePicker] = useState<{
    ids: string[];
    title: string;
    folders: PickerFolder[];
    currentParentId: string | null;
  } | null>(null);
  const [moveBusy, setMoveBusy] = useState(false);

  // Upload state — drives the Live-Activity upload card above the FAB (1301).
  // stage 1 = encrypting · stage 2 = uploading · stage 3 = storing/done.
  // Task 1685 fix 2: the FAB stays ACTIVE during an upload — the queue is
  // appendable mid-flight (Guus: "tijdens upload van file op ios kun je niet
  // extra files uploaden met + knop"). The old disabled-FAB decision is gone;
  // uploads simply queue up behind the running one.
  // It lives in FilesSharedProvider so a queued upload and its card survive
  // native folder pushes and pops.

  // Task 1685 fix 6 — resolves when the per-folder name effect below finishes
  // (cache/index seeds applied + decrypt batch applied). The pre-upload dedupe
  // must AWAITS this before matching names: findConflict used to return null
  // whenever decryptedNames hadn't hydrated yet, and the batch path then
  // silently skipped the conflict check entirely.
  const folderNamesReadyRef = useRef<Promise<void>>(Promise.resolve());
  /** Wait (bounded) until the current folder's decrypted names have been applied. */
  const waitForFolderNames = useCallback(async (): Promise<void> => {
    await Promise.race([
      folderNamesReadyRef.current,
      new Promise<void>((resolve) => setTimeout(resolve, FOLDER_NAMES_HYDRATION_WAIT_MS)),
    ]);
  }, []);

  // Task 1685 review should-fix 1 — ONE upload loop at a time. A second pick
  // while a batch runs used to start a SECOND concurrent serial loop: two
  // writers on the single `upload` card state (either loop's setUpload(null)
  // could vanish the other's card) and 2 concurrent encrypted streams. Every
  // upload entry point (single doc, photo batch, resume) runs through this
  // gate; a pick made while busy is QUEUED behind the running loop and says so
  // with a toast. (The gate promise-chain never rejects: a task's own failure
  // is the task caller's to handle.)
  // `uploadGateRef` is shared by every folder route through the provider.

  // Task 1685 review should-fix 2 — fileId of the upload currently in flight,
  // set around every encryptedUpload and cleared when it settles. For a FRESH
  // upload the tapped placeholder row carries the SERVER id (unknown until the
  // attempt finishes), so handlePendingUpload additionally gates on the gate's
  // busy flag; the ref makes the RESUME-of-a-resume row match exactly.
  const activeUploadFileIdRef = useRef<string | null>(null);

  // Trust details sheet — opened by tapping the lock icon on a row/grid cell.
  const [trustFile, setTrustFile] = useState<FileEntry | null>(null);
  const openTrust = useCallback((file: FileEntry) => {
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    setTrustFile(file);
  }, []);
  const closeTrust = useCallback(() => setTrustFile(null), []);
  const trustFileName = trustFile
    ? (decryptedNames[trustFile.id] ?? displayName(trustFile))
    : '';
  const mimeTypeFor = useCallback((file: FileEntry): string | null => {
    const name = decryptedNames[file.id] ?? displayName(file);
    return decryptedMimeTypes[file.id] ?? file.mime_type ?? guessMimeType(name);
  }, [decryptedMimeTypes, decryptedNames]);
  const withDecryptedMime = useCallback((file: FileEntry): FileEntry => {
    const mimeType = mimeTypeFor(file);
    return mimeType === file.mime_type ? file : { ...file, mime_type: mimeType };
  }, [mimeTypeFor]);

  // New-folder modal (Android — Alert.prompt is iOS-only). Drives a small
  // controlled Modal further down in the render tree.
  const [newFolderOpen, setNewFolderOpen] = useState(false);
  const [newFolderName, setNewFolderName] = useState('');
  const [creatingFolder, setCreatingFolder] = useState(false);

  // Rename modal (Android — Alert.prompt is iOS-only). `submit` is the same
  // submitRename the iOS prompt runs.
  const [renameTarget, setRenameTarget] = useState<{ currentName: string; submit: (next: string) => Promise<void> } | null>(null);
  const [renameName, setRenameName] = useState('');
  const [renaming, setRenaming] = useState(false);
  const confirmRenameModal = useCallback(async () => {
    if (!renameTarget || renaming) return;
    setRenaming(true);
    try {
      await renameTarget.submit(renameName);
    } finally {
      setRenaming(false);
      setRenameTarget(null);
    }
  }, [renameTarget, renameName, renaming]);

  // Task 1587 — "+" → New file: the type picker + name step (NewFileSheet,
  // on the shared BottomSheet). Errors are shown inline in the sheet.
  const [newFileOpen, setNewFileOpen] = useState(false);

  // Export state (1177) — a top-of-Files "Exporting…" indicator shown for the
  // whole prepare phase (download + decrypt → temp) of Save to Files / Save to
  // Photos, so a large file no longer looks frozen before the native sheet.
  // 1180 — `exporting` is ONLY a show/hide + name toggle. It flips exactly twice
  // per export (on start, on clear), never per progress tick — the per-tick
  // percentage lives inside <ExportProgressBanner/> and is fed imperatively via
  // `exportBannerRef` so a progress tick NEVER re-renders FilesScreen / its
  // FlatList (that render churn is what crashed 1177 on a 3 GB file, #188).
  const [exporting, setExporting] = useState<{ name: string } | null>(null);
  const exportBannerRef = useRef<ExportProgressBannerHandle>(null);

  // Scroll shadow — appears when list is scrolled past top
  const [isScrolled, setIsScrolled] = useState(false);
  // 1313 — the floating header's height, measured. It is NOT constant: the
  // breadcrumb row, the pinned-folders row, the search field and select mode
  // each change it, and the list's top inset has to track it or content hides
  // under the chrome.
  const [headerHeight, setHeaderHeight] = useState(0);
  // 1357 — same pattern, for the bottom search bar (search icon + input +
  // Cancel, now that Guus's layout ruling moved the filter capsules to the
  // top of the content area — see `headerHeight` above). It is not a fixed
  // height either: Dynamic Type changes the input row's height, and the
  // safe-area bottom inset varies by device. The list's bottom inset has to
  // track it or the last row(s) hide under the glass (1338b review MAJOR 2).
  const [searchBarHeight, setSearchBarHeight] = useState(0);

  // Resolve filenames for the current folder (task 0807 — folder-load perf).
  //
  // Cache/index FIRST, decrypt only the misses, and ONE batched native call for
  // the whole folder instead of N per-file bridge crossings:
  //   1. A name whose persistent (fileId,version) cache entry matches the row's
  //      version_number is a hit → 0 decrypts.
  //   2. A name already in the session map / search-index seed (no version
  //      conflict) is a hit → 0 decrypts.
  //   3. Everything else is a miss → ONE `decryptNames` batch call (master-key
  //      stays in the SE handle, 0556). Request-uploads (content-key) fall back
  //      to a per-file decrypt (rare).
  // The session map is NOT cleared per folder (it was at the old :1406); only on
  // lock. Results write through to the persistent cache for instant cold launch.
  useEffect(() => {
    if (!isUnlocked) {
      setDecryptedNames({});
      setDecryptedMimeTypes({});
      setUnavailableNameIds({});
      return;
    }
    const folderId = currentFolder.id;
    const folderKey = folderCacheKey(folderId);

    // Task 1685 fix 6 — signal for waitForFolderNames(): every exit path of
    // this effect resolves the promise, so a dedupe check never waits on a
    // folder whose names were resolved from cache/index (zero decrypts) and
    // never waits past the batch actually applying.
    let releaseNames!: () => void;
    folderNamesReadyRef.current = new Promise<void>((resolve) => { releaseNames = resolve; });

    const encrypted = files.filter((f) => (f.name_encrypted ?? '').startsWith('{'));
    if (encrypted.length === 0) {
      releaseNames();
      return;
    }

    // ── Phase 1: seed from cache/index, collect misses ──────────────────────
    const knownNames = decryptedNamesRef.current;
    const knownMimes = decryptedMimeTypesRef.current;
    const cache = nameCacheRef.current;
    const seedNames: Record<string, string> = {};
    const seedMimes: Record<string, string | null> = {};
    const misses: FileEntry[] = [];
    let cacheHits = 0;

    for (const f of encrypted) {
      const version = f.version_number ?? 0;
      const cached = cache[f.id];
      if (cached && cached.version === version) {
        // Valid persistent-cache hit — surface it if not already shown.
        if (knownNames[f.id] == null) seedNames[f.id] = cached.name;
        if (cached.mime != null && knownMimes[f.id] == null) seedMimes[f.id] = cached.mime;
        cacheHits += 1;
        continue;
      }
      if (!cached && knownNames[f.id] != null) {
        // Index/session seed already provides the name and the row carries no
        // stale-version signal we can detect → trust it (index is kept current).
        cacheHits += 1;
        continue;
      }
      // No cache, or cache version is stale (renamed elsewhere) → must decrypt.
      misses.push(f);
    }

    if (Object.keys(seedNames).length > 0) setDecryptedNames((prev) => ({ ...seedNames, ...prev }));
    if (Object.keys(seedMimes).length > 0) setDecryptedMimeTypes((prev) => ({ ...seedMimes, ...prev }));

    if (misses.length === 0) {
      recordRuntimeTrace('files.folder_decrypt', {
        folderId, total: encrypted.length, cacheHits, batchDecrypted: 0, batchCalls: 0,
      });
      releaseNames();
      return;
    }

    // ── Phase 2: batch-decrypt the misses (ONE call) ────────────────────────
    let cancelled = false;
    let batchCalls = 0;
    void (async () => {
      const requestUploads = misses.filter((f) => isRequestUpload(f));
      const normal = misses.filter((f) => !isRequestUpload(f));
      const appliedNames: Record<string, string> = {};
      const appliedMimes: Record<string, string | null> = {};
      const failedNames: Record<string, true> = {};

      if (normal.length > 0) {
        try {
          batchCalls += 1;
          const results = await decryptNames(
            normal.map((f) => ({ fileId: f.id, nameEncrypted: f.name_encrypted ?? '' })),
          );
          if (cancelled) return;
          results.forEach((r, i) => {
            const f = normal[i];
            if (!f || !r) return;
            if (r.error || !r.name) {
              // Task 1592 — a per-row failure is settled (not "still
              // loading"). A JS-only build without the native batch is not.
              if (r.error !== 'decryptNames unavailable') {
                failedNames[f.id] = true;
                recordRuntimeTrace('files.name_decrypt_failed', {
                  fileId: f.id,
                  isFolder: f.is_folder,
                  error: r.error ?? 'empty name',
                });
              }
              return;
            }
            appliedNames[f.id] = r.name;
            appliedMimes[f.id] = r.mimeType ?? null;
          });
        } catch {
          // Batch unavailable (JS-only build / locked) — leave misses unresolved;
          // displayName() shows "Encrypted file" rather than ciphertext.
        }
      }

      // Request-upload names (rare): per-file content-key decrypt.
      await Promise.all(
        requestUploads.map(async (f) => {
          if (cancelled) return;
          try {
            const payload = encryptedMetadataPayloadToBytes(f.name_encrypted ?? '');
            if (!payload) return;
            const plaintext = await decryptMetadataWithKey(
              await getRequestContentKey(f),
              payload.nonce,
              payload.ciphertext,
            );
            const md = parseDecryptedMetadata(plaintext);
            appliedNames[f.id] = md.name;
            appliedMimes[f.id] = md.mimeType;
          } catch {
            // leave unset
          }
        }),
      );

      if (cancelled) return;

      // Enrich MIME from the decrypted filename when the row has none.
      for (const f of misses) {
        if (f.is_folder || f.mime_type != null) continue;
        const nm = appliedNames[f.id];
        if (!nm || appliedMimes[f.id] != null) continue;
        const guessed = guessMimeType(nm);
        if (guessed) appliedMimes[f.id] = guessed;
      }

      // Write through to the persistent (fileId,version) cache + persist.
      let cacheChanged = false;
      for (const f of misses) {
        const nm = appliedNames[f.id];
        if (nm == null) continue;
        nameCacheRef.current[f.id] = {
          name: nm,
          mime: appliedMimes[f.id] ?? null,
          version: f.version_number ?? 0,
        };
        cacheChanged = true;
      }
      if (cacheChanged) scheduleSaveNameCache(nameCacheRef.current, nameCacheEpochRef.current);

      if (Object.keys(appliedNames).length > 0) {
        setDecryptedNames((prev) => ({ ...prev, ...appliedNames }));
      }
      if (Object.keys(failedNames).length > 0) {
        setUnavailableNameIds((prev) => ({ ...prev, ...failedNames }));
      }
      if (Object.keys(appliedMimes).length > 0) {
        setDecryptedMimeTypes((prev) => ({ ...prev, ...appliedMimes }));
      }

      recordRuntimeTrace('files.folder_decrypt', {
        folderId,
        total: encrypted.length,
        cacheHits,
        batchDecrypted: normal.length,
        requestUploads: requestUploads.length,
        batchCalls,
      });

      // Push decrypted names to the File Provider cache so the iOS Files app
      // shows real filenames instead of "Encrypted file".
      if (filesFolderKeyRef.current === folderKey) {
        void syncDecryptedEntriesToFileProvider(
          files,
          { ...decryptedNamesRef.current, ...appliedNames },
          folderId,
        ).catch(() => {});
      }
      releaseNames();
    })();
    return () => {
      cancelled = true;
      // A dep change (or unmount) mid-batch must never leave the dedupe wait hanging.
      releaseNames();
    };
  }, [currentFolder.id, files, isUnlocked, decryptNames, getRequestContentKey]);

  // Hydrate the offline manager's manifest on mount (idempotent).
  useEffect(() => {
    void offlineManager.init();
  }, []);

  // Load per-file lock state on mount
  useEffect(() => {
    SecureStore.getItemAsync('beebeeb.locked_files')
      .then((raw) => { if (raw) setLockedFileIds(new Set(JSON.parse(raw) as string[])); })
      .catch(() => {})
      .finally(() => setLockStateReady(true));
  }, []);

  // Load persisted view mode on mount
  useEffect(() => {
    SecureStore.getItemAsync('beebeeb_view_mode')
      .then((raw) => { if (raw === 'grid' || raw === 'list') setViewMode(raw); })
      .catch(() => {});
  }, []);

  const toggleViewMode = useCallback(() => {
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    setViewMode((prev) => {
      const next = prev === 'list' ? 'grid' : 'list';
      SecureStore.setItemAsync('beebeeb_view_mode', next).catch(() => {});
      return next;
    });
  }, []);

  useEffect(() => {
    filesCountRef.current = files.length;
    if (filesFolderKeyRef.current !== folderCacheKey(currentFolder.id)) return;
    if (files.length === 0) return;
    folderFilesCacheRef.current[folderCacheKey(currentFolder.id)] = files;
    // Run ONLY when `files` actually changes — NEVER on a bare folder change.
    // On the root→child navigation commit, the layout effect (above) has already
    // advanced filesFolderKeyRef to the new folder, but the closure `files` still
    // holds the PREVIOUS folder's rows (setFiles is async). With `currentFolder.id`
    // in the deps this effect fired on that boundary render and wrote the old
    // folder's rows under the NEW folder's cache key — poisoning e.g. a child's
    // cache with root's contents (the "open Backups, see root" bug). On a sparse
    // cold-start tree that poison then became session-permanent (the focus effect
    // trusts the poisoned cache instead of fetching). Depending on `files` alone
    // is sufficient: optimistic edits (upload/move/delete) all change the `files`
    // reference, and filesFolderKeyRef only advances in lock-step with a real
    // setFiles, so key↔content stay consistent. (Co-defect: sync-client flips
    // ready=true on a sparse catch-up tree — filed separately.)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [files]);

  const applyFilesForFolder = useCallback((
    parentId: string | null,
    nextFiles: FileEntry[],
    options: { preserveCachedOnEmpty?: boolean } = {},
  ): boolean => {
    const unique = uniqueFileEntries(filterSelfChildEntries(nextFiles, parentId));
    const cacheKey = folderCacheKey(parentId);
    const shouldRender = shouldApplyFilesForFolderToVisibleRows(parentId, filesFolderKeyRef.current);
    if (unique.length > 0) {
      folderFilesCacheRef.current[cacheKey] = unique;
      if (!shouldRender) return false;
      filesFolderKeyRef.current = cacheKey;
      setFiles(unique);
      return true;
    }

    const cached = folderFilesCacheRef.current[cacheKey];
    if (options.preserveCachedOnEmpty && cached && cached.length > 0) {
      if (!shouldRender) return false;
      filesFolderKeyRef.current = cacheKey;
      setFiles(cached);
      return true;
    }

    delete folderFilesCacheRef.current[cacheKey];
    if (!shouldRender) return false;
    filesFolderKeyRef.current = cacheKey;
    setFiles([]);
    return true;
  }, []);

  // 0797 — Replace the visible listing the instant the folder changes so the
  // PREVIOUS folder's items never flash while the new folder loads. `files`
  // is a single state slice shared across folders, so without this the FlatList
  // keeps rendering the old folder's rows until the async fetch/sync-derive
  // resolves — exactly the "empty nested folder briefly shows other items" bug.
  //
  // Runs in a layout effect (before paint) and is source-agnostic: it covers
  // tapping into a folder, breadcrumb jumps, and the back button. When we have
  // the destination folder's entries cached we render them immediately (instant,
  // then reconciled by the sync derive below); otherwise we clear to an empty
  // list under the loading skeleton until authoritative data arrives.
  const folderFetchGenerationRef = useRef(0);
  // Number of listing fetches currently running (a silent refresh never piles onto one).
  const fetchesInFlightRef = useRef(0);
  // Something other than a fetch (the sync tree, a cached folder) just supplied
  // the rows for this folder. Any fetch still in flight is now stale and its
  // `finally` will skip clearing the flags, so clear them here: otherwise the
  // amber refresh spinner (or the skeleton, which has no pull-to-refresh) stays
  // up for good.
  const supersedeInFlightFetch = useCallback(() => {
    folderFetchGenerationRef.current += 1;
    setLoading(false);
    setRefreshing(false);
  }, []);
  const renderedFolderKeyRef = useRef(folderCacheKey(currentFolder.id));
  useLayoutEffect(() => {
    const key = folderCacheKey(currentFolder.id);
    if (renderedFolderKeyRef.current === key) return;
    renderedFolderKeyRef.current = key;
    folderFetchGenerationRef.current += 1;
    filesFolderKeyRef.current = key;
    const cached = folderFilesCacheRef.current[key];
    if (cached && cached.length > 0) {
      filesCountRef.current = cached.length;
      setFiles(cached);
    } else {
      // No cached content for the destination — show the loading skeleton
      // (not the "empty folder" copy) until the fetch/sync derive resolves.
      filesCountRef.current = 0;
      setFiles([]);
      setLoading(true);
    }
    setRefreshing(false);
    setError(null);
  }, [currentFolder.id]);

  // Task 2055 — sync nodes carry only `storage_pool_id`; the country comes from
  // GET /files rows of the same file (learned per POOL, see sync-storage-locations).
  const poolLookupRef = useRef(newPoolLookupState());
  const poolLocationsRef = useRef(poolLookupRef.current.known);
  const entriesFromNodes = useCallback((nodes: SyncNode[]): FileEntry[] => {
    return nodes.map((n) => {
      const entry = syncNodeToFileEntry(n);
      const loc = knownPoolLocation(poolLocationsRef.current, n);
      return loc ? ({ ...entry, storage_location: loc } as FileEntry) : entry;
    });
  }, []);
  const resolvePoolLocations = useCallback(async (parentId: string | null, nodes: SyncNode[]) => {
    try {
      // Callers for a pool already being looked up await the SAME request, then
      // each re-derives its own folder's rows (PR 188 review).
      const settled = await resolvePoolLocationsShared(
        poolLookupRef.current,
        nodes,
        () => listAllFiles(parentId ?? undefined),
      );
      if (!settled) return;
      const fresh = sync.children(parentId).filter((n) => !n.is_trashed);
      if (fresh.length > 0) {
        applyFilesForFolder(parentId, entriesFromNodes(fresh), { preserveCachedOnEmpty: true });
      }
    } catch {
      // a failed lookup is not marked tried: the next tree bump retries it
    }
  }, [sync, applyFilesForFolder, entriesFromNodes]);

  // ------------------------------------------------------------------
  // Fetch files
  // ------------------------------------------------------------------

  const fetchFiles = useCallback(async (parentId: string | null, isRefresh = false, opts: { silent?: boolean } = {}) => {
    const generation = ++folderFetchGenerationRef.current;
    fetchesInFlightRef.current += 1;
    const isRequestStillVisible = () =>
      generation === folderFetchGenerationRef.current &&
      shouldApplyFolderRequestToVisibleState(parentId, filesFolderKeyRef.current);
    const hasVisibleFiles = filesCountRef.current > 0;
    if (isRequestStillVisible()) {
      if (isRefresh || hasVisibleFiles) {
        // A silent refresh (foreground, unlock, import) must not pop the pull spinner.
        if (!opts.silent) setRefreshing(true);
      } else {
        setLoading(true);
      }
    }
    if (isRequestStillVisible()) {
      setError(null);
    }
    const endPerf = perfMark.start('files.fetch', {
      parent: parentId ?? 'root',
      refresh: isRefresh,
    });
    let renderedCachedIndex = false;
    const folderStartedAt = Date.now();
    recordRuntimeTrace('files.folder_load.start', { parentId, generation, refresh: isRefresh });

    try {
      const result = await loadFolderWithCachedRows(
        () => listAllFiles(parentId ?? undefined),
        !isRefresh && !hasVisibleFiles
          ? async () => {
              const cacheStartedAt = Date.now();
              const cachedIndex = await loadCachedFileIndex();
              recordRuntimeTrace('files.folder_cache.loaded', { parentId, elapsedMs: Date.now() - cacheStartedAt, entries: cachedIndex?.files.length ?? 0 });
              return cachedIndex ? filesForFolderFromIndex(cachedIndex, parentId) : null;
            }
          : null,
        (cachedFiles) => {
          if (!isRequestStillVisible()) return;
          if (applyFilesForFolder(parentId, cachedFiles, { preserveCachedOnEmpty: true })) {
            renderedCachedIndex = true;
            setLoading(false);
            setRefreshing(true);
          }
        },
      );
      const rendered = isRequestStillVisible() && applyFilesForFolder(parentId, result, { preserveCachedOnEmpty: false });
      endPerf({ count: result.length, source: 'folder' });
      recordRuntimeTrace('files.folder_load.complete', { parentId, generation, count: result.length, applied: rendered, elapsedMs: Date.now() - folderStartedAt });
      if (rendered) {
        setHasLoadedOnceTrue();
        setFetchedAt(Date.now());
      }
    } catch (err) {
      endPerf({ error: true });
      // A failed refresh keeps the rows already on screen (the freshness line says so).
      if (isRequestStillVisible() && !renderedCachedIndex && !hasVisibleFiles) {
        setError(friendlyError(err));
      }
    } finally {
      fetchesInFlightRef.current -= 1;
      if (isRequestStillVisible()) {
        setLoading(false);
        setRefreshing(false);
      }
    }
  }, [applyFilesForFolder, setHasLoadedOnceTrue]);

  // Track the folder ID we last loaded for so re-focus from a child screen
  // (e.g. Preview) does not redundantly re-derive the file list. Replaced by
  // a separate useEffect for live sync updates while the screen is focused.
  const lastLoadedFolderRef = useRef<string | null | undefined>(undefined);

  // Fetch on mount and when folder changes. When the CRDT sync engine is
  // ready, derive the list from the in-memory tree instead of hitting
  // /api/v1/files — that path stays as a fallback (server too old, or
  // sync still booting).
  //
  // Guard: wait for the vault unlock attempt to settle before fetching.
  // This prevents the brief "Encrypted file" flash that occurs when files
  // arrive before the master key is loaded from the Secure Enclave.
  // BiometricGuard triggers the auto-unlock on startup; unlockAttempted
  // becomes true once it completes (success or failure).
  useFocusEffect(
    useCallback(() => {
      if (!unlockAttempted) {
        // Keep the skeleton visible while the keychain lookup is in flight
        setLoading(true);
        return;
      }

      // When returning from a child screen (e.g. Preview), skip the
      // re-derive / re-fetch if we already have data for this folder.
      // This prevents a race condition where the sync tree or API returns
      // a partial result during re-focus, replacing the full file list.
      const folderKey = folderCacheKey(currentFolder.id);
      const cachedFolderFiles = folderFilesCacheRef.current[folderKey];
      if (
        lastLoadedFolderRef.current === currentFolder.id &&
        cachedFolderFiles &&
        cachedFolderFiles.length > 0
      ) {
        // Data is already loaded for this folder — preserve it.
        // Live sync updates are handled by the useEffect below.
        return;
      }

      if (sync.ready) {
        const liveNodes = sync.children(currentFolder.id).filter((n) => !n.is_trashed);
        // The CRDT engine flips `ready` once `start()` resolves, which can
        // beat the actual snapshot for catch-up paths or when the server
        // returns an empty initial frame. Falling through to fetchFiles in
        // that case prevents the Files tab from rendering the empty state
        // for an existing account on first paint after login.
        //
        // 0797 — For a NESTED folder we navigated into, its own node is present
        // in the in-memory tree, which means the snapshot for this subtree has
        // loaded. An empty children list is therefore authoritative: render the
        // empty folder instantly from memory instead of falling through to a
        // slow network fetch (the cause of the laggy empty-folder load). The
        // root (id === null) keeps the conservative guard so an existing account
        // never flashes the empty state during the catch-up race.
        const folderResolvedInTree =
          currentFolder.id !== null && sync.getNode(currentFolder.id) !== undefined;
        const haveAuthoritativeData =
          liveNodes.length > 0 || (cachedFolderFiles?.length ?? 0) > 0 || folderResolvedInTree;
        if (haveAuthoritativeData) {
          supersedeInFlightFetch();
          applyFilesForFolder(
            currentFolder.id,
            entriesFromNodes(liveNodes),
            // When the folder is resolved-empty in the tree, don't preserve a
            // stale cache — clear to the real (empty) state.
            { preserveCachedOnEmpty: !folderResolvedInTree },
          );
          lastLoadedFolderRef.current = currentFolder.id;
          void resolvePoolLocations(currentFolder.id, liveNodes);
          setLoading(false);
          setError(null);
          setHasLoadedOnceTrue();
          return;
        }
      }
      fetchFiles(currentFolder.id);
      lastLoadedFolderRef.current = currentFolder.id;
      // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [currentFolder.id, fetchFiles, unlockAttempted, sync.ready, setHasLoadedOnceTrue])
  );

  // Live sync updates: when treeVersion changes while the screen is focused
  // and sync is ready, re-derive the file list from the CRDT tree. This is
  // separate from the useFocusEffect above so that returning from a child
  // screen does NOT redundantly re-derive (which caused a race where only
  // a partial result replaced the full list).
  useEffect(() => {
    if (!isFocused || !sync.ready || !unlockAttempted) return;
    if (lastLoadedFolderRef.current !== currentFolder.id) return;
    const liveNodes = sync.children(currentFolder.id).filter((n) => !n.is_trashed);
    if (liveNodes.length > 0) {
      supersedeInFlightFetch();
      applyFilesForFolder(
        currentFolder.id,
        entriesFromNodes(liveNodes),
        { preserveCachedOnEmpty: true },
      );
      void resolvePoolLocations(currentFolder.id, liveNodes);
    }
    // Re-derive whenever the tree mutates (treeVersion bumps on every op).
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [isFocused, sync.treeVersion]);

  // Belt-and-braces: on auth+unlock transition, ensure at least one fetch has
  // been kicked even if the focus effect was suppressed. Idempotent — the
  // ref guard prevents firing more than once per login and we skip when the
  // focus effect already produced authoritative data.
  const loginFetchKickedRef = useRef(false);
  useEffect(() => {
    if (!isAuthenticated || !unlockAttempted) {
      loginFetchKickedRef.current = false;
      lastLoadedFolderRef.current = undefined;
      return;
    }
    if (loginFetchKickedRef.current) return;
    if (hasLoadedOnceRef.current) {
      loginFetchKickedRef.current = true;
      return;
    }
    loginFetchKickedRef.current = true;
    void fetchFiles(currentFolder.id, false);
  }, [isAuthenticated, unlockAttempted, currentFolder.id, fetchFiles]);

  // ------------------------------------------------------------------
  // One owner of "Drive is fresh": foreground, unlock and share-import all
  // re-list the folder on screen through the same silent, throttled path.
  // (Live changes and reconnect catch-up arrive through the sync tree.)
  // ------------------------------------------------------------------
  const currentFolderIdRef = useRef(currentFolder.id);
  currentFolderIdRef.current = currentFolder.id;
  const syncReadyRef = useRef(sync.ready);
  syncReadyRef.current = sync.ready;
  const fetchFilesRef = useRef(fetchFiles);
  fetchFilesRef.current = fetchFiles;
  const lastFreshnessRefreshAtRef = useRef<number | null>(null);
  const freshnessRefresh = useCallback((reason: string) => {
    if (!hasLoadedOnceRef.current) return; // first load is owned by the focus effect
    // When sync is live, a foreground return is covered by its catch-up (changes arrive
    // through the tree); only unlock and import need a REST listing.
    if (reason === 'foreground' && syncReadyRef.current) return;
    // One listing at a time: an import still goes through (it supersedes the running one).
    if (reason !== 'share-import' && fetchesInFlightRef.current > 0) return;
    const now = Date.now();
    // An import finishing right after the foreground refresh must still land, so it skips the throttle.
    if (reason !== 'share-import' && !shouldRunFreshnessRefresh({ lastRunAt: lastFreshnessRefreshAtRef.current, now })) return;
    lastFreshnessRefreshAtRef.current = now;
    recordRuntimeTrace('files.freshness_refresh', { reason, parentId: currentFolderIdRef.current });
    void fetchFilesRef.current(currentFolderIdRef.current, true, { silent: true });
  }, []);

  useEffect(() => {
    // Only a return from a real background period; 'inactive' alone is the Face ID
    // sheet, Control Center or the app switcher peek.
    let leftTheAppAt: number | null = null;
    const sub = AppState.addEventListener('change', (next) => {
      if (next === 'background' && leftTheAppAt === null) leftTheAppAt = Date.now();
      if (next === 'active') {
        if (leftTheAppAt !== null && Date.now() - leftTheAppAt >= FOREGROUND_MIN_BACKGROUND_MS) {
          freshnessRefresh('foreground');
        }
        leftTheAppAt = null;
      }
    });
    return () => sub.remove();
  }, [freshnessRefresh]);

  useEffect(() => onDriveRefreshRequest((reason) => freshnessRefresh(reason)), [freshnessRefresh]);

  const wasUnlockedRef = useRef(isUnlocked);
  useEffect(() => {
    if (isUnlocked && !wasUnlockedRef.current) freshnessRefresh('unlock');
    wasUnlockedRef.current = isUnlocked;
  }, [isUnlocked, freshnessRefresh]);


  // Storage usage — fetched once on mount, refreshed alongside pull-to-refresh
  const fetchUsage = useCallback(async () => {
    try {
      setUsage(await getStorageUsage());
    } catch {
      // Endpoint may be unavailable in dev — silently skip the banner
    }
  }, []);

  useEffect(() => {
    fetchUsage();
  }, [fetchUsage]);

  // ------------------------------------------------------------------
  // Navigation handlers
  // ------------------------------------------------------------------

  const navigateToFolder = useCallback((folder: FileEntry) => {
    const name = decryptedNames[folder.id] ?? displayName(folder);
    const params = searchActive
      ? buildFolderRouteParams(
          { id: folder.id, name, parentId: folder.parent_id ?? null },
          allEntries(),
        )
      : {
          folderId: folder.id,
          name,
          path: appendFolderToBreadcrumbStack(folderStack, { id: folder.id, name }),
        };
    navigation.push('Folder', params);
  }, [allEntries, decryptedNames, folderStack, navigation, searchActive]);

  const navigateToBreadcrumb = useCallback((index: number) => {
    const target = folderStack[index];
    if (!target) return;
    if (target.id === null) {
      navigation.navigate('Drive', { action: 'root' });
      return;
    }

    const routes = navigation.getState().routes;
    const existingIndex = routes.findIndex((candidate) => (
      candidate.name === 'Folder' && candidate.params?.folderId === target.id
    ));
    if (existingIndex >= 0) {
      const popCount = routes.length - existingIndex - 1;
      if (popCount > 0) navigation.pop(popCount);
      return;
    }

    navigation.replace('Folder', {
      folderId: target.id,
      name: target.name,
      path: folderStack.slice(0, index + 1),
    });
  }, [folderStack, navigation]);

  useAndroidFilesBack({
    selecting: selectMode,
    searching: searchActive,
    folderDepth: 1,
    exitSelection: () => {
      setSelectMode(false);
      setSelectedIds(new Set());
    },
    closeSearch: () => {
      setSearchActive(false);
      setSearchQuery('');
    },
    goToParent: () => navigation.goBack(),
  });

  // Open the collapsed-breadcrumb popover, measuring the "…" chip so the popover
  // hangs directly under it.
  const openBreadcrumbPopover = useCallback(() => {
    Haptics.selectionAsync();
    breadcrumbChipRef.current?.measureInWindow((x, y, width, height) => {
      setBreadcrumbAnchor({ x, y, width, height });
      setBreadcrumbPopoverOpen(true);
    });
  }, []);

  const onBreadcrumbCrumbPress = useCallback((stackIndex: number) => {
    setBreadcrumbPopoverOpen(false);
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    navigateToBreadcrumb(stackIndex);
  }, [navigateToBreadcrumb]);

  // Task 1685 fix 7 — durable resume affordance. api.ts records, once per
  // upload attempt, a per-file pointer (fileId → resumeKey + sourceUri + name
  // + parent + mime + size). This memo map caches the per-file lookups so
  // repeated taps never repeat SecureStore reads; the first tap after a
  // relaunch pays a single local read (ms), not a network round-trip.
  const resumeInfosRef = useRef<Map<string, UploadResumeInfo | null>>(new Map());
  const getResumeInfoForTap = useCallback(async (fileId: string): Promise<UploadResumeInfo | null> => {
    const memo = resumeInfosRef.current.get(fileId);
    if (memo !== undefined) return memo;
    const info = await getUploadResumeForFile(fileId).catch(() => null);
    resumeInfosRef.current.set(fileId, info);
    return info;
  }, []);

  // 1303 — a pending (never-finalized) upload placeholder gets a real
  // affordance instead of a dead-end toast: tap → status + Discard. Discard
  // trashes the row server-side (stale_upload_cleanup reaps its blobs at the
  // 7-day mark regardless) and drops it from the visible list immediately.
  // Task 1685 fix 7 — the discarded attempt's resume pointer is dropped too.
  const discardPendingUpload = useCallback(async (file: FileEntry) => {
    void forgetUploadResume(file.id);
    resumeInfosRef.current.set(file.id, null);
    try {
      // Task 1683f: discarding a pending upload cancels its in-flight engine
      // too (same contract as trash).
      abortUploadForFile(file.id);
      void abandonFileUpload(file.id).catch(() => {});
      await deleteFile(file.id);
      void removeFromFileProviderCache([file.id]);
      setFiles((prev) => prev.filter((f) => f.id !== file.id));
      showToast({ type: 'success', message: 'Pending upload discarded' });
      fetchFiles(currentFolder.id, true);
    } catch (err) {
      showToast({ type: 'error', message: `Couldn't discard: ${friendlyError(err)}` });
    }
  }, [currentFolder.id, fetchFiles, showToast]);

  // Task 1685 fix 7 — actually resume an interrupted attempt: re-run
  // encryptedUpload with the recorded inputs. api.ts recomputes the identical
  // resumeKey, finds the stored resume state and continues from
  // lastUploadedChunkIndex against the same upload session; if the server
  // swept the session in the meantime, its bounded re-init takeover restarts
  // it under the same file id. Requires the recorded source file to still
  // exist — an evicted cache copy honestly reports instead of faking resume.
  const resumePendingUpload = useCallback(async (file: FileEntry, info: UploadResumeInfo) => {
    const sourceInfo = await FileSystem.getInfoAsync(info.sourceUri).catch(() => ({ exists: false }) as { exists: boolean });
    if (!sourceInfo.exists) {
      showToast({
        type: 'error',
        message: `"${info.name}" is no longer on this device, so this upload can't continue. Discard it and add the file again.`,
      });
      return;
    }

    // Task 1685 review should-fix 1 — a resume is an upload loop like any
    // other: it queues behind a running batch instead of becoming a second
    // concurrent writer on the single upload card.
    const runResume = async (): Promise<void> => {
      const loc = trustLocation(undefined);
      const display = info.name || displayName(file) || 'file';
      setUpload({ fileName: display, stage: 2, percent: 0, place: loc.place, region: loc.region });
      const allowProgress = createProgressThrottle(UPLOAD_PROGRESS_MIN_INTERVAL_MS);
      // Task SF-0001 (mobile#259 review M2): a pointer from before the rule may
      // carry the id the SERVER chose; that resume restarts as a new create
      // under an id minted here (its old session is abandoned by the upload).
      const target = await resumeUploadFileId(info, generateFileId);
      activeUploadFileIdRef.current = target.fileId;
      // mobile#259 round 3: the run registers under the NEW id, but the row the
      // user can tap (and Discard) is still the old one. Register the old id
      // too and forward it into the run, so Discard stops the restarted upload.
      const restartedAbort = target.restarted ? registerUploadAbort(file.id) : undefined;
      try {
        // An interrupted OVERWRITE resumes as an overwrite: the row already carries a sealed name. Hand the
        // upload that row's CURRENT sealed name, read now (the list copy may be behind a rename).
        const currentNameEncrypted = !target.restarted && file.name_encrypted
          ? await readCurrentNameEncrypted(target.fileId)
          : undefined;
        const uploaded = await encryptedUpload({
          fileId: target.fileId,
          signal: restartedAbort,
          v2InitNameEncrypted: currentNameEncrypted,
          uri: info.sourceUri,
          name: info.name,
          parentId: info.parentId ?? undefined,
          mimeType: info.mimeType ?? undefined,
          encryptChunkFn: encryptChunk,
          encryptMetadataFn: encryptMetadata,
          masterKeyHandleId: getMasterKeyHandleId(),
          onProgress: (progress) => {
            if (!allowProgress.allow(progress)) return;
            const percent = progress.bytesTotal > 0
              ? Math.round((progress.bytesUploaded / progress.bytesTotal) * 100)
              : 0;
            setUpload((prev) => {
              const base = prev ?? { fileName: display, stage: 2 as UploadStage, percent: 0, place: loc.place, region: loc.region };
              const stage: UploadStage = progress.phase === 'preparing' ? 1 : progress.phase === 'finalizing' ? 3 : 2;
              return {
                ...base,
                stage,
                percent,
                chunksUploaded: progress.chunksUploaded,
                chunksTotal: progress.chunksTotal,
                chunkSizeBytes: progress.chunkSizeBytes,
                bytesUploaded: progress.bytesUploaded,
                bytesTotal: progress.bytesTotal,
                cryptoBytesPerSec: progress.cryptoBytesPerSec,
                // Task 2062: the country the server named at init, while the bytes move.
                place: progress.storageCountry ?? base.place,
              };
            });
          },
        });
        const finalLoc = trustLocation(uploaded.storage_pool_id, uploaded);
        setUpload({ fileName: display, stage: 'done', percent: 100, place: finalLoc.place, region: finalLoc.region });
        const copyUri = info.sourceUri;
        if (currentNameEncrypted) await dropPreviewCache(uploaded.id, info.name, info.mimeType);
        const seedPreview = queueRawUploadedPreview(uploaded.id, info.name, info.mimeType, copyUri, uploaded.size_bytes);
        setFiles((prev) => upsertFileEntry(prev, uploaded));
        indexFile(uploaded.id, toSearchIndexEntry(uploaded, info.name, currentFolder.id));
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
        showToast({ type: 'success', message: `"${display}" stored in ${finalLoc.place}` });
        fetchFiles(currentFolder.id, true);
        setTimeout(() => setUpload((cur) => (cur && cur.stage === 'done' ? null : cur)), 1800);
        // Resume pointer is spent — the upload completed.
        void forgetUploadResume(uploaded.id);
        resumeInfosRef.current.set(uploaded.id, null);
        if (target.restarted) {
          void forgetUploadResume(file.id);
          resumeInfosRef.current.set(file.id, null);
        }
        // Post-crash the thumbnail jobs never ran: regenerate both variants
        // through the bounded queue, then clean up the plaintext upload copy
        // (only the screen-owned `upload-*` cache file — never the picker's own).
        void Promise.allSettled([
          seedPreview,
          thumbnailUploadQueue.run(() => generateAndUploadThumbnail(uploaded.id, copyUri, info.mimeType, getFileKeyBytes, 'medium', thumbSealer(uploaded.id, uploaded.name_encrypted))),
          thumbnailUploadQueue.run(() => generateAndUploadThumbnail(uploaded.id, copyUri, info.mimeType, getFileKeyBytes, 'small', thumbSealer(uploaded.id, uploaded.name_encrypted))),
          thumbnailUploadQueue.run(() => generateAndUploadThumbnail(uploaded.id, copyUri, info.mimeType, getFileKeyBytes, 'large', thumbSealer(uploaded.id, uploaded.name_encrypted))),
        ]).then(() => {
          const leaf = copyUri.split('/').pop() ?? '';
          if (leaf.startsWith('upload-')) void discardUploadCacheCopy(copyUri, '');
        });
      } catch (err) {
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Error);
        if (err instanceof ApiError && isAccountRefusalCode(err.code)) requestAccountStateRefresh();
        showToast({ type: 'error', message: `Resume failed: ${friendlyError(err)}` });
        setUpload(null);
        // The attempt may have advanced since — re-read the pointer next tap.
        resumeInfosRef.current.delete(file.id);
      } finally {
        activeUploadFileIdRef.current = null;
        settleUploadSignal(file.id, restartedAbort);
      }
    };

    const gate = uploadGateRef.current!;
    if (gate.isBusy()) {
      showToast({ type: 'info', message: 'Resume queued — it starts when the current upload finishes.' });
    }
    void gate.run(runResume).catch(() => {
      // The resume path toasts its own failures; this only guards the gate.
    });
  }, [currentFolder.id, fetchFiles, showToast, encryptChunk, encryptMetadata, getMasterKeyHandleId, getFileKeyBytes, indexFile, thumbSealer]);

  // Task 1685 fix 3 — respond to the tap IMMEDIATELY. The old handler awaited
  // getUploadStatus (a network round-trip) BEFORE showing anything, which read
  // as "I tap and nothing happens for a long time". The dialog now opens with
  // local state alone; the server status refines asynchronously and only
  // reconciles the list — never a second, stacked dialog.
  const handlePendingUpload = useCallback(async (file: FileEntry) => {
    const resumeInfo = await getResumeInfoForTap(file.id);
    // Task 1685 review should-fix 2 — never offer Resume for a row that is
    // uploading RIGHT NOW (or while any upload loop runs): a duplicate resume
    // would double-PUT chunks / double-finalize. For a fresh upload the row's
    // server id isn't known client-side until the attempt finishes, so the
    // gate's busy flag carries that case; the ref pins the resume-of-resume row.
    const gate = uploadGateRef.current!;
    const uploadInFlight = gate.isBusy() || activeUploadFileIdRef.current !== null;
    const offerResume = canOfferResume(resumeInfo, activeUploadFileIdRef.current, file.id, uploadInFlight);
    // mobile#259 round 3: a pointer from before the client-minted-id rule
    // restarts from the first part (resumeUploadFileId); say so.
    const detail = offerResume
      ? resumeInfo!.selfMinted === true
        ? `"${resumeInfo!.name}" was interrupted before it finished. Resume continues the upload with the parts that were already stored.`
        : `"${resumeInfo!.name}" was interrupted before it finished. Resume uploads it again from the start.`
      : uploadInFlight
        ? 'An upload is in progress right now. Discarding removes this placeholder and its stored chunks. To upload the file again, add it from its source.'
        : 'This upload never finished.\n\nDiscarding removes this placeholder and its stored chunks. To upload the file, add it again from its source.';
    const buttons: Array<{ text: string; style?: 'cancel' | 'default' | 'destructive'; onPress?: () => void }> = [];
    if (offerResume && resumeInfo) {
      buttons.push({ text: 'Resume upload', onPress: () => { void resumePendingUpload(file, resumeInfo); } });
    }
    buttons.push({ text: 'Discard upload', style: 'destructive', onPress: () => { void discardPendingUpload(file); } });
    buttons.push({ text: 'Keep', style: 'cancel' });
    Alert.alert(offerResume ? 'Upload pending — can resume' : 'Upload pending', detail, buttons);
    // Async refinement — silent. If the server already finished the upload,
    // refresh so the stale placeholder goes away; otherwise nothing to say
    // that the dialog didn't already say.
    void (async () => {
      try {
        const status = await getUploadStatus(file.id);
        if (!status.is_uploading) fetchFiles(currentFolder.id, true);
      } catch {
        // unreachable server — the dialog already offered its ways out
      }
    })();
  }, [currentFolder.id, discardPendingUpload, fetchFiles, getResumeInfoForTap, resumePendingUpload]);

  const ensureFileReady = useCallback(async (file: FileEntry): Promise<boolean> => {
    if (file.is_folder) return true;
    if (file.is_uploading === true) {
      showToast({ type: 'info', message: 'Upload is still pending. Finish or retry the upload before opening this file.' });
      return false;
    }
    // Older cached and production rows omit this field for completed files.
    // A tap must not wait on the upload-status endpoint before navigation;
    // explicit pending rows are handled above and by openFilesEntry.
    return true;
  }, [showToast]);

  const openFile = useCallback(
    async (file: FileEntry) => {
      try {
        // Locked folders prompt inside openFilesEntry; locked files are gated
        // by PreviewScreen alone (a prompt here too asked for Face ID twice).
        // Keep ALL gating in open-lock-gate.ts — its test source-checks this body.
        await openFilesEntryGuardRef.current!(file, {
          navigateToFolder,
          handlePendingUpload,
          ensureFileReady,
          openPreview: (f) =>
            navigation.navigate('Preview', {
              fileId: f.id,
              fileName: decryptedNames[f.id] ?? displayName(f),
              mimeType: mimeTypeFor(f) ?? undefined,
              sizeBytes: f.size_bytes,
              createdAt: f.created_at,
              chunkCount: f.chunk_count,
              versionNumber: f.version_number,
              storagePoolId: f.storage_pool_id ?? null,
              // 0883 — let Preview auto self-repair a missing thumbnail for this
              // owner media file from the downloaded plaintext (undefined ⇒ skip).
              hasThumbnail: f.has_thumbnail,
              thumbnailBytes: f.thumbnail_bytes,
              hasPreview: f.has_preview,
              previewFormat: f.preview_format ?? null,
              previewPx: f.preview_px ?? null,
              previewBytes: f.preview_bytes ?? null,
              // File-request uploads (0643): pass the sealed-key fields so Preview
              // decrypts with the request content key, not the master-key path.
              fileRequestId: f.file_request_id ?? null,
              senderEphemeralPubkey: f.sender_ephemeral_pubkey ?? null,
              wrappedContentKey: f.wrapped_content_key ?? null,
            }),
        });
      } catch {
        showToast({ type: 'error', message: "Couldn't open file" });
      }
    },
    [navigateToFolder, navigation, decryptedNames, mimeTypeFor, ensureFileReady, handlePendingUpload, showToast],
  );

  const handleRefresh = useCallback(() => {
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    fetchFiles(currentFolder.id, true);
  }, [currentFolder.id, fetchFiles]);

  // The same pull-to-refresh control for the list, its skeleton and the error
  // view, so the gesture is never missing. Select mode drops it entirely.
  const pullToRefreshControl = (
    <RefreshControl
      refreshing={refreshing}
      onRefresh={handleRefresh}
      tintColor={c.amber}
      colors={[c.amber]}
      // Without this the spinner appears underneath the floating header.
      progressViewOffset={headerHeight}
    />
  );

  const handleReviewBackup = useCallback(() => {
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    (navigation.navigate as any)('Tabs', { screen: 'Settings' });
  }, [navigation]);

  const pickAndUploadFile = useCallback(async () => {
    const uploadTrace = createManualUploadTrace(recordRuntimeTrace);
    if (!phraseVerified) {
      Alert.alert(
        'Save your master key first',
        'Verify your master key before uploading. Go to Settings → Security to complete verification.',
        [{ text: 'OK' }],
      );
      return;
    }
    if (blockIfReadOnly()) return;
    let picked: DocumentPicker.DocumentPickerResult;
    try {
      picked = await DocumentPicker.getDocumentAsync({
        copyToCacheDirectory: true,
        multiple: false,
      });
    } catch (err) {
      uploadTrace.mark('picker_failed');
      Alert.alert('Error', friendlyError(err));
      return;
    }
    if (picked.canceled || !picked.assets?.[0]) {
      uploadTrace.mark('picker_cancelled');
      return;
    }

    const asset = picked.assets[0];
    uploadTrace.mark('picker_return', { sizeBytes: asset.size ?? null });
    let uploadFileId = await generateFileId();   // new UUID by default
    let uploadFileName = asset.name;       // original name by default
    // Task SF-0001 (mobile#259 review M9): the listed row the user chose to
    // overwrite; an add-only member's 403 falls back to a new file.
    let replacingExistingId: string | undefined;
    const gate = uploadGateRef.current!;
    const queued = gate.isBusy();
    let optimisticRowId: string | null = null;
    let optimisticReplacedExisting = false;

    const showPendingRow = (id: string, name: string, showUploadCard = true) => {
      const now = new Date().toISOString();
      setFiles((prev) => {
        const existingIndex = prev.findIndex((entry) => entry.id === id);
        if (existingIndex >= 0) {
          optimisticReplacedExisting = true;
          return prev.map((entry, index) => index === existingIndex ? { ...entry, is_uploading: true } : entry);
        }
        return upsertFileEntry(prev, {
          id,
          name_encrypted: '',
          mime_type: asset.mimeType ?? null,
          size_bytes: asset.size ?? 0,
          is_folder: false,
          is_uploading: true,
          chunk_count: 1,
          created_at: now,
          updated_at: now,
          parent_id: currentFolder.id,
        });
      });
      setDecryptedNames((prev) => ({ ...prev, [id]: name }));
      if (showUploadCard) {
        const loc = trustLocation(undefined);
        setUpload({ fileName: name, stage: 1, percent: 0, place: loc.place, region: loc.region });
      }
      optimisticRowId = id;
      uploadTrace.mark('row_visible');
    };

    const removePendingRow = (id: string) => {
      setFiles((prev) => prev.filter((entry) => entry.id !== id));
      setDecryptedNames((prev) => {
        const next = { ...prev };
        delete next[id];
        return next;
      });
      optimisticRowId = null;
    };

    if (queued) {
      uploadTrace.mark('queued');
      showToast({ type: 'info', message: 'Upload queued — it starts when the current one finishes.' });
      showPendingRow(uploadFileId, uploadFileName, false);
    } else {
      showPendingRow(uploadFileId, uploadFileName);
    }

    // ── Conflict check (task 1685 fix 6 — prompt, never silent) ────────────
    // The old auto-version shortcut (same name + size differs → version with
    // NO prompt) is gone: every conflict asks. Wait for the folder's decrypted
    // names first — findConflict returns null when they lag, which used to
    // mean the check silently passed.
    uploadTrace.mark('name_hydration_wait_start');
    await waitForFolderNames();
    uploadTrace.mark('name_hydration_wait_done');

    const existingFile = findConflict(asset.name);
    if (existingFile) {
      if (optimisticRowId) removePendingRow(optimisticRowId);
      const uniqueName = getUniqueMobileName(asset.name, folderFileNames());
      const choice = await promptFileConflict(asset.name, existingFile.id, uniqueName);
      if (choice.action === 'cancel') {
        if (!queued) setUpload(null);
        uploadTrace.mark('cancelled_at_conflict');
        return;
      }
      if (choice.action === 'overwrite') {
        // Reuse the existing file ID → server stores a new version of it
        uploadFileId = existingFile.id;
        replacingExistingId = existingFile.id;
      } else {
        // Keep both: upload under the suffixed name with a fresh ID
        uploadFileName = choice.finalName;
      }
      showPendingRow(uploadFileId, uploadFileName, !queued);
    }

    // Task 1685 review should-fix 1 — the upload itself is the gated unit: the
    // picker and the conflict prompt stay immediate, the bytes wait their turn.
    const runSingleFile = async (): Promise<void> => {
      const loc = trustLocation(undefined);
      setUpload({ fileName: uploadFileName, stage: 1, percent: 0, place: loc.place, region: loc.region });
      if (optimisticRowId === null) showPendingRow(uploadFileId, uploadFileName);
      uploadTrace.mark('queue_start');
      // Task 1685 fix 5 — surface progress at ≈4 Hz, not per native poll tick:
      // setUpload re-renders this 5,400-line screen + its FlatList per call.
      const allowProgress = createProgressThrottle(UPLOAD_PROGRESS_MIN_INTERVAL_MS);
      activeUploadFileIdRef.current = uploadFileId;
      try {
        uploadTrace.mark('encrypted_upload_start');
        const uploaded = await uploadReplacingOrAdding(replacingExistingId, uploadFileId, generateFileId, (targetFileId, replacing, currentNameEncrypted) => encryptedUpload({
          fileId: targetFileId,
          uri: asset.uri,
          name: uploadFileName,
          parentId: currentFolder.id ?? undefined,
          mimeType: asset.mimeType ?? undefined,
          v2InitNameEncrypted: replacing ? currentNameEncrypted : undefined,
          encryptChunkFn: encryptChunk,
          encryptMetadataFn: encryptMetadata,
          masterKeyHandleId: getMasterKeyHandleId(),
          onProgress: (progress) => {
            uploadTrace.progress(progress);
            if (!allowProgress.allow(progress)) return;
            const percent = progress.bytesTotal > 0
              ? Math.round((progress.bytesUploaded / progress.bytesTotal) * 100)
              : 0;
            setUpload((prev) => {
              const base = prev ?? { fileName: asset.name, stage: 1 as UploadStage, percent: 0, place: loc.place, region: loc.region };
              const stage: UploadStage = progress.phase === 'preparing' ? 1 : progress.phase === 'finalizing' ? 3 : 2;
              return {
                ...base,
                stage,
                percent,
                chunksUploaded: progress.chunksUploaded,
                chunksTotal: progress.chunksTotal,
                chunkSizeBytes: progress.chunkSizeBytes,
                bytesUploaded: progress.bytesUploaded,
                bytesTotal: progress.bytesTotal,
                cryptoBytesPerSec: progress.cryptoBytesPerSec,
                // Task 2062: the country the server named at init, while the bytes move.
                place: progress.storageCountry ?? base.place,
              };
            });
          },
        }));
        uploadTrace.mark('complete_done');
        if (uploaded.id === replacingExistingId) await dropPreviewCache(uploaded.id, uploadFileName, asset.mimeType ?? null);
        uploadTrace.mark('shared_key_outcome_done', {
          outcome: sharedKeyOutcome(uploaded.id) ?? 'clear',
        });
        const completed: FileEntry = {
          ...uploaded,
          mime_type: uploaded.mime_type ?? asset.mimeType ?? null,
          parent_id: uploaded.parent_id === undefined ? currentFolder.id : uploaded.parent_id,
          is_uploading: false,
        };
        const finalLoc = trustLocation(completed.storage_pool_id, completed);
        setUpload({ fileName: uploadFileName, stage: 'done', percent: 100, place: finalLoc.place, region: finalLoc.region });
        const pendingId = optimisticRowId;
        const seedPreview = queueRawUploadedPreview(completed.id, uploadFileName, asset.mimeType, asset.uri, completed.size_bytes);
        setFiles((prev) => reconcileCompletedUploadRows(prev, pendingId, completed, optimisticReplacedExisting));
        setDecryptedNames((prev) => {
          const next = { ...prev, [completed.id]: uploadFileName };
          if (pendingId && pendingId !== completed.id && !optimisticReplacedExisting) delete next[pendingId];
          return next;
        });
        optimisticRowId = completed.id;
        uploadTrace.mark('local_row_complete');
        // Add to the encrypted search index so the new file is searchable
        // across the whole vault from the next keystroke. Let React commit the
        // completed row before cloning the index for this background update.
        setTimeout(() => {
          indexFile(completed.id, toSearchIndexEntry(completed, uploadFileName, currentFolder.id));
          uploadTrace.mark('search_index_done');
        }, 0);
        void syncDecryptedEntriesToFileProvider(
          [completed],
          { [completed.id]: uploadFileName },
          currentFolder.id,
        ).then((count) => {
          uploadTrace.mark('file_provider_done', { count });
        }).catch((err) => {
          uploadTrace.mark('file_provider_failed', { errorName: err instanceof Error ? err.name : typeof err });
        });
        void loadFileIndex({ force: true }).then((result) => {
          uploadTrace.mark('file_index_revalidate_done', {
            source: result.source,
            count: result.files?.length ?? 0,
          });
        }).catch((err) => {
          uploadTrace.mark('file_index_revalidate_failed', { errorName: err instanceof Error ? err.name : typeof err });
        });
        // Fire-and-forget: generate + upload medium and large encrypted thumbnails for media files.
        // Task 1685 fix 4 — bounded: both variants go through the shared 2-slot
        // queue, so a burst of manual uploads can't stack unbounded full-image
        // decodes (the bulk-crash class of task 1669).
        void Promise.allSettled([
          seedPreview,
          thumbnailUploadQueue.run(() => generateAndUploadThumbnail(completed.id, asset.uri, asset.mimeType ?? null, getFileKeyBytes, 'medium', thumbSealer(completed.id, completed.name_encrypted))),
          thumbnailUploadQueue.run(() => generateAndUploadThumbnail(completed.id, asset.uri, asset.mimeType ?? null, getFileKeyBytes, 'small', thumbSealer(completed.id, completed.name_encrypted))),
          thumbnailUploadQueue.run(() => generateAndUploadThumbnail(completed.id, asset.uri, asset.mimeType ?? null, getFileKeyBytes, 'large', thumbSealer(completed.id, completed.name_encrypted))),
        ]).then((results) => {
          uploadTrace.mark('thumbnails_done', { rejected: results.filter((result) => result.status === 'rejected').length });
        });
        void Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
        donateSiriShortcut('upload');
        showToast({ type: 'success', message: `"${uploadFileName}" stored in ${finalLoc.place}` });
        void fetchFiles(currentFolder.id, true, { silent: true }).then(() => {
          uploadTrace.mark('refresh_done');
        });
        uploadTrace.mark('post_upload_scheduled');
        // Hold the "Stored · Key stayed here" flash briefly before clearing.
        setTimeout(() => setUpload((cur) => (cur && cur.stage === 'done' ? null : cur)), 1800);
      } catch (err) {
        uploadTrace.mark('failed', { errorName: err instanceof Error ? err.name : typeof err });
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Error);
        // Task 1037: a trial that lapsed while the app was open shows up here
        // first. Re-read the account so the banner and backup follow.
        if (err instanceof ApiError && isAccountRefusalCode(err.code)) requestAccountStateRefresh();
        showToast({ type: 'error', message: `Upload failed: ${friendlyError(err)}` });
        setUpload(null);
        if (optimisticRowId) {
          if (optimisticReplacedExisting) {
            setFiles((prev) => prev.map((entry) => entry.id === optimisticRowId ? { ...entry, is_uploading: false } : entry));
          } else {
            removePendingRow(optimisticRowId);
          }
        }
      } finally {
        activeUploadFileIdRef.current = null;
      }
    };

    void gate.run(runSingleFile).catch(() => {
      // The single-file path toasts its own failure; this only guards the gate.
    });
  }, [currentFolder.id, fetchFiles, phraseVerified, blockIfReadOnly, showToast, findConflict, waitForFolderNames, folderFileNames, encryptChunk, encryptMetadata, indexFile, thumbSealer]);

  const pickAndUploadPhotos = useCallback(async () => {
    if (!phraseVerified) {
      Alert.alert(
        'Save your master key first',
        'Verify your master key before uploading. Go to Settings → Security to complete verification.',
        [{ text: 'OK' }],
      );
      return;
    }
    if (blockIfReadOnly()) return;
    const { status } = await ImagePicker.requestMediaLibraryPermissionsAsync();
    if (status !== 'granted') {
      Alert.alert('Permission required', 'Allow photo library access to upload photos.');
      return;
    }

    let picked: ImagePicker.ImagePickerResult;
    try {
      picked = await ImagePicker.launchImageLibraryAsync({
        // 1292 — the menu item says "Upload photo or video"; the picker excluded videos.
        mediaTypes: ['images', 'videos'],
        allowsMultipleSelection: true,
        quality: 1,
        // 1294 follow-up (Guus, device: "i select videos but doesnt work. photo does work."):
        // by default PHPicker TRANSCODES videos to a "compatible" representation (H.265 -> H.264)
        // before resolving — a minutes-long, zero-feedback export for a real camera video, which
        // reads as the picker doing nothing (confirmed on sim: a 12.8 MB HEVC arrived as 38 MB
        // H.264). We are an E2E storage app: store the user's ORIGINAL bytes, don't transcode.
        preferredAssetRepresentationMode: ImagePicker.UIImagePickerPreferredAssetRepresentationMode.Current,
      });
    } catch (err) {
      Alert.alert('Error', friendlyError(err));
      return;
    }
    if (picked.canceled || picked.assets.length === 0) return;

    // Task 1685 review should-fix 1 — the batch loop is the gated unit: the
    // picker stays immediate, the upload waits its turn behind any running
    // loop instead of starting a second concurrent serial loop (two writers
    // on the single `upload` card state, two encrypted streams).
    const runBatch = async (): Promise<void> => {
      // Task 1685 fix 6 — pre-upload existence check. Wait for the folder's
      // decrypted names first (the old findConflict returned null while they
      // lagged, so the check silently passed), match every picked name against
      // the current folder, and ASK per conflicting file — with an
      // apply-to-remaining shortcut — before any bytes move. The old batch flow
      // decided silently: auto-version on size-differs, auto-rename otherwise,
      // which is exactly how re-uploading after a crash duplicated everything.
      const total = picked.assets.length;
      await waitForFolderNames();
      const folderNamesById: Record<string, string> = {};
      for (const f of files) {
        if (f.is_folder) continue;
        const n = decryptedNamesRef.current[f.id];
        if (n) folderNamesById[f.id] = n;
      }
      const folderNameSet = new Set(Object.values(folderNamesById).map((n) => n.toLowerCase()));
  
      const rawNames: string[] = picked.assets.map((asset, index) => {
        const isVideo = asset.type === 'video';
        return asset.fileName ?? `${isVideo ? 'video' : 'photo'}-${Date.now()}-${index}.${isVideo ? 'mp4' : 'jpg'}`;
      });
  
      const conflicts: BatchConflictInput[] = [];
      for (let i = 0; i < total; i++) {
        const asset = picked.assets[i]!;
        if (!asset.uri) continue;
        const existingId = findDecryptedNameConflict(rawNames[i]!, folderNamesById);
        if (!existingId) continue;
        const existingRow = files.find((f) => f.id === existingId);
        if (!existingRow) continue;
        conflicts.push({
          index: i,
          incomingName: rawNames[i]!,
          incomingMimeType: asset.mimeType ?? null,
          incomingSizeBytes: asset.fileSize ?? null,
          existingId,
          existingName: folderNamesById[existingId] ?? displayName(existingRow),
          existingNameEncrypted: existingRow.name_encrypted ?? '',
          existingSizeBytes: existingRow.size_bytes ?? null,
        });
      }
  
      let skippedConflicts = 0;
      let batchDecisions = new Map<number, BatchDecision>();
      if (conflicts.length > 0) {
        const resolutions: Array<ConflictResolution | undefined> = new Array(conflicts.length).fill(undefined);
        let cancelledBatch = false;
        for (let c = 0; c < conflicts.length; c++) {
          if (resolutions[c]) continue;
          const conflict = conflicts[c]!;
          const choice = await promptBatchConflict(
            {
              incomingName: conflict.incomingName,
              incomingSizeBytes: conflict.incomingSizeBytes,
              existingName: conflict.existingName,
              existingSizeBytes: conflict.existingSizeBytes,
            },
            conflicts.length - c - 1,
          );
          if (choice === 'cancel') { cancelledBatch = true; break; }
          const resolved: ConflictResolution =
            choice === 'overwrite-rest' ? 'overwrite' : choice === 'skip-rest' ? 'skip' : choice;
          resolutions[c] = resolved;
          if (choice === 'overwrite-rest') resolutions.fill('overwrite', c + 1);
          if (choice === 'skip-rest') resolutions.fill('skip', c + 1);
        }
        if (cancelledBatch) {
          setUpload(null);
          return;
        }
        batchDecisions = planBatchResolutions(
          conflicts,
          resolutions as ConflictResolution[],
          new Set([...folderNameSet, ...rawNames.map((n) => n.toLowerCase())]),
        );
        for (const decision of batchDecisions.values()) {
          if (decision.action === 'skip') skippedConflicts += 1;
        }
      }
  
      let successCount = 0;
      let lastLoc = trustLocation(undefined);
      let lastName = '';
      // Track names already used in this batch to avoid duplicate suffixes.
      // Pre-seed with the planner's keep-both finals so a later plain upload of
      // the same name can never steal a reserved name.
      const usedInBatch = new Set<string>();
      for (const decision of batchDecisions.values()) {
        if (decision.action === 'keep-both') usedInBatch.add(decision.finalName.toLowerCase());
      }
      let exportFailures = 0;
      for (let i = 0; i < total; i++) {
        const asset = picked.assets[i]!;
        if (!asset.uri) {
          // iCloud-offloaded originals can fail to export (network, storage); a missing uri
          // would previously just skip with no signal — count and report honestly below.
          exportFailures += 1;
          continue;
        }
        const decision = batchDecisions.get(i);
        if (decision?.action === 'skip') continue;
  
        const isVideoAsset = asset.type === 'video';
        let name = rawNames[i]!;
        let fileId = await generateFileId();
        // Task SF-0001 (mobile#259 review M9): see the single-file path.
        let replacingExistingId: string | undefined;
        if (decision?.action === 'version-existing') {
          // Overwrite → a new version of the existing row (same id + name bytes).
          fileId = decision.existingId;
          replacingExistingId = decision.existingId;
        } else if (decision?.action === 'keep-both') {
          name = decision.finalName;
        } else if (usedInBatch.has(name.toLowerCase())) {
          // Plain within-batch duplicate (same name picked twice, neither row
          // conflicted server-side): suffix silently — the planner reserved
          // nothing for these, and the first occurrence keeps its plain name.
          name = getUniqueMobileName(name, new Set([...folderNameSet, ...usedInBatch]));
        }
        usedInBatch.add(name.toLowerCase());
  
        const display = total > 1 ? `${name} (${i + 1}/${total})` : name;
        lastName = display;
        setUpload({ fileName: display, stage: 1, percent: 0, place: lastLoc.place, region: lastLoc.region });
        // Task 1685 fix 5 — ≈4 Hz progress state, not per poll tick.
        const allowProgress = createProgressThrottle(UPLOAD_PROGRESS_MIN_INTERVAL_MS);
        activeUploadFileIdRef.current = fileId;
        // Task 1593 — the pre-encryption copy in Library/Caches (upload-*) is
        // plaintext: delete it once the upload and both thumbnails are done.
        let uploadUri: string | null = null;
        const preparationStartedAt = Date.now();
        recordRuntimeTrace('upload.photo.prepare_start', { fileId, batchIndex: i + 1, batchTotal: total, sizeBytes: asset.fileSize ?? null });
        try {
          uploadUri = await copyPhotoAssetToUploadCache(asset.uri, fileId, name);
          recordRuntimeTrace('upload.photo.source_ready', { fileId, elapsedMs: Date.now() - preparationStartedAt });
          const sourceUri = uploadUri;
          const uploaded = await uploadReplacingOrAdding(replacingExistingId, fileId, generateFileId, (targetFileId, replacing, currentNameEncrypted) => encryptedUpload({
            fileId: targetFileId,
            uri: sourceUri,
            name,
            parentId: currentFolder.id ?? undefined,
            mimeType: asset.mimeType ?? (isVideoAsset ? 'video/mp4' : 'image/jpeg'),
            v2InitNameEncrypted: replacing ? currentNameEncrypted : undefined,
            encryptChunkFn: encryptChunk,
            encryptMetadataFn: encryptMetadata,
            masterKeyHandleId: getMasterKeyHandleId(),
            onProgress: (progress) => {
              if (!allowProgress.allow(progress)) return;
              const percent = progress.bytesTotal > 0
                ? Math.round((progress.bytesUploaded / progress.bytesTotal) * 100)
                : 0;
              setUpload((prev) => {
                const base = prev ?? { fileName: display, stage: 1 as UploadStage, percent: 0, place: lastLoc.place, region: lastLoc.region };
                const stage: UploadStage = progress.phase === 'preparing' ? 1 : progress.phase === 'finalizing' ? 3 : 2;
                return {
                  ...base,
                  stage,
                  percent,
                  chunksUploaded: progress.chunksUploaded,
                  chunksTotal: progress.chunksTotal,
                  chunkSizeBytes: progress.chunkSizeBytes,
                  bytesUploaded: progress.bytesUploaded,
                  bytesTotal: progress.bytesTotal,
                  cryptoBytesPerSec: progress.cryptoBytesPerSec,
                  // Task 2062: the country the server named at init, while the bytes move.
                  place: progress.storageCountry ?? base.place,
                };
              });
            },
          }));
          // Retain the completed RAW source before publishing its row. Opening it
          // immediately must not download the same 50–100 MB we just uploaded.
          const copyUri = uploadUri;
          if (uploaded.id === replacingExistingId) await dropPreviewCache(uploaded.id, name, asset.mimeType ?? null);
          const seedPreview = queueRawUploadedPreview(uploaded.id, name, asset.mimeType, copyUri, uploaded.size_bytes);
          lastLoc = trustLocation(uploaded.storage_pool_id, uploaded);
          setFiles((prev) => upsertFileEntry(prev, uploaded));
          indexFile(uploaded.id, toSearchIndexEntry(uploaded, name, currentFolder.id));
          // Fire-and-forget: image picker only returns images, so always thumbnail (medium + large).
          // Task 1685 fix 4 — bounded: per-variant jobs in the shared 2-slot queue
          // (≤2 concurrent full-image decodes process-wide; queued jobs are just
          // closures, so a 64-asset batch can no longer stack 128 decodes).
          uploadUri = null;
          void Promise.allSettled([
            seedPreview,
            thumbnailUploadQueue.run(() => generateAndUploadThumbnail(uploaded.id, copyUri, asset.mimeType ?? 'image/jpeg', getFileKeyBytes, 'medium', thumbSealer(uploaded.id, uploaded.name_encrypted))),
            thumbnailUploadQueue.run(() => generateAndUploadThumbnail(uploaded.id, copyUri, asset.mimeType ?? 'image/jpeg', getFileKeyBytes, 'small', thumbSealer(uploaded.id, uploaded.name_encrypted))),
            thumbnailUploadQueue.run(() => generateAndUploadThumbnail(uploaded.id, copyUri, asset.mimeType ?? 'image/jpeg', getFileKeyBytes, 'large', thumbSealer(uploaded.id, uploaded.name_encrypted))),
          ]).then(() => discardUploadCacheCopy(copyUri, asset.uri));
          successCount += 1;
        } catch (err) {
          if (uploadUri) void discardUploadCacheCopy(uploadUri, asset.uri);
          console.warn('[UPLOAD] Error type:', typeof err, err instanceof Error ? err.constructor.name : 'unknown');
          console.warn('[UPLOAD] Error message:', err instanceof Error ? err.message : String(err));
          Haptics.notificationAsync(Haptics.NotificationFeedbackType.Error);
          if (err instanceof ApiError && isAccountRefusalCode(err.code)) requestAccountStateRefresh();
          showToast({ type: 'error', message: `${name}: ${friendlyError(err)}` });
        } finally {
          activeUploadFileIdRef.current = null;
        }
      }
      if (successCount > 0) {
        setUpload({ fileName: lastName, stage: 'done', percent: 100, place: lastLoc.place, region: lastLoc.region });
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
        donateSiriShortcut('upload');
        showToast({
          type: 'success',
          message: successCount === 1
            ? `Item stored in ${lastLoc.place}`
            : `${successCount} items stored in ${lastLoc.place}`,
        });
        fetchFiles(currentFolder.id, true);
        setTimeout(() => setUpload((cur) => (cur && cur.stage === 'done' ? null : cur)), 1800);
      } else {
        setUpload(null);
      }
      if (skippedConflicts > 0) {
        // Task 1685 fix 6 — a skipped conflict is a decision, not a failure; say it anyway.
        showToast({
          type: 'info',
          message: skippedConflicts === 1
            ? 'Skipped 1 file that was already in this folder'
            : `Skipped ${skippedConflicts} files that were already in this folder`,
        });
      }
      if (exportFailures > 0) {
        // 1294 follow-up — an asset the system could not export (iCloud original that failed to
        // download, storage pressure) used to vanish silently. Say so.
        Alert.alert(
          'Some items could not be read',
          `${exportFailures} ${exportFailures === 1 ? 'item' : 'items'} could not be exported from your photo library. Check that originals are downloadable (iCloud) and try again.`,
        );
      }
    };

    const gate = uploadGateRef.current!;
    if (gate.isBusy()) {
      showToast({ type: 'info', message: 'Upload queued — it starts when the current one finishes.' });
    }
    void gate.run(runBatch).catch(() => {
      // Per-file errors are toasted inside runBatch; this only guards the gate.
    });
  }, [files, currentFolder.id, fetchFiles, phraseVerified, blockIfReadOnly, showToast, waitForFolderNames, encryptChunk, encryptMetadata, indexFile, thumbSealer]);

  const openDocumentScanner = useCallback(() => {
    if (!phraseVerified) {
      Alert.alert(
        'Save your master key first',
        'Verify your master key before scanning documents. Go to Settings → Security to complete verification.',
        [{ text: 'OK' }],
      );
      return;
    }
    if (blockIfReadOnly()) return;
    navigation.navigate('DocumentScanner', { parentId: currentFolder.id ?? undefined });
  }, [currentFolder.id, navigation, phraseVerified, blockIfReadOnly]);

  // 0777 — FAB button feedback (Medium), then the native add sheet.
  // 0789 — the "+" FAB opens the native iOS UIMenu pull-down (see addMenuActions /
  // onAddAction below, declared once the four upload handlers are in scope).

  // Quick-action / deep-link landing. The tab param is transferred to the
  // Drive route first when a pushed folder is focused; Drive then owns the
  // one-shot action. A same-tab re-press therefore pops the native stack,
  // while a normal Back from a search result leaves Drive's query untouched.
  const driveRouteAction = route.name === 'Drive' ? route.params?.action : undefined;
  const driveRouteFolderId = route.name === 'Drive' ? route.params?.folderId : undefined;
  useEffect(() => {
    if (!isFocused) return;
    const action = driveRouteAction ?? tabAction;
    if (!action) return;
    const folderId = driveRouteAction ? driveRouteFolderId : tabFolderId;
    if (tabAction) clearTabAction();

    if (route.name !== 'Drive') {
      navigation.navigate('Drive', { action, folderId });
      return;
    }

    navigation.setParams({ action: undefined, folderId: undefined });
    if (action === 'root') {
      setSearchActive(false);
      setSearchQuery('');
      setRecentFilterActive(false);
      setSelectMode(false);
      setSelectedIds(new Set());
    } else if (action === 'upload') {
      pickAndUploadFile();
    } else if (action === 'search') {
      setSearchActive(true);
      // Tiny delay so the input has mounted before we focus, otherwise the
      // keyboard sometimes drops on iOS cold-launch.
      setTimeout(() => searchInputRef.current?.focus(), 50);
    } else if (action === 'scan') {
      openDocumentScanner();
    } else if (action === 'recent') {
      setRecentFilterActive(true);
    } else if (action === 'folder' && folderId) {
      const entry = allEntries()[folderId];
      const name = entry?.name || 'Folder';
      navigation.push('Folder', buildFolderRouteParams({ id: folderId, name }, allEntries()));
    }
  }, [
    allEntries,
    clearTabAction,
    driveRouteAction,
    driveRouteFolderId,
    isFocused,
    navigation,
    openDocumentScanner,
    pickAndUploadFile,
    route.name,
    tabAction,
    tabFolderId,
  ]);

  const submitNewFolder = useCallback(async (rawName: string) => {
    const trimmed = rawName.trim();
    if (!trimmed) return;
    try {
      if (!isUnlocked) {
        Alert.alert('Vault is locked', 'Unlock the vault before creating folders.');
        return;
      }
      const folderId = await generateFileId();
      const encName = await encryptMetadata(folderId, fileMetadataPlaintext(trimmed, null));
      const nameEncrypted = encryptedMetadataToJson(encName);
      const folder = await createFolder(nameEncrypted, currentFolder.id ?? undefined, folderId);
      const now = new Date().toISOString();
      const safe: FileEntry = {
        ...folder,
        created_at: folder.created_at ?? now,
        updated_at: folder.updated_at ?? now,
      };
      setFiles((prev) => upsertFileEntry(prev, safe));
      setDecryptedNames((prev) => ({ ...prev, [safe.id]: trimmed }));
      indexFile(safe.id, toSearchIndexEntry(safe, trimmed, currentFolder.id));
    } catch (err) {
      Alert.alert('Error', friendlyError(err));
    }
  }, [currentFolder.id, encryptMetadata, indexFile, isUnlocked]);

  const showNewFolderPrompt = useCallback(() => {
    if (Platform.OS === 'ios') {
      Alert.prompt(
        'New folder',
        'Enter a name for the new folder',
        (name) => {
          if (name) void submitNewFolder(name);
        },
        'plain-text',
        '',
        'default',
      );
    } else {
      // Android: Alert.prompt isn't supported, so drive a controlled Modal
      // with a TextInput. State lives at the screen level so the modal
      // re-renders cleanly and we can disable the action while creating.
      setNewFolderName('');
      setCreatingFolder(false);
      setNewFolderOpen(true);
    }
  }, [submitNewFolder]);

  // ── Task 1587 — "+" → New file (NewFileSheet) ─────────────────────────────
  /** Decrypted names of EVERY sibling in the current folder (folders too: a
   *  file and a folder with the same name side by side do not survive a sync
   *  to a case-insensitive file system). */
  const currentFolderNames = useCallback((): string[] => {
    const out: string[] = [];
    for (const f of files) {
      const n = decryptedNames[f.id];
      if (n) out.push(n);
    }
    return out;
  }, [files, decryptedNames]);

  /** "+" → New file. The same gates as every other upload: a verified
   *  master key, and an unlocked vault — a locked vault is offered an
   *  unlock (Face ID / keychain) rather than a plaintext path. */
  const openNewFileSheet = useCallback(() => {
    if (!phraseVerified) {
      Alert.alert(
        'Save your master key first',
        'Verify your master key before creating files. Go to Settings → Security to complete verification.',
        [{ text: 'OK' }],
      );
      return;
    }
    if (blockIfReadOnly()) return;
    if (!isUnlocked) {
      Alert.alert(
        'Unlock to create a file',
        'New files are encrypted on this phone before they leave it, so the vault has to be unlocked first.',
        [
          { text: 'Cancel', style: 'cancel' },
          {
            text: 'Unlock',
            onPress: () => {
              // unlock() can resolve without unlocking (an unlock already in
              // flight that then fails, a cancelled Face ID) — open the sheet
              // only when the vault really is open (task 1587 review).
              void unlock(undefined, 'new_file_sheet')
                .then(() => {
                  let open = false;
                  try { open = getMasterKeyHandleId() != null; } catch { open = false; }
                  if (open) setNewFileOpen(true);
                })
                .catch(() => {});
            },
          },
        ],
      );
      return;
    }
    setNewFileOpen(true);
  }, [phraseVerified, blockIfReadOnly, isUnlocked, unlock, getMasterKeyHandleId]);

  /**
   * Every decryptable name in a FRESH, complete listing of the folder — the
   * on-screen list can lag a sibling added or renamed from another device,
   * and the server cannot check names itself: it only ever sees encrypted
   * ones. Every row is decrypted now on the folder-name effect's paths
   * (request uploads via getRequestContentKey); the on-screen cache is only a
   * fallback for a failed decrypt — lib/create-new-document.ts
   * `decryptFolderNames`, unit-tested.
   */
  const freshFolderNames = useCallback(async (parentId: string | null): Promise<string[]> => {
    const siblings = await listAllFiles(parentId ?? undefined);
    return decryptFolderNames(siblings, {
      isRequestUpload,
      decryptNormalNames: async (normal) => {
        const results = await decryptNames(
          normal.map((f) => ({ fileId: f.id, nameEncrypted: f.name_encrypted ?? '' })),
        );
        return normal.map((_, i) => {
          const r = results[i];
          return r && !r.error && r.name ? r.name : null;
        });
      },
      decryptRequestUploadName: async (f) => {
        const payload = encryptedMetadataPayloadToBytes(f.name_encrypted ?? '');
        if (!payload) throw new Error('unreadable metadata');
        const plaintext = await decryptMetadataWithKey(
          await getRequestContentKey(f),
          payload.nonce,
          payload.ciphertext,
        );
        return parseDecryptedMetadata(plaintext).name;
      },
      cachedName: (f) => decryptedNamesRef.current[f.id],
    });
  }, [decryptNames, getRequestContentKey]);

  /**
   * NewFileSheet's `onCreate`: the flow itself (fresh-listing clash check,
   * starter file, encrypted upload through the SAME path as "Upload file",
   * abandon on failure) is lib/create-new-document.ts, unit-tested with
   * mocks; this wires the real deps and does the UI side. Throws a
   * user-facing Error on failure; the sheet shows it inline.
   */
  const createNewDocument = useCallback(async (req: NewFileRequest) => {
    const parentId = currentFolder.id ?? null;
    const uploaded = await createNewDocumentFile(
      req,
      parentId,
      {
        isUnlocked: () => isUnlocked,
        listFolderNames: freshFolderNames,
        generateFileId,
        writeTempFile: async (fileId, content) => {
          if (!FileSystem.cacheDirectory) throw new Error('No cache directory available');
          // Named after the file id, never the (plaintext) name.
          const uri = `${FileSystem.cacheDirectory}new-${fileId}`;
          await gatedPlaintextWrite('new text file', uri, FileSystem, () =>
            FileSystem.writeAsStringAsync(uri, content, { encoding: FileSystem.EncodingType.UTF8 }),
          );
          return uri;
        },
        deleteTempFile: (uri) => FileSystem.deleteAsync(uri, { idempotent: true }),
        upload: ({ fileId, uri, name, parentId: pid, mimeType }) => encryptedUpload({
          fileId,
          uri,
          name,
          parentId: pid ?? undefined,
          mimeType,
          encryptChunkFn: encryptChunk,
          encryptMetadataFn: encryptMetadata,
          masterKeyHandleId: getMasterKeyHandleId(),
        }),
        abandonUpload: abandonTextFileUpload,
      },
      friendlyError,
    );
    const { name, mimeType } = req;
    setFiles((prev) => upsertFileEntry(prev, uploaded));
    setDecryptedNames((prev) => ({ ...prev, [uploaded.id]: name }));
    setDecryptedMimeTypes((prev) => ({ ...prev, [uploaded.id]: mimeType }));
    indexFile(uploaded.id, toSearchIndexEntry(uploaded, name, parentId));
    setNewFileOpen(false);
    Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
    showToast({ type: 'success', message: `${name} created · encrypted` });
    fetchFiles(parentId, true);
    navigation.navigate('Preview', previewParamsForNewDocument(uploaded, req));
  }, [isUnlocked, currentFolder.id, freshFolderNames, encryptChunk, encryptMetadata, getMasterKeyHandleId, indexFile, fetchFiles, navigation, showToast]);

  // Duplicate: the copy is made on the phone (lib/duplicate-file.ts).
  const { duplicate: duplicateFileOnPhone, progressSheet: duplicateProgressSheet } = useDuplicateFile({
    onShow: (parentId) => {
      fetchFiles(parentId, true);
      navigation.getParent<NativeBottomTabNavigationProp<TabParamList>>()?.setParams({
        action: parentId ? 'folder' : 'root',
        folderId: parentId,
      });
    },
    onDuplicated: (entry, name, parentId) => {
      if ((currentFolder.id ?? null) !== parentId) return;
      setFiles((prev) => upsertFileEntry(prev, entry));
      setDecryptedNames((prev) => ({ ...prev, [entry.id]: name }));
      indexFile(entry.id, toSearchIndexEntry(entry, name, parentId));
    },
  });

  // 0789 — "+" add menu as native iOS UIMenu items, with trailing SF Symbols.
  // (Placed after all four upload handlers are declared.)
  // 0791 — `imageColor` MUST be set explicitly. On the New Architecture the
  // Fabric bridge always forwards `imageColor` as `@(action.imageColor)` (a C++
  // int that defaults to 0 when JS omits it); native then tints the symbol with
  // `RCTConvert.uiColor(0)` = fully transparent, so the glyph renders blank with
  // its space reserved. Passing the label color tints it visibly on both arches.
  // 1587 — the table (and its order: uploads, then an inline "create" section
  // with New file / New folder) lives in
  // lib/new-document.ts so it is unit-tested.
  const addMenuActions = useMemo<MenuAction[]>(
    () => buildAddMenuActions(c.ink, Platform.OS) as MenuAction[],
    [c.ink],
  );

  const onAddAction = useCallback(({ nativeEvent }: NativeActionEvent) => {
    switch (nativeEvent.event) {
      case 'photo': pickAndUploadPhotos(); return;
      case 'file': pickAndUploadFile(); return;
      case 'scan': openDocumentScanner(); return;
      case 'folder': showNewFolderPrompt(); return;
    }
    if (nativeEvent.event === NEW_FILE_ACTION_ID) openNewFileSheet();
  }, [pickAndUploadPhotos, pickAndUploadFile, openDocumentScanner, showNewFolderPrompt, openNewFileSheet]);

  const confirmNewFolderModal = useCallback(async () => {
    const trimmed = newFolderName.trim();
    if (!trimmed) return;
    setCreatingFolder(true);
    try {
      await submitNewFolder(trimmed);
      setNewFolderOpen(false);
      setNewFolderName('');
    } finally {
      setCreatingFolder(false);
    }
  }, [newFolderName, submitNewFolder]);

  // 0789 — sort options as native iOS UIMenu items: trailing SF Symbol per row,
  // the active sort carries the system checkmark (state 'on').
  const sortMenuActions = useMemo<MenuAction[]>(
    () =>
      SORT_ORDER.map((o) => ({
        id: o,
        title: SORT_LABELS[o],
        image: SORT_SF_SYMBOL[o],
        // 0791 — explicit tint so the SF Symbol renders (see addMenuActions note).
        imageColor: c.ink,
        state: o === sortOrder ? 'on' : 'off',
      })),
    [sortOrder, c.ink],
  );

  const onSortAction = useCallback(({ nativeEvent }: NativeActionEvent) => {
    const order = nativeEvent.event as SortOrder;
    if ((SORT_ORDER as string[]).includes(order)) setSortOrder(order);
  }, []);

  // 0800 — Long-pressing the (single-line, truncated) folder title opens a
  // native UIMenu whose header is the FULL folder name, plus a Copy action.
  const folderTitleMenuActions = useMemo<MenuAction[]>(
    () => [{ id: 'copy', title: 'Copy name', image: 'doc.on.doc', imageColor: c.ink }],
    [c.ink],
  );
  const onFolderTitleAction = useCallback(({ nativeEvent }: NativeActionEvent) => {
    if (nativeEvent.event === 'copy') {
      void Clipboard.setStringAsync(currentFolder.name);
      Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
      showToast({ type: 'success', message: 'Folder name copied' });
    }
  }, [currentFolder.name, showToast]);

  // Deep breadcrumbs collapse to "root … current" — tapping the "…" opens a
  // native iOS UIMenu of the in-between folders; the action id is the folderStack
  // index to jump to. (Guus request — keep the breadcrumb to 3 segments max.)
  // ------------------------------------------------------------------
  // Multi-select handlers
  // ------------------------------------------------------------------

  const enterSelectMode = useCallback((initialId?: string) => {
    _openSwipeable?.close();
    _openSwipeable = null;
    setSelectMode(true);
    setSelectedIds(initialId ? new Set([initialId]) : new Set());
  }, []);

  const exitSelectMode = useCallback(() => {
    setSelectMode(false);
    setSelectedIds(new Set());
  }, []);

  const moveEntriesToTrash = useCallback((entries: FileEntry[], singleName?: string) => {
    const uniqueEntries = uniqueFileEntries(entries);
    const ids = uniqueEntries.map((entry) => entry.id);
    if (ids.length === 0) return;

    const subtreeByRoot = new Map(ids.map((id) => [
      id,
      Array.from(new Set([id, ...sync.collectSubtreeIds([id])])),
    ]));
    const snapshotEntries = new Map<string, FileEntry>();
    for (const entry of uniqueEntries) snapshotEntries.set(entry.id, entry);
    for (const subtreeIds of subtreeByRoot.values()) {
      for (const id of subtreeIds) {
        if (snapshotEntries.has(id)) continue;
        const node = sync.getNode(id);
        if (node) snapshotEntries.set(id, syncNodeToFileEntry(node));
      }
    }
    const indexedBeforeTrash = allEntries();
    const expandRoots = (rootIds: string[]) => Array.from(new Set(rootIds.flatMap((id) => subtreeByRoot.get(id) ?? [id])));

    void moveToTrashWithUndo(ids, {
      trashFiles: trashFilesApi,
      restoreFile,
      removeFromFileProviderCache,
      signalFileProviderTrashChanged,
      restoreFileProviderCache: async (restoredIds) => {
        const restoredSubtree = expandRoots(restoredIds);
        const restoredEntries = restoredSubtree.map((id) => snapshotEntries.get(id)).filter((entry): entry is FileEntry => !!entry);
        const restoredNames: Record<string, string> = {};
        for (const id of restoredSubtree) {
          const name = decryptedNames[id] ?? indexedBeforeTrash[id]?.name;
          if (name) restoredNames[id] = name;
        }
        await syncDecryptedEntriesToFileProvider(restoredEntries, restoredNames);
      },
      showToast,
      openTrash: () => navigation.navigate('Trash'),
      hide: hideOptimisticallyTrashed,
      unhide: revealOptimisticallyTrashed,
      collectSubtreeIds: expandRoots,
      onTrashed: async (subtreeIds) => {
        const gone = new Set(subtreeIds);
        setFiles((prev) => prev.filter((entry) => !gone.has(entry.id)));
        await onFilesDeleted(subtreeIds, { subtree: true, kind: 'trash' });
        revealOptimisticallyTrashed(subtreeIds);
      },
      onMissing: async (missingIds) => {
        const goneIds = expandRoots(missingIds);
        const gone = new Set(goneIds);
        setFiles((prev) => prev.filter((entry) => !gone.has(entry.id)));
        await onFilesDeleted(goneIds, { subtree: true });
        revealOptimisticallyTrashed(goneIds);
      },
      onRestored: (restoredIds) => {
        const restoredSubtree = expandRoots(restoredIds);
        const currentParent = currentFolder.id ?? null;
        const rowsForCurrentFolder = restoredSubtree
          .map((id) => snapshotEntries.get(id))
          .filter((entry): entry is FileEntry => !!entry && (entry.parent_id ?? null) === currentParent);
        if (rowsForCurrentFolder.length > 0) {
          setFiles((prev) => uniqueFileEntries([...rowsForCurrentFolder, ...prev]));
        }
        for (const id of restoredSubtree) {
          const indexed = indexedBeforeTrash[id];
          if (indexed) indexFile(id, indexed);
        }
        revealOptimisticallyTrashed(restoredSubtree);
      },
      refreshAfterRestore: () => {
        void fetchFiles(currentFolder.id, true, { silent: true });
      },
      changeTrashCount: adjustTrashCount,
      notifyTrashChanged,
      singleName,
      trace: recordRuntimeTrace,
    });
  }, [allEntries, currentFolder.id, decryptedNames, fetchFiles, indexFile, navigation, showToast, sync]);

  const toggleSelect = useCallback((item: FileEntry) => {
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (next.has(item.id)) next.delete(item.id);
      else next.add(item.id);
      return next;
    });
  }, []);

  const handleSelectAll = useCallback((allIds: string[]) => {
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    setSelectedIds((prev) =>
      prev.size === allIds.length ? new Set() : new Set(allIds),
    );
  }, []);

  const handleBatchTrash = useCallback(() => {
    if (selectedIds.size === 0) return;
    // The root Backups folder is a system folder: the rest of the selection still goes through.
    const { allowed: trashableIds, skippedProtected } = partitionProtectedBackupsRoot([...selectedIds]);
    if (trashableIds.length === 0) {
      showToast({ type: 'info', message: BACKUPS_PROTECTED_MESSAGE });
      return;
    }
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Medium);
    const count = trashableIds.length;
    Alert.alert(
      'Move to Trash',
      `${count} item${count === 1 ? '' : 's'} will be moved to Trash.${skippedProtected ? `\n\n${BACKUPS_PROTECTED_MESSAGE}` : ''}`,
      [
        { text: 'Cancel', style: 'cancel' },
        {
          text: 'Move to Trash',
          style: 'destructive',
          onPress: () => {
            for (const id of trashableIds) {
              abortUploadForFile(id);
              void abandonFileUpload(id).catch(() => {});
            }
            const selectedEntries = [...selectedIds]
              .map((id) => files.find((entry) => entry.id === id) ?? sync.getNode(id))
              .map((entry) => entry && 'is_trashed' in entry ? syncNodeToFileEntry(entry) : entry)
              .filter((entry): entry is FileEntry => !!entry);
            exitSelectMode();
            moveEntriesToTrash(selectedEntries);
          },
        },
      ],
    );
  }, [exitSelectMode, files, moveEntriesToTrash, selectedIds, showToast, sync]);

  const handleBatchShare = useCallback(() => {
    if (selectedIds.size === 0) return;
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Medium);
    if (selectedIds.size > 1) {
      Alert.alert('Share', 'Select one file to share.');
      return;
    }
    const id = [...selectedIds][0]!;
    const item = files.find((f) => f.id === id);
    if (!item) return;
    const name = decryptedNames[id] ?? displayName(item);
    void (async () => {
      if (!(await ensureFileReady(item))) return;
      exitSelectMode();
      if (sharedFileKeyIsLoaded(item.id)) { Alert.alert('Share', 'Not available for files added by others yet.'); return; }
      navigation.navigate('ShareSheet', {
        fileId: id,
        fileName: name,
        mimeType: mimeTypeFor(item) ?? undefined,
        sizeBytes: item.size_bytes,
        // Task 2238 — a folder's link is a snapshot bundle of its files.
        isFolder: item.is_folder === true,
      });
    })();
  }, [selectedIds, files, decryptedNames, exitSelectMode, navigation, mimeTypeFor, ensureFileReady]);

  // 0796 — Build the FULL selectable folder tree for the Move picker. Folder
  // STRUCTURE comes from the authoritative in-memory sync tree (`sync.allNodes`),
  // names from the cached search index → in-memory decryptedNames → on-demand
  // decrypt → display fallback. The moved items and their entire subtree are
  // excluded so a folder can never be moved into itself or a descendant.
  const buildPickerFolders = useCallback(async (movingIds: string[]): Promise<PickerFolder[]> => {
    // The folder skeleton only (a query on a mirrored tree), not every file of the vault.
    let folderNodes: SyncNode[] = sync.folderNodes();
    if (folderNodes.length === 0) {
      // Sync not ready — fall back to a flat root listing (better than nothing).
      try {
        const all = await listAllFiles();
        folderNodes = all.filter((f) => f.is_folder).map((f) => ({
          id: f.id,
          name_encrypted: f.name_encrypted ?? '',
          parent_id: f.parent_id ?? null,
          is_folder: true,
          size_bytes: f.size_bytes ?? 0,
          content_hash: null,
          version_number: 1,
          has_thumbnail: false,
          storage_pool_id: f.storage_pool_id ?? null,
          is_trashed: false,
          is_starred: false,
          created_at: f.created_at,
          updated_at: f.updated_at,
        }));
      } catch {
        folderNodes = [];
      }
    }

    // Exclude the moved folders + their descendants.
    const childrenOf = new Map<string | null, SyncNode[]>();
    for (const n of folderNodes) {
      const list = childrenOf.get(n.parent_id) ?? [];
      list.push(n);
      childrenOf.set(n.parent_id, list);
    }
    const excluded = new Set<string>();
    const movingSet = new Set(movingIds);
    const queue = folderNodes.filter((n) => movingSet.has(n.id));
    for (const node of queue) excluded.add(node.id);
    while (queue.length > 0) {
      const node = queue.pop()!;
      for (const child of childrenOf.get(node.id) ?? []) {
        if (!excluded.has(child.id)) {
          excluded.add(child.id);
          queue.push(child);
        }
      }
    }

    // Resolve decrypted names.
    const indexEntries = allEntries();
    const nameCache: Record<string, string> = {};
    const toDecrypt: SyncNode[] = [];
    for (const n of folderNodes) {
      if (excluded.has(n.id)) continue;
      const cached = decryptedNames[n.id] ?? indexEntries[n.id]?.name;
      if (cached) nameCache[n.id] = cached;
      else if ((n.name_encrypted ?? '').startsWith('{')) toDecrypt.push(n);
      else nameCache[n.id] = displayName(syncNodeToFileEntry(n)) || 'Untitled folder';
    }
    const BATCH = 12;
    for (let i = 0; i < toDecrypt.length; i += BATCH) {
      await Promise.all(
        toDecrypt.slice(i, i + BATCH).map(async (n) => {
          try {
            const payload = encryptedMetadataPayloadToBytes(n.name_encrypted ?? '');
            if (payload) {
              const plaintext = await decryptMetadata(n.id, payload.nonce, payload.ciphertext);
              const { name } = parseDecryptedMetadata(plaintext);
              if (name) {
                nameCache[n.id] = name;
                return;
              }
            }
          } catch {
            // fall through to display fallback
          }
          nameCache[n.id] = displayName(syncNodeToFileEntry(n)) || 'Untitled folder';
        }),
      );
    }

    return folderNodes
      .filter((n) => !excluded.has(n.id))
      .map((n) => ({ id: n.id, name: nameCache[n.id] ?? 'Untitled folder', parentId: n.parent_id }));
  }, [sync, allEntries, decryptedNames, decryptMetadata]);

  const openMovePicker = useCallback(async (ids: string[]) => {
    if (ids.length === 0) return;
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    try {
      const folders = await buildPickerFolders(ids);
      setMovePicker({
        ids,
        title: ids.length === 1 ? 'Move' : `Move ${ids.length} items`,
        folders,
        currentParentId: currentFolder.id,
      });
    } catch {
      Alert.alert('Error', 'Could not load folders.');
    }
  }, [buildPickerFolders, currentFolder.id]);

  const performMove = useCallback(async (targetId: string | null) => {
    const picker = movePicker;
    if (!picker || moveBusy) return;
    // Defence in depth: the protected Backups root never moves, whatever opened the picker.
    const ids = partitionProtectedBackupsRoot(picker.ids).allowed;
    if (ids.length === 0) { setMovePicker(null); return; }
    const destName = targetId === null
      ? 'Drive'
      : picker.folders.find((f) => f.id === targetId)?.name ?? 'folder';
    setMoveBusy(true);
    try {
      // R11 — per-item moves so a partial failure reconciles correctly.
      // Promise.all rejected on the first failure, so items that had already
      // moved server-side were never removed from this view or reindexed (UI
      // diverged from server until a manual refresh). allSettled lets us apply
      // the successes and leave the failed items exactly where they were.
      const results = await Promise.allSettled(ids.map((id) => moveFile(id, targetId)));
      const movedIds: string[] = [];
      let firstError: unknown;
      results.forEach((result, i) => {
        if (result.status === 'fulfilled') {
          movedIds.push(ids[i]!);
        } else if (firstError === undefined) {
          firstError = result.reason;
        }
      });
      for (const id of movedIds) {
        const moved = files.find((f) => f.id === id);
        if (!moved) continue;
        indexFile(id, toSearchIndexEntry(moved, decryptedNames[id] ?? displayName(moved), targetId));
        // R13 — mirror the move into the sync tree (the source the list
        // re-derives from on focus / treeVersion), so it isn't reverted before
        // the server's SSE echo lands.
        sync.applyLocalOp(moved.is_folder ? 'folder_move' : 'file_move', {
          id,
          old_parent_id: currentFolder.id,
          new_parent_id: targetId,
        });
      }
      const movedSet = new Set(movedIds);
      setFiles((prev) => prev.filter((f) => !movedSet.has(f.id)));
      const failedCount = ids.length - movedIds.length;
      if (movedIds.length === 0) {
        // Nothing moved — surface the error and keep the picker open to retry.
        Alert.alert('Error', friendlyError(firstError));
      } else if (failedCount === 0) {
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
        showToast({
          type: 'success',
          message: ids.length === 1 ? `Moved to ${destName}` : `Moved ${ids.length} items to ${destName}`,
        });
        setMovePicker(null);
        if (selectMode) exitSelectMode();
      } else {
        // Partial failure — reconcile what moved, tell the user what didn't.
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Warning);
        showToast({
          type: 'info',
          message: `Moved ${movedIds.length} of ${ids.length} to ${destName}; ${failedCount} could not be moved`,
        });
        setMovePicker(null);
        if (selectMode) exitSelectMode();
      }
    } catch (err) {
      Alert.alert('Error', friendlyError(err));
    } finally {
      setMoveBusy(false);
    }
  }, [movePicker, moveBusy, files, decryptedNames, indexFile, showToast, selectMode, exitSelectMode, sync, currentFolder.id]);

  const handleBatchMove = useCallback(() => {
    if (selectedIds.size === 0) return;
    // The root Backups folder cannot be moved: the rest of the selection still can.
    const { allowed: movableIds, skippedProtected } = partitionProtectedBackupsRoot([...selectedIds]);
    if (skippedProtected) {
      showToast({
        type: 'info',
        message: movableIds.length === 0
          ? BACKUPS_PROTECTED_MOVE_MESSAGE
          : `${BACKUPS_PROTECTED_MOVE_MESSAGE} Moving the rest.`,
      });
    }
    if (movableIds.length === 0) return;
    void openMovePicker(movableIds);
  }, [selectedIds, openMovePicker, showToast]);

  const handleSearchToggle = useCallback(() => {
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    setSearchActive((prev) => {
      if (!prev) donateSiriShortcut('search');
      else setSearchQuery('');
      return !prev;
    });
  }, []);

  useEffect(() => {
    if (!searchActive || selectMode) return;
    const timer = setTimeout(() => searchInputRef.current?.focus(), 100);
    return () => clearTimeout(timer);
  }, [searchActive, selectMode]);

  const navigateToPinned = useCallback((pf: { id: string; name: string }) => {
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    navigation.push('Folder', buildFolderRouteParams(pf, allEntries()));
  }, [allEntries, navigation]);

  const togglePin = useCallback((item: FileEntry, name: string) => {
    setPinnedFolders((prev) => {
      const isPinned = prev.some((p) => p.id === item.id);
      if (isPinned) {
        Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
        return prev.filter((p) => p.id !== item.id);
      }
      if (prev.length >= 5) {
        Alert.alert('Max pins reached', 'You can pin up to 5 folders. Unpin one to add another.');
        return prev;
      }
      Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
      return [...prev, { id: item.id, name }];
    });
  }, []);

  // A folder's descendant files, for recursive offline (0794). fix-all
  // 2026-12-14: gathered when asked, one folder's children at a time, instead
  // of a parent→children index of the WHOLE vault rebuilt on every tree change
  // (341,379 nodes copied per sync op on the account that failed).
  const folderDescendantFileIds = useCallback((folderId: string): string[] => {
    const out: string[] = [];
    const seen = new Set<string>([folderId]);
    const stack: string[] = [folderId];
    while (stack.length > 0) {
      const pid = stack.pop()!;
      for (const child of sync.children(pid)) {
        if (child.is_trashed) continue;
        if (child.is_folder) {
          if (!seen.has(child.id)) {
            seen.add(child.id);
            stack.push(child.id);
          }
        } else out.push(child.id);
      }
    }
    return out;
    // `sync.children` is stable; the tree version makes callers re-ask after a change.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sync.children, sync.treeVersion]);

  // 0793 — toggle a single FILE offline. The offlineManager owns the queued →
  // downloading N% → available pipeline (with real byte progress); the row
  // indicator reflects it live. The encrypted blob is stored as-is (decrypted
  // client-side at open time) — no plaintext at rest, no cloud round-trip.
  const toggleOffline = useCallback(async (item: FileEntry, fileName: string) => {
    if (offlineManager.getStatus(item.id)) {
      await offlineManager.removeFile(item.id);
      Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
      showToast({ type: 'info', message: 'Removed from offline' });
      return;
    }
    if (!(await ensureFileReady(item))) return;
    offlineManager.makeFilesAvailable([{ id: item.id, name: fileName }]);
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    showToast({ type: 'info', message: 'Saving for offline…' });
  }, [showToast, ensureFileReady]);

  // 0794 — make a FOLDER available offline: recursively enqueue every nested
  // file (walked from the cached sync tree, reusing the same subtree pattern as
  // the move picker). The folder row shows aggregate progress; removing it
  // cancels/clears the whole subtree.
  const toggleFolderOffline = useCallback(async (folder: FileEntry) => {
    const fileIds = folderDescendantFileIds(folder.id);
    if (offlineManager.isFolderOffline(folder.id)) {
      await offlineManager.removeFolder(folder.id, fileIds);
      Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
      showToast({ type: 'info', message: 'Folder removed from offline' });
      return;
    }
    offlineManager.markFolderOffline(folder.id);
    if (fileIds.length === 0) {
      showToast({ type: 'info', message: 'Folder is empty — nothing to download' });
      return;
    }
    const index = allEntries();
    const files = fileIds.map((id) => ({ id, name: index[id]?.name ?? decryptedNames[id] ?? 'File' }));
    offlineManager.makeFilesAvailable(files);
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
    showToast({
      type: 'info',
      message: `Saving ${fileIds.length} file${fileIds.length === 1 ? '' : 's'} offline…`,
    });
  }, [folderDescendantFileIds, allEntries, decryptedNames, showToast]);

  const handleLongPress = useCallback((item: FileEntry) => {
    const name = decryptedNames[item.id] ?? displayName(item);
    const itemMimeType = mimeTypeFor(item);
    const isPinned = pinnedFolders.some((p) => p.id === item.id);
    const pinLabel = isPinned ? 'Unpin' : 'Pin to top';
    const isImage = !item.is_folder && (itemMimeType ?? '').startsWith('image/');
    const isVideo = !item.is_folder && (itemMimeType ?? '').startsWith('video/');
    const isMedia = isImage || isVideo;
    const offlineTracked = item.is_folder
      ? offlineManager.isFolderOffline(item.id)
      : offlineManager.getStatus(item.id) != null;
    const offlineLabel = offlineTracked ? 'Remove offline' : 'Make available offline';
    const isLocked = lockedFileIds.has(item.id);
    const lockLabel = isLocked ? 'Unlock file' : 'Lock file';
    // 'Send via Constellation' is intentionally hidden — Constellation crypto is v1 mock
    // (random bytes instead of real X25519 ECDH). Re-enable when real per-transfer
    // encryption is implemented. See task 0093.
    const options = itemActionOptions({
      isFolder: item.is_folder === true,
      isMedia,
      isProtectedRoot: isProtectedBackupsRoot(item.id),
      offlineLabel,
      pinLabel,
      lockLabel,
    });
    const destructiveIndex = options.indexOf(item.is_folder ? 'Delete' : 'Move to Trash');
    const cancelIndex = options.length - 1;

    // Shared by the iOS Alert.prompt and the Android modal.
    const submitRename = async (input: string) => {
      const next = input.trim();
      if (!next || next === name) return;
      try {
        // Client-version-commitment (task 14): the context seals the new name against the
        // row's CURRENT sealed name, read fresh (a list copy can be stale; owned and shared-folder items alike).
        const nameEncrypted = await sealRenameFromFresh(item.id, (id, current) => sealRenameName(id, current, next, mimeTypeFor(item)));
        await renameFile(item.id, nameEncrypted);
        // R13 — mirror the rename into the sync tree so a focus /
        // treeVersion re-derive doesn't flash the old name before the
        // server's SSE echo lands.
        sync.applyLocalOp(item.is_folder ? 'folder_rename' : 'file_rename', {
          id: item.id,
          new_name_encrypted: nameEncrypted,
        });
        setFiles((prev) =>
          prev.map((f) => (
            f.id === item.id
              ? { ...f, name_encrypted: nameEncrypted, updated_at: new Date().toISOString() }
              : f
          )),
        );
        setDecryptedNames((prev) => ({ ...prev, [item.id]: next }));
        indexFile(item.id, toSearchIndexEntry(
          { ...item, name_encrypted: nameEncrypted, updated_at: new Date().toISOString() },
          next,
          currentFolder.id,
        ));
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
        showToast({ type: 'success', message: `Renamed to "${next}"` });
      } catch (err) {
        // VersionUnreadableError: nothing was sent; friendlyError shows its copy.
        Alert.alert('Error', friendlyError(err));
      }
    };

    const promptRename = () => {
      if (Platform.OS === 'ios') {
        Alert.prompt(
          'Rename',
          undefined,
          [
            { text: 'Cancel', style: 'cancel' },
            { text: 'Save', onPress: (input?: string) => { void submitRename(input ?? ''); } },
          ],
          'plain-text',
          name,
        );
      } else {
        // Android: Alert.prompt is iOS-only, so drive a controlled Modal.
        setRenameName(name);
        setRenameTarget({ currentName: name, submit: submitRename });
      }
    };

    // 0796 — open the native nested folder picker (drill-in + breadcrumb).
    const promptMove = () => { void openMovePicker([item.id]); };

    // 0795 — decrypt the file to a sandboxed temp via the same native streaming
    // path the previewer uses, then hand it to the native save sheet. Decryption
    // is client-side; downloads hit only our own API. (Replaces the old export
    // path that wrote the still-ENCRYPTED blob straight to disk.)
    // 1181 — map a MIME type to a real media file extension. Slicing the MIME
    // subtype (the old behaviour) produced 'bin' for anything with a subtype
    // longer than 5 chars (video/quicktime, image/svg+xml) and mislabelled
    // others (image/jpeg -> 'jpeg'), which the native Photos importer then
    // classifies as .unknown and refuses to save. A correct extension gives
    // the saved temp the right UTI so Photos accepts it.
    const MIME_TO_EXT: Record<string, string> = {
      'image/jpeg': 'jpg',
      'image/jpg': 'jpg',
      'image/pjpeg': 'jpg',
      'image/png': 'png',
      'image/gif': 'gif',
      'image/heic': 'heic',
      'image/heif': 'heif',
      'image/webp': 'webp',
      'image/tiff': 'tiff',
      'image/bmp': 'bmp',
      'video/quicktime': 'mov',
      'video/mp4': 'mp4',
      'video/mpeg': 'mpg',
      'video/x-m4v': 'm4v',
      'video/3gpp': '3gp',
      'video/webm': 'webm',
      'video/x-msvideo': 'avi',
      'video/x-matroska': 'mkv',
    };
    // Round 3 (mobile#265 review): the extension goes into the preview-cache
    // file URI, and both the name and the mime type are someone else's
    // choice for a shared file — only a plain one (`plainExtension`) is used.
    const extForSave = (): string => {
      const dot = name.lastIndexOf('.');
      const fromName = dot > 0 && dot < name.length - 1 ? plainExtension(name.slice(dot + 1)) : null;
      if (fromName) return fromName;
      const mime = (itemMimeType ?? '').toLowerCase();
      if (MIME_TO_EXT[mime]) return MIME_TO_EXT[mime];
      const fromMime = plainExtension(mime.split('/')[1]);
      return fromMime && fromMime.length <= 5 ? fromMime : 'bin';
    };
    const decryptForSave = async (): Promise<string> => {
      const requestUpload = isRequestUpload(item);
      const { keyProvider, handleId } = requestUpload
        ? { keyProvider: () => getRequestContentKey(item), handleId: null as number | null }
        : { keyProvider: () => getFileKeyBytes(item.id), handleId: getMasterKeyHandleId() };
      const decryptedUri = await decryptToTempFile(
        item.id, keyProvider, extForSave(), item.size_bytes, item.chunk_count, handleId,
        {
          useProvidedFileKey: requestUpload,
          // 1180 — crash-safe Save progress. The native handle path
          // (downloadAndDecryptFileNative, handleId != null) streams to disk, so
          // onProgress is memory-safe. Push each event into the ISOLATED banner
          // via its ref — this does NOT setState on FilesScreen, so the FlatList
          // never re-renders per tick (the #188/1177 crash cause).
          onProgress: (event) => exportBannerRef.current?.setProgress(event),
          onOfflineFallback: () => {
            showToast({ type: 'info', message: 'Offline copy unreadable. Re-downloading...' });
          },
        },
      );
      // 0883 — auto self-repair: the plaintext is now on disk. If this owner
      // media file has no server thumbnail, generate + upload one from those
      // bytes (fire-and-forget, never blocks the save). Request uploads use a
      // different content key and are skipped inside the helper.
      maybeSelfRepairThumbnailFromLocalFile({
        fileId: item.id,
        localPlaintextUri: decryptedUri,
        mimeType: itemMimeType,
        hasServerThumbnail: item.has_thumbnail,
        serverThumbnailBytes: item.thumbnail_bytes,
        isRequestUpload: requestUpload,
        getFileKeyBytes,
        onRepaired: (id) => {
          setFiles((prev) => prev.map((f) => (f.id === id ? { ...f, has_thumbnail: true } : f)));
        },
      });
      return decryptedUri;
    };

    const saveToFiles = async () => {
      if (!(await ensureFileReady(item))) return;
      if (!(await Sharing.isAvailableAsync())) {
        Alert.alert('Not available', 'Saving is not available on this device.');
        return;
      }
      const idBasedName = `${item.id}.${extForSave()}`;
      setExporting({ name });
      // Task 2253 — a fresh per-export folder under the registered
      // `beebeeb-export/` plaintext leaf, named with the file's real name
      // (sanitized for the filesystem only — accents/CJK are kept exactly).
      let cleanupExport: (() => Promise<void>) | null = null;
      try {
        const decryptedUri = await decryptForSave();
        const prepared = await prepareExportShareCopy({
          sourceUri: decryptedUri,
          displayName: name,
          idBasedName,
        });
        cleanupExport = prepared.cleanup;
        // Prepare phase done — dismiss the indicator the moment the native
        // sheet opens (shareAsync only resolves once it's dismissed).
        setExporting(null);
        await Sharing.shareAsync(prepared.uri, {
          mimeType: itemMimeType ?? 'application/octet-stream',
          UTI: itemMimeType ?? 'public.data',
          dialogTitle: `Save "${name}"`,
        });
      } catch (err) {
        showToast({ type: 'error', message: `Could not save: ${friendlyError(err)}` });
      } finally {
        setExporting(null);
        // The per-export folder holds the plaintext copy — remove it (and the
        // copy it contains) once the sheet closes.
        if (cleanupExport) void cleanupExport();
      }
    };

    const saveToGallery = async () => {
      if (!(await ensureFileReady(item))) return;
      // 1181 — Photos only accepts images and videos. The menu already gates
      // this action to media, but guard defensively: never let a non-media file
      // reach the save path and surface a false "Saved to Photos".
      if (!isMedia) {
        showToast({
          type: 'error',
          message: "This file type can't be saved to Photos. Use Save to Files instead.",
        });
        return;
      }
      // Videos need post-import verification so we can avoid a false success
      // toast when PhotoKit creates a placeholder but no visible video. Full
      // read/write permission lets getAssetInfoAsync validate the new asset.
      // Task 1688 — get first: an already-granted library (including
      // LIMITED access, where saving into the selected set works) must not
      // re-present the "Select More Photos" sheet from a plain save action;
      // only a not-granted library prompts, and only because the user just
      // tapped Save to Photos.
      const perm = await ensurePhotoPermission(MediaLibrary, { writeOnly: !isVideo });
      if (!perm.granted) {
        Alert.alert(
          'Permission required',
          'Allow Photos access to save to your library.',
        );
        return;
      }
      setExporting({ name });
      try {
        const decryptedUri = await decryptForSave();
        // Prepare phase done — clear the indicator before the (fast) native save.
        setExporting(null);
        // 1181 — createAssetAsync imports the ORIGINAL file via PhotoKit and
        // resolves with the created asset (unlike saveToLibraryAsync, which
        // re-encodes via the legacy UIImageWriteToSavedPhotosAlbum API and
        // resolves on a nil-error even when nothing durable was written — e.g.
        // under Limited access). We only report success once Photos confirms a
        // real asset id, so "Saved to Photos" is always honest. The decrypted
        // temp is kept until this await resolves so import can read it.
        const asset = await MediaLibrary.createAssetAsync(decryptedUri);
        if (!asset?.id) {
          throw new Error('Photos did not confirm the save');
        }
        const assetInfo = await MediaLibrary.getAssetInfoAsync(asset, {
          shouldDownloadFromNetwork: false,
        });
        const expectedMediaType = isVideo ? MediaLibrary.MediaType.video : MediaLibrary.MediaType.photo;
        if (assetInfo.mediaType !== expectedMediaType) {
          throw new Error(`Photos saved an unexpected asset type: ${assetInfo.mediaType}`);
        }
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
        showToast({ type: 'success', message: 'Saved to Photos' });
      } catch (err) {
        showToast({ type: 'error', message: `Save failed: ${friendlyError(err)}` });
      } finally {
        setExporting(null);
      }
    };

    const confirmDeleteFolder = () => {
      Alert.alert(
        'Move folder to Trash',
        `"${name}" will be moved to Trash.`,
        [
          { text: 'Cancel', style: 'cancel' },
          {
            text: 'Move to Trash',
            style: 'destructive',
            onPress: () => moveEntriesToTrash([item], name),
          },
        ],
      );
    };

    const confirmMoveToTrash = () => {
      Alert.alert(
        'Move to Trash',
        `"${name}" will be moved to Trash.`,
        [
          { text: 'Cancel', style: 'cancel' },
          {
            text: 'Move to Trash',
            style: 'destructive',
            onPress: () => {
              abortUploadForFile(item.id);
              void abandonFileUpload(item.id).catch(() => {});
              moveEntriesToTrash([item], name);
            },
          },
        ],
      );
    };

    const showProof = (proof: ProofOfExistence) => {
      setProofModal({ proof, name });
    };

    const promptProveExistence = async () => {
      if (!(await ensureFileReady(item))) return;
      const existing = proofs[item.id];
      if (existing) {
        showProof(existing);
        return;
      }
      try {
        const proof = await createProofOfExistence(item.id);
        setProofs((prev) => ({ ...prev, [item.id]: proof }));
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
        showToast({ type: 'success', message: 'Proof created' });
        showProof(proof);
      } catch (err) {
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Error);
        Alert.alert('Could not create proof', friendlyError(err));
      }
    };

    const showDetails = async () => {
      // Task 1592 / 2050 — the same "Stored in" source as the Info and Encryption
      // details sheets: the file's own COUNTRY (GET /files/:id when the row
      // carries none); "Europe" if it cannot be read, and for a folder.
      const fileLocation = item.is_folder ? null : await loadFileStorageLocation(item);
      const storedIn = storageLocationLabel(fileStorageCountry({ storage_location: fileLocation }));
      const lines = item.is_folder
        ? [
            `Name:      ${name}`,
            `Type:      Folder`,
            `Created:   ${formatDate(item.created_at)}`,
            `Modified:  ${formatDate(item.updated_at)}`,
            `Stored in: ${storedIn}`,
            `ID:        ${item.id.slice(0, 8)}`,
          ]
        : [
            `Name:      ${name}`,
            `Type:      ${itemMimeType ?? 'File'}`,
            `Size:      ${formatSize(item.size_bytes)}`,
            `Created:   ${formatDate(item.created_at)}`,
            `Modified:  ${formatDate(item.updated_at)}`,
            `Stored in: ${storedIn}`,
            `ID:        ${item.id.slice(0, 8)}`,
          ];
      Alert.alert(item.is_folder ? 'Folder details' : 'File details', lines.join('\n'));
    };

    const dispatchAction = (option: string) => {
      if (isProtectedBackupsRoot(item.id) && ['Rename', 'Move to...', 'Delete', 'Move to Trash'].includes(option)) {
        showToast({ type: 'info', message: BACKUPS_PROTECTED_MESSAGE });
        return;
      }
      switch (option) {
        case 'Rename': promptRename(); return;
        case 'Open':
        case 'Preview': openFile(item); return;
        case 'Share':
          void (async () => {
            if (!(await ensureFileReady(item))) return;
            if (sharedFileKeyIsLoaded(item.id)) { Alert.alert('Share', 'Not available for files added by others yet.'); return; }
      navigation.navigate('ShareSheet', {
              fileId: item.id,
              fileName: name,
              mimeType: itemMimeType ?? undefined,
              sizeBytes: item.size_bytes,
              // Task 2238 — a folder's link is a snapshot bundle of its files.
              isFolder: item.is_folder === true,
            });
          })();
          return;
        case 'Send via Constellation':
          // Safety net — Constellation crypto is v1 mock (random bytes instead of
          // real X25519 ECDH). Hidden from the action menu until real per-transfer
          // encryption is implemented. See task 0093.
          return;
        case 'Save to Files': void saveToFiles(); return;
        case 'Save to Photos': void saveToGallery(); return;
        case 'Move to...': void promptMove(); return;
        case 'Duplicate':
          void (async () => {
            if (!(await ensureFileReady(item))) return;
            void duplicateFileOnPhone({
              id: item.id,
              name,
              mimeType: itemMimeType ?? null,
              sizeBytes: item.size_bytes ?? null,
              chunkCount: item.chunk_count ?? null,
              parentId: item.parent_id ?? null,
              isFolder: item.is_folder === true,
              requestKey: isRequestUpload(item) ? () => getRequestContentKey(item) : undefined,
            });
          })();
          return;
        case 'Make available offline':
        case 'Remove offline':
          if (item.is_folder) void toggleFolderOffline(item);
          else void toggleOffline(item, name);
          return;
        case 'Create proof': void promptProveExistence(); return;
        case 'Delete': confirmDeleteFolder(); return;
        case 'Move to Trash': confirmMoveToTrash(); return;
        case 'Pin to top':
        case 'Unpin': togglePin(item, name); return;
        case 'Lock file':
          void (async () => {
            await lockFile(item.id);
            setLockedFileIds((prev) => new Set([...prev, item.id]));
            Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
            // Task 1539 (finding 5, lead decision — PR #109 review): was the
            // unqualified "is now locked" — dishonest, since the lock has no
            // keychainAccessGroup and is not visible to the File Provider
            // extension, so the SAME file opened through the iOS Files app
            // is not locked. See lock-copy.ts for the full context.
            showToast({ type: 'success', message: lockedToastMessage(name) });
          })();
          return;
        case 'Unlock file':
          void (async () => {
            const result = await LocalAuthentication.authenticateAsync({
              promptMessage: 'Authenticate to unlock this file',
              disableDeviceFallback: true,
            });
            if (!result.success) return;
            await unlockFile(item.id);
            setLockedFileIds((prev) => {
              const next = new Set(prev);
              next.delete(item.id);
              return next;
            });
            Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
            showToast({ type: 'success', message: `"${name}" is now unlocked` });
          })();
          return;
        case 'Details': void showDetails(); return;
      }
    };

    // 0777 — present via the reusable native bottom sheet instead of
    // ActionSheetIOS/Alert. Reuses the dynamic options + dispatchAction.
    const sheetRows: ActionSheetRow[] = options.slice(0, cancelIndex).map((opt, i) => ({
      key: opt,
      label: opt,
      icon: rowActionIcon(opt),
      destructive: i === destructiveIndex,
      testID: sheetActionTestId(opt),
      onPress: () => dispatchAction(opt),
    }));
    const subtitle = sharedOutcomeMessage(sharedKeyOutcome(item.id), null) ?? (item.is_folder
      ? 'Folder'
      : `${formatSize(item.size_bytes)}  ·  ${formatDate(item.updated_at)}`);
    setRowSheet({
      header: {
        name,
        subtitle,
        thumbnail: <Ionicons name={item.is_folder ? 'folder' : 'document'} size={20} color={c.ink3} />,
      },
      rows: sheetRows,
    });
    setRowSheetOpen(true);
  }, [
    navigation,
    openFile,
    decryptedNames,
    showToast,
    pinnedFolders,
    togglePin,
    toggleOffline,
    toggleFolderOffline,
    proofs,
    lockedFileIds,
    currentFolder.id,
    indexFile,
    sync,
    encryptMetadata,
    mimeTypeFor,
    ensureFileReady,
    duplicateFileOnPhone,
    getRequestContentKey,
    moveEntriesToTrash,
  ]);

  // Filtered + sorted file list
  const vaultSearchMatches = useMemo(() => {
    const query = searchQuery.trim();
    if (!query) return [];
    return searchVault(query).filter(
      (match) => !isDeviceManifest(match.entry.name, match.entry.parent, match.entry.parent ? parentIdOf(match.entry.parent) : null),
    );
  }, [searchQuery, searchVault, searchIndexReady, parentIdOf, backupsRootId]);

  // Rows the user may see: the listing without the internal backup manifest. Drive rows, search,
  // Recents and the "Recent files" filter all start from this, never from `files`.
  const visibleFiles = useMemo(
    () => hideDeviceManifests(files, (f) => decryptedNames[f.id], parentIdOf)
      .filter((entry) => !optimisticallyTrashedIds.has(entry.id)),
    [files, decryptedNames, parentIdOf, backupsRootId, optimisticallyTrashedIds],
  );

  const displayedFiles = useMemo(() => {
    let result = uniqueFileEntries(visibleFiles);
    if (recentFilterActive) {
      const cutoff = Date.now() - 24 * 60 * 60 * 1000;
      result = result.filter((f) => !f.is_folder && new Date(f.updated_at).getTime() >= cutoff);
    }
    // 1338b — the bottom bar's filter capsules narrow client-side over
    // `fileCategory` (mime-based, already-decrypted). There is no
    // server-side kind filter; this is a plain subtractive .filter(), so it
    // never disturbs whatever order its input already has.
    const applyKindFilter = (rows: FileEntry[]) =>
      searchActive && searchFilterKind !== 'all'
        ? rows.filter((f) => matchesSearchFilterKind(fileCategory(withDecryptedMime(f)), searchFilterKind))
        : rows;
    if (searchQuery.trim()) {
      const q = searchQuery.toLowerCase();
      const seen = new Set<string>();
      const vaultResults = vaultSearchMatches.filter((match) => !optimisticallyTrashedIds.has(match.id)).map((match) => {
        seen.add(match.id);
        return searchResultToFileEntry(match);
      });
      const localFallback = result.filter((f) => {
        if (seen.has(f.id)) return false;
        const name = decryptedNames[f.id] ?? displayName(f);
        return name.toLowerCase().includes(q);
      });
      if (vaultResults.length > 0) {
        // The encrypted search index already ranks these by relevance
        // (searchIndex() sorts by score) — `mergeRankedSearchResults` has no
        // sort concept at all, so returning its result directly (never
        // through `applySortOrder`) is what keeps that ranking intact. See
        // its doc comment: this is the exact fix for a real regression.
        return mergeRankedSearchResults(
          vaultResults,
          localFallback,
          (f) => fileCategory(withDecryptedMime(f)),
          searchActive ? searchFilterKind : 'all',
        );
      }
      result = localFallback;
    }
    return applySortOrder(applyKindFilter(result), sortOrder, decryptedNames);
  }, [files, searchQuery, decryptedNames, sortOrder, vaultSearchMatches, recentFilterActive, searchActive, searchFilterKind, withDecryptedMime, visibleFiles, optimisticallyTrashedIds]);

  const showTrashEntry = shouldShowTrashRow({
    isRoot: currentFolder.id === null,
    selectMode,
    searchActive,
  });
  const renderTrashEntry = useCallback(() => {
    if (!showTrashEntry) return null;
    const label = trashRowLabel(trashCount);
    return (
      <TouchableOpacity
        testID="drive-trash-row"
        accessibilityRole="button"
        accessibilityLabel={label}
        onPress={() => navigation.navigate('Trash')}
        style={[styles.trashRow, { borderTopColor: c.line }]}
      >
        <View style={[styles.trashRowIcon, { backgroundColor: c.paper2 }]}>
          <Ionicons name="trash-outline" size={19} color={c.ink2} />
        </View>
        <Text style={[styles.trashRowLabel, { color: c.ink }]}>{label}</Text>
        <Ionicons name="chevron-forward" size={16} color={c.ink4} />
      </TouchableOpacity>
    );
  }, [c, navigation, showTrashEntry, trashCount]);

  // ------------------------------------------------------------------
  // Render helpers
  // ------------------------------------------------------------------

  const renderBreadcrumbs = () => {
    // Deep paths collapse to exactly 3 segments: root  …  current. The "…" is a
    // native iOS UIMenu of every in-between folder, so any ancestor is reachable
    // in one tap without a long horizontal scroll. Shallow paths (≤3) render in
    // full. (Guus request.)
    if (folderStack.length > 3) {
      const root = folderStack[0];
      const current = folderStack[folderStack.length - 1];
      return (
        <View style={[styles.breadcrumbRow, styles.breadcrumbCollapsedRow]}>
          <TouchableOpacity
            onPress={() => {
              Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
              navigateToBreadcrumb(0);
            }}
            hitSlop={{ top: 8, bottom: 8, left: 4, right: 4 }}
            testID="breadcrumb-crumb-0"
            accessibilityLabel={`Navigate to ${root.name}`}
            accessibilityRole="button"
          >
            <Text style={[styles.breadcrumbText, { color: c.amberDeep }]} numberOfLines={accessibilityLayout ? 2 : 1}>
              {root.name}
            </Text>
          </TouchableOpacity>

          <Ionicons name="chevron-forward" size={12} color={c.ink4} style={styles.breadcrumbChevron} />

          <TouchableOpacity
            onPress={openBreadcrumbPopover}
            hitSlop={{ top: 8, bottom: 8, left: 4, right: 4 }}
            testID="breadcrumb-collapse"
            accessibilityLabel="Show folders in between"
            accessibilityRole="button"
          >
            <View ref={breadcrumbChipRef} collapsable={false} style={styles.breadcrumbEllipsis}>
              <Text style={[styles.breadcrumbText, { color: c.amberDeep, fontWeight: '600' }]}>…</Text>
            </View>
          </TouchableOpacity>

          <Ionicons name="chevron-forward" size={12} color={c.ink4} style={styles.breadcrumbChevron} />

          <Text
            testID={`breadcrumb-crumb-${folderStack.length - 1}`}
            style={[styles.breadcrumbText, { color: c.ink, fontWeight: '600', flexShrink: 1 }]}
            numberOfLines={accessibilityLayout ? 2 : 1}
            ellipsizeMode="tail"
          >
            {current.name}
          </Text>
        </View>
      );
    }
    return (
      <ScrollView
        horizontal
        showsHorizontalScrollIndicator={false}
        style={styles.breadcrumbScroll}
        contentContainerStyle={styles.breadcrumbRow}
      >
        {folderStack.map((entry, index) => {
          const isLast = index === folderStack.length - 1;
          return (
            <View key={entry.id ?? 'root'} style={styles.breadcrumbItem}>
              {index > 0 && (
                <Ionicons
                  name="chevron-forward"
                  size={12}
                  color={c.ink4}
                  style={styles.breadcrumbChevron}
                />
              )}
              <TouchableOpacity
                disabled={isLast}
                onPress={() => {
                  Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
                  navigateToBreadcrumb(index);
                }}
                hitSlop={{ top: 8, bottom: 8, left: 4, right: 4 }}
                testID={`breadcrumb-crumb-${index}`}
                accessibilityLabel={`Navigate to ${entry.name}`}
                accessibilityRole="button"
              >
                <Text
                  style={[
                    styles.breadcrumbText,
                    { color: c.amberDeep },
                    isLast && { color: c.ink, fontWeight: '600' },
                  ]}
                  numberOfLines={accessibilityLayout ? 2 : 1}
                >
                  {entry.name}
                </Text>
              </TouchableOpacity>
            </View>
          );
        })}
      </ScrollView>
    );
  };

  // 3 most recently modified non-folder files — reuses the existing files array
  const recentFiles = useMemo(() => (
    uniqueFileEntries(visibleFiles)
      .filter((f) => !f.is_folder)
      .sort((a, b) => new Date(b.updated_at).getTime() - new Date(a.updated_at).getTime())
      .slice(0, 3)
  ), [visibleFiles]);
  const backupPendingCount = backupProgress.pending ?? 0;
  const showBackupContinueBanner =
    isPhotoBackupEnabled &&
    backupPendingCount > 0 &&
    backupProgress.state === 'waitingForAppOpen' &&
    folderStack.length === 1 &&
    !selectMode &&
    !searchActive;
  const backupItemLabel = includeVideos
    ? backupPendingCount === 1 ? 'item is' : 'items are'
    : backupPendingCount === 1 ? 'photo is' : 'photos are';

  const renderRecentSection = () => {
    if (recentFiles.length === 0 || folderStack.length > 1 || selectMode || searchActive) return null;
    return (
      <View style={[styles.pinnedSection, { borderBottomColor: c.line }]}>
        <Text style={[styles.pinnedLabel, { color: c.ink3 }]}>Recent</Text>
        <ScrollView
          horizontal
          showsHorizontalScrollIndicator={false}
          contentContainerStyle={styles.pinnedRow}
        >
          {recentFiles.map((item) => {
            const effectiveItem = withDecryptedMime(item);
            const category = fileCategory(effectiveItem);
            const name = decryptedNames[item.id] ?? displayName(item);
            return (
              <TouchableOpacity
                key={item.id}
                style={[
                  styles.recentCard,
                  accessibilityLayout && { width: Math.min(screenWidth - spacing.xl * 2, 220), minHeight: Math.ceil(105 * Math.min(fontScale, 1.6)) },
                  { backgroundColor: c.paper2, borderColor: c.line },
                ]}
                onPress={() => openFile(item)}
                activeOpacity={0.7}
                accessibilityLabel={`Open recent file ${name}`}
                accessibilityRole="button"
              >
                <FileIcon
                  category={category}
                  fileId={item.id}
                  hasThumbnail={item.has_thumbnail}
                  locked={lockedFileIds.has(item.id)}
                  lockStateReady={lockStateReady}
                />
                {name ? (
                  <Text style={[styles.recentName, { color: c.ink }]} numberOfLines={accessibilityLayout ? 3 : 1}>
                    {name}
                  </Text>
                ) : (
                  <View style={{ height: 12, width: 80, borderRadius: 3, backgroundColor: c.line, marginTop: 4 }} />
                )}
                <Text style={[styles.recentDate, { color: c.ink4 }]} numberOfLines={accessibilityLayout ? 2 : 1}>
                  {formatDate(item.updated_at)}
                </Text>
              </TouchableOpacity>
            );
          })}
        </ScrollView>
      </View>
    );
  };

  const renderPinnedSection = () => {
    if (pinnedFolders.length === 0 || selectMode || searchActive) return null;
    return (
      <View style={[styles.pinnedSection, { borderBottomColor: c.line }]}>
        <Text style={[styles.pinnedLabel, { color: c.ink3 }]}>Pinned</Text>
        <ScrollView
          horizontal
          showsHorizontalScrollIndicator={false}
          contentContainerStyle={styles.pinnedRow}
        >
          {pinnedFolders.map((pf) => (
            <TouchableOpacity
              key={pf.id}
              style={[styles.pinnedChip, accessibilityLayout && { maxWidth: Math.min(screenWidth - spacing.xl * 2, 260) }, { borderColor: c.amber, backgroundColor: c.amberBg }]}
              onPress={() => navigateToPinned(pf)}
              activeOpacity={0.7}
              accessibilityLabel={`Open pinned folder ${pf.name}`}
              accessibilityRole="button"
            >
              <Icon name="folder" size={13} color={c.amberDeep} />
              <Text style={[styles.pinnedChipText, { color: c.amberDeep }]} numberOfLines={accessibilityLayout ? 2 : 1}>
                {pf.name}
              </Text>
            </TouchableOpacity>
          ))}
        </ScrollView>
      </View>
    );
  };

  const handleSwipeShare = useCallback((item: FileEntry) => {
    const name = decryptedNames[item.id] ?? displayName(item);
    void (async () => {
      if (!(await ensureFileReady(item))) return;
      if (sharedFileKeyIsLoaded(item.id)) { Alert.alert('Share', 'Not available for files added by others yet.'); return; }
      navigation.navigate('ShareSheet', {
        fileId: item.id,
        fileName: name,
        mimeType: mimeTypeFor(item) ?? undefined,
        sizeBytes: item.size_bytes,
        // Task 2238 — a folder's link is a snapshot bundle of its files.
        isFolder: item.is_folder === true,
      });
    })();
  }, [navigation, decryptedNames, mimeTypeFor, ensureFileReady]);

  const handleSwipeDelete = useCallback((item: FileEntry) => {
    if (isProtectedBackupsRoot(item.id)) {
      showToast({ type: 'info', message: BACKUPS_PROTECTED_MESSAGE });
      return;
    }
    const name = decryptedNames[item.id] ?? displayName(item);
    Alert.alert(
      'Move to Trash',
      `"${name}" will be moved to Trash.`,
      [
        { text: 'Cancel', style: 'cancel' },
        {
          text: 'Move to Trash',
          style: 'destructive',
          onPress: () => {
            abortUploadForFile(item.id);
            void abandonFileUpload(item.id).catch(() => {});
            moveEntriesToTrash([item], name);
          },
        },
      ],
    );
  }, [decryptedNames, moveEntriesToTrash, showToast]);

  // Long-press enters multi-select with the pressed row already selected,
  // matching the runbook expectation. The previous ActionSheet (rename,
  // pin, prove-existence, etc.) is reachable from the multi-select toolbar
  // and via swipe; if more single-row actions need to come back, attach a
  // discrete trigger (e.g. a tappable "..." chip) instead of overloading
  // long-press.
  const handleRowLongPress = useCallback((item: FileEntry) => {
    Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Medium);
    enterSelectMode(item.id);
  }, [enterSelectMode]);

  // Per-item offline status for the row indicator. Files read the manager
  // directly; folders aggregate over their descendant files (0794). Depends on
  // offlineVersion so the FlatList re-renders rows as downloads progress.
  const offlineStatusFor = useCallback((item: FileEntry): OfflineStatus | undefined => {
    if (item.is_folder) {
      if (!offlineManager.isFolderOffline(item.id)) return undefined;
      const fileIds = folderDescendantFileIds(item.id);
      const agg = offlineManager.aggregate(fileIds);
      return { state: agg.state, progress: agg.progress };
    }
    return offlineManager.getStatus(item.id);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [offlineVersion, folderDescendantFileIds]);

  // 1338 step a — stable anchor for e2e over search result rows, keyed by the
  // file id (matching the `file-row-actions-${item.id}` convention already in
  // this file); undefined outside search so normal browsing rows are unchanged.
  // 1338b — also true with no query once a filter capsule narrows the list
  // (e.g. "Photos" with nothing typed): that is still a search-surfaced view,
  // not plain browsing, so the same anchors and empty-state apply.
  const isShowingSearchResults = searchActive && (!!searchQuery.trim() || searchFilterKind !== 'all');

  // 1350 — the plain-browsing counterpart to the search-result anchor above:
  // `file-row-${item.id}` on FILE rows only (folders stay untagged; nothing
  // needs to select "a folder" by id today). This is what file-preview-test.yaml
  // now taps instead of matching filename extensions as free text, which was
  // ambiguous — the same regex also matched the Recent section's "Open recent
  // file <name>" cards (which render above the list and have no id) and
  // `file-row-actions-${item.id}` (the "..." menu button), so the tap could
  // land on either instead of the row. `file-row-${item.id}` never collides
  // with `file-row-actions-${item.id}` because "actions-" isn't a valid prefix
  // of a UUID, so an id regex anchored to hex digits right after `file-row-`
  // cannot match the actions button.
  const fileRowTestId = useCallback(
    (item: FileEntry) => (item.is_folder ? undefined : `file-row-${item.id}`),
    [],
  );

  // 1338b — the query to amber-highlight in result rows; undefined outside
  // search results so normal browsing renders names exactly as before.
  const searchHighlightQuery = isShowingSearchResults ? searchQuery.trim() || undefined : undefined;

  const renderFileRow = useCallback(({ item }: { item: FileEntry }) => (
    <FileRowItem
      item={withDecryptedMime(item)}
      decryptedName={decryptedNames[item.id]}
      nameUnavailable={!!unavailableNameIds[item.id]}
      onPress={openFile}
      onLongPress={handleLongPress}
      onShare={handleSwipeShare}
      onDelete={handleSwipeDelete}
      onTrustPress={openTrust}
      selectMode={selectMode}
      isSelected={selectedIds.has(item.id)}
      onToggleSelect={toggleSelect}
      sortOrder={sortOrder}
      offlineStatus={offlineStatusFor(item)}
      hasProof={!!proofs[item.id]}
      isShared={item.is_folder && (item.share_count ?? 0) > 0}
      isLocked={lockedFileIds.has(item.id)}
      lockStateReady={lockStateReady}
      testID={isShowingSearchResults ? `search-result-${item.id}` : fileRowTestId(item)}
      highlightQuery={searchHighlightQuery}
    />
  ), [decryptedNames, unavailableNameIds, withDecryptedMime, openFile, handleLongPress, handleSwipeShare, handleSwipeDelete, openTrust, selectMode, selectedIds, toggleSelect, sortOrder, offlineStatusFor, proofs, lockedFileIds, lockStateReady, isShowingSearchResults, searchHighlightQuery, fileRowTestId]);

  // Grid sizing — 3 columns, evenly spaced, responsive to screen width
  const GRID_COLUMNS = accessibilityLayout ? 1 : 3;
  const GRID_GAP = 10;
  const gridCardWidth = useMemo(() => {
    const totalGutter = spacing.lg * 2 + GRID_GAP * (GRID_COLUMNS - 1);
    return Math.floor((screenWidth - totalGutter) / GRID_COLUMNS);
  }, [GRID_COLUMNS, screenWidth]);

  const renderFileGrid = useCallback(({ item }: { item: FileEntry }) => (
    <FileGridItem
      item={withDecryptedMime(item)}
      decryptedName={decryptedNames[item.id]}
      nameUnavailable={!!unavailableNameIds[item.id]}
      onPress={openFile}
      onLongPress={handleLongPress}
      onTrustPress={openTrust}
      selectMode={selectMode}
      isSelected={selectedIds.has(item.id)}
      onToggleSelect={toggleSelect}
      sortOrder={sortOrder}
      cardWidth={gridCardWidth}
      offlineStatus={offlineStatusFor(item)}
      hasProof={!!proofs[item.id]}
      isShared={item.is_folder && (item.share_count ?? 0) > 0}
      isLocked={lockedFileIds.has(item.id)}
      lockStateReady={lockStateReady}
      testID={isShowingSearchResults ? `search-result-${item.id}` : fileRowTestId(item)}
      highlightQuery={searchHighlightQuery}
    />
  ), [decryptedNames, unavailableNameIds, withDecryptedMime, openFile, handleLongPress, openTrust, selectMode, selectedIds, toggleSelect, sortOrder, gridCardWidth, offlineStatusFor, proofs, lockedFileIds, lockStateReady, isShowingSearchResults, searchHighlightQuery, fileRowTestId]);

  const renderEmpty = () => {
    if (loading) return null;
    // 1338b — an honest empty state for the bottom search bar, covering both
    // "no query matches" and "a filter capsule narrowed the query to zero"
    // (or zero with no query typed at all — just browsing "Photos" here).
    if (searchActive && (searchQuery.trim() || searchFilterKind !== 'all')) {
      const query = searchQuery.trim();
      const kindLabel = SEARCH_FILTER_KINDS.find((k) => k.value === searchFilterKind)?.label;
      const subtitle = query
        ? `Nothing matches "${query}"${kindLabel && searchFilterKind !== 'all' ? ` in ${kindLabel}` : ''}`
        : `No ${(kindLabel ?? '').toLowerCase()} here`;
      return (
        <View style={styles.emptyContainer}>
          <Text style={[styles.emptyTitle, { color: c.ink2 }]}>No results</Text>
          <Text style={[styles.emptySubtitle, { color: c.ink3 }]}>{subtitle}</Text>
        </View>
      );
    }
    // Wait for at least one authoritative fetch before claiming the folder
    // is empty. Otherwise existing accounts see "Upload your first file" on
    // the first paint after login while the index is still being fetched.
    // The unlock guard is intentionally additive — `loading` already covers
    // most of this, but the sync-ready branch can transition us out of
    // `loading` before any data is on disk.
    const stillResolving = !hasLoadedOnce && (refreshing || !unlockAttempted);
    if (stillResolving) {
      return (
        <View style={styles.emptyContainer}>
          <ActivityIndicator color={c.amber} />
        </View>
      );
    }
    return (
      <View style={styles.emptyContainer}>
        <Text style={[styles.emptyTitle, { color: c.ink2 }]}>No files yet</Text>
        <Text style={[styles.emptySubtitle, { color: c.ink3 }]}>
          {currentFolder.id === null
            ? 'Upload your first file to get started.'
            : 'This folder is empty.'}
        </Text>
      </View>
    );
  };

  const renderError = () => {
    const isOffline = !!error && /offline|network|connection|internet|unreachable|reach|fetch/i.test(error);
    return (
      <View style={styles.errorContainer}>
        <Ionicons name={isOffline ? 'cloud-offline-outline' : 'alert-circle-outline'} size={48} color={c.ink3} />
        <Text style={[styles.errorText, { color: c.ink2 }]}>{error}</Text>
        <TouchableOpacity
          style={[styles.retryButton, { backgroundColor: c.amber }]}
          onPress={() => fetchFiles(currentFolder.id)}
        >
          <Text style={[styles.retryButtonText, { color: c.ink }]}>Retry</Text>
        </TouchableOpacity>
      </View>
    );
  };

  // ------------------------------------------------------------------
  // Main render
  // ------------------------------------------------------------------

  const allDisplayedIds = displayedFiles.map((f) => f.id);
  const allSelected = selectedIds.size === allDisplayedIds.length && allDisplayedIds.length > 0;
  // 1341 — on-glass ink for the select-mode action bar (see the GlassSurface
  // note at its render site below).
  const actionBarMaterial = glassMaterial(themeScheme);

  return (
    <View style={[styles.root, { backgroundColor: c.paper }]}>
      {/* 1313 — content runs full-bleed UNDER the chrome. The scroll-edge blur
          only appears once something is actually scrolled beneath it, which is
          what iOS does; at rest the header sits on the page colour and a blur
          band would just be a tint. `isScrolled` used to drive a hairline
          border here — the blur replaces it. */}
      {isScrolled ? <ScrollEdgeBlur height={headerHeight || SCROLL_EDGE.chromeFallback} /> : null}
      <View
        style={[styles.headerArea, { paddingTop: insets.top }]}
        onLayout={(e) => {
          const h = Math.round(e.nativeEvent.layout.height);
          setHeaderHeight((prev) => (Math.abs(prev - h) > 1 ? h : prev));
        }}
      >
      {/* Header — select mode vs normal mode */}
      {selectMode ? (
        <View style={[styles.header, accessibilityLayout && styles.headerAccessibility]}>
          <TouchableOpacity testID="select-mode-cancel" onPress={exitSelectMode} hitSlop={{ top: 8, bottom: 8, left: 8, right: 8 }}>
            <Text style={{ color: c.amberDeep, fontSize: 16, fontWeight: '500' }}>Cancel</Text>
          </TouchableOpacity>
          <Text style={[styles.selectTitle, { color: c.ink }]}>
            {selectedIds.size === 0 ? 'Select items' : `${selectedIds.size} selected`}
          </Text>
          <TouchableOpacity
            onPress={() => handleSelectAll(allDisplayedIds)}
            hitSlop={{ top: 8, bottom: 8, left: 8, right: 8 }}
          >
            <Text style={{ color: c.amberDeep, fontSize: 13, fontWeight: '500' }}>
              {allSelected ? 'Deselect All' : 'Select All'}
            </Text>
          </TouchableOpacity>
        </View>
      ) : (
        <View style={[styles.header, accessibilityLayout && styles.headerAccessibility]}>
          {folderStack.length > 1 && !searchActive && (
            // 1341 — was a flat backgroundColor: c.paper2 / borderColor: c.line
            // circle (styles.backButton radius 15). This is a floating chrome
            // control over the scrolling list (same as the header itself since
            // 1313), so it now reads through the shared glassMaterial(scheme)
            // instead of the opaque theme fill — the same material the tab bar
            // and every other floating circle use. No canvas artboard samples a
            // back-chevron circle at this exact 30pt size; DERIVED by extending
            // the recipe rather than sampled (see DEVIATIONS.md).
            // The TouchableOpacity is the OUTER element wrapping GlassCircle
            // (not nested inside it) — RN clips hitSlop to the parent view's
            // bounds, so an inner pressable's hitSlop would be clipped to the
            // fixed 30×30 circle instead of extending the touch target.
            <TouchableOpacity
              onPress={() => navigation.goBack()}
              hitSlop={{ top: 8, bottom: 8, left: 8, right: 8 }}
              accessibilityRole="button"
              accessibilityLabel="Back"
            >
              <GlassCircle scheme={themeScheme} size={30}>
                <Text style={[styles.backButtonText, { color: glassMaterial(themeScheme).label }]}>{'‹'}</Text>
              </GlassCircle>
            </TouchableOpacity>
          )}
          {/* 0800 — single line, tail-truncated (never stacks vertically);
              long-press surfaces the full name via a native UIMenu header. */}
          <MenuView
            title={currentFolder.name}
            onPressAction={onFolderTitleAction}
            actions={folderTitleMenuActions}
            shouldOpenOnLongPress
            themeVariant={themeScheme}
            style={[styles.titleMenu, accessibilityLayout && { minHeight: Math.ceil(34 * fontScale), justifyContent: 'center' }]}
          >
            <Text
              style={[styles.title, { color: c.ink }]}
              numberOfLines={accessibilityLayout ? 2 : 1}
              ellipsizeMode="tail"
              accessibilityLabel={currentFolder.name}
            >
              {currentFolder.name}
            </Text>
          </MenuView>
          <View style={{ flex: 1 }} />
          {!searchActive && visibleFiles.length > 0 && (
            <TouchableOpacity
              testID="select-mode-enter"
              onPress={() => enterSelectMode()}
              hitSlop={{ top: 8, bottom: 8, left: 8, right: 8 }}
              style={styles.searchButton}
              accessibilityLabel="Select files"
              accessibilityRole="button"
            >
              <Ionicons name="checkmark-circle-outline" size={20} color={c.ink2} />
            </TouchableOpacity>
          )}
          {!searchActive && (
            <TouchableOpacity
              onPress={toggleViewMode}
              hitSlop={{ top: 8, bottom: 8, left: 8, right: 8 }}
              style={styles.searchButton}
              accessibilityLabel={`Switch to ${viewMode === 'list' ? 'grid' : 'list'} view`}
              accessibilityRole="button"
            >
              <Ionicons
                name={viewMode === 'list' ? 'grid-outline' : 'list-outline'}
                size={20}
                color={c.ink2}
              />
            </TouchableOpacity>
          )}
          {!searchActive && (
            <MenuView
              title="Sort by"
              onPressAction={onSortAction}
              actions={sortMenuActions}
              shouldOpenOnLongPress={false}
              themeVariant={themeScheme}
              hitSlop={{ top: 8, bottom: 8, left: 8, right: 8 }}
              style={styles.searchButton}
            >
              <View
                style={styles.searchButton}
                accessibilityLabel={`Sort files, current: ${SORT_LABELS[sortOrder]}`}
                accessibilityRole="button"
              >
                <Ionicons
                  name="swap-vertical"
                  size={20}
                  color={sortOrder !== 'date-desc' ? c.amberDeep : c.ink2}
                />
              </View>
            </MenuView>
          )}
          <TouchableOpacity
            // 1324 — stable target for e2e. This button is header-anchored, and
            // the header is being moved by the iOS 26 work, so a coordinate tap
            // at it rots the same way the tab-bar ones did.
            testID="files-header-search"
            onPress={handleSearchToggle}
            hitSlop={{ top: 8, bottom: 8, left: 8, right: 8 }}
            style={styles.searchButton}
            accessibilityLabel={searchActive ? 'Close search' : 'Search files'}
            accessibilityRole="button"
          >
            <Ionicons
              name={searchActive ? 'close' : 'search'}
              size={20}
              color={searchActive ? c.amberDeep : c.ink2}
            />
          </TouchableOpacity>
        </View>
      )}

      {/* Task 1037: lapsed account. Persistent (no dismiss) and neutral: no
          price and no purchase link (task 1400, App Review 3.1.1(a)). */}
      {!selectMode && accountGate.kind === 'lapsed' && (
        <View
          style={[styles.readOnlyBanner, { backgroundColor: c.amberBg, borderColor: c.amber }]}
          accessibilityRole="alert"
          testID="lapsed-banner"
        >
          <Ionicons name="lock-closed-outline" size={16} color={c.amberDeep} style={styles.readOnlyBannerIcon} />
          <Text style={[styles.readOnlyBannerText, { color: c.ink }]}>
            {lapsedBannerText(accountGate.dataDeletionAt)}
          </Text>
        </View>
      )}

      {/* Task 1746: a no-card trial ended with usage above the allowance. Read-only
          above the allowance; download, export, delete and empty-trash stay. Facts
          only (task 1400): the server's sentence, no price, no purchase link. */}
      {!selectMode && accountGate.kind === 'trial_ended' && (
        <View
          style={[styles.readOnlyBanner, { backgroundColor: c.amberBg, borderColor: c.amber }]}
          accessibilityRole="alert"
          testID="trial-ended-banner"
        >
          <Ionicons name="lock-closed-outline" size={16} color={c.amberDeep} style={styles.readOnlyBannerIcon} />
          <Text style={[styles.readOnlyBannerText, { color: c.ink }]} testID="trial-ended-banner-text">
            {trialEndedBannerText(accountGate)}
          </Text>
        </View>
      )}

      {/* Storage warning — shown when nearing or exceeding plan limit */}
      {!selectMode && usage && usage.plan_limit_bytes > 0 && (() => {
        const ratio = usage.used_bytes / usage.plan_limit_bytes;
        if (ratio < 0.9) return null;
        const isFull = ratio >= 1;
        // Task 1540 findings 5, 8, 9: the previous copy/hint here promised an
        // in-app purchase action that does not exist (task 1400, App Review
        // 3.1.1(a) — no purchase mechanism anywhere in the app). "Delete
        // files" stays because it's the one thing the user can actually do
        // here; the rest points at the same non-tappable web note
        // StorageScreen already shows.
        //
        // Codex review on PR #108: the hint text still said "Manage", which
        // reads as a call to action even though the TouchableOpacity only
        // opens the informational Alert below (no navigation, no purchase
        // path). "Details" accurately names what tapping does.
        const message = isFull
          ? 'Storage full — delete files to continue'
          : `Storage almost full — ${formatSize(usage.used_bytes)} of ${formatSize(usage.plan_limit_bytes)} used`;
        return (
          <TouchableOpacity
            activeOpacity={0.7}
            onPress={() => Alert.alert(
              isFull ? 'Storage full' : 'Storage almost full',
              'Free up space by deleting files.',
            )}
            style={[
              styles.storageBanner,
              accessibilityLayout && styles.bannerAccessibility,
              {
                backgroundColor: isFull ? c.red : c.amberBg,
                borderColor: isFull ? c.red : c.amber,
              },
            ]}
          >
            <Ionicons
              name="warning-outline"
              size={16}
              color={isFull ? '#fff' : c.amberDeep}
            />
            <Text
              style={[styles.storageBannerText, { color: isFull ? '#fff' : c.ink }]}
              numberOfLines={accessibilityLayout ? undefined : 1}
            >
              {message}
            </Text>
            <Text style={[styles.storageBannerHint, { color: isFull ? '#fff' : c.amberDeep }]}>
              Details
            </Text>
          </TouchableOpacity>
        );
      })()}

      {showBackupContinueBanner && (
        <View style={[styles.backupContinueBanner, accessibilityLayout && styles.bannerAccessibility, { backgroundColor: c.paper2, borderColor: c.line }]}>
          <View style={[styles.backupContinueIcon, { backgroundColor: c.amberBg }]}>
            <Ionicons name="cloud-upload-outline" size={17} color={c.amberDeep} />
          </View>
          <View style={[styles.backupContinueTextWrap, accessibilityLayout && { flexBasis: '70%' }]}>
            <Text style={[styles.backupContinueTitle, { color: c.ink }]} numberOfLines={accessibilityLayout ? undefined : 1}>
              Backup waiting
            </Text>
            <Text style={[styles.backupContinueSubtitle, { color: c.ink3 }]} numberOfLines={accessibilityLayout ? undefined : 1}>
              {backupPendingCount.toLocaleString()} {backupItemLabel} waiting
            </Text>
          </View>
          <TouchableOpacity
            style={[styles.backupContinueButton, accessibilityLayout && { height: undefined, minHeight: 44, paddingVertical: 10 }, { backgroundColor: c.amber }]}
            onPress={handleReviewBackup}
            activeOpacity={0.75}
            accessibilityRole="button"
            accessibilityLabel="Review backup settings"
          >
            <Text style={[styles.backupContinueButtonText, { color: c.ink }]}>Review</Text>
          </TouchableOpacity>
        </View>
      )}

      {/* 1180 — top-of-Files "Exporting…" indicator for Save to Files / Save to
          Photos. Shown for the whole download + decrypt prepare phase so a large
          file no longer looks frozen before the native sheet appears. The banner
          owns its own progress state and is fed IMPERATIVELY via exportBannerRef
          (see decryptForSave onProgress) — a progress tick re-renders ONLY this
          ~40pt banner, never FilesScreen or its FlatList. That isolation is the
          whole point: it is what makes the restored "Downloading N% / Decrypting
          X/Y (N%)" progress crash-safe on a 3 GB export (1177/#188 regression). */}
      {duplicateProgressSheet}
      {exporting && !selectMode && (
        <ExportProgressBanner ref={exportBannerRef} name={exporting.name} />
      )}

      {/* 1357 — Guus's layout ruling (verbatim, 2026-09-03): "the file type
          menu should actually be at the top & the search bar should only
          show up whenever someone clicks search." This supersedes 1338b's
          floating stack, which put the filter capsules at the bottom next to
          the input pill (DEVIATIONS.md "Phase 5"). The capsule row (and the
          "N matches elsewhere" hint that goes with it) now lives HERE, inside
          `headerArea` — the same floating chrome block as the title row and
          breadcrumbs — so it stays fixed while the list scrolls beneath it,
          and `headerHeight`'s own onLayout measurement (on the OUTER
          `headerArea` View) already grows to include it: the list's
          `paddingTop: headerHeight` and `ScrollEdgeBlur`'s height both track
          it automatically, no separate plumbing needed (task 1348's existing
          pattern). The input pill + Cancel are a separate concern now — see
          the bottom search bar block below, which REPLACES `GlassTabBar`
          rather than floating above it. */}
      {searchActive && !selectMode && (
        <View style={styles.searchFiltersSection}>
          {/* Filter capsules — ONE shared glass track (GlassCapsule) with the
              selected kind in its own bubbleFill/bubbleShadow/bubbleRim,
              mirroring the active-item pattern GlassSegment and GlassTabBar
              already established. The canvas's inactive chips are a flat,
              unblurred rgba(255,255,255,0.07) with no recipe token behind
              it — recorded in DEVIATIONS.md rather than inventing one. */}
          <GlassCapsule
            scheme={themeScheme}
            contentStyle={styles.searchFiltersTrack}
            style={styles.searchFiltersWrap}
          >
            <View
              style={[styles.searchFiltersRow, accessibilityLayout && { flexWrap: 'wrap' }]}
              testID="search-filters"
              accessibilityRole="tablist"
              accessibilityLabel="Filter search results"
            >
              {SEARCH_FILTER_KINDS.map((kind) => {
                const selected = searchFilterKind === kind.value;
                return (
                  <TouchableOpacity
                    key={kind.value}
                    testID={`search-filter-${kind.value}`}
                    onPress={() => setSearchFilterKind(kind.value)}
                    accessibilityRole="tab"
                    accessibilityState={{ selected }}
                    accessibilityLabel={kind.label}
                    // 1338b — the capsule itself is ~32-34pt tall (paddingVertical 8
                    // + a 13px label), under the 44pt minimum touch target. Vertical
                    // hitSlop only — items sit `gap: 2` apart, so horizontal hitSlop
                    // would overlap the neighbouring capsule's hit area.
                    hitSlop={{ top: 8, bottom: 8, left: 0, right: 0 }}
                    style={[
                      styles.searchFilterItem,
                      accessibilityLayout && { flexBasis: '45%' },
                      selected
                        ? [
                            actionBarMaterial.bubbleShadow,
                            {
                              backgroundColor: actionBarMaterial.bubbleFill,
                              borderTopColor: actionBarMaterial.bubbleRim,
                            },
                          ]
                        : null,
                    ]}
                  >
                    <Text
                      numberOfLines={accessibilityLayout ? undefined : 1}
                      style={[
                        styles.searchFilterLabel,
                        {
                          color: selected ? actionBarMaterial.label : actionBarMaterial.labelMuted,
                          fontWeight: selected ? '600' : '500',
                        },
                      ]}
                    >
                      {kind.label}
                    </Text>
                  </TouchableOpacity>
                );
              })}
            </View>
          </GlassCapsule>

          {/* Vault-wide hint — surfaces matches outside the current folder,
              relocated verbatim from the old top-bar mode, then again from
              1338b's bottom stack — it belongs with the filter it describes. */}
          {(() => {
            const q = searchQuery.trim();
            if (!q) return null;
            const inFolderIds = new Set(files.map((f) => f.id));
            // 1338b — must respect the active capsule too, or the hint
            // promises matches a tap on "elsewhere" wouldn't actually show
            // once the same filter narrows them away (`countMatchesElsewhere`
            // is unit tested against exactly this).
            const elsewhere = countMatchesElsewhere(
              vaultSearchMatches.map((m) => ({ id: m.id, category: fileCategory(searchResultToFileEntry(m)) })),
              inFolderIds,
              searchFilterKind,
            );
            if (elsewhere === 0) return null;
            return (
              <View style={styles.searchHintWrap}>
                <Text style={[styles.searchHintText, { color: actionBarMaterial.labelMuted }]}>
                  {elsewhere} match{elsewhere === 1 ? '' : 'es'} elsewhere in your vault
                </Text>
              </View>
            );
          })()}
        </View>
      )}

      {/* Breadcrumbs (only show when navigated into a folder, not during search or select) */}
      {folderStack.length > 1 && !searchActive && !selectMode && renderBreadcrumbs()}
      {/* Freshness line: only when the list may not be current. Lives inside the
          floating header so the list's top padding and the pull spinner's offset
          (both headerHeight) grow with it instead of being covered. */}
      {!selectMode && !searchActive ? (
        <FreshnessLine status={sync.status} syncedAt={sync.lastSyncAt} fetchedAt={fetchedAt} firstReadRows={sync.walkRows} />
      ) : null}
      </View>{/* end headerArea */}

      {/* Content */}
      {error ? (
        // The header floats, so every content branch needs the same top inset.
        <ScrollView
          style={{ flex: 1 }}
          contentContainerStyle={{ flexGrow: 1, paddingTop: headerHeight }}
          refreshControl={selectMode ? undefined : pullToRefreshControl}
        >
          {renderError()}
        </ScrollView>
      ) : loading && !refreshing ? (
        <ScrollView
          contentContainerStyle={{ paddingTop: headerHeight }}
          refreshControl={selectMode ? undefined : pullToRefreshControl}
        >
          {[0, 1, 2, 3, 4].map((i) => <SkeletonRow key={i} />)}
        </ScrollView>
      ) : (
        <FlatList
          // 1338 step a — search-results anchor only while actually showing
          // search matches; undefined during normal browsing (unchanged then).
          testID={isShowingSearchResults ? 'search-results' : undefined}
          // FlatList does not allow numColumns to change at runtime — remount with a key
          key={`${viewMode}-${GRID_COLUMNS}`}
          data={displayedFiles}
          keyExtractor={(item) => item.id}
          renderItem={viewMode === 'grid' ? renderFileGrid : renderFileRow}
          // Re-render rows as offline downloads progress (0793).
          extraData={offlineVersion}
          numColumns={viewMode === 'grid' ? GRID_COLUMNS : 1}
          columnWrapperStyle={viewMode === 'grid' ? styles.gridRow : undefined}
          ListEmptyComponent={renderEmpty}
          ListFooterComponent={renderTrashEntry}
          // 1313 — pinned/recent/banner moved OUT of the static flow and into
          // the list, so the whole content column scrolls under the floating
          // header. Passed as an element rather than a component so React
          // reconciles it instead of remounting, which would reset the pinned
          // row's horizontal scroll on every render.
          ListHeaderComponent={
            <View>
              {renderPinnedSection()}
              {renderRecentSection()}
              {recentFilterActive ? (
                <View style={[styles.recentFilterBanner, { backgroundColor: c.amberBg, borderColor: c.amberDeep }]}>
                  <Ionicons name="time-outline" size={14} color={c.amberDeep} />
                  <Text style={[styles.recentFilterText, { color: c.amberDeep }]}>Showing files from the last 24 hours</Text>
                  <TouchableOpacity onPress={() => setRecentFilterActive(false)} hitSlop={{ top: 8, bottom: 8, left: 8, right: 8 }}>
                    <Ionicons name="close-circle" size={16} color={c.amberDeep} />
                  </TouchableOpacity>
                </View>
              ) : null}
            </View>
          }
          onScroll={(e) => setIsScrolled(e.nativeEvent.contentOffset.y > 0)}
          scrollEventThrottle={100}
          refreshControl={selectMode ? undefined : pullToRefreshControl}
          contentContainerStyle={[
            displayedFiles.length === 0 ? styles.emptyList : undefined,
            viewMode === 'grid' ? styles.gridContent : undefined,
            {
              paddingTop: headerHeight,
              // 1357 — while search is active, the flush bottom search bar
              // (which REPLACES `GlassTabBar` in its own footprint — see the
              // bar's own doc comment below) replaces the FAB as what the
              // list must clear; the FAB is hidden then (see below), so `80`
              // (its own clearance) does not apply. The filter capsules no
              // longer factor in here at all — they moved to the TOP of the
              // content area (`headerHeight` already accounts for them).
              //
              // review MAJOR 2, reopened — `keyboardHeight` is required, not
              // optional: KeyboardAvoidingView lifts the bar above the
              // keyboard, but this FlatList is a sibling with no visibility
              // into that lift, so without adding the keyboard's own height
              // here the last row(s) sit permanently behind the bar for as
              // long as the keyboard is up, regardless of scroll position —
              // see computeSearchStackBottomPadding's doc comment for the
              // on-device proof. It is 0 the moment the keyboard is
              // dismissed (search-input blurred, search stays open).
              paddingBottom: searchActive
                ? computeSearchStackBottomPadding({
                    barHeight: searchBarHeight,
                    fallbackHeight: SEARCH_BAR_FALLBACK_HEIGHT,
                    keyboardHeight,
                  })
                : tabBarBottomInset + LIST_BOTTOM_CLEARANCE,
            },
          ]}
          removeClippedSubviews={true}
          windowSize={5}
          keyboardDismissMode="on-drag"
        />
      )}

      {/* 1301 — Live-Activity upload card (C2): measured AES rate + net rate
          + ETA. Hidden while search is active — its resting position
          (bottom + 64) sits inside the bottom search bar's own footprint
          (1357: the bar now occupies the whole tab-bar band, not just a
          floating stack above it), and the two together would overlap. */}
      {upload && !selectMode && !searchActive && (
        <UploadActivityCard
          upload={upload}
          bottom={tabBarBottomInset + FAB_BOTTOM_GAP + FAB_SIZE + UPLOAD_CARD_GAP_ABOVE_FAB}
        />
      )}

      {/* 1357 — Guus's layout ruling (verbatim, 2026-09-03): "...the search
          bar should only show up whenever someone clicks search. It at that
          moment should fill the menu bar at the bottom completely and
          including a cancel button too." This REPLACES `GlassTabBar` in its
          own footprint rather than floating a fixed gap above it (1338b's
          shape — see DEVIATIONS.md "Phase 5" for the superseded lines).

          `GlassTabBar` renders IN FLOW as a SIBLING of this whole screen
          (its own doc comment: "the navigator still reserves its height"),
          so before today this screen's own container already ended right
          where the tab bar began — a floating element positioned inside
          THIS screen could sit just above that boundary, but could never
          occupy the tab bar's own space, because that space belonged to a
          sibling this screen doesn't render. "Replace the tab bar" needs the
          tab bar's space reclaimed first: the `tabBarStyle: { display: 'none'
          }` effect above (`navigation.setOptions`) removes GlassTabBar from
          the navigator's layout entirely while searching (a custom `tabBar`
          render prop means react-navigation doesn't act on `tabBarStyle` by
          itself — GlassTabBar checks it by hand, see its own doc comment).
          Only once that space is actually reclaimed does this screen's own
          container grow to include it, and `bottom: 0` below lands exactly
          in the tab bar's old footprint — edge to edge, same total height —
          rather than merely floating above a still-visible bar. One flush
          `GlassSurface` (radius 0, elevated false) holds the icon + input +
          Cancel, the same "flush to all three screen edges" pattern the
          select-mode action bar below already established for this file. */}
      {searchActive && !selectMode && (
        <KeyboardAvoidingView
          pointerEvents="box-none"
          behavior={Platform.OS === 'ios' ? 'padding' : undefined}
          style={styles.searchBarDock}
        >
        {/* 1338b — measured on an INNER view, not the KeyboardAvoidingView
            itself: `behavior="padding"` grows the outer view's own height
            once the keyboard is up, which would inflate this measurement
            and over-pad the list. `searchBarHeight` tracks the space the
            FlatList must clear regardless of keyboard state — the keyboard's
            own contribution is added separately, in `keyboardHeight`. */}
        <View
          testID="search-bar"
          onLayout={(e) => {
            const h = Math.round(e.nativeEvent.layout.height);
            setSearchBarHeight((prev) => (Math.abs(prev - h) > 1 ? h : prev));
          }}
        >
          <GlassSurface
            scheme={themeScheme}
            radius={0}
            elevated={false}
            contentStyle={[
              styles.searchBarContent,
              // The removed tab bar used to reserve its own safe-area
              // clearance; this bar, sitting flush in that exact space, has
              // to reserve it itself now — `Math.max(insets.bottom, 12)`
              // mirrors GlassTabBar's own `insets.bottom || 12` fallback for
              // devices with no home-indicator inset.
              { paddingBottom: bottomAnchorInset(insets.bottom, Math.max(insets.bottom, 12)) },
            ]}
          >
            <Ionicons name="search" size={20} color={actionBarMaterial.labelMuted} />
            <TextInput
              testID="search-input"
              ref={searchInputRef}
              style={[styles.searchBarInput, { color: actionBarMaterial.label }]}
              value={searchQuery}
              onChangeText={setSearchQuery}
              placeholder="Search your vault..."
              placeholderTextColor={actionBarMaterial.labelMuted}
              returnKeyType="search"
              autoCapitalize="none"
              autoCorrect={false}
              clearButtonMode="while-editing"
            />
            <TouchableOpacity
              testID="search-cancel"
              onPress={handleSearchToggle}
              hitSlop={{ top: 8, bottom: 8, left: 8, right: 8 }}
              accessibilityLabel="Cancel search"
              accessibilityRole="button"
              style={styles.searchCancelButton}
            >
              <Text style={{ color: c.amberDeep, fontSize: 15, fontWeight: '600' }}>Cancel</Text>
            </TouchableOpacity>
          </GlassSurface>
        </View>
        </KeyboardAvoidingView>
      )}

      {/* Batch action bar — shown in select mode.
          1341 — was a flat View with backgroundColor: c.paper / borderTopColor:
          c.line + a hand-rolled borderTopWidth hairline (styles.actionBar).
          It floats over the file list exactly like the header does, so it now
          reads through the same glassMaterial(scheme) as the header and the
          tab bar below it, via GlassSurface (radius 0 — flush to all three
          screen edges, not a floating inset shape, so `elevated` stays off;
          the material's own rim border replaces the old flat hairline). No
          canvas artboard shows Drive's select mode, so this is DERIVED by
          extending the shared recipe to an analogous floating control bar,
          not sampled from a canvas pixel value — recorded in DEVIATIONS.md.
          Icon/label tint follows the same on-glass fix GlassTabBar already
          made: c.ink2/c.ink4 were tuned for the old OPAQUE bar and read flat
          on glass, so enabled swaps to material.label and disabled to
          material.labelMuted; the destructive Trash red stays c.red exactly
          like the tab bar's active amber stays literal amber on glass. */}
      {selectMode && (
        <GlassSurface
          scheme={themeScheme}
          radius={0}
          elevated={false}
          // 1394 — was flush `bottom: 0`, correct only while the tab bar
          // reserved its own flow height right below this screen's edge. The
          // overlay bar no longer does, so this floats the same shared inset
          // above it instead of landing underneath/behind the capsule.
          style={[styles.actionBar, { bottom: tabBarBottomInset }]}
          contentStyle={[styles.actionBarRow, accessibilityLayout && { flexWrap: 'wrap' }]}
        >
          <TouchableOpacity
            style={[styles.actionBarButton, accessibilityLayout && { flexBasis: '50%' }]}
            onPress={handleBatchShare}
            disabled={selectedIds.size === 0}
          >
            <Icon name="share" size={22} color={selectedIds.size === 0 ? actionBarMaterial.labelMuted : actionBarMaterial.label} />
            <Text style={[styles.actionBarLabel, { color: selectedIds.size === 0 ? actionBarMaterial.labelMuted : actionBarMaterial.label }]}>Share</Text>
          </TouchableOpacity>
          <TouchableOpacity
            style={[styles.actionBarButton, accessibilityLayout && { flexBasis: '50%' }]}
            onPress={() => void handleBatchMove()}
            disabled={selectedIds.size === 0}
          >
            <Icon name="folder" size={22} color={selectedIds.size === 0 ? actionBarMaterial.labelMuted : actionBarMaterial.label} />
            <Text style={[styles.actionBarLabel, { color: selectedIds.size === 0 ? actionBarMaterial.labelMuted : actionBarMaterial.label }]}>Move</Text>
          </TouchableOpacity>
          <TouchableOpacity
            style={[styles.actionBarButton, accessibilityLayout && { flexBasis: '50%' }]}
            onPress={handleBatchTrash}
            disabled={selectedIds.size === 0}
          >
            <Icon name="trash" size={22} color={selectedIds.size === 0 ? actionBarMaterial.labelMuted : c.red} />
            <Text style={[styles.actionBarLabel, { color: selectedIds.size === 0 ? actionBarMaterial.labelMuted : c.red }]}>Trash</Text>
          </TouchableOpacity>
        </GlassSurface>
      )}

      {/* Floating action button — hidden in select mode. Opens the native iOS
          UIMenu pull-down (0789). Task 1685 fix 2: it stays ACTIVE while an
          upload is running — picking more files appends them to the queue
          behind the in-flight uploads instead of being blocked. Also hides
          while search is active — 1357's bottom search bar now occupies the
          FAB's whole bottom-right corner (the entire tab-bar band, not just a
          floating stack beside it). */}
      {!selectMode && !searchActive && (
        <MenuView
          // 1284 — the menu ROWS are a native UIMenu and cannot carry RN testIDs; target them
          // by their visible titles. This id covers opening the menu without coordinate taps.
          testID="fab-add"
          onPressAction={onAddAction}
          actions={addMenuActions}
          shouldOpenOnLongPress={false}
          themeVariant={themeScheme}
          style={[styles.fab, { bottom: tabBarBottomInset + FAB_BOTTOM_GAP, backgroundColor: c.amber }]}
        >
          <View
            collapsable={false}
            style={styles.fabInner}
            accessibilityLabel="Add file or folder"
            accessibilityRole="button"
          >
            <Ionicons name="add" size={28} color={c.ink} />
          </View>
        </MenuView>
      )}

      {/* 0789 — file-row long-press still uses the reusable bottom sheet; sort + "+"
          are now native UIMenus (above). Converting the long-press to a native
          context menu is a tracked follow-up. */}
      <BBActionSheet
        visible={rowSheetOpen}
        onClose={() => setRowSheetOpen(false)}
        header={rowSheet?.header}
        rows={rowSheet?.rows ?? []}
      />

      {/* 0796 — native nested folder picker for "Move" */}
      <FolderPickerModal
        visible={movePicker !== null}
        title={movePicker?.title ?? 'Move'}
        folders={movePicker?.folders ?? []}
        currentParentId={movePicker?.currentParentId ?? null}
        busy={moveBusy}
        onCancel={() => { if (!moveBusy) setMovePicker(null); }}
        onConfirm={(targetId) => void performMove(targetId)}
      />

      {/* Android new-folder modal — Alert.prompt is iOS-only. */}
      <Modal
        visible={newFolderOpen}
        transparent
        animationType="fade"
        onRequestClose={() => setNewFolderOpen(false)}
      >
        <KeyboardAvoidingView
          style={styles.modalOverlay}
          behavior={Platform.OS === 'ios' ? 'padding' : undefined}
        >
          <TouchableOpacity
            activeOpacity={1}
            style={[styles.modalBackdrop, { backgroundColor: modalScrim(themeScheme) }]}
            onPress={() => !creatingFolder && setNewFolderOpen(false)}
          />
          <View style={[styles.modalCard, { backgroundColor: c.paper, borderColor: c.line }]}>
            <Text style={[styles.modalTitle, { color: c.ink }]}>New folder</Text>
            <Text style={[styles.modalBody, { color: c.ink3 }]}>Enter a name for the new folder.</Text>
            <TextInput
              value={newFolderName}
              onChangeText={setNewFolderName}
              placeholder="Folder name"
              placeholderTextColor={c.ink4}
              autoFocus
              autoCapitalize="sentences"
              returnKeyType="done"
              onSubmitEditing={() => void confirmNewFolderModal()}
              editable={!creatingFolder}
              style={[styles.modalInput, { color: c.ink, borderColor: c.line2, backgroundColor: c.paper2 }]}
              testID="create-folder-input"
              accessibilityLabel="Folder name"
            />
            <View style={styles.modalActions}>
              <TouchableOpacity
                style={styles.modalSecondary}
                onPress={() => setNewFolderOpen(false)}
                disabled={creatingFolder}
                accessibilityRole="button"
                accessibilityLabel="Cancel"
              >
                <Text style={[styles.modalSecondaryText, { color: c.ink2 }]}>Cancel</Text>
              </TouchableOpacity>
              <TouchableOpacity
                style={[styles.modalPrimary, { backgroundColor: c.amber, opacity: !newFolderName.trim() || creatingFolder ? 0.5 : 1 }]}
                onPress={() => void confirmNewFolderModal()}
                disabled={!newFolderName.trim() || creatingFolder}
                testID="create-folder-confirm"
                accessibilityRole="button"
                accessibilityLabel="Create folder"
              >
                <Text style={[styles.modalPrimaryText, { color: c.ink }]}>{creatingFolder ? 'Creating…' : 'Create'}</Text>
              </TouchableOpacity>
            </View>
          </View>
        </KeyboardAvoidingView>
      </Modal>

      {/* Android rename modal — Alert.prompt is iOS-only. */}
      <Modal
        visible={renameTarget !== null}
        transparent
        animationType="fade"
        onRequestClose={() => !renaming && setRenameTarget(null)}
      >
        <KeyboardAvoidingView
          style={styles.modalOverlay}
          behavior={Platform.OS === 'ios' ? 'padding' : undefined}
        >
          <TouchableOpacity
            activeOpacity={1}
            style={[styles.modalBackdrop, { backgroundColor: modalScrim(themeScheme) }]}
            onPress={() => !renaming && setRenameTarget(null)}
          />
          <View style={[styles.modalCard, { backgroundColor: c.paper, borderColor: c.line }]}>
            <Text style={[styles.modalTitle, { color: c.ink }]}>Rename</Text>
            <TextInput
              value={renameName}
              onChangeText={setRenameName}
              placeholder="Name"
              placeholderTextColor={c.ink4}
              autoFocus
              selectTextOnFocus
              autoCapitalize="sentences"
              returnKeyType="done"
              onSubmitEditing={() => void confirmRenameModal()}
              editable={!renaming}
              style={[styles.modalInput, { color: c.ink, borderColor: c.line2, backgroundColor: c.paper2 }]}
              testID="rename-input"
              accessibilityLabel="Name"
            />
            <View style={styles.modalActions}>
              <TouchableOpacity
                style={styles.modalSecondary}
                onPress={() => setRenameTarget(null)}
                disabled={renaming}
                accessibilityRole="button"
                accessibilityLabel="Cancel"
              >
                <Text style={[styles.modalSecondaryText, { color: c.ink2 }]}>Cancel</Text>
              </TouchableOpacity>
              <TouchableOpacity
                style={[styles.modalPrimary, { backgroundColor: c.amber, opacity: !renameName.trim() || renaming ? 0.5 : 1 }]}
                onPress={() => void confirmRenameModal()}
                disabled={!renameName.trim() || renaming}
                testID="rename-confirm"
                accessibilityRole="button"
                accessibilityLabel="Save"
              >
                <Text style={[styles.modalPrimaryText, { color: c.ink }]}>{renaming ? 'Saving…' : 'Save'}</Text>
              </TouchableOpacity>
            </View>
          </View>
        </KeyboardAvoidingView>
      </Modal>

      {/* 1587 — "+" → New file: the D3 type picker + name step. */}
      <NewFileSheet
        visible={newFileOpen}
        onClose={() => setNewFileOpen(false)}
        existingNames={currentFolderNames}
        folderLabel={currentFolder.name}
        onCreate={createNewDocument}
      />

      {/* Breadcrumb collapsed-path popover — indented tree of the in-between
          folders, anchored under the "…" chip. The native UIMenu can't draw an
          indent, so we render our own. Indent caps at 3 columns; folders deeper
          than that get an amber "…" and an "in <parent>" annotation. */}
      <Modal
        visible={breadcrumbPopoverOpen}
        transparent
        animationType="fade"
        onRequestClose={() => setBreadcrumbPopoverOpen(false)}
      >
        <TouchableOpacity
          activeOpacity={1}
          style={StyleSheet.absoluteFill}
          onPress={() => setBreadcrumbPopoverOpen(false)}
        />
        {breadcrumbAnchor ? (() => {
          const popW = Math.min(accessibilityLayout ? screenWidth - 24 : 300, screenWidth - 24);
          const left = Math.max(8, Math.min(breadcrumbAnchor.x - 10, screenWidth - popW - 8));
          const top = breadcrumbAnchor.y + breadcrumbAnchor.height + 4;
          const middle = folderStack.slice(1, folderStack.length - 1);
          return (
            <View
              style={[
                styles.breadcrumbPopover,
                { backgroundColor: c.paper, borderColor: c.line, width: popW, left, top },
              ]}
            >
              <ScrollView style={{ maxHeight: screenHeight * 0.5 }} bounces={false}>
                {middle.map((entry, i) => {
                  const stackIndex = i + 1;
                  const indent = Math.min(i, 2);
                  const showEllipsis = i >= 2;
                  const annotation = i >= 3 ? `in ${folderStack[i].name}` : null;
                  return (
                    <TouchableOpacity
                      key={entry.id ?? `crumb-${stackIndex}`}
                      onPress={() => onBreadcrumbCrumbPress(stackIndex)}
                      style={[styles.breadcrumbPopoverRow, { paddingLeft: 12 + indent * 18 }]}
                      testID={`breadcrumb-crumb-${stackIndex}`}
                      accessibilityRole="button"
                      accessibilityLabel={`Go to ${entry.name}`}
                    >
                      {showEllipsis ? (
                        <Text style={[styles.breadcrumbPopoverEllipsis, { color: c.amber }]}>…</Text>
                      ) : null}
                      <Ionicons
                        name="folder-outline"
                        size={18}
                        color={c.amberDeep}
                        style={styles.breadcrumbPopoverIcon}
                      />
                      <Text
                        style={[styles.breadcrumbPopoverLabel, { color: c.ink }]}
                        numberOfLines={accessibilityLayout ? 2 : 1}
                        ellipsizeMode="tail"
                      >
                        {entry.name}
                        {annotation ? <Text style={{ color: c.ink3 }}>{`  ${annotation}`}</Text> : null}
                      </Text>
                    </TouchableOpacity>
                  );
                })}
              </ScrollView>
            </View>
          );
        })() : null}
      </Modal>

      {/* Trust details bottom sheet — opened from the lock icon on a file row */}
      <TrustDetailsSheet
        file={trustFile}
        fileName={trustFileName}
        mimeType={trustFile ? mimeTypeFor(trustFile) : null}
        onClose={closeTrust}
      />

      {/* Proof of existence modal */}
      <Modal
        visible={proofModal !== null}
        animationType="slide"
        presentationStyle={Platform.OS === 'ios' ? 'pageSheet' : 'fullScreen'}
        onRequestClose={() => setProofModal(null)}
      >
        {proofModal && (
          <ProofDetailModal
            proof={proofModal.proof}
            fileName={proofModal.name}
            onClose={() => setProofModal(null)}
            showToast={showToast}
          />
        )}
      </Modal>
    </View>
  );
}

// ---------------------------------------------------------------------------
// Styles
// ---------------------------------------------------------------------------

const styles = StyleSheet.create({
  root: { flex: 1 },

  // Header
  headerArea: { position: 'absolute', top: 0, left: 0, right: 0, zIndex: 10 },
  header: { flexDirection: 'row', alignItems: 'center', paddingHorizontal: spacing.lg, paddingVertical: spacing.sm, gap: 8 },
  headerAccessibility: { alignItems: 'flex-start', flexWrap: 'wrap' },
  selectTitle: { flex: 1, fontSize: 16, fontWeight: '600', textAlign: 'center' },
  // 1341 — the 30×30 circle itself is now a GlassCircle (glass-recipe.ts),
  // which centers its own children; the outer TouchableOpacity (rendered
  // inline above) just wraps it for an unclipped hitSlop.
  backButtonText: { fontSize: 20, fontWeight: '600', marginTop: -2 },
  // 0800 — flexShrink lets a long folder name yield space to the trailing
  // action icons (truncating with "…") instead of wrapping to a second line.
  titleMenu: { flexShrink: 1 },
  title: { fontSize: 28, fontWeight: '700', flexShrink: 1 },
  searchButton: { width: 32, height: 32, alignItems: 'center', justifyContent: 'center' },

  // 1357 — the filter capsule row (+ its "N matches elsewhere" hint) now
  // lives at the TOP of the content area, inside `headerArea`, per Guus's
  // layout ruling. It has no canvas-sourced horizontal inset of its own
  // (`Search.dc.html` has no tab bar to clear at all — recorded in
  // DEVIATIONS.md) — `spacing.lg` matches the header row's own rhythm above.
  searchFiltersSection: { paddingHorizontal: spacing.lg, paddingTop: spacing.xs, paddingBottom: spacing.xs },
  searchFiltersWrap: { marginBottom: 10 },
  searchFiltersTrack: { padding: 4 },
  searchFiltersRow: { flexDirection: 'row', gap: 2 },
  searchFilterItem: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    paddingVertical: 8,
    paddingHorizontal: 8,
    borderRadius: GLASS_RADII.capsule,
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'transparent',
  },
  searchFilterLabel: { fontSize: 13, letterSpacing: -0.1 },
  searchHintWrap: { paddingHorizontal: 4, paddingBottom: 8 },
  searchHintText: { fontSize: 12 },
  // 1357 — the bottom search bar. It REPLACES `GlassTabBar` in its own
  // footprint (`tabBarStyle: { display: 'none' }` reclaims the space, see
  // the bar's own doc comment), so it docks edge to edge at the screen's
  // true bottom — no `spacing.lg` side margins, no floating gap above
  // anything, unlike 1338b's stack (DEVIATIONS.md "Phase 5").
  searchBarDock: { position: 'absolute', left: 0, right: 0, bottom: 0 },
  // Canvas `Search.dc.html:89` pill padding (`14px 20px`) carried over as
  // the flush bar's own content padding — there is no separate nested pill
  // any more (one glass surface, not glass-inside-glass); `paddingBottom`
  // is added dynamically (safe-area inset) at the call site.
  searchBarContent: { flexDirection: 'row', alignItems: 'center', gap: 12, paddingTop: 14, paddingHorizontal: spacing.lg },
  // Canvas query text is `font-size: 17px` — lifted verbatim.
  searchBarInput: { flex: 1, fontSize: 17, padding: 0 },
  searchCancelButton: { paddingVertical: 8, paddingHorizontal: 2 },

  // Pinned folders
  pinnedSection: { paddingTop: 8, paddingBottom: 4, borderBottomWidth: StyleSheet.hairlineWidth },
  pinnedLabel: { fontSize: 10, fontWeight: '600', textTransform: 'uppercase', letterSpacing: 0.5, paddingHorizontal: spacing.lg, marginBottom: 6 },
  pinnedRow: { paddingHorizontal: spacing.lg, gap: 8, paddingBottom: 10 },
  pinnedChip: { flexDirection: 'row', alignItems: 'center', gap: 5, paddingHorizontal: 10, paddingVertical: 6, borderRadius: radii.round, borderWidth: 1, maxWidth: 140 },
  pinnedChipText: { fontSize: 12, fontWeight: '600', flexShrink: 1 },
  recentCard: { width: 120, borderRadius: radii.md, borderWidth: 1, padding: 10, gap: 6 },
  recentName: { fontSize: 12, fontWeight: '500' },
  recentDate: { fontSize: 10 },

  // Breadcrumbs
  breadcrumbScroll: { flexGrow: 0, paddingBottom: spacing.sm },
  breadcrumbRow: { flexDirection: 'row', alignItems: 'center', paddingHorizontal: spacing.lg, gap: 2 },
  breadcrumbCollapsedRow: { paddingBottom: spacing.sm },
  breadcrumbEllipsis: { paddingHorizontal: 6, paddingVertical: 2, minWidth: 24, alignItems: 'center' },
  breadcrumbItem: { flexDirection: 'row', alignItems: 'center' },
  breadcrumbChevron: { marginHorizontal: 2 },
  breadcrumbText: { fontSize: 12, fontWeight: '500' },
  breadcrumbPopover: {
    position: 'absolute',
    borderWidth: StyleSheet.hairlineWidth,
    // 1341 — radius 12 has no canvas artboard or named GLASS_RADII behind it
    // (closest neighbours are GLASS_RADII.inner=13 and .tile=18, both a real
    // size change from 12) and this is an OPAQUE content card (a list of
    // folder names — the same "content sheet, not glass" class the ShareSheet
    // ruling #1 established), not a floating glass surface. Left as a literal
    // rather than silently snapped to a nearby recipe value.
    borderRadius: 12,
    paddingVertical: 6,
    // Was a hand-rolled shadowColor/Opacity/Radius/Offset with no cssShadow()
    // call. Same pixel-for-pixel shadow (shadowRadius 16 = cssBlur 32 halved,
    // offset 6, opacity 0.18), now expressed through the recipe's converter —
    // `elevation` is overridden back to the original 8 because cssShadow()
    // derives elevation from offsetY (round(6)=6), which would have quietly
    // changed the Android-only shadow depth; kept pixel-identical instead.
    ...cssShadow(6, 32, '#000', 0.18),
    elevation: 8,
  },
  breadcrumbPopoverRow: { flexDirection: 'row', alignItems: 'center', paddingRight: 14, paddingVertical: 10 },
  breadcrumbPopoverEllipsis: { width: 14, fontSize: 15, fontWeight: '700', textAlign: 'center', marginRight: 2 },
  breadcrumbPopoverIcon: { marginRight: 8 },
  breadcrumbPopoverLabel: { fontSize: 15, flexShrink: 1 },

  // Swipe actions
  swipeActions: { flexDirection: 'row' },
  swipeAction: { width: 72, alignItems: 'center', justifyContent: 'center', gap: 4 },
  swipeActionLabel: { color: '#fff', fontSize: 11, fontWeight: '600' },

  // Multi-select
  checkbox: { width: 22, height: 22, borderRadius: 11, borderWidth: 1.5, alignItems: 'center', justifyContent: 'center' },
  // 1341 — flexDirection/row moved to actionBarRow (GlassSurface contentStyle);
  // the old borderTopWidth hairline is gone, replaced by the material's own rim.
  actionBar: { position: 'absolute', bottom: 0, left: 0, right: 0 },
  actionBarRow: { flexDirection: 'row' },
  actionBarButton: { flex: 1, alignItems: 'center', justifyContent: 'center', paddingVertical: 12, gap: 3 },
  actionBarLabel: { fontSize: 10, fontWeight: '600' },

  // File list
  trashRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    minHeight: 56,
    marginTop: 8,
    paddingHorizontal: spacing.lg,
    borderTopWidth: StyleSheet.hairlineWidth,
  },
  trashRowIcon: { width: 34, height: 34, borderRadius: 17, alignItems: 'center', justifyContent: 'center' },
  trashRowLabel: { flex: 1, fontSize: 14, fontWeight: '600' },
  fileRow: { flexDirection: 'row', alignItems: 'center', paddingVertical: 12, paddingHorizontal: spacing.lg, borderBottomWidth: 1, gap: 12 },
  fileInfo: { flex: 1, minWidth: 0 },
  fileNameRow: { flexDirection: 'row', alignItems: 'center', gap: 4, minWidth: 0 },
  lockIcon: { flexShrink: 0 },
  offlineBadge: { flexShrink: 0, marginLeft: 2 },
  // 0793 — trailing offline indicator slot on the list row (loader + % aligned).
  offlineIndicator: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'flex-end',
    gap: 3,
    minWidth: 30,
    marginRight: 2,
  },
  offlinePct: { fontSize: 11, fontWeight: '600', fontVariant: ['tabular-nums'] },
  proofBadge: { flexShrink: 0, marginLeft: 2 },
  lockedBadge: { flexShrink: 0, marginLeft: 2 },
  fileName: { fontSize: 14, fontWeight: '500', flexShrink: 1 },
  nameUnavailable: { fontStyle: 'italic' },
  fileNameEncrypted: { fontStyle: 'italic' },
  fileMeta: { fontSize: 11, marginTop: 2 },
  cryptoMeta: { fontFamily: fonts.mono, fontSize: 10, marginTop: 1, letterSpacing: 0.2 },
  trustLock: {
    width: 28,
    height: 28,
    alignItems: 'center',
    justifyContent: 'center',
    marginRight: 4,
  },
  chevron: { fontSize: 18 },
  moreButton: { paddingHorizontal: 4, paddingVertical: 4 },

  // File grid
  gridContent: { paddingHorizontal: spacing.lg, paddingTop: 12 },
  gridRow: { gap: 10, marginBottom: 10 },
  gridCard: {
    borderRadius: radii.lg,
    paddingVertical: 14,
    paddingHorizontal: 10,
    alignItems: 'center',
    gap: 10,
    minHeight: 130,
    position: 'relative',
  },
  gridIconWrap: { alignItems: 'center', justifyContent: 'center', paddingTop: 4 },
  gridTextWrap: { width: '100%', alignItems: 'center', gap: 2 },
  gridNameRow: { flexDirection: 'row', alignItems: 'flex-start', gap: 3, justifyContent: 'center' },
  gridName: { fontSize: 12, fontWeight: '600', textAlign: 'center', lineHeight: 15 },
  gridMeta: { fontSize: 10, textAlign: 'center' },
  cryptoMetaGrid: { fontFamily: fonts.mono, fontSize: 9, textAlign: 'center', marginTop: 1, letterSpacing: 0.2 },
  gridTrustLock: {
    position: 'absolute',
    top: 6,
    left: 6,
    width: 18,
    height: 18,
    borderRadius: 9,
    alignItems: 'center',
    justifyContent: 'center',
    zIndex: 1,
  },
  gridCheckbox: {
    position: 'absolute',
    top: 6,
    right: 6,
    width: 18,
    height: 18,
    borderRadius: 9,
    borderWidth: 1.5,
    alignItems: 'center',
    justifyContent: 'center',
    zIndex: 1,
  },

  // Loading state
  loadingContainer: { flex: 1, alignItems: 'center', justifyContent: 'center', gap: 12 },
  loadingText: { fontSize: 13 },

  // Empty state
  emptyList: { flexGrow: 1 },
  emptyContainer: { flex: 1, alignItems: 'center', justifyContent: 'center', paddingHorizontal: spacing.xl, gap: 8 },
  emptyTitle: { fontSize: 16, fontWeight: '600' },
  emptySubtitle: { fontSize: 13, textAlign: 'center', lineHeight: 18 },

  // Error state
  errorContainer: { flex: 1, alignItems: 'center', justifyContent: 'center', paddingHorizontal: spacing.xl, gap: 16 },
  errorText: { fontSize: 14, textAlign: 'center', lineHeight: 20 },
  retryButton: { paddingHorizontal: 20, paddingVertical: 10, borderRadius: radii.md },
  retryButtonText: { fontSize: 14, fontWeight: '600' },

  // Storage warning banner
  storageBanner: {
    flexDirection: 'row',
    alignItems: 'center',
    marginHorizontal: spacing.lg,
    marginBottom: 8,
    paddingHorizontal: 12,
    paddingVertical: 9,
    borderRadius: radii.md,
    borderWidth: 1,
    gap: 8,
  },
  bannerAccessibility: { alignItems: 'flex-start', flexWrap: 'wrap' },
  storageBannerText: { flex: 1, fontSize: 12, fontWeight: '500' },
  // Task 1037 — lapsed (read-only) account banner. Same shape as the storage
  // banner, but the text wraps: the deletion date must never be truncated.
  readOnlyBanner: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    marginHorizontal: spacing.lg,
    marginBottom: 8,
    paddingHorizontal: 12,
    paddingVertical: 10,
    borderRadius: radii.md,
    borderWidth: 1,
    gap: 8,
  },
  readOnlyBannerIcon: { marginTop: 1 },
  readOnlyBannerText: { flex: 1, fontSize: 12, lineHeight: 17, fontWeight: '500' },
  storageBannerHint: { fontSize: 12, fontWeight: '700' },

  // 1177 — top-of-Files "Exporting…" indicator (Save to Files / Save to Photos
  // prepare phase). Matches the storage/backup banner shape; the amber spinner
  // + tabular-% mirrors the offline download indicator's visual language.
  // 1180 — export banner styles moved into ExportProgressBanner.tsx (isolated,
  // memoized, imperatively-updated) so progress ticks never re-render this screen.

  // Backup continuation banner
  backupContinueBanner: {
    flexDirection: 'row',
    alignItems: 'center',
    marginHorizontal: spacing.lg,
    marginBottom: 8,
    paddingHorizontal: 12,
    paddingVertical: 10,
    borderRadius: radii.md,
    borderWidth: 1,
    gap: 10,
  },
  backupContinueIcon: {
    width: 34,
    height: 34,
    borderRadius: 17,
    alignItems: 'center',
    justifyContent: 'center',
  },
  backupContinueTextWrap: { flex: 1, minWidth: 0 },
  backupContinueTitle: { fontSize: 13, fontWeight: '700' },
  backupContinueSubtitle: { fontSize: 12, lineHeight: 16, marginTop: 1 },
  backupContinueButton: {
    minWidth: 78,
    height: 34,
    borderRadius: radii.md,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: 12,
  },
  backupContinueButtonText: { fontSize: 12, fontWeight: '700' },

  // FAB — standard iOS size 56x56. The fill stays solid amber (not glass —
  // this is the ONE brand-accent primary action per the brand rule, matching
  // the canvas's own amber-filled icon tile, not the canvas's glass "+"
  // circle in the header, which this app's FAB doesn't correspond to 1:1).
  // 1341 — was the generic ink-coloured `shadows.lg` theme token; the canvas
  // amber tile at `Main.dc.html` box-shadow `0 6px 18px rgba(245,184,0,0.30)`
  // is now lifted verbatim via cssShadow(6, 18, '#F5B800', 0.30) instead.
  fab: {
    position: 'absolute',
    right: 20,
    width: 56,
    height: 56,
    borderRadius: 28,
    alignItems: 'center',
    justifyContent: 'center',
    ...cssShadow(6, 18, '#F5B800', 0.30),
  },
  fabInner: { width: '100%', height: '100%', alignItems: 'center', justifyContent: 'center' },
  sharedBadge: { marginLeft: 4 },

  // Android new-folder modal
  modalOverlay: { flex: 1, justifyContent: 'center', alignItems: 'center', paddingHorizontal: 24 },
  modalBackdrop: { position: 'absolute', top: 0, left: 0, right: 0, bottom: 0 },
  modalCard: {
    width: '100%',
    maxWidth: 360,
    borderRadius: radii.lg,
    borderWidth: 1,
    padding: 20,
    gap: 12,
    ...shadows.lg,
  },
  modalTitle: { fontSize: 17, fontWeight: '600' },
  modalBody: { fontSize: 13 },
  modalInput: {
    borderWidth: 1,
    borderRadius: radii.md,
    paddingHorizontal: 12,
    paddingVertical: 10,
    fontSize: 16,
  },
  modalActions: { flexDirection: 'row', justifyContent: 'flex-end', alignItems: 'center', gap: 12, marginTop: 4 },
  modalSecondary: { paddingVertical: 8, paddingHorizontal: 12 },
  modalSecondaryText: { fontSize: 15, fontWeight: '500' },
  modalPrimary: { paddingVertical: 8, paddingHorizontal: 16, borderRadius: radii.md },
  modalPrimaryText: { fontSize: 15, fontWeight: '600' },

  // Recent filter banner
  recentFilterBanner: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    marginHorizontal: spacing.lg,
    marginBottom: 6,
    paddingHorizontal: 10,
    paddingVertical: 7,
    borderRadius: radii.md,
    borderWidth: 1,
  },
  recentFilterText: { flex: 1, fontSize: 12, fontWeight: '500' },
});
