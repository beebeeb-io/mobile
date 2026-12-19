import { BBLogo } from "../components/BBLogo";
import { BBWordmark } from "../components/BBWordmark";
import { GlassCapsule } from '../components/glass';
import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  ActivityIndicator,
  Linking,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  TouchableOpacity,
  View,
  useWindowDimensions,
} from 'react-native';
import { useNavigation, useRoute } from '@react-navigation/native';
import type { NativeStackNavigationProp, NativeStackScreenProps } from '@react-navigation/native-stack';
import { radii, spacing } from '../theme';
import {
  opaqueLoginStart,
  opaqueLoginFinish,
  friendlyError,
  formatAccountDeletedMessage,
  TwoFactorRequiredError,
  getWebAppUrl,
} from '../lib/api';
import { SIGNUP_PATH, WEB_ACCOUNT_LINKS_ENABLED, createAccountCopy, webAppLink } from '../lib/web-links';
import { canSignUpNatively } from '../lib/onboarding/pre-account';
import { usePreAccountDocument } from '../lib/onboarding/use-pre-account';
import { consumeAccountDeletedNotice } from '../lib/account-deleted-notice';
import { useAuth } from '../lib/auth';
import { useTheme } from '../lib/theme-context';
import * as Haptics from 'expo-haptics';
import { markUnlocked } from '../lib/lock-state';
import { useCrypto } from '../lib/crypto-context';
import { appVersion } from '../lib/app-version';
import * as Device from 'expo-device';
import { getApiUrl, setToken } from '../lib/api';
import {
  adoptSignedIn,
  endReasonMessage,
  signInInBrowser,
} from '../lib/account-signin';
import DevicePairingShowScreen from './DevicePairingShowScreen';
import type { RootStackParamList } from '../App';

type Nav = NativeStackNavigationProp<RootStackParamList>;
type RouteProps = NativeStackScreenProps<RootStackParamList, 'Login'>['route'];

export default function LoginScreen() {
  const navigation = useNavigation<Nav>();
  const route = useRoute<RouteProps>();
  const { refreshAuth } = useAuth();
  const { colors: c, resolved } = useTheme();
  const { fontScale } = useWindowDimensions();
  const passwordRef = useRef<TextInput>(null);
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  // I6.1: signed out offers two choices first. The password form stays behind a small link
  // (offline unlock and the demo account for App Review use it).
  const [mode, setMode] = useState<'choice' | 'password' | 'device'>('choice');
  const [browserBusy, setBrowserBusy] = useState(false);
  const crypto = useCrypto();
  const cryptoRef = useRef(crypto);
  cryptoRef.current = crypto;
  const createAccount = createAccountCopy(WEB_ACCOUNT_LINKS_ENABLED);
  // Task 1746: the server decides whether this build may sign up natively. Any failure
  // to ask (old server, offline, unknown schema) keeps the text-only line below.
  const { state: preAccount } = usePreAccountDocument();
  const nativeSignup = canSignUpNatively(preAccount);

  // Task 1405 — real path: a live session's account got deleted elsewhere.
  // App.tsx's account-deleted handler stashed the notice right before
  // clearing the session and resetting to this screen. One-shot by design
  // (consumeAccountDeletedNotice clears it) — mount-only is correct here.
  useEffect(() => {
    const notice = consumeAccountDeletedNotice();
    if (notice) {
      setError(formatAccountDeletedMessage(notice.deletedAt, notice.shredAfter));
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Task 1405 — __DEV__ only: beebeeb://dev/login-error?deleted_at=...&shred_after=...
  // renders the exact error state with real body values, for a QA lane with
  // no way to type credentials into the simulator. Keyed on the params (not
  // mount-only) so re-opening the deep link on an already-mounted Login
  // screen re-applies it — React Navigation updates params in place rather
  // than remounting when the target route is already active.
  useEffect(() => {
    if (__DEV__ && route.params?.deleted_at && route.params?.shred_after) {
      setError(formatAccountDeletedMessage(route.params.deleted_at, route.params.shred_after));
    }
  }, [route.params?.deleted_at, route.params?.shred_after]);

  // Task 1551 — server task 1525's "you already have an account" signup
  // email links to `{APP_URL}/login?email=<address>` (production `login`
  // path in App.tsx's linking config). Keyed on the param (not mount-only,
  // same reasoning as the 1405 effect above) so re-opening the link on an
  // already-mounted Login screen re-applies it.
  useEffect(() => {
    if (route.params?.email) {
      setEmail(route.params.email);
    }
  }, [route.params?.email]);

  const styles = useMemo(() => StyleSheet.create({
    root: { flex: 1, backgroundColor: c.paper },
    scrollContent: { flexGrow: 1, justifyContent: 'center', paddingHorizontal: spacing.xl, paddingVertical: 40 },
    scrollContentLarge: { justifyContent: 'flex-start' },
    brandRow: { alignItems: 'center', marginBottom: spacing.xl },
    heading: { fontSize: 24, fontWeight: '700', color: c.ink, textAlign: 'center', marginBottom: 4 },
    subheading: { fontSize: 13, color: c.ink3, textAlign: 'center' },
    trustPill: { alignSelf: 'center', marginTop: 6, marginBottom: spacing.xl },
    trustPillBody: { paddingHorizontal: 16, paddingVertical: 9 },
    errorBanner: { backgroundColor: resolved === 'dark' ? '#2d1515' : '#fef2f2', borderWidth: 1, borderColor: resolved === 'dark' ? '#5c2828' : '#fecaca', borderRadius: radii.md, paddingVertical: spacing.sm, paddingHorizontal: spacing.md, marginBottom: spacing.lg },
    errorText: { fontSize: 12, color: c.red, lineHeight: 17 },
    label: { fontSize: 12, fontWeight: '600', color: c.ink2, marginBottom: 4, marginTop: spacing.md },
    input: { minHeight: 44, borderWidth: 1, borderColor: c.line, borderRadius: radii.md, paddingHorizontal: spacing.md, paddingVertical: 10, fontSize: 14, color: c.ink, backgroundColor: c.paper },
    button: { minHeight: 44, paddingVertical: 10, paddingHorizontal: spacing.md, backgroundColor: c.ink, borderRadius: radii.md, alignItems: 'center', justifyContent: 'center', marginTop: spacing.xl },
    buttonDisabled: { opacity: 0.6 },
    buttonText: { color: c.paper, fontSize: 14, fontWeight: '600' },
    footerRow: { flexDirection: 'row', flexWrap: 'wrap', alignItems: 'center', justifyContent: 'center', marginTop: spacing.lg },
    footerText: { fontSize: 13, color: c.ink3 },
    footerNote: { flex: 1, textAlign: 'center', lineHeight: 18 },
    footerLink: { fontSize: 13, color: c.amberDeep, fontWeight: '600' },
    regionRow: { alignItems: 'center', marginTop: spacing['2xl'] },
    regionText: { fontSize: 11, color: c.ink4 },
  }), [c, resolved]);

  // "Sign in": the account page in ASWebAuthenticationSession, back to beebeeb-drive://signin.
  async function handleBrowserSignIn() {
    setError(null);
    setBrowserBusy(true);
    try {
      const outcome = await signInInBrowser(getApiUrl(), Device.deviceName ?? Device.modelName ?? 'iPhone', appVersion().version);
      if (outcome.kind === 'cancelled') return;
      if (outcome.kind === 'ended') {
        setError(endReasonMessage(outcome.reason, 'new-device'));
        return;
      }
      const result = await adoptSignedIn(outcome.done, {
        adoptKey: async (key) => {
          try {
            await cryptoRef.current.unlock(undefined, 'new_account', key);
            return true;
          } catch {
            return false;
          }
        },
        setToken,
        markUnlocked,
        refreshAuth,
      });
      if (!result.ok) setError('This iPhone could not open your key. Try again.');
    } catch (err) {
      setError(friendlyError(err));
      Haptics.notificationAsync(Haptics.NotificationFeedbackType.Error);
    } finally {
      setBrowserBusy(false);
    }
  }

  async function handleLogin() {
    const trimmedEmail = email.trim().toLowerCase();
    if (!trimmedEmail || !password) {
      setError('Email and password are required.');
      return;
    }

    setError(null);
    setLoading(true);
    try {
      // OPAQUE login — no fallback to password-based auth.
      // If OPAQUE fails the error is surfaced to the user.
      const { state, serverMessage, serverState, ksf_version } = await opaqueLoginStart(trimmedEmail, password);
      await opaqueLoginFinish(trimmedEmail, password, state, serverMessage, serverState, ksf_version);
      // Token is stored by opaqueLoginFinish. App.tsx auth state will pick it up.
      markUnlocked();
      // Token stored — tell App to refresh auth state
      await refreshAuth();
      if (route.params?.returnTo === 'DevicePairingScan') {
        setTimeout(() => navigation.navigate('DevicePairingScan'), 0);
      }
    } catch (err) {
      if (err instanceof TwoFactorRequiredError) {
        // Navigate to the 2FA challenge screen with the partial token.
        // refreshAuth is deferred until after completeTwoFactor succeeds.
        setLoading(false);
        navigation.navigate('TwoFactorChallenge', { partialToken: err.partialToken });
        return;
      }
      // Task 1683i sweep — a wrong password fails INSIDE the native OPAQUE
      // finish (the client verifies the server MAC with the password-derived
      // key), and the raw Expo rejection ("Call to function
      // 'BeebeebCrypto.opaqueLoginFinish' has been rejected..") is not
      // user-facing wording. On this screen a finish rejection is the
      // credential-mismatch case: network failures fail earlier, at
      // loginStart, with their own message.
      const raw = err instanceof Error ? err.message : String(err);
      if (raw.includes('opaqueLoginFinish')) {
        setError('Incorrect password. Try again.');
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Error);
        return;
      }
      setError(friendlyError(err));
      Haptics.notificationAsync(Haptics.NotificationFeedbackType.Error);
    } finally {
      setLoading(false);
    }
  }

  if (mode === 'device') {
    return <DevicePairingShowScreen onBack={() => setMode('choice')} />;
  }

  return (
    <ScrollView
      style={styles.root}
      contentContainerStyle={[styles.scrollContent, fontScale > 1.3 && styles.scrollContentLarge]}
      automaticallyAdjustKeyboardInsets
      keyboardShouldPersistTaps="handled"
      keyboardDismissMode="interactive"
      showsVerticalScrollIndicator={false}
    >
      <View>
        {/* Logo / brand */}
        <View style={styles.brandRow}>
          <BBLogo size={48} />
          <BBWordmark size={22} style={{ marginTop: 12 }} />
        </View>

        <Text style={styles.heading}>Sign in</Text>
        {/* 1315 — the canvas puts the trust claim in a glass pill. The COPY is
            unchanged: the artboard says "keys never leave this device", but
            rewording a product trust claim is a content decision, not a
            restyle, so the shipped line keeps its wording. */}
        <GlassCapsule style={styles.trustPill} contentStyle={styles.trustPillBody}>
          <Text style={styles.subheading}>
            End-to-end encrypted cloud storage.
          </Text>
        </GlassCapsule>

        {/* Error banner */}
        {error && (
          <View style={styles.errorBanner}>
            <Text style={styles.errorText}>{error}</Text>
          </View>
        )}

        {mode === 'choice' ? (
          <View testID="signin-choice">
            <TouchableOpacity
              style={[styles.button, browserBusy && styles.buttonDisabled]}
              onPress={handleBrowserSignIn}
              disabled={browserBusy}
              activeOpacity={0.8}
              accessibilityRole="button"
              accessibilityLabel="Sign in"
              testID="sign-in-browser-button"
            >
              {browserBusy ? <ActivityIndicator color={c.paper} size="small" /> : <Text style={styles.buttonText}>Sign in</Text>}
            </TouchableOpacity>
            <TouchableOpacity
              style={[styles.button, { backgroundColor: c.paper, borderWidth: 1, borderColor: c.line, marginTop: spacing.md }]}
              onPress={() => setMode('device')}
              disabled={browserBusy}
              activeOpacity={0.8}
              accessibilityRole="button"
              accessibilityLabel="Sign in with another device"
              testID="sign-in-device-button"
            >
              <Text style={[styles.buttonText, { color: c.ink }]}>Sign in with another device</Text>
            </TouchableOpacity>
            <Text style={[styles.footerText, { textAlign: 'center', marginTop: spacing.lg }]}>You sign in at account.beebeeb.io.</Text>
            <TouchableOpacity
              onPress={() => setMode('password')}
              disabled={browserBusy}
              accessibilityRole="button"
              accessibilityLabel="Use email and password"
              testID="sign-in-use-password"
              style={{ alignItems: 'center', marginTop: spacing.md, minHeight: 44, justifyContent: 'center' }}
            >
              <Text style={styles.footerLink}>Use email and password</Text>
            </TouchableOpacity>
          </View>
        ) : null}

        {mode === 'password' ? (
        <>
        {/* Email */}
        <Text style={styles.label}>Email</Text>
        <TextInput
          style={styles.input}
          value={email}
          onChangeText={setEmail}
          placeholder="you@example.com"
          placeholderTextColor={c.ink4}
          keyboardType="email-address"
          autoCapitalize="none"
          autoCorrect={false}
          autoComplete="email"
          textContentType="username"
          returnKeyType="next"
          blurOnSubmit={false}
          onSubmitEditing={() => passwordRef.current?.focus()}
          testID="email-input"
          accessibilityLabel="Login email field"
          editable={!loading}
        />

        {/* Password */}
        <Text style={styles.label}>Password</Text>
        <TextInput
          ref={passwordRef}
          style={styles.input}
          value={password}
          onChangeText={setPassword}
          placeholder="Your password"
          placeholderTextColor={c.ink4}
          secureTextEntry
          autoCapitalize="none"
          autoComplete="password"
          textContentType="password"
          returnKeyType="go"
          onSubmitEditing={handleLogin}
          testID="password-input"
          accessibilityLabel="Login password field"
          editable={!loading}
        />

        {/* Login button */}
        <TouchableOpacity
          style={[styles.button, loading && styles.buttonDisabled]}
          onPress={handleLogin}
          activeOpacity={0.8}
          disabled={loading}
          accessibilityLabel="Sign in"
          testID="sign-in-button"
        >
          {loading ? (
            <ActivityIndicator color={c.paper} size="small" />
          ) : (
            <Text style={styles.buttonText}>Sign in</Text>
          )}
        </TouchableOpacity>
        </>
        ) : null}

        {/* Task 1037: accounts are created on the web, not in the app. With
            WEB_ACCOUNT_LINKS_ENABLED off (task 1400, App Review 3.1.1(a):
            web sign-up shows trial prices), this is one line of plain text. */}
        {nativeSignup ? (
          <TouchableOpacity
            style={[styles.button, { backgroundColor: c.paper, borderWidth: 1, borderColor: c.line, marginTop: spacing.md }]}
            onPress={() => navigation.navigate('Signup')}
            disabled={loading}
            activeOpacity={0.8}
            accessibilityRole="button"
            accessibilityLabel="Create account"
            testID="create-account-button"
          >
            <Text style={[styles.buttonText, { color: c.ink }]}>Create account</Text>
          </TouchableOpacity>
        ) : (
        <View style={styles.footerRow} testID="create-account-note">
          {createAccount.linkLabel ? (
            <>
              <Text style={styles.footerText}>{createAccount.text} </Text>
              <TouchableOpacity
                onPress={() => {
                  Linking.openURL(webAppLink(getWebAppUrl(), SIGNUP_PATH)).catch(() => {});
                }}
                disabled={loading}
                accessibilityRole="link"
                accessibilityLabel="Create account on beebeeb.io"
                testID="create-account-link"
              >
                <Text style={styles.footerLink}>{createAccount.linkLabel}</Text>
              </TouchableOpacity>
            </>
          ) : (
            <Text style={[styles.footerText, styles.footerNote]}>{createAccount.text}</Text>
          )}
        </View>
        )}

        {/* Region */}
        <View style={styles.regionRow}>
          <Text style={styles.regionText}>Stored in Europe.</Text>
        </View>
      </View>
    </ScrollView>
  );
}
