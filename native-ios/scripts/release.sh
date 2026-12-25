#!/usr/bin/env bash
# release.sh archive | export | upload     the app for TestFlight and the App Store; version and build stand in project.yml
# export signs with the team's distribution certificate and the App Store profiles named in ExportOptions.plist, which must be on
# this Mac; upload only with BB_IOS_UPLOAD_OK=1.
# ASC_KEY_ID, ASC_ISSUER_ID and ASC_KEY_PATH name the App Store Connect key; its value is never printed.
set -euo pipefail
N="$(cd "$(dirname "$0")/.." && pwd)"; cd "$N"
OUT=.build/release; ARCHIVE="$OUT/Drive.xcarchive"; mkdir -p "$OUT"
key=(-allowProvisioningUpdates -authenticationKeyPath "${ASC_KEY_PATH:?}" -authenticationKeyID "${ASC_KEY_ID:?}" -authenticationKeyIssuerID "${ASC_ISSUER_ID:?}")
logged() { local log="$OUT/$1.log"; shift; "$@" >"$log" 2>&1 || { grep -E 'error:|FAILED' "$log" | sort -u | cut -c1-300 | head -30 >&2; echo "failed, see $log" >&2; exit 1; }; }
case "${1:-}" in
  archive)
    [ -z "$(git status --porcelain --untracked-files=no)" ] || { echo "commit first: a build belongs to one commit" >&2; exit 1; }
    ./scripts/deps.sh; mkdir -p project; rm -rf "$ARCHIVE"
    corev="$(sed -n 's/^version = "\(.*\)"/\1/p' .deps/core/Cargo.toml | head -1) ($(git -C .deps/core/ rev-parse --short HEAD))"
    logged xcodegen xcodegen generate --quiet --spec project.yml --project project --project-root project
    logged archive xcodebuild archive -project project/Drive.xcodeproj -scheme Drive -configuration Release -destination 'generic/platform=iOS' \
      -archivePath "$ARCHIVE" -derivedDataPath .build/xcode-release ARCHS=arm64 BB_CHECKOUTS="$N/.build/xcode-release/SourcePackages/checkouts" BB_CORE_VERSION="$corev" DEBUG_INFORMATION_FORMAT=dwarf-with-dsym "${key[@]}"
    /usr/libexec/PlistBuddy -c 'Print :ApplicationProperties' "$ARCHIVE/Info.plist"; git rev-parse HEAD ;;
  export)
    rm -rf "$OUT/export"
    logged export xcodebuild -exportArchive -archivePath "$ARCHIVE" -exportPath "$OUT/export" -exportOptionsPlist ExportOptions.plist
    ls -la "$OUT"/export/*.ipa ;;
  upload)
    [ "${BB_IOS_UPLOAD_OK:-}" = 1 ] || { echo "upload refused: needs BB_IOS_UPLOAD_OK=1" >&2; exit 1; }
    # altool can exit 0 on a refused upload: only its own verdict counts.
    xcrun altool --upload-app -f "$OUT"/export/*.ipa -t ios --api-key "$ASC_KEY_ID" --api-issuer "$ASC_ISSUER_ID" --p8-file-path "$ASC_KEY_PATH" >"$OUT/upload.log" 2>&1 || true
    grep -q 'UPLOAD SUCCEEDED' "$OUT/upload.log" && ! grep -q 'UPLOAD FAILED' "$OUT/upload.log" && echo uploaded || { grep -iE 'error|FAILED' "$OUT/upload.log" | head -20 >&2; exit 1; } ;;
  *) sed -n '2,5p' "$0"; exit 64 ;;
esac
