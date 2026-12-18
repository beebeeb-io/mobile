# App Review notes: Drive iOS, account sign-in (update)

Status: draft for the update that follows the account-signin epic. Not submitted. Fill the demo
account in App Store Connect (App Review Information), never in this repository.

## What changed in this update

Signed out, Drive shows two choices:

1. **Sign in** opens our own account page (account.beebeeb.io) in an `ASWebAuthenticationSession` sheet.
   The person signs in there with their password (and two-step code, or a passkey). The sheet then
   returns to the app (`beebeeb-drive://signin`) and the app is signed in and unlocked.
2. **Sign in with another device** shows a QR code and a 12-character code on this iPhone. A device that is
   already signed in to the same account scans the QR (Settings, then "Sign in a new device") and approves.

Settings and Devices and sessions have "Sign in a new device" as their first row: it opens the in-app
camera scanner (or a field for the typed code), shows who is asking, asks for Face ID, then approves.

App lock, Face ID unlock, offline unlock and the shared keychain copy are unchanged.

## For the reviewer

- **Guideline 4.8 (Sign in with Apple):** not applicable. The account page is our own account system for
  Beebeeb; there is no third-party or social login anywhere in the app or the sheet.
- **Guideline 3.1.1 / 3.1.3(a):** the sheet is opened by the app with client id `drive-ios`. The account page
  recognises that client and shows **no sign-up, plan or price link** on any page of that visit. Accounts are
  created outside the app, as before. The app itself sells nothing and links to no other way to buy.
- **Guideline 2.1(a):** use the demo account below.
- **Camera:** used only to scan the QR code of another Beebeeb device ("Sign in a new device"). Nothing is photographed or stored.
- **Face ID:** used to approve a sign-in on a second device (the device's own user check) and for the
  existing app unlock.
- **Encryption:** end-to-end. The new device's key never leaves it; the account key moves from device to
  device sealed to a one-time key shown in the QR code, and our server never holds it.

## Demo account steps

Credentials: in App Store Connect, App Review Information (account `<demo email>`, two-step off).

1. Open Drive. Tap **Sign in**. The system sheet opens account.beebeeb.io. Enter the demo email and password, then
   confirm. The sheet closes and Drive opens signed in. (If the sheet is cancelled, Drive stays on the sign-in screen.)
2. Alternative: tap **Sign in with another device**, then **Use email and password** is also on the first screen
   for the demo account; it signs in without the sheet.
3. Settings: the first row is **Sign in a new device**. It needs a second device to approve for; the reviewer can
   skip it, or open Drive on a second iPhone or the web, choose **Sign in with another device**, and scan its QR.
4. Settings, Devices and sessions: the same row is first; the list below shows the signed-in devices.

## What we could not confirm

Whether Apple counts a page opened in `ASWebAuthenticationSession` as "in the app" for 3.1.1(a) is not stated in
the guidelines. The page therefore carries no sign-up, plan or price link when opened by an iOS app, so the answer
does not change what the reviewer sees.
