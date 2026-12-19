/**
 * Account sign-in for Drive iOS (epic account-signin, I1, I3, I6).
 *
 * Every protocol and key step lives in core (`account_signin`) behind the native module;
 * this file only holds what the screens need around it: the client id, the copy for each
 * way a request can end, typed-code handling, and the step from "signed in" to the app's
 * own session and vault. Never log a code, QR text, token, key or callback address (I6.6).
 */
import {
  accountApprovalApprove,
  accountApprovalBegin,
  accountApprovalClose,
  accountApprovalDeny,
  accountApprovalPoll,
  accountSignInBrowser,
  accountSignInCancel,
  accountSignInQrPoll,
  accountSignInQrStart,
  type AccountApprovalStep,
  type AccountEndReason,
  type AccountRequestFacts,
  type AccountSignedIn,
  type AccountSignInPoll,
  type AccountSignInShown,
} from '../../modules/beebeeb-crypto/src/BeebeebCrypto';

export type {
  AccountApprovalStep,
  AccountEndReason,
  AccountRequestFacts,
  AccountSignedIn,
  AccountSignInPoll,
  AccountSignInShown,
};

/** The registry's id for this app (I5). It, and only it, may use the redirect below. */
export const DRIVE_IOS_CLIENT_ID = 'drive-ios';
export const DRIVE_IOS_REDIRECT = 'beebeeb-drive://signin';
/** The QR is plain text, never a web address (I1). */
export const SCAN_PREFIX = 'beebeeb-link:v3:';

/** A typed code is 12 characters (XXXX-XXXX-XXXX); a Station shows 8 (XXXX-XXXX). */
const CODE_ALPHABET = /[A-Z0-9]/;

/** Upper-case, drop everything that is not a letter or digit, group by 4, at most 12 characters. */
export function normalizeTypedCode(raw: string): string {
  const chars = raw
    .toUpperCase()
    .split('')
    .filter((ch) => CODE_ALPHABET.test(ch))
    .slice(0, 12);
  const groups: string[] = [];
  for (let i = 0; i < chars.length; i += 4) groups.push(chars.slice(i, i + 4).join(''));
  return groups.join('-');
}

/** Continue is active at 12 characters, or at 8 for a Station code. */
export function isTypedCodeComplete(raw: string): boolean {
  const n = normalizeTypedCode(raw).replace(/-/g, '').length;
  return n === 12 || n === 8;
}

export function isScanPayload(text: string): boolean {
  return text.startsWith(SCAN_PREFIX);
}

/** A scanned code is a QR text only when it starts with the v3 prefix; anything else is ignored. */
export function scanKind(text: string): 'scan' | null {
  return isScanPayload(text) ? 'scan' : null;
}

/** I6.5: only the explicit native `device_revoked` removes the local account and keys. */
export function isDeviceRevokedError(err: unknown): boolean {
  const text = err instanceof Error ? err.message : String(err ?? '');
  return /(^|[^a-z_])device_revoked([^a-z_]|$)/.test(text);
}

/** Why a sign-in or an approval ended, in the words the screens show. */
export function endReasonMessage(reason: AccountEndReason, role: 'new-device' | 'approver'): string {
  switch (reason) {
    case 'denied':
      return role === 'new-device'
        ? 'The other device refused this sign-in.'
        : 'You refused the sign-in. Nothing was shared.';
    case 'wrong_code':
      return role === 'new-device'
        ? 'The code did not match. Here is a new one.'
        : 'That code does not match any request. Check it on the new device and try again.';
    case 'expired':
      return role === 'new-device'
        ? 'This code expired. Start again for a new one.'
        : 'That request expired. Ask the new device for a new code.';
    default:
      return 'The sign-in did not finish. Try again.';
  }
}

/** I6.5: a wrong code starts a fresh one at once on the new device. */
export function restartsAtOnce(reason: AccountEndReason): boolean {
  return reason === 'wrong_code';
}

export interface ReviewRow {
  label: string;
  value: string;
}

export interface ReviewSummary {
  title: string;
  measured: ReviewRow[];
  said: ReviewRow[];
  /** Shown when the server says the request comes from another network (I6.4). */
  networkWarning: string | null;
}

function nonEmpty(v: string | null | undefined): v is string {
  return typeof v === 'string' && v.trim().length > 0;
}

/** What the server measured, apart from what the new device says (PI-02c). */
export function reviewSummary(facts: AccountRequestFacts, timeLabel: (iso: string) => string): ReviewSummary {
  const measured: ReviewRow[] = [];
  if (nonEmpty(facts.measured.country)) measured.push({ label: 'Approximate place', value: facts.measured.country });
  if (facts.measured.sameNetwork != null) {
    measured.push({ label: 'Network', value: facts.measured.sameNetwork ? 'Same as this iPhone' : 'Another network' });
  }
  if (nonEmpty(facts.measured.address)) measured.push({ label: 'Network address', value: facts.measured.address });
  if (nonEmpty(facts.measured.at)) measured.push({ label: 'Asked at', value: timeLabel(facts.measured.at) });
  const said: ReviewRow[] = [];
  if (nonEmpty(facts.deviceName)) said.push({ label: 'Name', value: facts.deviceName });
  if (nonEmpty(facts.clientLabel)) {
    said.push({ label: 'App', value: nonEmpty(facts.version) ? `${facts.clientLabel} ${facts.version}` : facts.clientLabel });
  }
  return {
    title: nonEmpty(facts.deviceName) ? `Sign in ${facts.deviceName}?` : 'Sign in a new device?',
    measured,
    said,
    networkWarning:
      facts.measured.sameNetwork === false
        ? 'This request comes from another network than this iPhone. Only approve it if you started it yourself.'
        : null,
  };
}

/** What the app does with a finished sign-in. Injected so the order is testable. */
export interface AdoptDeps {
  /** Hands the key to the vault (the same path as a new account: `unlock(undefined, 'new_account', key)`). */
  adoptKey: (masterKey: Uint8Array) => Promise<boolean>;
  setToken: (token: string) => Promise<void>;
  refreshAuth: () => Promise<void>;
  markUnlocked: () => void;
}

export type AdoptResult = { ok: true; email: string } | { ok: false; reason: 'no_session' | 'key_refused' };

/**
 * After `Done`: the key goes to the vault first, then the session, then the app flips to its
 * signed-in stack. A sign-in with no session token (the account page's cookie) is not one this
 * app can use. The key buffer is zeroed here whatever happens.
 */
export async function adoptSignedIn(done: AccountSignedIn, deps: AdoptDeps): Promise<AdoptResult> {
  const key = done.masterKey;
  try {
    if (!done.sessionToken) return { ok: false, reason: 'no_session' };
    const adopted = await deps.adoptKey(key);
    if (!adopted) return { ok: false, reason: 'key_refused' };
    await deps.setToken(done.sessionToken);
    deps.markUnlocked();
    await deps.refreshAuth();
    return { ok: true, email: done.email };
  } finally {
    key.fill(0);
  }
}

// ── The new device ──────────────────────────────────────────────────────────

export type BrowserOutcome =
  | { kind: 'signed-in'; done: AccountSignedIn }
  | { kind: 'cancelled' }
  | { kind: 'ended'; reason: AccountEndReason };

/** "Sign in": the account page in ASWebAuthenticationSession; the result returns to the app's redirect. */
export async function signInInBrowser(baseUrl: string, deviceName: string, version: string): Promise<BrowserOutcome> {
  const r = await accountSignInBrowser(baseUrl, deviceName, version);
  if (r.state === 'done') return { kind: 'signed-in', done: r.signedIn };
  if (r.state === 'cancelled') return { kind: 'cancelled' };
  return { kind: 'ended', reason: r.reason };
}

/** "Sign in with another device": the QR and the 12 characters, then poll. */
export async function startQrSignIn(baseUrl: string, deviceName: string, version: string): Promise<AccountSignInShown> {
  return accountSignInQrStart(baseUrl, deviceName, version);
}

export async function pollQrSignIn(): Promise<AccountSignInPoll> {
  return accountSignInQrPoll();
}

export async function cancelQrSignIn(): Promise<void> {
  await accountSignInCancel();
}

// ── The approver ────────────────────────────────────────────────────────────

export type ApprovalSource = { via: 'scan' | 'typed'; text: string };

export function beginApproval(baseUrl: string, token: string, source: ApprovalSource): Promise<AccountApprovalStep> {
  return accountApprovalBegin(baseUrl, token, source.via, source.via === 'typed' ? normalizeTypedCode(source.text) : source.text);
}

export const pollApproval = accountApprovalPoll;
export const approveRequest = accountApprovalApprove;
export const denyRequest = accountApprovalDeny;
export const closeApproval = accountApprovalClose;
