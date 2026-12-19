import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ActivityIndicator,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  TouchableOpacity,
  View,
} from 'react-native';
import * as Haptics from 'expo-haptics';
import { useNavigation } from '@react-navigation/native';
import type { NativeStackNavigationProp } from '@react-navigation/native-stack';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { radii, spacing } from '../theme';
import { useTheme } from '../lib/theme-context';
import { useAuth } from '../lib/auth';
import { useCrypto } from '../lib/crypto-context';
import { getApiUrl, getToken } from '../lib/api';
import { requestDeviceOwnerAuth } from '../lib/device-owner-auth';
import {
  approveRequest,
  beginApproval,
  closeApproval,
  denyRequest,
  endReasonMessage,
  isDeviceRevokedError,
  isScanPayload,
  isTypedCodeComplete,
  normalizeTypedCode,
  pollApproval,
  reviewSummary,
  type AccountApprovalStep,
  type AccountRequestFacts,
} from '../lib/account-signin';
import type { RootStackParamList } from '../App';

type Nav = NativeStackNavigationProp<RootStackParamList>;
type Phase = 'input' | 'working' | 'review' | 'approving' | 'done' | 'ended';

type CameraProps = Record<string, unknown>;
function loadCameraView(): React.ComponentType<CameraProps> | null {
  try {
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    return (require('expo-camera') as { CameraView?: React.ComponentType<CameraProps> }).CameraView ?? null;
  } catch {
    return null;
  }
}

function loadCameraPermission(): (() => Promise<{ granted?: boolean; status?: string }>) | null {
  try {
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const m = require('expo-camera') as {
      requestCameraPermissionsAsync?: () => Promise<{ granted?: boolean; status?: string }>;
      Camera?: { requestCameraPermissionsAsync?: () => Promise<{ granted?: boolean; status?: string }> };
    };
    return m.requestCameraPermissionsAsync ?? m.Camera?.requestCameraPermissionsAsync ?? null;
  } catch {
    return null;
  }
}

function timeLabel(iso: string): string {
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
}

/**
 * "Sign in a new device" (I6.4): the camera, or the typed code, then the review (what Beebeeb
 * measured apart from what the device says), then this iPhone's own user check (Face ID), then
 * approve. Nothing is shown of the QR text or the code after it is used (I6.6).
 */
export default function DevicePairingScreen() {
  const navigation = useNavigation<Nav>();
  const insets = useSafeAreaInsets();
  const { colors: c } = useTheme();
  const { user, signOut } = useAuth();
  const crypto = useCrypto();
  const [phase, setPhase] = useState<Phase>('input');
  const [code, setCode] = useState('');
  const [facts, setFacts] = useState<AccountRequestFacts | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const [camera, setCamera] = useState<'checking' | 'granted' | 'off'>('checking');
  const CameraView = useMemo(() => loadCameraView(), []);
  const handled = useRef(false);
  const alive = useRef(true);
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(() => {
    alive.current = true;
    const ask = loadCameraPermission();
    if (!ask || !CameraView) {
      setCamera('off');
    } else {
      ask()
        .then((r) => alive.current && setCamera(r.granted || r.status === 'granted' ? 'granted' : 'off'))
        .catch(() => alive.current && setCamera('off'));
    }
    return () => {
      alive.current = false;
      if (timer.current) clearTimeout(timer.current);
      void closeApproval().catch(() => {});
    };
  }, [CameraView]);

  // I6.5: only an explicit device_revoked removes the local account; any other failure keeps the vault.
  const failed = useCallback(
    (err: unknown) => {
      if (isDeviceRevokedError(err)) {
        void signOut();
        return;
      }
      setPhase('ended');
      setMessage(endReasonMessage('failed', 'approver'));
    },
    [signOut],
  );

  const handleStep = useCallback(
    (step: AccountApprovalStep) => {
      if (!alive.current) return;
      if (step.step === 'review') {
        setFacts(step.facts);
        setPhase('review');
      } else if (step.step === 'wait') {
        setPhase('working');
        timer.current = setTimeout(() => {
          pollApproval().then(handleStep).catch(failed);
        }, Math.max(1, step.secs) * 1000);
      } else if (step.step === 'approved') {
        Haptics.notificationAsync(Haptics.NotificationFeedbackType.Success);
        setPhase('done');
      } else {
        handled.current = false;
        setPhase('ended');
        setMessage(endReasonMessage(step.reason, 'approver'));
      }
    },
    [failed],
  );

  const begin = useCallback(
    async (via: 'scan' | 'typed', text: string) => {
      setPhase('working');
      setMessage(null);
      try {
        const token = await getToken();
        if (!token) throw new Error('no session');
        handleStep(await beginApproval(getApiUrl(), token, { via, text }));
      } catch (err) {
        handled.current = false;
        failed(err);
      }
    },
    [failed, handleStep],
  );

  const onScanned = useCallback(
    (event: { data?: string }) => {
      const text = event?.data ?? '';
      // Only a Beebeeb QR text counts. A web address, or anything with ?code=, is ignored.
      if (handled.current || !isScanPayload(text)) return;
      handled.current = true;
      void begin('scan', text);
    },
    [begin],
  );

  const approve = useCallback(async () => {
    if (!user) return;
    setPhase('approving');
    try {
      // The device's own user check comes before the key proof (I6.4).
      const check = await requestDeviceOwnerAuth('Approve signing in a new device');
      if (!check.ok) {
        setPhase('review');
        if (check.reason !== 'cancelled') setMessage(check.message);
        return;
      }
      handleStep(await approveRequest(crypto.getMasterKeyHandleId(), user.user_id));
    } catch (err) {
      failed(err);
    }
  }, [crypto, failed, handleStep, user]);

  const deny = useCallback(async () => {
    try {
      handleStep(await denyRequest('refused'));
    } catch (err) {
      failed(err);
    }
    if (alive.current) navigation.goBack();
  }, [failed, handleStep, navigation]);

  const summary = facts ? reviewSummary(facts, timeLabel) : null;
  const typedReady = isTypedCodeComplete(code);

  return (
    <View style={{ flex: 1, backgroundColor: c.paper2 }}>
      <ScrollView
        contentContainerStyle={[styles.content, { paddingTop: insets.top + spacing.md, paddingBottom: insets.bottom + 120 }]}
        keyboardShouldPersistTaps="handled"
        showsVerticalScrollIndicator={false}
      >
        <TouchableOpacity
          onPress={() => navigation.goBack()}
          accessibilityRole="button"
          accessibilityLabel={phase === 'review' || phase === 'approving' ? 'Cancel' : 'Back'}
          hitSlop={12}
        >
          <Text style={[styles.back, { color: c.ink2 }]}>{phase === 'review' || phase === 'approving' ? 'Cancel' : 'Settings'}</Text>
        </TouchableOpacity>

        {phase === 'input' || phase === 'working' || phase === 'ended' ? (
          <>
            <Text style={[styles.heading, { color: c.ink }]}>Sign in a new device</Text>
            <Text style={[styles.body, { color: c.ink2 }]}>
              Point the camera at the QR code on the new device. With a scan there is nothing to type.
            </Text>
            <View style={[styles.camera, { backgroundColor: '#2b2824' }]}>
              {camera === 'granted' && CameraView && phase === 'input' ? (
                <CameraView
                  style={StyleSheet.absoluteFill}
                  facing="back"
                  barcodeScannerSettings={{ barcodeTypes: ['qr'] }}
                  onBarcodeScanned={onScanned}
                />
              ) : null}
              <View style={styles.finder} />
              <Text style={styles.cameraNote}>
                {camera === 'off' ? 'The camera is off. Type the code below.' : phase === 'working' ? 'Looking up the request…' : 'Looking for a Beebeeb QR code...'}
              </Text>
            </View>

            <View style={styles.orRow}>
              <View style={[styles.rule, { backgroundColor: c.line }]} />
              <Text style={{ color: c.ink3, fontSize: 13 }}>or</Text>
              <View style={[styles.rule, { backgroundColor: c.line }]} />
            </View>

            <Text style={[styles.label, { color: c.ink3 }]}>Type the code instead</Text>
            <TextInput
              style={[styles.input, { color: c.ink, borderColor: c.line, backgroundColor: c.paper }]}
              value={code}
              onChangeText={(t) => setCode(normalizeTypedCode(t))}
              placeholder="XXXX-XXXX-XXXX"
              placeholderTextColor={c.ink4}
              autoCapitalize="characters"
              autoCorrect={false}
              autoComplete="off"
              textContentType="none"
              maxLength={14}
              editable={phase !== 'working'}
              accessibilityLabel="Code from the new device"
              testID="approve-code-input"
            />
            <Text style={[styles.hint, { color: c.ink3 }]}>12 characters. A Station shows 8.</Text>
            {message ? <Text style={[styles.error, { color: c.red }]} testID="approve-message">{message}</Text> : null}
          </>
        ) : null}

        {(phase === 'review' || phase === 'approving') && summary ? (
          <>
            <Text style={[styles.heading, { color: c.ink }]}>{summary.title}</Text>
            <Text style={[styles.body, { color: c.ink2 }]}>
              It gets your keys, encrypted for that device only. Only approve it if you started this yourself.
            </Text>
            {summary.networkWarning ? (
              <View style={[styles.warning, { borderColor: c.red }]} testID="approve-network-warning">
                <Text style={{ color: c.red, fontSize: 14, lineHeight: 20 }}>{summary.networkWarning}</Text>
              </View>
            ) : null}
            <Text style={[styles.section, { color: c.ink3 }]}>MEASURED BY BEEBEEB</Text>
            <FactList rows={summary.measured} c={c} />
            <Text style={[styles.section, { color: c.ink3 }]}>SAID BY THAT DEVICE, CAN BE WRONG</Text>
            <FactList rows={summary.said} c={c} />
            {message ? <Text style={[styles.error, { color: c.red }]}>{message}</Text> : null}
          </>
        ) : null}

        {phase === 'done' ? (
          <>
            <Text style={[styles.heading, { color: c.ink }]}>Signed in</Text>
            <Text style={[styles.body, { color: c.ink2 }]} testID="approve-done">
              {facts?.deviceName ? `${facts.deviceName} is signed in to your account.` : 'The new device is signed in to your account.'}
            </Text>
          </>
        ) : null}
      </ScrollView>

      <View style={[styles.footer, { paddingBottom: insets.bottom + spacing.md, backgroundColor: c.paper2 }]}>
        {phase === 'input' || phase === 'working' || phase === 'ended' ? (
          <TouchableOpacity
            style={[styles.primary, { backgroundColor: c.amber, opacity: typedReady && phase !== 'working' ? 1 : 0.5 }]}
            disabled={!typedReady || phase === 'working'}
            onPress={() => void begin('typed', code)}
            accessibilityRole="button"
            accessibilityLabel="Continue"
            testID="approve-continue"
          >
            {phase === 'working' ? <ActivityIndicator color="#1a1814" /> : <Text style={styles.primaryText}>Continue</Text>}
          </TouchableOpacity>
        ) : null}
        {phase === 'review' || phase === 'approving' ? (
          <>
            <TouchableOpacity
              style={[styles.primary, { backgroundColor: c.amber, opacity: phase === 'approving' ? 0.6 : 1 }]}
              disabled={phase === 'approving'}
              onPress={() => void approve()}
              accessibilityRole="button"
              accessibilityLabel="Approve with Face ID"
              testID="approve-confirm"
            >
              <Text style={styles.primaryText}>Approve with Face ID</Text>
            </TouchableOpacity>
            <TouchableOpacity
              style={[styles.secondary, { borderColor: c.line, backgroundColor: c.paper }]}
              disabled={phase === 'approving'}
              onPress={() => void deny()}
              accessibilityRole="button"
              accessibilityLabel="Deny"
              testID="approve-deny"
            >
              <Text style={[styles.secondaryText, { color: c.ink }]}>Deny</Text>
            </TouchableOpacity>
          </>
        ) : null}
        {phase === 'done' ? (
          <TouchableOpacity
            style={[styles.primary, { backgroundColor: c.amber }]}
            onPress={() => navigation.goBack()}
            accessibilityRole="button"
            accessibilityLabel="Done"
            testID="approve-finish"
          >
            <Text style={styles.primaryText}>Done</Text>
          </TouchableOpacity>
        ) : null}
      </View>
    </View>
  );
}

function FactList({ rows, c }: { rows: { label: string; value: string }[]; c: { paper: string; line: string; ink: string; ink2: string } }) {
  return (
    <View style={[styles.list, { backgroundColor: c.paper, borderColor: c.line }]}>
      {rows.map((row, i) => (
        <View key={row.label} style={[styles.listRow, i > 0 && { borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: c.line }]}>
          <Text style={[styles.rowLabel, { color: c.ink }]}>{row.label}</Text>
          <Text style={[styles.rowValue, { color: c.ink2 }]} numberOfLines={2}>{row.value}</Text>
        </View>
      ))}
    </View>
  );
}

const styles = StyleSheet.create({
  content: { paddingHorizontal: spacing.xl },
  back: { fontSize: 16, marginBottom: spacing.lg },
  heading: { fontSize: 30, fontWeight: '700', letterSpacing: -0.6, marginBottom: spacing.sm },
  body: { fontSize: 16, lineHeight: 23, marginBottom: spacing.lg },
  camera: { height: 290, borderRadius: radii.xl, overflow: 'hidden', alignItems: 'center', justifyContent: 'center' },
  finder: { width: 150, height: 150, borderRadius: 24, borderWidth: 2, borderColor: 'rgba(255,255,255,0.6)' },
  cameraNote: { position: 'absolute', bottom: 14, color: 'rgba(255,255,255,0.45)', fontSize: 14 },
  orRow: { flexDirection: 'row', alignItems: 'center', gap: 12, marginVertical: spacing.lg },
  rule: { flex: 1, height: StyleSheet.hairlineWidth },
  label: { fontSize: 14, marginBottom: 8, marginLeft: 4 },
  input: { minHeight: 48, borderWidth: 1, borderRadius: radii.md, paddingHorizontal: spacing.md, fontSize: 18, letterSpacing: 1 },
  hint: { fontSize: 13, marginTop: 8, marginLeft: 4 },
  error: { fontSize: 14, lineHeight: 20, marginTop: spacing.md },
  warning: { borderWidth: 1, borderRadius: radii.md, padding: spacing.md, marginBottom: spacing.md },
  section: { fontSize: 12, letterSpacing: 0.6, marginTop: spacing.md, marginBottom: 8, marginLeft: 12 },
  list: { borderWidth: StyleSheet.hairlineWidth, borderRadius: radii.lg, overflow: 'hidden' },
  listRow: { flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', gap: 12, paddingVertical: 14, paddingHorizontal: 16 },
  rowLabel: { fontSize: 16 },
  rowValue: { fontSize: 16, flexShrink: 1, textAlign: 'right' },
  footer: { position: 'absolute', left: 0, right: 0, bottom: 0, paddingHorizontal: spacing.xl, paddingTop: spacing.sm, gap: 10 },
  primary: { minHeight: 52, borderRadius: radii.lg, alignItems: 'center', justifyContent: 'center' },
  primaryText: { fontSize: 17, fontWeight: '600', color: '#1a1814' },
  secondary: { minHeight: 52, borderRadius: radii.lg, borderWidth: 1, alignItems: 'center', justifyContent: 'center' },
  secondaryText: { fontSize: 17, fontWeight: '600' },
});
