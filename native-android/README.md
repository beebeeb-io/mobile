# Beebeeb Drive for Android

Kotlin and Compose on our `android-kit`. End-to-end encrypted storage, backed up and synced between phones and computers.

| Folder or file | What |
|---|---|
| `settings.gradle.kts` | takes `android-kit` in as a build of its own, and passes on the folder with core |
| `app/build.gradle.kts` | the app id `io.beebeeb.app`, the three build types, and the libraries of the app |
| `gradle/libs.versions.toml` | every version, in one place |
| `gradle.properties` | names the folder with core (`build/core-src`) and the kit (`../../android-kit`) |
| `CORE_REV` | the revision of core the app is built with |
| `KIT_REV` | the revision of `android-kit` (branch `drive-parts-main`) the app is built with |
| `scripts/build-android-core.sh` | fetches core at `CORE_REV` and builds the native library and the Kotlin functions |
| `app/src/main/AndroidManifest.xml` | the app, its launcher and the account links |
| `app/src/main/kotlin/io/beebeeb/drive/` | the app's Kotlin |
| `app/src/main/res/values/strings_<area>.xml` | the texts, one file per area |
| `app/src/main/res/xml/` | backup rules and the network rule |

- **One native library.** Core's build gives one library with core's functions, and `beebeeb.core.dir` points at that output. The kit compiles the bindings; adding them here too gives every class twice.
- **Permissions come with the piece that needs them.** The account package brings `INTERNET`, `ACCESS_NETWORK_STATE`, `USE_BIOMETRIC` and `CAMERA`.
- **No data in Android's backup** (`res/xml/data_extraction_rules.xml`, `backup_rules.xml`). Files move through sync, or through an export the person makes.
- **Three build types:** `debug`, `trial` (the release build beside the real app, another server, the debug key) and `release` (`io.beebeeb.app`). All three can be on one phone.
- **Links:** `https://app.beebeeb.io` with `autoVerify` for the account pages, and `beebeeb-drive://signin` back from the browser.
- **Signing:** release signs from `keystore.properties` beside `settings.gradle.kts` when it exists; the file and the key are never in this repository.
- **Building:** the Gradle wrapper is in this folder (Gradle 9.9.4): `./gradlew :app:assembleDebug`. It needs JDK 21, Android SDK platform 37.1, NDK 28.2.13676358, Rust and `cargo-ndk`, and `android-kit` checked out beside the repository. Run `scripts/build-android-core.sh` first, and check out `android-kit` at the revision in `KIT_REV`.
