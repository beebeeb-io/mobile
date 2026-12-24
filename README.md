<p align="center">
  <a href="https://beebeeb.io"><img src="https://beebeeb.io/assets/beebeeb-icon.png" alt="beebeeb" width="72" height="72" /></a>
</p>
<h1 align="center">beebeeb mobile</h1>
<p align="center">End-to-end encrypted cloud storage. iOS at launch; Android in testing.</p>
<p align="center"><strong>We can't recover your data. Not even if we wanted to.</strong> That's the point.</p>
<p align="center">
  <a href="https://github.com/beebeeb-io/mobile/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/beebeeb-io/mobile/ci.yml?branch=main&label=CI" alt="CI" /></a> &nbsp;
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0-555.svg" alt="License: AGPL-3.0" /></a> &nbsp;
  <img src="https://img.shields.io/badge/platform-iOS%20%C2%B7%20Android%20in%20testing-555.svg" alt="iOS · Android in testing" /> &nbsp;
  <a href="SECURITY.md"><img src="https://img.shields.io/badge/security-policy-555.svg" alt="Security policy" /></a>
</p>
<p align="center"><a href="https://beebeeb.io">Website</a> &nbsp;·&nbsp; <a href="https://beebeeb.io/security">How it works</a> &nbsp;·&nbsp; <a href="SECURITY.md">Report a vulnerability</a></p>
<p align="center"><sub>End-to-end encrypted cloud storage, built in Europe. Operated by Initlabs B.V., Wijchen, Netherlands.</sub></p>

---

<p align="center">
  <img src="marketing/01-files-drive.png" alt="beebeeb mobile — encrypted Drive on iOS" width="280" />
</p>

> **In active development — iOS-first.** Core screens and native encryption (UniFFI bindings to core) are implemented on iOS and Android; the iOS app is in TestFlight testing. **iOS at launch; Android in testing**: Android is in internal testing on Google Play (no public Play listing yet), and an early milestone APK (`v1.0.0-android-m2`) is on the GitHub releases.

The [beebeeb](https://beebeeb.io) mobile app — browse, preview, back up, and share your encrypted files from your phone. All encryption runs natively via UniFFI bindings to [core](https://github.com/beebeeb-io/core) (Swift on iOS, Kotlin on Android), not in JavaScript. The master key never leaves Rust and the keychain; the server only ever sees ciphertext.

## Get the app

Not on the App Store yet — the iOS build is currently **TestFlight only**. Android is in
testing (see the platform table below). [beebeeb.io/download](https://beebeeb.io/download)
is the canonical place to check current availability across every platform; until iOS is
public there, use [app.beebeeb.io](https://app.beebeeb.io) in your phone's browser (or the
[CLI](https://github.com/beebeeb-io/cli) on a computer).

## Features (planned and in progress)

- **File browser** — navigate folders, pinned folders, recent files
- **Photos** — date-grouped grid with camera backup
- **File preview** — images and PDFs rendered natively
- **Sharing** — bottom sheet with link settings and permission controls
- **Biometric lock** — Face ID and fingerprint authentication
- **Offline access** — pinned files available without connectivity
- **Push notifications** — share invitations, sync status, storage alerts

## Tech stack

| Layer | Technology |
|---|---|
| Framework | React Native |
| Platform | Expo (managed workflow) |
| Language | TypeScript |
| Navigation | React Navigation 7 (bottom tabs + native stack) |
| Secure storage | expo-secure-store |
| Crypto | [core](https://github.com/beebeeb-io/core) via UniFFI (native speed, not JS) |
| Package manager | Bun |

## Platform support

| Platform | Minimum version | Launch status |
|---|---|---|
| iOS | 16+ | Live on the App Store |
| Android | 12+ | In testing (Google Play internal testing); native crypto via UniFFI |

## Architecture

```mermaid
graph TD
    RN["React Native<br/>(TypeScript)"]
    EXPO["Expo<br/>Managed workflow"]
    UNIFFI["beebeeb-uniffi<br/>Swift + Kotlin bindings"]
    CORE["core<br/>AES-256-GCM, OPAQUE, HKDF"]
    API["beebeeb API<br/>api.beebeeb.io or localhost:3001"]

    RN --> EXPO
    RN --> UNIFFI
    RN --> API
    UNIFFI --> CORE
```

Encryption runs at native speed through UniFFI-generated bindings. The React Native layer handles UI and API calls; all cryptographic operations are delegated to the Rust core compiled for each platform's architecture.

## Getting started

### Prerequisites

- [Bun](https://bun.sh) (latest)
- [Expo CLI](https://docs.expo.dev/get-started/installation/)
- iOS Simulator (macOS) or Android emulator, or a device with [Expo Go](https://expo.dev/go)
- A beebeeb account on the hosted API at `https://api.beebeeb.io` (the app's default). The beebeeb API server is **not open source**, so there is no public repository to run it from; maintainers also test against an internal local server on `localhost:3001`

### Install and run

```sh
git clone https://github.com/beebeeb-io/mobile.git
cd mobile
bun install
bunx expo start
```

Press `i` for iOS Simulator, `a` for Android emulator, or scan the QR code with Expo Go.

### API environment

The checked-in simulator/dev-client default is `https://api.beebeeb.io` via `app.json` `expo.extra.apiUrl`, so local QA builds target the production API unless `EXPO_PUBLIC_API_URL` is set. The active target is shown in `Settings → About` as `API environment`, with the full URL below it, and is also logged at runtime as `[Beebeeb] API environment: …`.

Target the production API for beta-account QA:

```sh
bunx expo start --dev-client --host localhost --clear
```

Maintainers target an internal local server only when intentionally testing against one:

```sh
EXPO_PUBLIC_API_URL=http://localhost:3001 bunx expo start --dev-client --host localhost --clear
```

For Android emulator local API mode, use `EXPO_PUBLIC_API_URL=http://10.0.2.2:3001`.

### Platform-specific commands

```sh
bunx expo start --ios       # iOS Simulator
bunx expo start --android   # Android emulator
```

### iOS builds

iOS builds run locally on macOS (free on Apple Silicon — see `CLAUDE.md`):

```sh
eas build --platform ios --profile production --local --output ./build/beebeeb.ipa
eas submit --platform ios --path ./build/beebeeb.ipa
```

## Project structure

```
src/
  App.tsx               Root component, navigation setup
  api.ts                API client (same endpoints as web)
  theme.ts              Design tokens (RGB, converted from web's OKLCH)
  screens/
    FilesScreen.tsx      Files tab — pinned folders, recent files
    SharedScreen.tsx     Shared tab — files shared with you
    PhotosScreen.tsx     Photos tab — date grid, auto-backup
    SettingsScreen.tsx   Settings tab — security, backup, config
    PreviewScreen.tsx    File preview — PDF, images, with actions
```

## Current status

| Area | Status |
|---|---|
| Navigation and screens | Done |
| Design tokens and theming | Done |
| API client | Done |
| UniFFI crypto integration | In progress |
| Camera backup | In progress |
| Share extension | Planned |
| Offline mode | Planned |
| Android platform | In testing, not on the public Play Store yet; the share-extension hand-off (`consumePendingShare`) is iOS-only |

## Security

Found a vulnerability? Email **security@beebeeb.io** — see [SECURITY.md](SECURITY.md).

## Part of beebeeb

End-to-end encrypted, zero-knowledge cloud storage — made in Europe.
[core](https://github.com/beebeeb-io/core) · [cli](https://github.com/beebeeb-io/cli) · [web](https://github.com/beebeeb-io/web) · [mobile](https://github.com/beebeeb-io/mobile) · [desktop](https://github.com/beebeeb-io/desktop) · [website](https://beebeeb.io)

## License

[AGPL-3.0-or-later](LICENSE) — © Initlabs B.V. (KvK 95157565), Wijchen, Netherlands.
