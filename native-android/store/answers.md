# Beebeeb Drive in Google Play Console — answers (P55)

App: **Beebeeb Drive**, package `io.beebeeb.app`, listing language **en-US**.
The store texts for the listing are in `store/en-US/`: `title.txt` (app name), `short.txt` (short description), `full.txt` (full description), `release.txt` (what's new), `data-safety.txt` (the Data safety form).
Set by decision (Guus, 24 December): the name in Google Play is **Beebeeb Drive**; it stands in the draft listing and Google takes it over once the listing is complete.

## Store listing (en-US)
| Field | Limit | File | Length |
|---|---|---|---|
| App name | 30 | `en-US/title.txt` | Beebeeb Drive (13) |
| Short description | 80 | `en-US/short.txt` | see file |
| Full description | 4000 | `en-US/full.txt` | see file |
| What's new | 500 | `en-US/release.txt` | see file |
| App icon | 512 x 512 PNG with alpha | add before review (missing) | — |
| Feature graphic | 1024 x 500 | add before review (missing) | — |
| Phone screenshots | 2 to 8, 9:16 | add before review (missing) | — |

Copy rules followed: where data lives is said as **in Europe**, with no word about the US; honest about not being able to recover files without password and master key; "audited" only in the negated form; no prices, no "best", no emojis; features only what the build does.

## App content (§ each tab of Play Console → App content)

### Privacy policy
https://beebeeb.io/privacy

### App access
- All or some functionality is restricted: **Yes** (an account is needed; the app has no use without one).
- Give review instructions with a demo account that has a verified email, a populated vault and a plan/trial that is not ended. Two-factor off on that account. The reviewer can also create an account inside the app (sign-up is built in). Keep the demo password only in Play Console, never in this repo.

### Ads
- Does the app contain ads? **No.** No ad SDK, no advertising ID.

### Content rating (IARC questionnaire)
Answers to the questions asked:
- Violence, blood, sexual violence: **No**
- Sexuality / nudity: **No**
- Profanity, crude humour: **No**
- Controlled substances (drugs, alcohol, tobacco): **No**
- Gambling, simulated gambling: **No**
- Horror / fear, discrimination: **No**
- User-generated content: **Yes** — people upload their own files and can share them with others by link or by email. A person can stop sharing a link at any time; shared folders are approved by the owner; safety numbers can be compared.
- Does the user share their location? **No** (no location permission).
- Does the app allow unrestricted web access? **No** — it opens only our own pages (support, privacy, terms, legal, beebeeb.io, GitHub) in the browser, and the app has no browser of its own.
- Digital purchases: **Yes** — plans are bought through Google Play.
- Expected result: **Everyone / PEGI 3 / ESRB E / USK 0** (no restricted content). Submit the questionnaire in Console; the rating is Google's/IARC's to issue.

### Target audience
**18 and older** (decided in `board/briefs/play-console.md`). Do not select a child age group; the app is not directed at children.

### Health apps
**No** — it is not a health app, requests no health permission and uses no Health Connect data.

### Data safety
Filled from `store/en-US/data-safety.txt`: collects data, does not share it, encrypted in transit, deletion possible, no analytics/crash/ads SDK.

### Category
**Productivity** (app for storing and organising files and photos). Chosen here; Tools is the only alternative, both fit.

### Trader status
**Trader** — the developer account is an organisation trading as Beebeeb.io. The design README (`design/drive-android/README.md:50`) says: confirm that **Devidee B.V.** is a trader (saved for the whole account on 23 December, not yet per app), with the link to our terms: **https://beebeeb.io/terms**.
Open point for the lead: the app's About page says **Initlabs B.V.**, while the plan (G2) and the design README name **Devidee B.V.** for the Play account and the trader. Confirm which company is the trader in Console before saving; legal entity naming is not chosen here.

### Public account deletion page (blocks review — task 2219)
Play requires a deletion URL that works without signing in (names Beebeeb, the steps, what is deleted, what is kept, retention). It does not exist yet: `https://app.beebeeb.io/settings/delete-account` needs sign-in. Do not submit until that page is live; then put its URL in the Data safety form. Interim contact: https://beebeeb.io/support (and support@beebeeb.io).

### Still to do in Console before the first upload (from `board/briefs/play-console.md`)
- Contact address: support@beebeeb.io; accept the terms of Play App Signing.
- Our own signing key goes in before the first bundle on Guus's word (G3).
- **Automatic protection: turn off** for every app before first upload (chosen 24 December).
- "Accept US export laws" was accepted for this developer account on 24 December.

## Permissions, each with its reason
Source: `native-android/app/src/main/AndroidManifest.xml` plus the merged manifests of `android-kit/account`, `android-kit/kit` and the Google Play billing library.

| Permission | Why in one sentence |
|---|---|
| `INTERNET` | To reach Beebeeb's servers for sign-in, sync, uploads, sharing and plans. |
| `ACCESS_NETWORK_STATE` | To know when the connection comes back, so the offline banner goes away by itself. |
| `USE_BIOMETRIC` | For the app lock and for confirming it is you (password/fingerprint/face) before deleting a backup or your account. |
| `CAMERA` | To scan document pages into an encrypted PDF, take a photo into a folder, and read the QR code of a device that asks to be signed in. |
| `POST_NOTIFICATIONS` | For backup progress, "couldn't back up", security alerts and shared-file updates, asked only at its own step. |
| `FOREGROUND_SERVICE` | For uploads and backups that keep going while the app is not in front. |
| `FOREGROUND_SERVICE_DATA_SYNC` | Same, for the uploads and backups that continue outside the app. |
| `RUN_USER_INITIATED_JOBS` | So an upload the person started finishes on Android 14 and later even if the app leaves the screen. |
| `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | So audio keeps playing when the app goes to the background. |
| `READ_MEDIA_IMAGES` | To back up your photos on Android 13 and newer, asked only when you turn on photo backup. |
| `READ_MEDIA_VIDEO` | To back up your videos on Android 13 and newer, asked only when you turn on photo backup. |
| `READ_MEDIA_VISUAL_USER_SELECTED` | To back up only the photos you picked, on Android 14 and newer when "Selected photos" is chosen. |
| `READ_EXTERNAL_STORAGE` (max Android 12) | The same photo backup permission on Android 12 and older. |
| `ACCESS_MEDIA_LOCATION` | So a photo's backup keeps where it was taken, encrypted on the phone like the photo. |
| `READ_CONTACTS` | To make an encrypted copy of your contacts when you turn contacts backup on. |
| `READ_CALENDAR` | To make an encrypted copy of your calendars and events when you turn calendar backup on. |
| `WRITE_EXTERNAL_STORAGE` (max Android 9) | To save a file from Beebeeb to the phone on Android 9 and older. |
| `com.android.vending.BILLING` (from the Play billing library) | To let you buy a paid plan through Google Play inside the app. |

No location, microphone, health, SMS, call or advertising-ID permission is declared.
