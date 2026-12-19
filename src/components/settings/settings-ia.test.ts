// @ts-nocheck — bun test types are outside the Expo tsconfig.
import { describe, expect, test } from 'bun:test';
import { readFileSync } from 'node:fs';
import ts from 'typescript';

const source = readFileSync(new URL('../../screens/SettingsScreen.tsx', import.meta.url), 'utf8');
const ast = ts.createSourceFile('SettingsScreen.tsx', source, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
const categories = [];
const rows = [];
function visit(node, home = null) {
  if (ts.isJsxElement(node) && node.openingElement.tagName.getText(ast) === 'SettingsCategory') {
    home = node.openingElement.attributes.properties.find((a) => a.name?.text === 'id')?.initializer?.text;
    categories.push(home);
  }
  if (ts.isJsxSelfClosingElement(node) && ['SettingsRow', 'ToggleRow', 'SectionHeader'].includes(node.tagName.getText(ast))) {
    const label = node.attributes.properties.find((a) => ['label', 'title'].includes(a.name?.text))?.initializer?.text;
    if (label) rows.push({ label, home });
  }
  ts.forEachChild(node, (child) => visit(child, home));
}
visit(ast);

describe('settings information architecture', () => {
  test('each settings section lives inside exactly one of eight categories', () => {
    expect(categories).toHaveLength(8);
    expect([...new Set(categories)].sort()).toEqual(['account', 'appearance', 'backups', 'help', 'notifications', 'privacy', 'security', 'storage']);
    expect(rows.length).toBeGreaterThan(30);
    // The one row above the categories is the account sign-in entry (account-signin 27, I6.4).
    expect(rows.filter((row) => row.home === null)).toEqual([{ label: 'Sign in a new device', home: null }]);
  });
  test('backup policy, photo display and security controls have distinct homes', () => {
    for (const label of ['Back up camera roll', 'Include videos', 'Photo sources', 'Photo loading & quality', 'Trash']) {
      expect(rows.filter((row) => row.label === label)).toEqual([{ label, home: 'backups' }]);
    }
    for (const label of ['App lock', 'Two-factor authentication']) {
      expect(rows.filter((row) => row.label === label)).toEqual([{ label, home: 'security' }]);
    }
    // First row of Settings and first row of Devices (DR-03b, DR-03c).
    expect(rows.filter((row) => row.label === 'Sign in a new device')).toEqual([
      { label: 'Sign in a new device', home: null },
      { label: 'Sign in a new device', home: 'security' },
    ]);
    expect(rows.filter((row) => row.label === 'Sign out')).toEqual([{ label: 'Sign out', home: 'account' }]);
  });
  test('no generic Advanced entry or OS-specific names misdescribe shared actions', () => {
    expect(rows.filter((row) => ['Advanced', 'Face ID lock', 'Siri & Shortcuts', 'Rate on App Store'].includes(row.label))).toEqual([]);
    expect(rows.filter((row) => row.label === 'System settings')).toEqual([{ label: 'System settings', home: 'help' }]);
  });
  test('account and local backup alerts keep both existing preference writers', () => {
    expect(source.includes("handleNotifPrefToggle('backup_complete', v)")).toBe(true);
    expect(source.includes("handleBackupNotifPrefToggle('backupSummaries', v)")).toBe(true);
    expect(source.includes('title="Account notifications"')).toBe(true);
    expect(source.includes('title="On this device"')).toBe(true);
  });

  test('contact and calendar rows do not keep the retired local stats pipeline alive', () => {
    for (const retiredName of [
      'contactsStats',
      'calendarStats',
      'contactsLastSession',
      'calendarLastSession',
      'contactsNativeStatus',
      'calendarNativeStatus',
      'loadNativeContactCalendarBackupStatus',
      'BeebeebCrypto.getContactsBackupStatus',
      'BeebeebCrypto.getCalendarBackupStatus',
      'CONTACTS_LAST_SCAN_KEY',
      'CALENDAR_LAST_SCAN_KEY',
      'CONTACTS_LAST_SCAN_COUNT_KEY',
      'CALENDAR_LAST_SCAN_COUNT_KEY',
      'beebeeb_contacts_last_scan',
      'beebeeb_calendar_last_scan',
    ]) {
      expect(source).not.toContain(retiredName);
    }
  });
});
