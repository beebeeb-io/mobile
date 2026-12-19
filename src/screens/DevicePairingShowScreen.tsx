import { useCallback, useEffect, useRef, useState } from 'react';
import { ActivityIndicator, Image, ScrollView, StyleSheet, Text, TouchableOpacity, View } from 'react-native';
import * as Device from 'expo-device';
import { useNavigation } from '@react-navigation/native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { radii, spacing } from '../theme';
import { useTheme } from '../lib/theme-context';
import { useAuth } from '../lib/auth';
import { useCrypto } from '../lib/crypto-context';
import { getApiUrl, setToken } from '../lib/api';
import { appVersion } from '../lib/app-version';
import { markUnlocked } from '../lib/lock-state';
import {
  adoptSignedIn,
  cancelQrSignIn,
  endReasonMessage,
  pollQrSignIn,
  restartsAtOnce,
  startQrSignIn,
  type AccountEndReason,
  type AccountSignInShown,
} from '../lib/account-signin';

/**
 * "Sign in with another device" (I6.1, PD-02 for iOS): a QR and the 12 characters, polled until a
 * signed-in device approves. LoginScreen embeds it (the signed-out stack has no second screen) and
 * passes `onBack`; without it the screen goes back through the navigator.
 * The QR text and the code are never logged; the QR text never leaves native memory (a picture only).
 */
export default function DevicePairingShowScreen({ onBack }: { onBack?: () => void }) {
  const navigation = useNavigation();
  const insets = useSafeAreaInsets();
  const { colors: c } = useTheme();
  const { refreshAuth } = useAuth();
  const crypto = useCrypto();
  const cryptoRef = useRef(crypto);
  cryptoRef.current = crypto;
  const [shown, setShown] = useState<AccountSignInShown | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const [ended, setEnded] = useState(false);
  const alive = useRef(true);
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);

  const back = useCallback(() => {
    void cancelQrSignIn().catch(() => {});
    if (onBack) onBack();
    else navigation.goBack();
  }, [navigation, onBack]);

  const begin = useCallback(async (note: string | null) => {
    if (timer.current) clearTimeout(timer.current);
    setShown(null);
    setEnded(false);
    setMessage(note);
    try {
      const name = Device.deviceName ?? Device.modelName ?? 'iPhone';
      const next = await startQrSignIn(getApiUrl(), name, appVersion().version);
      if (!alive.current) return;
      setShown(next);
      const tick = async () => {
        if (!alive.current) return;
        try {
          const step = await pollQrSignIn();
          if (!alive.current) return;
          if (step.state === 'waiting') {
            timer.current = setTimeout(tick, Math.max(1, step.secs) * 1000);
          } else if (step.state === 'done') {
            const result = await adoptSignedIn(step.signedIn, {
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
            if (!result.ok && alive.current) {
              setEnded(true);
              setMessage('This iPhone could not open your key. Try again.');
            }
          } else {
            handleEnd(step.reason);
          }
        } catch {
          if (alive.current) {
            setEnded(true);
            setMessage(endReasonMessage('failed', 'new-device'));
          }
        }
      };
      timer.current = setTimeout(tick, 1000);
    } catch {
      if (alive.current) {
        setEnded(true);
        setMessage(endReasonMessage('failed', 'new-device'));
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [refreshAuth]);

  function handleEnd(reason: AccountEndReason) {
    if (restartsAtOnce(reason)) {
      void begin(endReasonMessage(reason, 'new-device'));
      return;
    }
    setShown(null);
    setEnded(true);
    setMessage(endReasonMessage(reason, 'new-device'));
  }

  useEffect(() => {
    alive.current = true;
    void begin(null);
    return () => {
      alive.current = false;
      if (timer.current) clearTimeout(timer.current);
      void cancelQrSignIn().catch(() => {});
    };
  }, [begin]);

  return (
    <ScrollView
      style={{ flex: 1, backgroundColor: c.paper }}
      contentContainerStyle={[styles.content, { paddingTop: insets.top + spacing.md, paddingBottom: insets.bottom + spacing.lg }]}
      showsVerticalScrollIndicator={false}
    >
      <TouchableOpacity onPress={back} accessibilityRole="button" accessibilityLabel="Back" hitSlop={12} testID="signin-device-back">
        <Text style={[styles.back, { color: c.ink2 }]}>Back</Text>
      </TouchableOpacity>
      <Text style={[styles.heading, { color: c.ink }]}>Sign in with another device</Text>
      <Text style={[styles.body, { color: c.ink3 }]}>
        On a device that is signed in to Beebeeb, open Settings, then Sign in a new device, and scan this code.
      </Text>

      <View style={[styles.qrCard, { backgroundColor: '#ffffff', borderColor: c.line }]}>
        {shown ? (
          <Image source={{ uri: shown.qrImage }} style={styles.qr} accessibilityLabel="QR code to scan from a signed-in device" testID="signin-device-qr" />
        ) : ended ? null : (
          <ActivityIndicator color={c.ink3} />
        )}
      </View>

      {shown ? (
        <View style={styles.codeBlock}>
          <Text style={[styles.codeLabel, { color: c.ink3 }]}>No camera? Type this code instead</Text>
          <Text style={[styles.code, { color: c.ink }]} selectable={false} testID="signin-device-code">
            {shown.typedCode}
          </Text>
          <Text style={[styles.codeLabel, { color: c.ink3 }]}>Waiting for approval…</Text>
        </View>
      ) : null}

      {message ? (
        <Text style={[styles.note, { color: ended ? c.red : c.ink3 }]} testID="signin-device-message">
          {message}
        </Text>
      ) : null}

      {ended ? (
        <TouchableOpacity
          style={[styles.primary, { backgroundColor: c.amber }]}
          onPress={() => void begin(null)}
          accessibilityRole="button"
          accessibilityLabel="Get a new code"
          testID="signin-device-retry"
        >
          <Text style={[styles.primaryText, { color: '#1a1814' }]}>Get a new code</Text>
        </TouchableOpacity>
      ) : null}
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  content: { flexGrow: 1, paddingHorizontal: spacing.xl },
  back: { fontSize: 15, marginBottom: spacing.lg },
  heading: { fontSize: 28, fontWeight: '700', letterSpacing: -0.5, marginBottom: spacing.sm },
  body: { fontSize: 15, lineHeight: 22, marginBottom: spacing.xl },
  qrCard: { alignSelf: 'center', width: 264, height: 264, borderRadius: radii.xl, borderWidth: 1, alignItems: 'center', justifyContent: 'center' },
  qr: { width: 232, height: 232 },
  codeBlock: { alignItems: 'center', marginTop: spacing.xl, gap: 6 },
  codeLabel: { fontSize: 13 },
  code: { fontSize: 24, fontWeight: '600', letterSpacing: 2, fontVariant: ['tabular-nums'] },
  note: { fontSize: 14, lineHeight: 20, textAlign: 'center', marginTop: spacing.lg },
  primary: { minHeight: 50, borderRadius: radii.lg, alignItems: 'center', justifyContent: 'center', marginTop: spacing.xl },
  primaryText: { fontSize: 16, fontWeight: '600' },
});
