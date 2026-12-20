import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { GestureHandlerRootView } from 'react-native-gesture-handler';
import { registerRootComponent } from 'expo';
import { StatusBar } from 'expo-status-bar';
import { ActivityIndicator, AppState, type AppStateStatus, type ImageSourcePropType, Keyboard, Linking, Platform, StyleSheet, useWindowDimensions, View } from 'react-native';
import AsyncStorage from '@react-native-async-storage/async-storage';
import * as SecureStore from 'expo-secure-store';
import * as FileSystem from 'expo-file-system/legacy';
import { NavigationContainer, createNavigationContainerRef, type NavigatorScreenParams } from '@react-navigation/native';
import { createNativeBottomTabNavigator, type NativeBottomTabScreenProps } from '@bottom-tabs/react-navigation';
import type { SFSymbol } from 'sf-symbols-typescript';
import { createNativeStackNavigator } from '@react-navigation/native-stack';
import { initialWindowMetrics, SafeAreaProvider, useSafeAreaInsets } from 'react-native-safe-area-context';
import { Text } from 'react-native';
import { Ionicons } from '@expo/vector-icons';
import { colors } from './theme';
import * as Font from 'expo-font';
import { ThemeProvider, useTheme } from './lib/theme-context';
import type { PerformanceStorageProfile } from './lib/performance-storage-settings';
import { ToastProvider } from './lib/toast-context';
import { requestDriveRefresh } from './lib/drive-freshness';
import { setSyncTraceSink } from './lib/sync-client';
import { recordRuntimeTrace } from './lib/runtime-trace';
import { sweepExportLeftovers } from './lib/native-decrypt';
import { createJsEventLoopMonitor } from './lib/js-event-loop-monitor';
import { flushMarksBeforeSignOut } from './lib/sign-out-mark-flush';
import { BBLogo } from './components/BBLogo';
import {
  hasToken,
  clearToken,
  ApiError,
  getApiUrl,
  getMe,
  getToken,
  logout,
  registerSessionExpiredHandler,
  registerAccountDeletedHandler,
} from './lib/api';
import type { User } from './lib/api';
import { stashAccountDeletedNotice } from './lib/account-deleted-notice';
import { AuthContext } from './lib/auth';
import {
  CryptoProvider,
  physicalVaultUsesSoftwareFallback,
  SIMULATOR_MASTER_KEY_FILE,
  useCrypto,
  usesSoftwareVaultFallback,
} from './lib/crypto-context';
// Task 1594: the vault key is bound to its owner (key-ownership.ts).
import {
  MASTER_KEY_CHECK_LABEL,
  clearKeyOwner,
  precheckKeyOwner,
  readKeyOwner,
} from './lib/key-ownership';
import { getMeNamingKeyOwner, retryStartupGetMe } from './lib/cold-start-owner';
import { markUnlocked, wasRecentlyUnlocked } from './lib/lock-state';
import {
  APP_LOCK_DELAY_KEY,
  APP_LOCK_PREF_KEY,
  classifyKeyLoad,
  isAppLockEnabled,
  parseLockDelayMs,
  softwareFallbackUnlockPlan,
  shouldLockAtLaunch,
  shouldRelockOnReturn,
} from './lib/app-lock-policy';
import {
  nativeVaultAuthConfirmsFace,
  PASSCODE_MIGRATION_KEY,
  runPasscodeKeyMigration,
} from './lib/app-lock-migration';
import { SyncProvider } from './lib/sync-context';
// Importing it installs the sync wiring: the on-disk vault mirror and the stores that follow sync.
import './lib/sync-wiring-app';
import { useNetworkStatus } from './lib/useNetworkStatus';
import { hydrateShareKeys, setPendingShareKey } from './lib/share-key-store';
import * as Haptics from 'expo-haptics';
import * as Notifications from 'expo-notifications';
import * as BeebeebCrypto from '../modules/beebeeb-crypto';
import { populateFileProviderCache } from './lib/file-provider-mount';
import { ensureFilesMountedByDefault } from './lib/files-mount-default';
import { runFilesPostUnlock } from './lib/files-ready';
import { createForegroundReturnTracker } from './lib/drive-freshness';
import FilesReadySheet from './components/FilesReadySheet';
import { initLocalIdentifierMap } from './lib/local-identifier-map';
import { applyPreferenceUpdateOp } from './lib/photo-preview-sync';
import { photoPreviewAppActive } from './lib/photo-preview-runner';
import { deletePreviewSamples } from './lib/photo-preview-cache';
import { onPreferenceUpdateOp } from './lib/sync-client';
import { resetThumbnailSelfRepairState } from './lib/thumbnail-self-repair';
import {
  accountDeletionPurgePending,
  clearAccountDeletionPurge,
  noteAccountDeleted,
  accountIdForDeletedElsewhere,
  purgeAllPlaintextCaches,
} from './lib/account-cleanup';
import { singleFlight } from './lib/single-flight';
import { createSignedOutPurger } from './lib/signed-out-purge';
import {
  setupNotificationHandler,
  registerForPushNotifications,
  unregisterPushToken,
  handleNotificationTap,
} from './lib/push-notifications';
import { registerDevice } from './lib/device-registration';

// `preference_update` sync ops: the photo preview setting changed on another device.
onPreferenceUpdateOp(applyPreferenceUpdateOp);


const optionalFontAssets: Record<string, number> = {};

try {
  optionalFontAssets['JetBrainsMono-Regular'] = require('../assets/fonts/JetBrainsMono-Regular.ttf') as number;
} catch {
  // Optional brand font is not committed in all builds; React Native falls back to the platform monospace.
}

try {
  optionalFontAssets['JetBrainsMono-Medium'] = require('../assets/fonts/JetBrainsMono-Medium.ttf') as number;
} catch {
  // Optional brand font is not committed in all builds; React Native falls back to the platform monospace.
}

// Eager screens — auth entry points and tab destinations (Tab navigator handles its own lazy mounting)
import LoginScreen from './screens/LoginScreen';
import WelcomeScreen from './screens/WelcomeScreen';
import SignupScreen from './screens/SignupScreen';
import { markWelcomeSeen, readWelcomeSeen } from './lib/welcome-seen';
import { applyDevFixtureName } from './lib/onboarding/dev-fixture';
import { requestAccountStateRefresh } from './lib/account-state';
import { isSignupUnlockInProgress } from './lib/signup-unlock-guard';
import { AccountOnboardingOverlay } from './components/onboarding/AccountOverlay';
import TwoFactorChallengeScreen from './screens/TwoFactorChallengeScreen';
import FilesScreen from './screens/FilesScreen';
import SharedScreen from './screens/SharedScreen';
import SharedFolderActivityScreen from './screens/SharedFolderActivityScreen';
import PhotosScreen from './screens/PhotosScreen';
import SettingsScreen from './screens/SettingsScreen';

import PreviewScreen from './screens/PreviewScreen';
import ShareSheetScreen from './screens/ShareSheetScreen';
import SharedViewScreen from './screens/SharedViewScreen';
import TrashScreen from './screens/TrashScreen';
import BackupGuidesScreen from './screens/BackupGuidesScreen';
import PrivacyScreen from './screens/PrivacyScreen';
import DeleteAccountScreen from './screens/DeleteAccountScreen';
import StorageScreen from './screens/StorageScreen';
import RecoveryPhraseVerifyScreen from './screens/RecoveryPhraseVerifyScreen';
import RecoveryUnlockScreen from './screens/RecoveryUnlockScreen';
import DevicePairingScreen from './screens/DevicePairingScreen';
import { ConstellationScannerScreen as DevicePairingScanScreen } from './screens/ConstellationScannerScreen';
import DevicePairingShowScreen from './screens/DevicePairingShowScreen';
import ConstellationSendScreen from './screens/ConstellationSendScreen';
import BiometricLockScreen from './screens/BiometricLockScreen';
import { NeedsPlanOverlay } from './screens/NeedsPlanScreen';
import { AccountStateProvider, useAccountState } from './lib/account-state-context';
import { readOnlyUploadMessage } from './lib/account-state';
import PhraseNotConfirmedScreen from './screens/PhraseNotConfirmedScreen';
import DocumentScannerScreen from './screens/DocumentScannerScreen';
import TwoFactorSetupScreen from './screens/TwoFactorSetupScreen';
import BackupInsightsScreen from './screens/BackupInsightsScreen';
import SpeedtestScreen from './screens/SpeedtestScreen';
import AdvancedSettingsScreen from './screens/AdvancedSettingsScreen';
import PhotoPreviewsScreen from './screens/PhotoPreviewsScreen';
import PhotoPreviewCompareScreen from './screens/PhotoPreviewCompareScreen';
import ThumbnailWorkerScreen from './screens/ThumbnailWorkerScreen';
import { clearLegacyPhotoExclusions } from './lib/photo-exclusion-cleanup';
import PhotoSourcesScreen from './screens/PhotoSourcesScreen';
import FirstRunSetupScreen from './screens/FirstRunSetupScreen';
import CoachMarks from './components/first-run/CoachMarks';
// __DEV__-only glass primitives gallery (task 1311). Registered below only
// when __DEV__, so it is unreachable in a production build.
import GlassGalleryScreen from './screens/GlassGalleryScreen';
import DevPlaintextPurgeScreen from './screens/DevPlaintextPurgeScreen';
import { navigationThemeFor } from './lib/navigation-theme';
import FileRequestsScreen from './screens/FileRequestsScreen';
import CreateFileRequestScreen from './screens/CreateFileRequestScreen';

import ErrorBoundary from './components/ErrorBoundary';
import ConfirmActionPrompt from './components/ConfirmActionPrompt';
import { DiagnosticPanel, LAST_CONNECTED_KEY } from './components/DiagnosticPanel';
import { BackupProvider } from './lib/backup-context';
import { SettingsAttentionProvider, useSettingsAttention } from './lib/settings-attention-context';
import { settingsTabBadge } from './lib/settings-attention';
import { AnnouncementProvider } from './lib/announcement-context';
import AnnouncementBanner from './components/AnnouncementBanner';
import { ensureAppBackupFolder } from './services/BackupService';
import { shareImportMessage } from './lib/share-routing';
import { discardAllPendingShares, getPendingSharesCount, processPendingShares } from '../plugins/share-extension/PendingSharesHandler';
import { useToast } from './lib/toast-context';
import { clearWidgetData } from './utils/widgetData';
import { ensureDevicePerformanceProfile } from './lib/device-performance';
import {
  classifyStartupError,
  SecureStorageReadError,
  shouldKeepStartupRestoring,
  startupAuthStateForError,
  StartupTokenReadRecoveryError,
  decideStartupAuthUi,
  type StartupAuthState,
} from './lib/startup-auth';
import { SecureStoragePanel } from './components/SecureStoragePanel';
import { shouldClearPendingMarkerOnBoot, shouldRouteToPhraseGate } from './lib/phrase-confirmation-gate';
import AndroidThumbnailRepairWorker from './lib/AndroidThumbnailRepairWorker';
import { startRunDiagnostics } from './lib/run-diagnostics-runtime';
import { BeebeebThumbnails } from '../modules/beebeeb-crypto';
import { FirstRunSetupProvider, useFirstRunSetup } from './lib/first-run-context';
import { CoachMarksProvider, useCoachMarks } from './lib/coach-marks-context';
import { coachMarksCanPresentOnRoute, type CoachMarkStep } from './lib/coach-marks';
import { clearActiveFirstRunAccount, type FirstRunSettingsCategory } from './lib/first-run-setup';
import { firstRunSecureStorage } from './lib/first-run-storage';
import { overlayScreen } from './lib/onboarding/overlay-screen';
import { FilesSharedProvider, FilesTabBarVisibilityProvider } from './lib/files-shared-state';
import {
  filesTabReselectAction,
  type BreadcrumbEntry,
  type FilesAction,
} from './lib/folder-navigation';

const PHRASE_VERIFIED_KEY = 'beebeeb_phrase_verified';
const MASTER_KEY_FALLBACK_LABEL = 'io.beebeeb.master-key.fallback';
const STARTUP_STEP_TIMEOUT_MS = 5000;
const STARTUP_TOKEN_READ_RECOVERY_TIMEOUT_MS = 15_000;

type StartupDiagnosticResult =
  | 'success'
  | 'slow'
  | 'token-present'
  | 'no-token'
  | 'restored'
  | 'invalid-token'
  | 'transient-failure'
  | 'recovery-timeout'
  | 'failed';

function logStartupDiagnostic(
  stage: string,
  result: StartupDiagnosticResult,
  startedAt: number,
  fallback?: string,
): void {
  const durationMs = Date.now() - startedAt;
  const fallbackSuffix = fallback ? ` fallback=${fallback}` : '';
  const message = `[Beebeeb][StartupAuth] stage=${stage} result=${result} duration_ms=${durationMs}${fallbackSuffix}`;
  if (result === 'success' || result === 'token-present' || result === 'no-token' || result === 'restored') {
    console.info(message);
  } else {
    console.warn(message);
  }
}

async function readStartupTokenWithRecovery(): Promise<string | null> {
  const stage = 'read-session-token';
  const startedAt = Date.now();
  let slowTimer: ReturnType<typeof setTimeout> | undefined;
  let recoveryTimer: ReturnType<typeof setTimeout> | undefined;

  const recoveryTimeout = new Promise<never>((_, reject) => {
    slowTimer = setTimeout(() => {
      logStartupDiagnostic(stage, 'slow', startedAt, 'waiting');
    }, STARTUP_STEP_TIMEOUT_MS);
    recoveryTimer = setTimeout(() => {
      logStartupDiagnostic(stage, 'recovery-timeout', startedAt, 'diagnostics');
      reject(new StartupTokenReadRecoveryError());
    }, STARTUP_TOKEN_READ_RECOVERY_TIMEOUT_MS);
  });

  try {
    // A rejection from getToken() is the secure store itself failing (Keychain
    // locked before first unlock, protected-data race, no keychain access) —
    // tag it so startup shows the secure-storage state, not network diagnostics.
    const tokenRead = getToken().catch((err: unknown) => {
      throw new SecureStorageReadError(err);
    });
    const token = await Promise.race([tokenRead, recoveryTimeout]);
    logStartupDiagnostic(stage, token !== null ? 'token-present' : 'no-token', startedAt);
    return token;
  } catch (err) {
    if (!(err instanceof StartupTokenReadRecoveryError)) {
      logStartupDiagnostic(stage, 'failed', startedAt, classifyStartupError(err));
    }
    throw err;
  } finally {
    if (slowTimer) clearTimeout(slowTimer);
    if (recoveryTimer) clearTimeout(recoveryTimer);
  }
}

function withStartupTimeout<T>(promise: Promise<T>, fallback: T, label: string): Promise<T> {
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timeout = new Promise<T>((resolve) => {
    timer = setTimeout(() => {
      console.warn(`[Beebeeb][StartupAuth] stage=${label} result=slow duration_ms=${STARTUP_STEP_TIMEOUT_MS} fallback=default`);
      resolve(fallback);
    }, STARTUP_STEP_TIMEOUT_MS);
  });
  return Promise.race([promise, timeout]).finally(() => {
    if (timer) clearTimeout(timer);
  });
}

// ---------------------------------------------------------------------------
// Navigation types
// ---------------------------------------------------------------------------

export type TabParamList = {
  // `action` lets deep links / quick actions ask Files to do something on
  // arrival (`'upload'` opens the picker, `'search'` focuses the search bar,
  // `'scan'` opens document scanner, `'recent'` shows last-24h filter, and
  // `'root'` resets the Files tab to Drive root on same-tab reselect.
  // FilesScreen consumes & clears the param so the action only fires once.
  Files: { action?: FilesAction; folderId?: string | null } | undefined;
  Shared: undefined;
  Photos: undefined;
  Settings: { firstRunCategory?: FirstRunSettingsCategory } | undefined;
  // 1308a — the iOS 26 native search-role tab (Apple's own "bar morphs into a
  // search field" behaviour, replacing 1312's glass search orb). Its own
  // tabPress is always intercepted (`preventsDefault` + a listener) and
  // redirected into Files' existing `{action:'search'}` contract (1338/1357)
  // — this route's own screen is never actually shown.
  Search: undefined;
};

export type FilesStackParamList = {
  Drive: { action?: FilesAction; folderId?: string | null } | undefined;
  Folder: {
    folderId: string;
    name: string;
    path: BreadcrumbEntry[];
  };
};

export type RootStackParamList = {
  // Auth screens
  Login: {
    returnTo?: 'DevicePairingScan';
    // __DEV__-only deep-link params (task 1405) — render the account_deleted
    // error state with real body values without typing credentials into the
    // simulator. See beebeeb://dev/login-error in the linking config below.
    deleted_at?: string;
    shred_after?: string;
    // Task 1551 — server task 1525's "you already have an account" signup
    // email links to `{APP_URL}/login?email=<address>`. Prefilled by
    // LoginScreen when present. See the production `login` path in the
    // linking config below.
    email?: string;
  } | undefined;
  TwoFactorChallenge: { partialToken: string };
  // Task 1746: first-run screen and native signup (signed-out stack).
  Welcome: undefined;
  Signup: undefined;
  // Main app
  Tabs: NavigatorScreenParams<TabParamList> | undefined;
  FirstRunSetup: undefined;
  Trash: undefined;
  // File requests (0643)
  FileRequests: undefined;
  CreateFileRequest: undefined;
  Preview: {
    fileId: string;
    fileName: string;
    mimeType?: string;
    sizeBytes?: number;
    createdAt?: string;
    versionNumber?: number;
    storagePoolId?: string | null;
    /** Number of encrypted chunks. Multi-chunk files (>1) can't be previewed yet. */
    chunkCount?: number;
    /** Serialised JSON array of photo entries for swipe navigation from PhotosScreen. */
    photoListJson?: string;
    /** Index of the tapped photo within the photoList. */
    initialPhotoIndex?: number;
    /** Snapshot of the Photos screen performance profile to avoid a first-frame default. */
    performanceStorageProfile?: PerformanceStorageProfile;
    /**
     * Server `has_thumbnail` truth for the opened file (0883 auto self-repair).
     * Only owner navigators (Photos/Files) pass it. The full-source path repairs
     * missing or known degraded thumbnails from the local plaintext.
     * Undefined ⇒ unknown ⇒ self-repair skips (avoids network-probe storms).
     */
    hasThumbnail?: boolean;
    /** Known encrypted thumbnail bytes for local-source quality repair (0554). */
    thumbnailBytes?: number | null;
    /** Server `has_preview` for the opened file: the viewer shows the stored photo preview first. */
    hasPreview?: boolean;
    /** The stored preview's format and long edge (a cached copy made at another setting is refetched). */
    previewFormat?: 'heic' | 'jpeg' | null;
    previewPx?: number | null;
    previewBytes?: number | null;
    // ── File-request uploads (0643) ──
    // When set, the file arrived through a file request and must be decrypted
    // with the request content key (resolved from these), NOT the master-key
    // path. All three present ⇒ request file. See file-request-crypto.ts.
    fileRequestId?: string | null;
    senderEphemeralPubkey?: string | null;
    wrappedContentKey?: string | null;
    /**
     * Task 1587 — open straight in the text editor (a file just created from
     * the Files "+" menu). Honoured once, only if the file passes the normal
     * edit gate once its text has loaded; otherwise the read view shows.
     */
    startInEditMode?: boolean;
  };
  SharedFolderActivity: { folderId?: string } | undefined;
  ShareSheet: {
    fileId: string;
    fileName: string;
    mimeType?: string;
    sizeBytes?: number;
    /**
     * Task 2238 — the target is a FOLDER: the sheet mints a snapshot bundle of
     * every file below it (a `file` share on the folder row cannot download).
     */
    isFolder?: boolean;
  };
  // Incoming share link: beebeeb://s/:token or https://app.beebeeb.io/s/:token
  SharedView: { token: string };
  BackupGuides: undefined;
  // Auth / onboarding upgrade screens
  RecoveryPhraseVerify: { phrase: string[] };
  RecoveryUnlock: undefined;
  // Task 1445 (ruling 2) — cold relaunch mid-onboarding, phrase words gone.
  PhraseNotConfirmed: undefined;
  Privacy: undefined;
  DeleteAccount: undefined;
  Storage: undefined;
  // Device pairing (Amber Constellation)
  DevicePairing: undefined;
  DevicePairingScan: undefined;
  DevicePairingShow: undefined;
  // Constellation peer transfer — sender flow.
  ConstellationSend: { fileId: string; fileName: string };
  DocumentScanner: { parentId?: string } | undefined;
  TwoFactorSetup: undefined;
  BackupInsights: undefined;
  Speedtest: undefined;
  AdvancedSettings: undefined;
  PhotoPreviews: undefined;
  PhotoPreviewCompare: { localIdentifier?: string };
  ThumbnailWorker: undefined;
  PhotoSources: undefined;
  /** `__DEV__` only — the iOS 26 glass primitives gallery (task 1311). */
  GlassGallery: undefined;
  DevPlaintextPurge: undefined;
};

// ---------------------------------------------------------------------------
// Deep linking configuration
// ---------------------------------------------------------------------------

const linking = {
  // Real share/file links are served from app.beebeeb.io (the web app host);
  // beebeeb.io is the marketing domain. Both must be intercepted so a tapped
  // share link (app.beebeeb.io/s/:token) opens the in-app SharedView instead of
  // launching the app to the default tab and stranding the recipient.
  // exp+beebeeb:// is the dev scheme prebuild derives from the app.json slug;
  // the Android manifest already claims it, so it belongs in prefixes too
  // (task 1683e) or such URLs reach the app but never route.
  prefixes: [
    'beebeeb://',
    'exp+beebeeb://',
    'https://app.beebeeb.io',
    'https://beebeeb.io',
  ],
  config: {
    screens: {
      // `__DEV__` only: a direct route to the glass primitives gallery
      // (task 1311), so the material can be screenshotted reproducibly with
      //   xcrun simctl openurl <udid> beebeeb://dev/glass
      // rather than tapped through Settings. Absent from release builds.
      // Same pattern extended (task 1399) to Storage/Privacy/DeleteAccount so
      // a headless QA lane (no Maestro, no tap simulator) can screenshot the
      // App Review compliance screens reproducibly:
      //   xcrun simctl openurl <udid> beebeeb://dev/storage
      //   xcrun simctl openurl <udid> beebeeb://dev/privacy
      //   xcrun simctl openurl <udid> beebeeb://dev/delete-account
      // Task 1405 extends the same pattern to the account_deleted login
      // error: query params ride straight into route.params (React
      // Navigation's default behavior for a bare path with no :segments).
      //   xcrun simctl openurl <udid> "beebeeb://dev/login-error?deleted_at=2026-09-13T00:00:00Z&shred_after=2026-10-13T00:00:00Z"
      ...(__DEV__ ? {
        GlassGallery: 'dev/glass',
        Storage: 'dev/storage',
        Privacy: 'dev/privacy',
        DeleteAccount: 'dev/delete-account',
        DevPlaintextPurge: 'dev/purge-plaintext-caches',
        Login: 'dev/login-error',
      } : {
        // Task 1551 — server task 1525's "you already have an account"
        // signup email links to `{APP_URL}/login?email=<address>`;
        // app.beebeeb.io is already a universal-link domain (see
        // SharedView/BackupInsights below), so this just needs a path
        // registered for LoginScreen to read `route.params.email` and
        // prefill the field. Kept OUT of the __DEV__ branch on purpose: one
        // screen name can only own one linking path, and __DEV__ builds
        // already depend on `dev/login-error` above for QA (task 1405) —
        // real device QA / TestFlight (where __DEV__ is false) is what
        // exercises this path. See task 1551 Notes for the open rung.
        Login: 'login',
      }),
      Tabs: {
        // Bare tab name → its tab. beebeeb://photos lands on Photos,
        // beebeeb://shared on Shared, etc. Files keeps the empty path so
        // a plain beebeeb:// (or app cold-launch) opens the default tab.
        // beebeeb://upload and beebeeb://search are intercepted in
        // handleShortcutURL below so they can pass an `action` param.
        screens: {
          Files: {
            path: 'files',
            screens: { Drive: '' },
          },
          Shared: 'shared',
          Photos: 'photos',
          Settings: 'settings',
        },
        path: '',
      },
      SharedView: 's/:token',
      BackupInsights: 'settings/backup-insights',
    },
  },
};

const Tab = createNativeBottomTabNavigator<TabParamList>();
const FilesStack = createNativeStackNavigator<FilesStackParamList>();
const Stack = createNativeStackNavigator<RootStackParamList>();

// Module-level nav ref so non-component code (deep-link handler / quick
// action listener) can dispatch navigation without a hook.
const navigationRef = createNavigationContainerRef<RootStackParamList>();

function isBackupInsightsURL(url: string): boolean {
  const normalized = url.toLowerCase().replace(/\/+$/, '');
  return normalized === 'beebeeb://settings/backup-insights' ||
    normalized === 'https://app.beebeeb.io/settings/backup-insights' ||
    normalized === 'https://beebeeb.io/settings/backup-insights';
}

function dispatchWhenNavigationReady(dispatch: () => void, attempt = 0): void {
  if (navigationRef.isReady()) {
    dispatch();
    return;
  }
  if (attempt >= 30) return;
  setTimeout(() => dispatchWhenNavigationReady(dispatch, attempt + 1), 150);
}

// Configure in-foreground notification display before any component mounts.
setupNotificationHandler();

// ---------------------------------------------------------------------------
// Offline banner
// ---------------------------------------------------------------------------

function OfflineBanner() {
  const insets = useSafeAreaInsets();
  const { colors: c } = useTheme();
  const { fontScale } = useWindowDimensions();
  return (
    <View style={[offlineStyles.banner, fontScale >= 1.3 && offlineStyles.bannerAccessibility, { top: insets.top + 8, backgroundColor: c.amberBg, borderColor: c.line }]}>
      <View style={[offlineStyles.iconCircle, { backgroundColor: c.line2 }]}>
        <Ionicons name="cloud-offline-outline" size={14} color={c.amberDeep} />
      </View>
      <View style={offlineStyles.textBlock}>
        <Text style={[offlineStyles.title, { color: c.ink }]}>No connection</Text>
        <Text style={[offlineStyles.sub, { color: c.ink3 }]}>Working from your device · changes will sync when you're back</Text>
      </View>
    </View>
  );
}

const offlineStyles = StyleSheet.create({
  banner: {
    position: 'absolute',
    left: 16,
    right: 16,
    zIndex: 999,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
    borderWidth: 1,
    borderRadius: 10,
    paddingHorizontal: 12,
    paddingVertical: 10,
    shadowColor: '#000',
    shadowOffset: { width: 0, height: 2 },
    shadowOpacity: 0.08,
    shadowRadius: 6,
    elevation: 4,
  },
  bannerAccessibility: { alignItems: 'flex-start' },
  iconCircle: {
    width: 28,
    height: 28,
    borderRadius: 14,
    alignItems: 'center',
    justifyContent: 'center',
  },
  textBlock: { flex: 1 },
  title: { fontSize: 12, fontWeight: '600' },
  sub: { fontSize: 10.5, marginTop: 1 },
});

// ---------------------------------------------------------------------------
// Tab icons — platform-branching.
//
// iOS: SF Symbols (task 1308a). The native tab bar renders + tints these
// itself (tabBarActiveTintColor/tabBarInactiveTintColor), so there is no
// `color`/`focused` prop to thread through a wrapper component — just the
// outline/filled pair.
//
// Android: SF Symbols don't exist there; react-native-bottom-tabs only
// accepts image sources (require() or {uri}) for its BottomNavigationView.
// We ship monochrome Lucide-outline SVGs (assets/tab-icons/) that the bar
// tints itself via itemIconTintList — same geometry language as the app's
// Feather/Lucide icon set (src/components/Icon.tsx). One glyph per tab; the
// iOS filled/outline distinction doesn't carry over, but tint conveys state.
// ---------------------------------------------------------------------------

const TAB_SF_SYMBOLS: Record<string, { focused: SFSymbol; unfocused: SFSymbol }> = {
  Files: { focused: 'folder.fill', unfocused: 'folder' },
  Shared: { focused: 'person.2.fill', unfocused: 'person.2' },
  Photos: { focused: 'photo.fill', unfocused: 'photo' },
  Settings: { focused: 'gearshape.fill', unfocused: 'gearshape' },
  // Apple's own search tabs use the plain (non-filled) magnifying glass in
  // both states — there is no "magnifyingglass.fill" symbol.
  Search: { focused: 'magnifyingglass', unfocused: 'magnifyingglass' },
};

// Monochrome (black) single-glyph assets; the native bar applies its tint.
const TAB_ANDROID_ICONS: Record<string, number> = {
  Files: require('../assets/tab-icons/folder.svg'),
  Shared: require('../assets/tab-icons/users.svg'),
  Photos: require('../assets/tab-icons/image.svg'),
  Settings: require('../assets/tab-icons/settings.svg'),
  Search: require('../assets/tab-icons/search.svg'),
};
function tabIcon(routeName: string, focused: boolean): ImageSourcePropType | { sfSymbol: SFSymbol } {
  if (Platform.OS === 'android') {
    return TAB_ANDROID_ICONS[routeName] ?? TAB_ANDROID_ICONS.Files;
  }
  const pair = TAB_SF_SYMBOLS[routeName];
  return { sfSymbol: focused ? (pair?.focused ?? 'questionmark') : (pair?.unfocused ?? 'questionmark') };
}

// ---------------------------------------------------------------------------
// Share Extension dropbox drain — runs inside ToastProvider so we can toast
// imported counts, and depends on `user` so we never upload while signed out.
// ---------------------------------------------------------------------------

// Task 1593 — see the signed-out effect in App().
const signedOutPurger = createSignedOutPurger({
  full: () => purgeAllPlaintextCaches(),
});

setSyncTraceSink((name, fields) => recordRuntimeTrace(name, fields));

function ShareSheetImporter({ enabled: enabledProp }: { enabled: boolean }) {
  const { showToast } = useToast();
  const { isUnlocked, encryptChunk, encryptMetadata } = useCrypto();
  // Task 1037: a needs_plan / lapsed account cannot upload. Leave the shared
  // files in the dropbox (they import once the account can take uploads)
  // instead of failing them on every foreground. Wait for the first account
  // read so a blocked account never starts a drain.
  const { ready: accountReady, gate: accountGate } = useAccountState();
  const blockedMessage = readOnlyUploadMessage(accountGate);
  const enabled = enabledProp && accountReady;
  const enabledRef = useRef(enabled);
  const blockedMessageRef = useRef(blockedMessage);
  const blockedToastShownRef = useRef(false);
  const cryptoRef = useRef({ isUnlocked, encryptChunk, encryptMetadata });
  enabledRef.current = enabled;
  blockedMessageRef.current = blockedMessage;
  cryptoRef.current = { isUnlocked, encryptChunk, encryptMetadata };

  const drain = useCallback(async () => {
    if (!enabledRef.current) return;
    if (blockedMessageRef.current) {
      if (!blockedToastShownRef.current && (await getPendingSharesCount().catch(() => 0)) > 0) {
        blockedToastShownRef.current = true;
        showToast({ type: 'info', message: `Shared files were not imported. ${blockedMessageRef.current}` });
      }
      return;
    }
    try {
      const crypto = cryptoRef.current;
      const result = await processPendingShares({
        vaultUnlocked: crypto.isUnlocked,
        encryptChunkFn: crypto.encryptChunk,
        encryptMetadataFn: crypto.encryptMetadata,
        resolveAppFolder: ensureAppBackupFolder,
      });
      if (result.uploaded > 0) {
        requestDriveRefresh('share-import');
        showToast({ type: 'success', message: shareImportMessage(result) });
      }
      if (result.failed > 0) {
        showToast({ type: 'error', message: `${result.failed} share import${result.failed === 1 ? '' : 's'} failed` });
      }
      if (result.skipped > 0 && !crypto.isUnlocked) {
        const noun = result.skipped === 1 ? 'file' : 'files';
        showToast({ type: 'info', message: `Unlock Beebeeb to import ${result.skipped} shared ${noun}` });
      }
    } catch {
      // never let the importer crash the app
    }
  }, [showToast]);

  // Drain on first render once enabled, then again on every foreground.
  // Also re-run when the account stops being read-only (Refresh after a plan
  // was chosen) so waiting shares import straight away.
  useEffect(() => {
    if (enabled) drain();
  }, [enabled, blockedMessage, drain]);

  useEffect(() => {
    const sub = AppState.addEventListener('change', (next) => {
      if (next === 'active') drain();
    });
    return () => sub.remove();
  }, [drain]);

  return null;
}

// ---------------------------------------------------------------------------
// Biometric guard — lives inside CryptoProvider so it can call useCrypto()
// ---------------------------------------------------------------------------

function BiometricGuard({
  locked,
  startupLockChecked,
  userId,
  onUnlock,
  onLockRequired,
  onRecoveryRequired,
}: {
  locked: boolean;
  startupLockChecked: boolean;
  userId: string | undefined;
  onUnlock: () => void;
  onLockRequired: () => void;
  onRecoveryRequired: () => void;
}) {
  const crypto = useCrypto();
  // Task 2335 delta review (P2-1) — once per launch, and after every unlock below: remove the
  // export plaintext a killed Save left in Caches. It never touches a live preview or stream.
  useEffect(() => {
    if (Platform.OS !== 'web') void sweepExportLeftovers().catch(() => 0);
  }, []);

  // There is deliberately no silent cold-launch unlock here. A signed-in cold
  // launch always shows BiometricLockScreen, which is the SOLE driver of the
  // unlock: a second keychain-backed unlock firing alongside it would raise a
  // second Face ID prompt (the double-prompt, tasks 0792 / 0882), and a
  // swallowed failure of a silent one left the app open with a locked vault.

  // Post-login vault unlock — a sign-in mid-session sits inside the grace window
  // (markUnlocked), which suppresses the BiometricLockScreen, so NOTHING else
  // calls crypto.unlock(), unlockAttempted never flips true, and FilesScreen
  // parks on its skeleton forever (gated on unlockAttempted at
  // FilesScreen.tsx:1870).
  //
  // The `!locked` guard is load-bearing: on a COLD-LAUNCH (locked === true) this returns early so the BiometricLockScreen remains the
  // SOLE unlock driver — this must NOT reintroduce the double-Face-ID the lock
  // screen / silent-unlock split fixed (tasks 0792 / 0882). We only drive an
  // unlock once the startup lock decision has settled AND no lock screen is up
  // AND the vault is neither unlocked nor even attempted. crypto.unlock() has
  // in-flight dedup, so any overlap with another driver is a no-op.
  useEffect(() => {
    if (!userId) return;
    if (!startupLockChecked) return;
    if (locked) return;
    if (crypto.isUnlocked || crypto.unlockAttempted) return;
    crypto.unlock(undefined, 'post_login_vault_unlock').catch((err) => {
      // A failed key load never leaves the app open with a locked vault: a
      // cancelled / failed prompt hands over to the lock screen, which can
      // retry. A missing key is VaultRecoveryGate's job (needsRecoveryPhrase).
      if (classifyKeyLoad({ error: err, viaPassword: false }) === 'stay-locked') onLockRequired();
    });
  }, [userId, startupLockChecked, locked, crypto.isUnlocked, crypto.unlockAttempted]);

  // The vault key load raises its OWN Face ID prompt only when it reads the
  // biometric-gated Secure-Enclave key — i.e. on a real release build with a
  // cold vault. When the vault is already warm (foreground re-lock) or we're
  // on a simulator / Debug build, the load is silent, so the lock screen must
  // prompt explicitly to enforce a biometric. Getting this wrong in either
  // direction is the double-prompt (prompt + SE) or a missing gate (task 0792).
  const requireExplicitBiometric = crypto.isUnlocked || usesSoftwareVaultFallback();

  async function handleUnlocked(opts?: {
    fallbackUnlock?: boolean;
    softwareFallbackAuthenticated?: boolean;
  }): Promise<{
    ok: boolean;
    nativeFaceAuthConfirmed: boolean;
    explicitDeviceAuthRequired: boolean;
  }> {
    const viaPassword = opts?.fallbackUnlock ?? false;
    let physicalFallbackPresent = false;
    if (userId) {
      // Preserve the vault's long-standing "owner before prompt" invariant.
      // A stale key for another account is purged without Face ID, and a
      // crash-left fallback without its recovery-check marker routes directly
      // to recovery instead of raising a pointless device-owner sheet.
      const ownerPrecheck = await precheckKeyOwner(userId);
      const hasProvisionedKey = ownerPrecheck !== 'purged' && (
        await SecureStore.getItemAsync(MASTER_KEY_CHECK_LABEL).catch(() => null)
      ) != null;
      if (hasProvisionedKey) {
        physicalFallbackPresent = await physicalVaultUsesSoftwareFallback();
      }
    }
    const softwareFallbackPlan = softwareFallbackUnlockPlan({
      physicalFallbackPresent,
      deviceOwnerAuthenticated: opts?.softwareFallbackAuthenticated === true,
      viaPassword,
    });
    if (softwareFallbackPlan === 'authenticate') {
      return {
        ok: false,
        nativeFaceAuthConfirmed: false,
        explicitDeviceAuthRequired: true,
      };
    }
    // Read this before the native load: an upgraded `.devicePasscode` key is
    // migrated during that load, but its one-time sheet proves only the iPhone
    // passcode, not Face ID consent. Stay conservative until a later current-
    // policy unlock (or an explicit wizard/settings Face ID attempt).
    const accessControlAlreadyCurrent = (
      await SecureStore.getItemAsync(PASSCODE_MIGRATION_KEY).catch(() => null)
    ) === '1';
    let loadError: unknown = null;
    try {
      await crypto.unlock(undefined, 'app_biometric_lock_screen', undefined, {
        preferSoftwareFallback: softwareFallbackPlan === 'prefer-fallback',
      });
    } catch (err) {
      loadError = err;
    }
    // A cancelled Secure-Enclave Face ID or a transient keychain read stays
    // locked so the lock screen can prompt again. A missing key (fresh install
    // / restore) or a failed key load after the Beebeeb password check goes to
    // the recovery flow. Neither ever opens the app with a locked vault.
    const outcome = classifyKeyLoad({ error: loadError, viaPassword });
    if (outcome === 'stay-locked') {
      return { ok: false, nativeFaceAuthConfirmed: false, explicitDeviceAuthRequired: false };
    }
    const migrateAccessControl = outcome !== 'recovery';
    if (outcome === 'recovery') {
      onRecoveryRequired();
    }
    // Authentication and key classification are complete. Do not keep the
    // lock-screen spinner visible while optional post-unlock housekeeping runs.
    onUnlock();
    void sweepExportLeftovers().catch(() => 0);
    void (async () => {
      if (migrateAccessControl) {
        // Move a legacy Face-ID-only or passcode-only key to user presence.
        // This is single-flight, and finishes before workers are resumed.
        await runPasscodeKeyMigration({
          get: (key) => SecureStore.getItemAsync(key),
          set: (key, value) => SecureStore.setItemAsync(key, value),
          setBiometricRequirement: crypto.setBiometricRequirement,
        });
      }
      const token = await getToken().catch(() => null);
      if (token) {
        await BeebeebCrypto.mirrorSessionToAppGroup(token, getApiUrl()).catch(() => false);
      }
      // The domain registrar prewarms mounted Files roots after unlock.
      // Resume any thumbnail worker pool jobs that were paused during lock.
      if (Platform.OS === 'ios') {
        try { await BeebeebThumbnails.resumeWorkers(); } catch {}
      }
    })();
    return {
      ok: true,
      nativeFaceAuthConfirmed: nativeVaultAuthConfirmsFace({
        accessControlAlreadyCurrent,
        explicitAuthRequired: requireExplicitBiometric,
        vaultOpened: outcome === 'open',
        viaPassword,
        viaSoftwareFallback: softwareFallbackPlan === 'prefer-fallback',
      }),
      explicitDeviceAuthRequired: false,
    };
  }

  if (!locked) return null;
  return (
    <View style={{ position: 'absolute', top: 0, left: 0, right: 0, bottom: 0 }}>
      <BiometricLockScreen onUnlocked={handleUnlocked} requireExplicitBiometric={requireExplicitBiometric} />
    </View>
  );
}

function VaultRecoveryGate({ enabled, forceRecovery, onRecoveryRouted, navReady, navReadyEpoch }: { enabled: boolean; forceRecovery: boolean; onRecoveryRouted: () => void; navReady: boolean; navReadyEpoch: number }) {
  const crypto = useCrypto();

  useEffect(() => {
    // Gate on the DEDICATED needsRecoveryPhrase signal, not the outcome-
    // agnostic unlockAttempted. unlockAttempted flips true on ANY settled
    // unlock — including a transient Secure-Enclave fast-fail on cold launch,
    // which is NOT a missing key and must not route to recovery. Only a
    // genuine no-key result (fresh Debug-sim / device restore) sets
    // needsRecoveryPhrase. See crypto-context loadVerifiedMasterKeyHandle.
    // 1283 (filed as 1205; renumbered in the 2026-08-29 workspace ID deconflict) —
    // this gate silently no-ops on the post-login path (cold launch is
    // fine), leaving a keyless device dead-ended on Drive. Trace every run so
    // the reason is visible instead of inferred.
    recordRuntimeTrace('vault.recovery_gate.run', {
      enabled,
      navReady,
      navReadyEpoch,
      navRefReady: navigationRef.isReady(),
      needsRecoveryPhrase: crypto.needsRecoveryPhrase,
      isUnlocked: crypto.isUnlocked,
      currentRoute: navigationRef.isReady() ? navigationRef.getCurrentRoute()?.name ?? null : null,
    });
    if (!enabled || !(crypto.needsRecoveryPhrase || forceRecovery) || crypto.isUnlocked) return;
    // Bail until the navigation container is ready. navReady is in the dep
    // array so this effect re-fires the moment nav becomes ready, even if
    // needsRecoveryPhrase flipped to true earlier (common on cold launch
    // when keychain auto-unlock fails fast before NavigationContainer's
    // onReady fires).
    if (!navReady || !navigationRef.isReady()) return;

    const currentRoute = navigationRef.getCurrentRoute()?.name;
    if (
      currentRoute === 'RecoveryUnlock' ||
      currentRoute === 'RecoveryPhraseVerify'
    ) {
      if (forceRecovery) onRecoveryRouted();
      return;
    }

    navigationRef.navigate('RecoveryUnlock');
    if (forceRecovery) onRecoveryRouted();
    // 1283 — navReadyEpoch in the deps is the actual fix: every container (re)mount re-runs this
    // effect once the new navigator is ready, so a navigate() swallowed by a remount is simply
    // re-issued against the live navigator instead of being lost forever.
  }, [enabled, forceRecovery, navReady, navReadyEpoch, crypto.needsRecoveryPhrase, crypto.isUnlocked]);

  return null;
}

// Task 1445 (ruling 2) — routes a cold relaunch that lands mid-onboarding
// (session + master key already persisted, phrase never confirmed) to the
// blocking PhraseNotConfirmed screen instead of the vault. `enabled` is
// pre-gated by App() on `shouldRouteToPhraseGate` (App.tsx below). Since task
// 1037 the app no longer creates accounts, so this only still matters for an
// account created in-app by an older build whose phrase was never confirmed.
// Mirrors VaultRecoveryGate's shape exactly, including the navReadyEpoch
// re-fire-on-remount fix (1283) — the same CryptoProvider user-keyed remount
// that motivated it here can swallow a navigate() here too.
function PhraseGate({ enabled, navReady, navReadyEpoch }: { enabled: boolean; navReady: boolean; navReadyEpoch: number }) {
  useEffect(() => {
    if (!enabled) return;
    if (!navReady || !navigationRef.isReady()) return;

    const currentRoute = navigationRef.getCurrentRoute()?.name;
    if (
      currentRoute === 'PhraseNotConfirmed' ||
      currentRoute === 'RecoveryPhraseVerify' ||
      currentRoute === 'RecoveryUnlock' ||
      currentRoute === 'DeleteAccount'
    ) {
      return;
    }

    navigationRef.navigate('PhraseNotConfirmed');
  }, [enabled, navReady, navReadyEpoch]);

  return null;
}

function FirstRunSetupGate({
  enabled,
  navReady,
  navReadyEpoch,
}: {
  enabled: boolean;
  navReady: boolean;
  navReadyEpoch: number;
}) {
  const crypto = useCrypto();
  const setup = useFirstRunSetup();
  const account = useAccountState();
  const accountStep = overlayScreen(account.document, account.unsupportedSchema);

  useEffect(() => {
    if (!enabled || !navReady || !navigationRef.isReady()) return;
    if (!crypto.isUnlocked || !account.ready || account.gate.kind === 'needs_plan' || accountStep) return;
    if (!setup.shouldShowWizard) return;
    if (navigationRef.getCurrentRoute()?.name === 'FirstRunSetup') return;
    navigationRef.navigate('FirstRunSetup');
  }, [
    account.gate.kind,
    account.ready,
    accountStep,
    crypto.isUnlocked,
    enabled,
    navReady,
    navReadyEpoch,
    setup.shouldShowWizard,
  ]);

  return null;
}

function CoachMarksGate({ enabled, navigationEpoch }: { enabled: boolean; navigationEpoch: number }) {
  const crypto = useCrypto();
  const setup = useFirstRunSetup();
  const coach = useCoachMarks();
  const account = useAccountState();
  const accountStep = overlayScreen(account.document, account.unsupportedSchema);
  const currentRoute = navigationEpoch >= 0 && navigationRef.isReady()
    ? navigationRef.getCurrentRoute()?.name ?? null
    : null;
  const navigateTo = useCallback((step: CoachMarkStep) => {
    if (!navigationRef.isReady()) return;
    if (step === 'drive') navigationRef.navigate('Tabs', { screen: 'Files', params: { action: 'root' } });
    else if (step === 'photos') navigationRef.navigate('Tabs', { screen: 'Photos' });
    else if (step === 'shared') navigationRef.navigate('Tabs', { screen: 'Shared' });
    else navigationRef.navigate('Tabs', { screen: 'Settings' });
  }, []);

  const canShow = enabled &&
    crypto.isUnlocked &&
    setup.ready &&
    setup.state.completed &&
    account.ready &&
    account.gate.kind !== 'needs_plan' &&
    coachMarksCanPresentOnRoute(coach.state, currentRoute) &&
    !accountStep;

  return <CoachMarks enabled={canShow} navigateTo={navigateTo} />;
}

// Task 1722 round 4 (Guus 2026-10-15, Q1 "Files on by default"): on every unlock and after a
// real, long background return, the signed-in account gets Beebeeb in iOS Files unless it turned Files off in
// Settings (src/lib/files-mount-default.ts: register when mounted, mount when not, stay off
// after an explicit off). Q2: sign-out still removes the domain and the Files key.
function FileProviderDomainRegistrar({ enabled, userId }: { enabled: boolean; userId: string | null }) {
  const crypto = useCrypto();
  const registeringRef = useRef(false);
  const attemptedRef = useRef(false);
  const deferredRegistrationRef = useRef(false);
  const foregroundTrackerRef = useRef(createForegroundReturnTracker());
  const returnedFromBackground = useCallback((next: string) => foregroundTrackerRef.current(next), []);
  const [filesReadyVisible, setFilesReadyVisible] = useState(false);

  const register = useCallback(async () => {
    if (Platform.OS !== 'ios' || !enabled || !crypto.isUnlocked || !userId) return;
    if (registeringRef.current || attemptedRef.current) return;

    registeringRef.current = true;
    attemptedRef.current = true;
    try {
      const token = await getToken();
      if (!token) return;
      // After every unlock: session to the App Group, Files mounted (the extension's key and the
      // authentication throttle are handled by the registration), root and working set signalled,
      // and the "ready" sheet when Files had asked for authentication a few minutes ago.
      const captured: { outcome: Awaited<ReturnType<typeof ensureFilesMountedByDefault>> | null } = { outcome: null };
      const { showReady } = await runFilesPostUnlock({
        readAuthRequiredAt: BeebeebCrypto.getFileProviderAuthRequiredAt,
        clearAuthRequired: BeebeebCrypto.clearFileProviderAuthRequired,
        mirrorSession: () => BeebeebCrypto.mirrorSessionToAppGroup(token, getApiUrl()),
        ensureFiles: async () => {
          captured.outcome = await ensureFilesMountedByDefault(userId);
          const { action, result } = captured.outcome;
          return {
            action,
            changed: result?.added === true || result?.removedBeforeAdd === true,
          };
        },
        signalEnumerators: BeebeebCrypto.signalFileProviderEnumerators,
        now: Date.now,
      });
      if (showReady) setFilesReadyVisible(true);
      if (!captured.outcome) return;
      const { action, result } = captured.outcome;
      // LD-0002 round 2: the native side deferred (no background time left to open the cache).
      // Nothing failed: register again the next time the app is foreground.
      deferredRegistrationRef.current = result?.deferred === 'gate_closed';
      if (deferredRegistrationRef.current) {
        attemptedRef.current = false;
        return;
      }
      // "registered" is not "presented in Files". userVisibleRootError != null
      // means iOS could not surface the location (the user may have removed it),
      // so don't treat it as mounted.
      const mounted =
        !!result &&
        result.registered &&
        result.cacheDatabaseReady !== false &&
        !result.userVisibleRootError;
      if (mounted) {
        void populateFileProviderCache(crypto.decryptMetadata, { recursive: false, decryptNames: crypto.decryptNames }).catch(() => {});
      }
      if (__DEV__) {
        console.log('[FileProvider] domain registration', action, result);
      }
    } catch (error) {
      if (__DEV__) {
        console.warn('[FileProvider] domain registration failed', error);
      }
    } finally {
      registeringRef.current = false;
    }
  }, [crypto.decryptMetadata, crypto.decryptNames, crypto.isUnlocked, enabled, userId]);

  useEffect(() => {
    attemptedRef.current = false;
    foregroundTrackerRef.current = createForegroundReturnTracker();
  }, [crypto.isUnlocked, enabled, userId]);

  useEffect(() => {
    void register();
  }, [register]);

  useEffect(() => {
    const sub = AppState.addEventListener('change', (next) => {
      if (returnedFromBackground(next)) {
        // Re-check only after a real, long background. Bare inactive/active
        // transitions (Face ID, Control Center) keep the current attempt.
        attemptedRef.current = false;
        void register();
      } else if (next === 'active' && deferredRegistrationRef.current) {
        // LD-0002 round 2: the last registration was deferred (no background time to open the
        // cache); the app is foreground now, so register again.
        attemptedRef.current = false;
        void register();
      }
    });
    return () => sub.remove();
  }, [register, returnedFromBackground]);

  return <FilesReadySheet visible={filesReadyVisible} onDismissed={() => setFilesReadyVisible(false)} />;
}

// ---------------------------------------------------------------------------
// Tab Navigator
// ---------------------------------------------------------------------------

function FilesNavigator({ route, navigation }: NativeBottomTabScreenProps<TabParamList, 'Files'>) {
  const clearTabAction = useCallback(() => {
    navigation.setParams({ action: undefined, folderId: undefined });
  }, [navigation]);

  return (
    <FilesSharedProvider
      tabAction={route.params?.action}
      tabFolderId={route.params?.folderId}
      clearTabAction={clearTabAction}
    >
      <FilesStack.Navigator
        initialRouteName="Drive"
        screenOptions={{
          headerShown: false,
          gestureEnabled: true,
          animation: 'default',
        }}
      >
        <FilesStack.Screen name="Drive" component={FilesScreen} />
        <FilesStack.Screen
          name="Folder"
          component={FilesScreen}
          getId={({ params }) => params.folderId}
        />
      </FilesStack.Navigator>
    </FilesSharedProvider>
  );
}

function SearchRedirectScreen() {
  return null;
}

function TabNavigator() {
  const { colors: c } = useTheme();
  const [filesTabBarHidden, setFilesTabBarHidden] = useState(false);
  // Task 2245 (P1): ONE source for the Settings badge and the Settings root
  // rows. Storage refreshes on foreground (inside the hook) and when
  // Settings gains focus (SettingsScreen calls `refresh()`).
  const settingsAttention = useSettingsAttention();
  // 1308a — native tab badges take ONLY a string; there is no per-badge
  // background/text colour hook on iOS at all (`tabBarBadgeBackgroundColor`/
  // `tabBarBadgeTextColor` are Android-only — confirmed reading the
  // installed library's types, see the 1308a gate notes in the task file).
  // The old red-vs-amber DOT distinction between "backup failed" and
  // "backup running" has no native equivalent to fall back to. Guus's
  // ruling (via lead, 2026-09-13): failed shows the OS's own red "!" pill;
  // a merely-running backup shows no badge at all — silent progress is
  // fine, a failure is the thing that needs the interrupt. storageWarning
  // already rendered as an unstyled-by-color "!" before this change (its
  // `amberDeep` fill was the only thing distinguishing it from "failed", and
  // that distinction is exactly what's gone now), so folding it into the
  // same string loses no legible signal that survives this library's badge
  // model. Recorded in DEVIATIONS.md.
  // Task 2245 rung finding: passing `undefined` removes the prop, and the
  // native tab bar keeps the last badge (“!” stayed after both reasons
  // cleared). An empty string is converted to nil by the tab view and is a
  // real prop transition, so the badge clears.
  const settingsBadge: string = settingsTabBadge(settingsAttention);

  return (
    <FilesTabBarVisibilityProvider setHidden={setFilesTabBarHidden}>
    <Tab.Navigator
      tabBarHidden={filesTabBarHidden}
      tabBarActiveTintColor={c.amber}
      // No effect on iOS 26+ (Liquid Glass tabs don't tint inactive icons by
      // colour) — kept for iOS <26 devices, which still get the stock
      // UITabBar (native, overlay, correctly aligned; just not glass).
      tabBarInactiveTintColor={c.ink4}
      screenListeners={{
        tabPress: () => {
          Keyboard.dismiss();
          Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Light);
        },
      }}
      screenOptions={({ route }) => ({
        tabBarIcon: ({ focused }) => tabIcon(route.name, focused),
        // The scene must not paint under the capsule's rounded corners.
        sceneStyle: { backgroundColor: c.paper },
      })}
    >
      <Tab.Screen
        name="Files"
        component={FilesNavigator}
        options={{ tabBarButtonTestID: 'tab-files' }}
        listeners={({ navigation, route }) => ({
          tabPress: () => {
            const state = navigation.getState();
            const focusedRoute = state.routes[state.index];
            const action = filesTabReselectAction(focusedRoute?.key === route.key);
            if (action) navigation.setParams({ action });
          },
        })}
      />
      <Tab.Screen name="Shared" component={SharedScreen} options={{ tabBarButtonTestID: 'tab-shared' }} />
      <Tab.Screen name="Photos" component={PhotosScreen} options={{ tabBarButtonTestID: 'tab-photos' }} />
      <Tab.Screen
        name="Settings"
        component={SettingsScreen}
        options={{ tabBarBadge: settingsBadge, tabBarButtonTestID: 'tab-settings' }}
      />
      {/* 1308a/1308b — the native iOS 26 search-role tab. Tapping it is Apple's
          own "bar morphs into a search field with a Cancel" behaviour — the
          exact thing 1357's ruling asked for, now native instead of a JS
          reconstruction. This route's OWN screen never actually shows:
          `preventsDefault` plus the `tabPress` listener below redirect every
          activation into the Files tab's existing `{action:'search'}`
          contract (1338/1357) before the default tab switch completes. */}
      <Tab.Screen
        name="Search"
        component={SearchRedirectScreen}
        options={{ role: 'search', tabBarButtonTestID: 'tab-search', preventsDefault: true }}
        listeners={({ navigation }) => ({
          tabPress: (e) => {
            e.preventDefault();
            navigation.navigate('Files', { action: 'search' });
          },
        })}
      />
    </Tab.Navigator>
    </FilesTabBarVisibilityProvider>
  );
}

// ---------------------------------------------------------------------------
// Root App
// ---------------------------------------------------------------------------

export default function App() {
  const { colors: c, resolved } = useTheme();
  const [user, setUser] = useState<User | null>(null);
  const [checking, setChecking] = useState(true);
  // Task 1746: null until read. false = a fresh install that has not seen the Welcome
  // screen; it is the first screen of the signed-out stack until then.
  const [welcomeSeen, setWelcomeSeen] = useState<boolean | null>(null);
  const [loadingStatus, setLoadingStatus] = useState('');
  const [loadingFailed, setLoadingFailed] = useState(false);
  const [showDiagnostics, setShowDiagnostics] = useState(false);
  const [startupRateLimited, setStartupRateLimited] = useState<{ retryAfterSeconds?: number } | null>(null);
  const [showSecureStorageError, setShowSecureStorageError] = useState(false);

  const [fontsLoaded] = Font.useFonts(optionalFontAssets);
  // fontsLoaded is false until fonts resolve — app renders fine either way
  // (RN silently falls back to system monospace for unknown family names)
  void fontsLoaded; // used implicitly: font is available once loaded

  // Record why the previous run ended and watch this one (background footprint, memory warnings).
  useEffect(() => {
    startRunDiagnostics();
  }, []);

  useEffect(() => {
    const monitor = createJsEventLoopMonitor({ trace: recordRuntimeTrace });
    monitor.start();
    return () => monitor.stop();
  }, []);

  // Biometric lock: show lock screen when app resumes from background
  const [locked, setLocked] = useState(false);
  // Set when the vault key could not be loaded after the Beebeeb password
  // check: routes to the recovery / password unlock flow.
  const [recoveryRequested, setRecoveryRequested] = useState(false);
  // Bind the lock decision to the authenticated account. A stale "checked"
  // value from the signed-out splash must never make the first restored-
  // session frame paintable before this account's lock is decided.
  const [lockDecisionUserId, setLockDecisionUserId] = useState<string | null>(null);
  const startupLockChecked = user == null || lockDecisionUserId === user.user_id;
  const appStateRef = useRef<AppStateStatus>(AppState.currentState);
  const backgroundAtRef = useRef<number | null>(null);
  const startupRunIdRef = useRef(0);
  // Task 1667 round 9: the signed-in account, for the account-deleted handler
  // (registered once, so it cannot read `user` itself).
  const currentUserIdRef = useRef<string | null>(null);
  // Task 1667 round 14 (review of mobile#182 at 18312919): at a cold start
  // `currentUserIdRef` is still null when refreshAuth's getMe can answer 403
  // account_deleted. The stored key's owner record is the stored session's
  // account (a different signed-in account purges it at unlock, and every
  // sign-out clears it), the same owner native trusts for the signed-in
  // account (`confirmMasterKeyHandle`). Read before getMe, so the deletion
  // names that account and native discards only its kept marks. Round 15:
  // on both paths, refreshAuth and the cold launch's retryGetMe
  // (src/lib/cold-start-owner.ts).
  const coldStartOwnerRef = useRef<string | null>(null);

  // Phrase verification: false until the user types back their master key.
  // Defaults to true so existing (pre-phrase-flow) users are unaffected.
  const [phraseVerified, setPhraseVerified] = useState(true);
  const [navReady, setNavReady] = useState(false);
  // 1283 — increments on EVERY NavigationContainer onReady, including remounts (the container
  // remounts under CryptoProvider's user-keyed remount on sign-in). navReady alone is stale-true
  // across a remount, so effects keyed only on it never re-fire — which is how the vault-recovery
  // redirect could be issued against a dying navigator and silently vanish.
  const [navReadyEpoch, setNavReadyEpoch] = useState(0);
  const [navigationStateEpoch, setNavigationStateEpoch] = useState(0);

  const isConnected = useNetworkStatus();

  const refreshAuth = useCallback(async () => {
    try {
      // Task 1593 — never let a signed-out purge still running delete the new
      // session's first cache writes.
      await signedOutPurger.settled();
      // Round 15: the same owner-naming call as the cold launch (retryGetMe).
      const me = await getMeNamingKeyOwner({
        owner: coldStartOwnerRef,
        signedInUserId: currentUserIdRef.current,
        readKeyOwner,
        getMe,
      });
      signedOutPurger.sessionStarted(); // task 1593 r3: reopen the plaintext gate
      setUser(me);
      // Task 1667 round 9: a new session — purges are ordinary sign-outs again
      // (an account deletion made every purge since run as 'account-deleted').
      clearAccountDeletionPurge();
      SecureStore.setItemAsync(LAST_CONNECTED_KEY, new Date().toISOString()).catch(() => {});
      // Register this device with the clients API first so we can thread
      // the canonical client_devices UUID into the push-token registration.
      // Both are best-effort — failures are silently swallowed inside each fn.
      void registerDevice().then((clientDeviceId) => {
        void registerForPushNotifications(clientDeviceId, { requestPermission: false });
      });
      // Hydrate the PhotoKit identifier map so thumbnails can short-circuit
      // through PHImageManager for camera-roll-backed files (task 0552).
      // Fire-and-forget — never block auth on this network call.
      void initLocalIdentifierMap().catch((err: unknown) =>
        console.warn('[App] initLocalIdentifierMap failed', err),
      );
      // Tell the native backup engine whether to make photo previews (for this
      // account), and continue an interrupted Apply.
      void photoPreviewAppActive({ accountId: me.user_id, force: true });
    } catch (err) {
      // Round 14: the 403 account_deleted handler already ran (inside getMe);
      // getMeNamingKeyOwner has cleared the owner.
      // Only a definitive 401 means the session is gone — and request() has
      // already cleared the invalid token in that case. Transient failures
      // (offline/network ApiError(0), 5xx, Secure-Enclave warm-up) must NOT
      // destroy a valid stored session: keep it so the next attempt can retry.
      if (err instanceof ApiError && err.status === 401) {
        await clearToken();
        setUser(null);
      }
    }
  }, []);

  // Handle notification taps — deep-link to the relevant screen.
  useEffect(() => {
    const sub = Notifications.addNotificationResponseReceivedListener((response) => {
      handleNotificationTap(response, navigationRef);
    });
    return () => sub.remove();
  }, []);

  const runSignOut = useCallback(async () => {
    // Remove the push token before clearing the session.
    void unregisterPushToken();
    // Task 1667 round 2 (Codex P1 "Preserve uploads that have not reached the
    // server map"): mark every completed camera-roll upload the server's
    // per-device map does not have yet WHILE the session still works (the
    // purge below runs after logout() revoked it). Bounded natively by a hard
    // 8 s deadline and here by 8 s + margin even if the native promise never
    // settles (round 3); what is left is kept for this account's next sign-in
    // on this device.
    // Round 9: not after an account deletion. Nothing of a deleted account is
    // kept for a next sign-in, so there is nothing to mark for it.
    if (Platform.OS === 'ios' && !accountDeletionPurgePending()) {
      await flushMarksBeforeSignOut(() => BeebeebCrypto.flushBackupServerMarksForSignOut());
    }
    try {
      await logout();
    } catch {
      await clearToken();
    }
    await BeebeebCrypto.deleteKeyFromKeychain().catch(() => false);
    await BeebeebCrypto.removeFileProviderAccess().catch(() => null);
    await BeebeebCrypto.mirrorSessionToAppGroup(null, null).catch(() => false);
    await BeebeebCrypto.mirrorSimulatorFileProviderMasterKey(null).catch(() => false);
    if (Platform.OS === 'ios') {
      try { await BeebeebThumbnails.clearQueueOnSignOut(); } catch {}
    }
    resetThumbnailSelfRepairState();
    await discardAllPendingShares().catch(() => 0);
    await clearWidgetData().catch(() => {});
    await SecureStore.deleteItemAsync(MASTER_KEY_CHECK_LABEL).catch(() => {});
    await SecureStore.deleteItemAsync(MASTER_KEY_FALLBACK_LABEL).catch(() => {});
    await FileSystem.deleteAsync(SIMULATOR_MASTER_KEY_FILE, { idempotent: true }).catch(() => {});
    await clearKeyOwner(); // task 1594 — the owner record goes with the key
    // Task 1399 follow-up (Codex P1): a zero-knowledge app must not leave
    // decrypted thumbnails/names/caches on disk for whoever signs in next on
    // this device. Every ordinary sign-out purges them, not just deletion —
    // see account-cleanup.ts. Never throws; never blocks sign-out.
    await purgeAllPlaintextCaches().catch(() => ({ removed: 0, failed: 0 }));
    // Task 1445 (ruling 2): PHRASE_VERIFIED_KEY is device-global, not
    // per-account (same reasoning as the loadPreferences boot-clear above).
    // Without this, signing out of an interrupted signup and logging into a
    // DIFFERENT, already-verified account in the SAME app session (no
    // relaunch, so the boot-time clear never runs) would incorrectly gate
    // that unrelated account behind PhraseNotConfirmedScreen. This was a
    // real, pre-existing gap — ruling 2 asked to "confirm and cite" that
    // sign-out already clears it; it did not, until this line.
    await SecureStore.deleteItemAsync(PHRASE_VERIFIED_KEY).catch(() => {});
    // A compare/settings sample encode still running during the purge can finish
    // after it: remove the samples once more now that sign-out is done.
    await deletePreviewSamples().catch(() => {});
    setPhraseVerified(true);
    setUser(null);
  }, []);
  // Task 1667 round 4 (Codex P1 "Serialize overlapping database purge
  // holds"): one sign-out at a time. Sign out tapped twice (two confirmation
  // alerts), or two screens asking at once, joins the run already in progress
  // instead of starting a second flush, logout and storage purge.
  const signOut = useMemo(() => singleFlight(runSignOut), [runSignOut]);

  // Retry getMe() on transient startup failures. A 401 is definitive: the
  // API client clears the invalid token, and startup must render signed-out
  // instead of staying in diagnostics. Network/server/timeout failures keep
  // the restoring surface so a valid stored token is not treated as logout.
  // Task 1667 round 15 (review item 4): the cold launch names the stored
  // key's owner during getMe too (getMeNamingKeyOwner), so a cold-launch 403
  // account_deleted names the account instead of discarding every account's
  // kept marks.
  const retryGetMe = useCallback(
    (): Promise<User | null> =>
      retryStartupGetMe(
        () =>
          getMeNamingKeyOwner({
            owner: coldStartOwnerRef,
            signedInUserId: currentUserIdRef.current,
            readKeyOwner,
            getMe,
          }),
        (err) => err instanceof ApiError && err.status === 401,
      ),
    [],
  );

  // Shared preferences loader — called from runStartup and also when
  // diagnostics are on screen so prefs are ready when the user retries.
  const loadPreferences = useCallback(async (tokenExists: boolean) => {
    // Check phrase verification state — only applies to new OPAQUE signups.
    // Existing users who pre-date the phrase flow are treated as verified.
    try {
      const phraseKey = await SecureStore.getItemAsync(PHRASE_VERIFIED_KEY);
      // Task 1445 (ruling 2): PHRASE_VERIFIED_KEY is a single, device-global
      // key, not namespaced per account. A 'pending' marker with NO session
      // on this boot belongs to whatever signup was interrupted last (or
      // this is a fresh install that inherited Keychain state iOS can carry
      // across a reinstall) — it must not leak forward and incorrectly gate
      // whichever account logs in next. `signOut()` also clears this
      // explicitly for the in-session account-switch case this boot check
      // can't see.
      if (shouldClearPendingMarkerOnBoot({ tokenExists, phraseKey: phraseKey as 'pending' | 'verified' | null })) {
        await SecureStore.deleteItemAsync(PHRASE_VERIFIED_KEY).catch(() => {});
        setPhraseVerified(true);
      } else {
        // 'pending' means signup set the flag but verification wasn't completed.
        // Absent key (legacy user) or 'verified' both mean verified = true.
        setPhraseVerified(phraseKey !== 'pending');
      }
    } catch {
      setPhraseVerified(true);
    }
  }, []);

  // Full startup flow — extracted so the diagnostic panel's Retry can rerun it
  const runStartup = useCallback(async () => {
    setShowDiagnostics(false);
    setStartupRateLimited(null);
    setShowSecureStorageError(false);
    setLoadingFailed(false);
    setLoadingStatus('Restoring session...');
    setChecking(true);

    const runId = startupRunIdRef.current + 1;
    startupRunIdRef.current = runId;
    const isCurrentStartupRun = () => startupRunIdRef.current === runId;

    let slowTimer: ReturnType<typeof setTimeout> | undefined;
    let needsDiagnostics = false;
    let startupAuthState: StartupAuthState = 'unknown';

    try {
      const token = await readStartupTokenWithRecovery();
      if (!isCurrentStartupRun()) return;
      const tokenExists = token !== null;
      startupAuthState = tokenExists ? 'token-present' : 'no-token';

      if (tokenExists) {
        setLoadingStatus('Contacting server...');
        slowTimer = setTimeout(() => {
          if (isCurrentStartupRun()) setLoadingStatus('Taking longer than usual...');
        }, 5_000);

        const profileStartedAt = Date.now();
        let me: User | null = null;
        try {
          me = await retryGetMe();
          if (!isCurrentStartupRun()) return;
        } catch (err) {
          if (err instanceof ApiError && err.status === 401) {
            if (!isCurrentStartupRun()) return;
            startupAuthState = 'invalid-token';
            logStartupDiagnostic('fetch-profile', 'invalid-token', profileStartedAt);
            setUser(null);
            setLoadingStatus('Loading preferences...');
            await withStartupTimeout(loadPreferences(false), undefined, 'load-preferences');
            if (!isCurrentStartupRun()) return;
            setShowDiagnostics(false);
            setChecking(false);
            return;
          }
          throw err;
        }
        clearTimeout(slowTimer);
        slowTimer = undefined;

        if (me) {
          startupAuthState = 'restored';
          logStartupDiagnostic('fetch-profile', 'restored', profileStartedAt);
          setLoadingStatus('Unlocking vault...');
          setUser(me);
          SecureStore.setItemAsync(LAST_CONNECTED_KEY, new Date().toISOString()).catch(() => {});
          // Register this device with the clients API (best-effort, cold launch).
          void registerDevice().then((clientDeviceId) => {
            // Android needs its channel before token registration. Startup is
            // passive: first-run setup or Settings owns the permission prompt.
            if (Platform.OS === 'android') {
              void registerForPushNotifications(clientDeviceId, { requestPermission: false });
            }
          });
          // Hydrate PhotoKit identifier map on cold launch too (refreshAuth
          // only fires for the sign-in path; runStartup is the cold-launch
          // path and needs its own hydration so prefetch doesn't race the
          // empty map). Fire-and-forget — never block startup on this.
          void initLocalIdentifierMap().catch((err: unknown) =>
            console.warn('[App] initLocalIdentifierMap (cold launch) failed', err),
          );
          void photoPreviewAppActive({ accountId: me.user_id, force: true });
        } else {
          // All transient retries exhausted — keep the restoring/diagnostic
          // surface. The token remains stored, so showing Login here would be
          // a false logout on cold launch.
          logStartupDiagnostic('fetch-profile', 'transient-failure', profileStartedAt, 'diagnostics');
          needsDiagnostics = true;
          setLoadingStatus('');
          setShowDiagnostics(true);
        }
      }

      // When diagnostics are showing, keep the splash screen visible — don't
      // fall through to the auth/main navigator until the user retries or
      // chooses to sign in.
      if (needsDiagnostics) {
        // Still load preferences in the background so they're ready on retry
        if (isCurrentStartupRun()) {
          void withStartupTimeout(loadPreferences(tokenExists), undefined, 'load-preferences');
        }
        return;
      }

      setLoadingStatus('Loading preferences...');
      await withStartupTimeout(loadPreferences(tokenExists), undefined, 'load-preferences');
      if (!isCurrentStartupRun()) return;

      setChecking(false);
    } catch (err) {
      startupAuthState = startupAuthStateForError(err, startupAuthState);
      const decision = decideStartupAuthUi(startupAuthState);
      const fallback = decision === 'show-secure-storage-error'
        ? 'secure-storage'
        : shouldKeepStartupRestoring(startupAuthState) ? 'diagnostics' : 'signed-out';
      console.warn(
        `[Beebeeb][StartupAuth] stage=startup result=failed fallback=${fallback} reason=${classifyStartupError(err)}`,
      );
      if (!isCurrentStartupRun()) return;
      setLoadingStatus('');
      if (decision === 'show-secure-storage-error') {
        // Stay on the splash surface: the stored session may be perfectly
        // valid once the device is unlocked, so this is not a sign-out.
        setShowDiagnostics(false);
        setShowSecureStorageError(true);
        setChecking(true);
      } else if (startupAuthState === 'rate-limited') {
        // A 429 on /auth/me: busy panel with a countdown, session kept.
        setStartupRateLimited({ retryAfterSeconds: err instanceof ApiError ? err.retryAfterSeconds : undefined });
        setShowDiagnostics(true);
        setChecking(true);
      } else if (shouldKeepStartupRestoring(startupAuthState)) {
        setShowDiagnostics(true);
        setChecking(true);
      } else {
        setUser(null);
        setShowDiagnostics(false);
        setChecking(false);
      }
    } finally {
      if (slowTimer) clearTimeout(slowTimer);
    }
  }, [retryGetMe, loadPreferences]);

  // One-shot migration: remove legacy thumbnail-repair AsyncStorage keys that
  // are no longer used by the redesigned thumbnail system (Plan C).
  useEffect(() => {
    void (async () => {
      const MIGRATION_KEY = 'beebeeb:thumbnail-quality-migration:v1';
      const done = await AsyncStorage.getItem(MIGRATION_KEY);
      if (done === '1') return;
      try {
        await AsyncStorage.multiRemove([
          'beebeeb:thumbnail-repair-settings:v1',
          'beebeeb:thumbnail-repair-status:v1',
          // The per-user thumbnail quality setting no longer exists.
          'beebeeb:thumbnail-quality:v1',
        ]);
      } catch {}
      await AsyncStorage.setItem(MIGRATION_KEY, '1');
    })();
  }, []);

  // One-shot: the retired "folders shown in Photos" exclusion list is deleted.
  useEffect(() => {
    void clearLegacyPhotoExclusions({
      get: (key) => AsyncStorage.getItem(key),
      set: (key, value) => AsyncStorage.setItem(key, value),
      deleteSecure: (key) => SecureStore.deleteItemAsync(key),
    });
  }, []);

  // On mount: check for an existing session
  useEffect(() => {
    void runStartup();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    if (!user) {
      setLocked(false);
      setLockDecisionUserId(null);
      backgroundAtRef.current = null;
      return;
    }

    // Every signed-in cold launch locks, whatever the app lock setting says;
    // the setting only governs relocking when the user returns later. A
    // sign-in that just authenticated is inside the grace window.
    setLocked(shouldLockAtLaunch({ signedIn: true, recentlyUnlocked: wasRecentlyUnlocked() }));
    setLockDecisionUserId(user.user_id);
  }, [user?.user_id]);

  // Register session-expired handler so 401s auto-sign-out
  useEffect(() => {
    registerSessionExpiredHandler(() => {
      setUser(null); // plaintext purge: the signed-out effect (task 1593)
    });
  }, []);

  // Register account-deleted handler (task 1405) — fires when a live
  // session's account got deleted elsewhere. Stash the notice for
  // LoginScreen to read on mount, then sign out locally the same lightweight
  // way session expiry does (the token is already cleared by api.ts; there
  // is no server session left to log out of).
  useEffect(() => {
    registerAccountDeletedHandler((deletedAt, shredAfter) => {
      stashAccountDeletedNotice({ deletedAt, shredAfter });
      // Task 1667 round 9 (Codex P1): the account is gone, so the signed-out
      // purge below runs as 'account-deleted' for it and keeps nothing of it
      // (no pending marks), not as an ordinary sign-out.
      // Round 14: at a cold start the account is named by the stored key's
      // owner (read in refreshAuth before getMe). Only when neither is known
      // does the purge discard every kept mark (fail closed).
      noteAccountDeleted(accountIdForDeletedElsewhere(currentUserIdRef.current, coldStartOwnerRef.current));
      setUser(null); // plaintext purge: the signed-out effect (task 1593)
    });
  }, []);

  // Task 1593 (round 2) — THE one place decrypted plaintext is purged when the
  // app reaches its signed-out surface, whatever got it there: signOut(), a
  // 401 in refreshAuth, session expiry, account deleted elsewhere, a rejected
  // token or no token at launch, the startup-failure fallback, diagnostics →
  // "Sign in". Every case gets the full signOut() purge incl. the native
  // registry (round 3: a cold signed-out launch too) — src/lib/signed-out-purge.ts.
  useEffect(() => {
    signedOutPurger.noteUser(user != null);
  }, [user]);
  useEffect(() => {
    // Round 15 (review item 5): cleared at sign-out, so a later session's
    // refreshAuth reads the key owner instead of naming the previous user.
    if (!user && currentUserIdRef.current) {
      void clearActiveFirstRunAccount(firstRunSecureStorage, currentUserIdRef.current).catch(() => {});
    }
    currentUserIdRef.current = user ? user.user_id : null;
  }, [user]);
  const onSignedOutSurface = !checking && !showDiagnostics && !showSecureStorageError && user == null;
  useEffect(() => {
    if (onSignedOutSurface) void signedOutPurger.enterSignedOut();
  }, [onSignedOutSurface]);

  // Photo previews: on foreground, re-mirror the account setting natively
  // (throttled) and continue an interrupted Apply.
  useEffect(() => {
    const userId = user?.user_id;
    if (!userId) return;
    const subscription = AppState.addEventListener('change', (next: AppStateStatus) => {
      if (next === 'active') void photoPreviewAppActive({ accountId: userId });
    });
    return () => subscription.remove();
  }, [user?.user_id]);

  // Relock when returning to the app: only if the app lock setting is ON and the
  // app was in the background for longer than the delay (APP_LOCK_DELAY_KEY, in
  // ms; default 15 minutes). A quick app-switcher peek does not lock.
  useEffect(() => {
    const subscription = AppState.addEventListener('change', async (nextState: AppStateStatus) => {
      appStateRef.current = nextState;

      // Only `background` starts the timer. `inactive` is fired by the system
      // for incidental events (notification panel pull, the Face ID and
      // passcode sheets, share sheet, app switcher peek) and must not be
      // treated as the user leaving the app. Without this distinction the
      // prompt itself produces an inactive→active cycle that re-locks at once.
      if (nextState === 'background') {
        if (backgroundAtRef.current == null) {
          backgroundAtRef.current = Date.now();
        }
        return;
      }

      // Evaluate on any return to `active` that followed a REAL background
      // period (iOS often passes through `inactive` on the way back).
      if (nextState === 'active' && backgroundAtRef.current != null) {
        const backgroundedForMs = Date.now() - backgroundAtRef.current;
        backgroundAtRef.current = null;

        try {
          const pref = await SecureStore.getItemAsync(APP_LOCK_PREF_KEY);
          const delayRaw = await SecureStore.getItemAsync(APP_LOCK_DELAY_KEY);
          // Recently authenticated? The system briefly backgrounds the app
          // around the prompt and again right after changing the setting.
          if (
            shouldRelockOnReturn({
              enabled: isAppLockEnabled(pref),
              backgroundedForMs,
              delayMs: parseLockDelayMs(delayRaw),
              recentlyUnlocked: wasRecentlyUnlocked(),
            })
          ) {
            setLocked(true);
          }
        } catch {
          // SecureStore unavailable (e.g. web) — ignore
        }
      }
    });
    return () => subscription.remove();
  }, []);

  // Handle Home Screen Quick Actions (3D Touch / Haptic Touch shortcuts).
  // beebeeb://photos / shared / settings are handled by React Navigation's
  // linking config; beebeeb://upload and beebeeb://search bypass it so they
  // can pass an `action` param into Files (the screen reads + clears it).
  useEffect(() => {
    const handleShortcutURL = (url: string | null) => {
      if (!url) return;
      let action: 'upload' | 'search' | 'scan' | 'recent' | null = null;
      if (url === 'beebeeb://upload') action = 'upload';
      else if (url === 'beebeeb://search') action = 'search';
      else if (url === 'beebeeb://scan') action = 'scan';
      else if (url === 'beebeeb://recent') action = 'recent';
      const dispatch = () => {
        if (!navigationRef.isReady()) return;
        if (isBackupInsightsURL(url)) {
          navigationRef.navigate('BackupInsights');
          return;
        }
        if (!action) return;
        // The Tabs route's deep-nested signature isn't easy to express in
        // RootStackParamList without leaking nav internals; the runtime
        // shape `{ screen, params }` is what react-navigation expects, and
        // navigationRef.navigate is permissive at runtime.
        // eslint-disable-next-line @typescript-eslint/no-explicit-any
        (navigationRef.navigate as any)('Tabs', {
          screen: 'Files',
          params: { action },
        });
      };
      // Cold-launch URLs may arrive before the container is mounted; retry
      // for a short window; Live Activity taps can arrive before auth restore
      // has mounted the authenticated stack.
      if (action || isBackupInsightsURL(url)) {
        dispatchWhenNavigationReady(dispatch);
      }
    };

    Linking.getInitialURL().then(handleShortcutURL).catch(() => {});
    const sub = Linking.addEventListener('url', ({ url }) => handleShortcutURL(url));
    return () => sub.remove();
  }, []);

  // Capture #key= fragments from share URLs before React Navigation routing
  // strips the hash. The fragment is stored in share-key-store.ts and consumed
  // by SharedViewScreen on mount so the "Download in browser" CTA can open the
  // full URL (including key) in Safari.
  useEffect(() => {
    // Restore any share key persisted by a prior process before the sync
    // consume path runs (cold-start race, task 0710).
    void hydrateShareKeys();
    function captureShareFragment(url: string | null): void {
      if (!url) return;
      const hashIdx = url.indexOf('#');
      if (hashIdx === -1) return;
      const fragment = url.slice(hashIdx + 1);
      const params = new URLSearchParams(fragment);
      const shareKey = params.get('key');
      if (!shareKey) return;
      const tokenMatch = /\/s\/([^/?#]+)/.exec(url);
      if (tokenMatch) {
        setPendingShareKey(tokenMatch[1], shareKey);
      }
    }
    Linking.getInitialURL().then(captureShareFragment).catch(() => {});
    const sub = Linking.addEventListener('url', ({ url }) => captureShareFragment(url));
    return () => sub.remove();
  }, []);

  // Called from RecoveryPhraseVerifyScreen on successful word verification.
  const markPhraseVerified = useCallback(async () => {
    try {
      await SecureStore.setItemAsync(PHRASE_VERIFIED_KEY, 'verified');
    } catch { /* SecureStore unavailable (web) */ }
    setPhraseVerified(true);
  }, []);

  const isAuthenticated = user !== null;

  // Task 1746, DEV-ONLY (the whole effect is a no-op in release): render the account UI
  // from a contract fixture. xcrun simctl openurl <udid> "beebeeb://dev/onboarding-fixture?name=account.trial_ended.ios"
  useEffect(() => {
    if (!__DEV__) return;
    const apply = (url: string | null) => {
      if (!url || !url.includes('dev/onboarding-fixture')) return;
      const m = /[?&]name=([^&#]+)/.exec(url);
      const changed = applyDevFixtureName(m ? decodeURIComponent(m[1]) : 'off');
      console.info(`[Beebeeb] dev onboarding fixture ${m ? m[1] : 'off'} changed=${changed}`);
      if (changed) requestAccountStateRefresh();
    };
    Linking.getInitialURL().then(apply).catch(() => {});
    const sub = Linking.addEventListener('url', ({ url }) => apply(url));
    return () => sub.remove();
  }, []);

  // Task 1746: first-run Welcome screen. Read once; a live session marks it seen so an
  // upgrading user who signs out later lands on Login, never on a first-run screen.
  useEffect(() => {
    let alive = true;
    void readWelcomeSeen().then((seen) => {
      if (alive) setWelcomeSeen((prev) => (prev === null ? seen : prev));
    });
    return () => {
      alive = false;
    };
  }, []);
  useEffect(() => {
    if (user) {
      setWelcomeSeen(true);
      void markWelcomeSeen();
    }
  }, [user]);

  // Task 1445 (ruling 2): an account whose master key was never
  // confirmed is sent to PhraseNotConfirmed. Since task 1037 no account is
  // created in-app, so this only applies to one made by an older build.
  const needsPhraseGate = shouldRouteToPhraseGate({
    isAuthenticated,
    phraseVerified,
  });

  // Listen for a successful login from the auth screens
  // by polling the token after navigation events
  const handleNavigationStateChange = useCallback(async () => {
    setNavigationStateEpoch((epoch) => epoch + 1);
    if (user) return;
    // Task 1746 (restores the 1594 round 6 guard removed with the old signup): while
    // signup is storing the new account's key, `user` must not flip underneath it.
    if (isSignupUnlockInProgress()) return;
    const tokenExists = await hasToken();
    if (tokenExists) {
      await refreshAuth();
    }
  }, [user, refreshAuth]);

  // Loading splash while checking auth, or diagnostic panel when server is unreachable
  if (checking || !startupLockChecked || welcomeSeen === null || showDiagnostics || showSecureStorageError) {
    return (
      <SafeAreaProvider initialMetrics={initialWindowMetrics}>
        <View style={{ flex: 1, backgroundColor: c.paper, alignItems: 'center', justifyContent: 'center', paddingHorizontal: showDiagnostics || showSecureStorageError ? 0 : 32 }}>
          <BBLogo size={48} />
          <View style={{ height: 20 }} />
          {showSecureStorageError ? (
            <SecureStoragePanel onRetry={() => void runStartup()} />
          ) : showDiagnostics ? (
            <DiagnosticPanel
              rateLimited={startupRateLimited ?? undefined}
              onRetry={() => void runStartup()}
              onSignIn={() => {
                startupRunIdRef.current += 1;
                setShowDiagnostics(false);
                setChecking(false);
                setUser(null);
              }}
            />
          ) : (
            <>
              {!loadingFailed && <ActivityIndicator color={c.ink3} />}
              {loadingStatus ? (
                <Text style={{ color: c.ink3, fontSize: 13, marginTop: 12, textAlign: 'center' }}>
                  {loadingStatus}
                </Text>
              ) : null}
              {loadingFailed ? (
                <View style={{ alignItems: 'center', marginTop: 8 }}>
                  <Text style={{ color: c.red, fontSize: 14, fontWeight: '600', textAlign: 'center' }}>
                    Something went wrong
                  </Text>
                  <Text style={{ color: c.ink3, fontSize: 13, marginTop: 6, textAlign: 'center', lineHeight: 18 }}>
                    We couldn't reach our servers.{'\n'}Check status.beebeeb.io for updates.
                  </Text>
                </View>
              ) : null}
            </>
          )}
        </View>
        <StatusBar style={resolved === 'dark' ? 'light' : 'dark'} />
      </SafeAreaProvider>
    );
  }

  return (
    <AuthContext.Provider value={{ user, refreshAuth, signOut, phraseVerified, markPhraseVerified }}>
      {/* Task 1594: userId binds the vault key to this account — a key owned by
          anyone else is purged before it is loaded (key-ownership.ts). */}
      <CryptoProvider key={user?.user_id ?? 'signed-out'} userId={user?.user_id ?? null}>
      {/* Task 1037: account_state (needs_plan / lapsed) for this account.
          Inside the user-keyed CryptoProvider so it resets on every sign-in. */}
      <AccountStateProvider userId={user?.user_id ?? null}>
      {/* initialMetrics: without it SafeAreaProvider renders NO children until its native
          view sends onInsetsChange. On sign-in this provider remounts (CryptoProvider key)
          on a RECYCLED native view with the same frame, which gets no layout pass and never
          sends the event: the window stayed white until background -> foreground (ir-08). */}
      <SafeAreaProvider initialMetrics={initialWindowMetrics}>
      <SyncProvider>
      <ToastProvider>
      <AnnouncementProvider>
      <BackupProvider>
        <FirstRunSetupProvider accountId={user?.user_id ?? null}>
        <CoachMarksProvider accountId={user?.user_id ?? null}>
        <SettingsAttentionProvider>
        <NavigationContainer
          ref={navigationRef}
          // 1320 — without this react-navigation uses its light DefaultTheme and
          // paints container backgrounds white in dark mode.
          theme={navigationThemeFor(resolved)}
          linking={linking}
          onReady={() => {
            setNavReady(true);
            setNavReadyEpoch((epoch) => epoch + 1);
          }}
          onStateChange={handleNavigationStateChange}
        >
            <VaultRecoveryGate enabled={isAuthenticated && startupLockChecked && !locked} forceRecovery={recoveryRequested} onRecoveryRouted={() => setRecoveryRequested(false)} navReady={navReady} navReadyEpoch={navReadyEpoch} />
            <PhraseGate enabled={needsPhraseGate && startupLockChecked && !locked} navReady={navReady} navReadyEpoch={navReadyEpoch} />
            <FirstRunSetupGate
              enabled={isAuthenticated && startupLockChecked && !locked && !needsPhraseGate}
              navReady={navReady}
              navReadyEpoch={navReadyEpoch}
            />
            <CoachMarksGate
              enabled={navReady && isAuthenticated && startupLockChecked && !locked && !needsPhraseGate}
              navigationEpoch={navigationStateEpoch}
            />
            <DevicePerformanceCalibrator enabled={isAuthenticated && startupLockChecked && !locked} />
            {isAuthenticated && startupLockChecked && !locked && Platform.OS === 'android'
              ? <AndroidThumbnailRepairWorker enabled />
              : null}
            <FileProviderDomainRegistrar enabled={isAuthenticated && startupLockChecked && !locked} userId={user?.user_id ?? null} />
            <Stack.Navigator screenOptions={{ headerShown: false }}>
              {isAuthenticated ? (
                <>
                  <Stack.Screen name="Tabs" component={TabNavigator} />
                  <Stack.Screen
                    name="FirstRunSetup"
                    component={FirstRunSetupScreen}
                    options={{ gestureEnabled: false, animation: 'fade' }}
                  />
                  <Stack.Screen
                    name="RecoveryUnlock"
                    component={RecoveryUnlockScreen}
                    options={{ gestureEnabled: false }}
                  />
                  <Stack.Screen
                    name="Preview"
                    component={PreviewScreen}
                    // Preview redesign (design/preview-redesign-ios.html,
                    // section 00/01) — 'modal' maps to
                    // UIModalPresentationPageSheet on iOS, which is exactly
                    // the "~130pt unused" bug the design calls out: a
                    // rounded card that starts below the status bar, with
                    // the title bar floating lower still. 'fullScreenModal'
                    // (UIModalPresentationFullScreen) removes both — content
                    // now runs from y=0. That presentation style has no
                    // built-in interactive dismiss, so PreviewScreen now
                    // implements its own swipe-down-to-close via a
                    // PanGestureHandler on the glass header row (see the
                    // `closeTranslateY` comment next to `handleClose` in
                    // PreviewScreen.tsx) instead of relying on the sheet.
                    options={{ presentation: 'fullScreenModal', animation: 'slide_from_bottom' }}
                  />
                  <Stack.Screen
                    name="ShareSheet"
                    component={ShareSheetScreen}
                    // 1586 — the sheet animates itself (shared BottomSheet:
                    // slide up, drag between detents, slide down, THEN pop),
                    // so the route has no transition of its own.
                    options={{
                      presentation: 'transparentModal',
                      animation: 'none',
                      contentStyle: { backgroundColor: 'transparent' },
                    }}
                  />
                  <Stack.Screen
                    name="SharedView"
                    component={SharedViewScreen}
                    options={{ presentation: 'modal', animation: 'slide_from_bottom' }}
                  />
                  <Stack.Screen name="Trash" component={TrashScreen} />
                  <Stack.Screen name="SharedFolderActivity" component={SharedFolderActivityScreen} options={{ headerShown: true, title: 'Activity' }} />
                  <Stack.Screen name="FileRequests" component={FileRequestsScreen} />
                  <Stack.Screen name="CreateFileRequest" component={CreateFileRequestScreen} />
                  <Stack.Screen name="BackupGuides" component={BackupGuidesScreen} />
                  <Stack.Screen name="Privacy" component={PrivacyScreen} options={{ headerShown: false }} />
                  <Stack.Screen name="DeleteAccount" component={DeleteAccountScreen} options={{ headerShown: false }} />
                  <Stack.Screen name="Storage" component={StorageScreen} options={{ headerShown: false }} />
                  <Stack.Screen
                    name="RecoveryPhraseVerify"
                    component={RecoveryPhraseVerifyScreen}
                    options={{ gestureEnabled: false }}
                  />
                  <Stack.Screen
                    name="PhraseNotConfirmed"
                    component={PhraseNotConfirmedScreen}
                    options={{ gestureEnabled: false }}
                  />
                  <Stack.Screen name="DevicePairing" component={DevicePairingScreen} />
                  <Stack.Screen name="DevicePairingScan" component={DevicePairingScanScreen} />
                  <Stack.Screen name="DevicePairingShow" component={DevicePairingShowScreen} />
                  <Stack.Screen
                    name="ConstellationSend"
                    component={ConstellationSendScreen}
                    options={{ presentation: 'modal', animation: 'slide_from_bottom' }}
                  />
                  <Stack.Screen
                    name="DocumentScanner"
                    component={DocumentScannerScreen}
                    options={{ presentation: 'modal', animation: 'slide_from_bottom' }}
                  />
                  <Stack.Screen
                    name="TwoFactorSetup"
                    component={TwoFactorSetupScreen}
                    options={{ title: 'Two-Factor Authentication', headerShown: false }}
                  />
                  <Stack.Screen
                    name="BackupInsights"
                    component={BackupInsightsScreen}
                    options={{ headerShown: false }}
                  />
                  <Stack.Screen
                    name="Speedtest"
                    component={SpeedtestScreen}
                    options={{ headerShown: false }}
                  />
                  <Stack.Screen
                    name="AdvancedSettings"
                    component={AdvancedSettingsScreen}
                    options={{ headerShown: false }}
                  />
                  <Stack.Screen
                    name="PhotoPreviews"
                    component={PhotoPreviewsScreen}
                    options={{ headerShown: false }}
                  />
                  <Stack.Screen
                    name="PhotoPreviewCompare"
                    component={PhotoPreviewCompareScreen}
                    options={{ headerShown: false, presentation: 'fullScreenModal' }}
                  />
                  {__DEV__ ? (
                    <Stack.Screen
                      name="GlassGallery"
                      component={GlassGalleryScreen}
                      options={{ headerShown: false }}
                    />
                  ) : null}
                  {__DEV__ ? (
                    <Stack.Screen
                      name="DevPlaintextPurge"
                      component={DevPlaintextPurgeScreen}
                      options={{ headerShown: false }}
                    />
                  ) : null}
                  <Stack.Screen
                    name="ThumbnailWorker"
                    component={ThumbnailWorkerScreen}
                    options={{ headerShown: false }}
                  />
                  <Stack.Screen
                    name="PhotoSources"
                    component={PhotoSourcesScreen}
                    options={{ headerShown: false }}
                  />
                </>
              ) : (
                <>
                  {welcomeSeen === false ? (
                    <Stack.Screen name="Welcome" component={WelcomeScreen} />
                  ) : null}
                  <Stack.Screen
                    name="Login"
                    component={LoginScreen}
                    options={{ animationTypeForReplace: 'pop' }}
                  />
                  <Stack.Screen
                    name="Signup"
                    component={SignupScreen}
                    // Swiping back mid-ceremony would drop a phrase the person has
                    // already written down; the flow has its own Back and Cancel.
                    options={{ gestureEnabled: false }}
                  />
                  <Stack.Screen
                    name="TwoFactorChallenge"
                    component={TwoFactorChallengeScreen}
                    options={{ headerShown: false, gestureEnabled: false }}
                  />
                </>
              )}
            </Stack.Navigator>
        </NavigationContainer>
        </SettingsAttentionProvider>
        </CoachMarksProvider>
        </FirstRunSetupProvider>

        {/* Offline banner */}
        {!isConnected && <OfflineBanner />}

        {/* Server-sent announcement banner */}
        <AnnouncementBanner />

        {/* Task 1037: a needs_plan account cannot use the app until a plan
            is chosen on the web. Covers the whole file UI; the biometric
            lock below still renders on top of it. */}
        {isAuthenticated && <NeedsPlanOverlay />}

        {/* Task 1746: the account-stage onboarding document. Blocks the file UI only for
            a required step this build can do (confirm the email, accept the Terms), a
            client that is too old, or a required step it cannot do. Text first, never a
            purchase element. Rendered after NeedsPlanOverlay so it wins when both apply. */}
        {isAuthenticated && <AccountOnboardingOverlay />}

        {/* Biometric lock overlay — shown when app resumes from background */}
        {isAuthenticated && (
          <BiometricGuard
            locked={locked}
            startupLockChecked={startupLockChecked}
            userId={user?.user_id}
            onUnlock={() => { markUnlocked(); setLocked(false); }}
            onLockRequired={() => setLocked(true)}
            onRecoveryRequired={() => setRecoveryRequested(true)}
          />
        )}

        {/* Share Extension dropbox — uploads files dropped by BeebeebShare */}
        <ShareSheetImporter enabled={isAuthenticated && startupLockChecked && !locked} />

        {/* The app's own password-prompt sheet for step-up re-auth — every
            platform drives this now (task 1610, Issue 2 round 2); no more
            native Alert.prompt on iOS. */}
        <ConfirmActionPrompt />

        <StatusBar style={resolved === 'dark' ? 'light' : 'dark'} />
      </BackupProvider>
      </AnnouncementProvider>
      </ToastProvider>
      </SyncProvider>
      </SafeAreaProvider>
      </AccountStateProvider>
      </CryptoProvider>
    </AuthContext.Provider>
  );
}

function AppWithErrorBoundary() {
  return (
    <GestureHandlerRootView style={{ flex: 1 }}>
      <ErrorBoundary>
        <ThemeProvider>
          <App />
        </ThemeProvider>
      </ErrorBoundary>
    </GestureHandlerRootView>
  );
}

function DevicePerformanceCalibrator({ enabled }: { enabled: boolean }) {
  const crypto = useCrypto();

  useEffect(() => {
    if (!enabled || !crypto.isUnlocked) return;
    const timer = setTimeout(() => {
      void ensureDevicePerformanceProfile(crypto).catch(() => null);
    }, 2500);
    return () => clearTimeout(timer);
  }, [crypto, enabled]);

  return null;
}

registerRootComponent(AppWithErrorBoundary);
