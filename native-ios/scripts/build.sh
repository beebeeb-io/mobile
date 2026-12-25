#!/usr/bin/env bash
# build.sh core | live | live-check <Folder> | sim | device | test
# core        Rust core for simulator and device, and its Swift bindings into Vendor/Core
# live        the DriveLive library through Xcode
# live-check  types of the whole DriveLive module, no code generation: the errors of Live/<Folder>/ and a count of the rest
# sim/device  the app (device: Release, unsigned unless SIGN=1)          test  the app's tests (SIM=<simulator name>)
# API_BASE=http://localhost:3121 overrides the server address of a build.
set -euo pipefail
N="$(cd "$(dirname "$0")/.." && pwd)"; cd "$N"
XB=.build/xcode
SLOT="$(cd "$(git rev-parse --path-format=absolute --git-common-dir)/../../.." && pwd)/scripts/coord/build-slot.sh"
queue() { if [ -x "$SLOT" ]; then "$SLOT" -n 1 -- "$@"; else "$@"; fi; }

core() {
  ./scripts/deps.sh
  local src target out=Vendor/Core t
  src="$(cd -P .deps/core && pwd)"
  target="$N/.deps/core-target"
  [ -L .deps/core ] && target="$HOME/code/bb-targets/dio-core"
  export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$target}" IPHONEOS_DEPLOYMENT_TARGET=16.0 CARGO_BUILD_JOBS="${CARGO_BUILD_JOBS:-4}"
  for t in aarch64-apple-ios-sim:sim aarch64-apple-ios:ios; do
    (cd "$src" && queue cargo build --locked --release -p beebeeb-uniffi --features legacy-bindings --target "${t%:*}")
    mkdir -p "$out/lib/${t#*:}"
    ln -sfn "$CARGO_TARGET_DIR/${t%:*}/release/libbeebeeb_uniffi.a" "$out/lib/${t#*:}/libbeebeeb_uniffi.a"
  done
  local lib="$CARGO_TARGET_DIR/aarch64-apple-ios-sim/release/libbeebeeb_uniffi.a"
  if [ ! -f "$out/beebeeb_uniffi.swift" ] || [ "$lib" -nt "$out/beebeeb_uniffi.swift" ]; then
    local tmp; tmp="$(mktemp -d)"
    (cd "$src" && queue cargo run --locked --release -p beebeeb-uniffi --features legacy-bindings,cli --bin uniffi-bindgen -- \
      generate --library "$lib" --language swift --out-dir "$tmp")
    mkdir -p "$out/include"
    cp "$tmp/beebeeb_uniffi.swift" "$out/"
    cp "$tmp/beebeeb_uniffiFFI.h" "$out/include/"
    cp "$tmp/beebeeb_uniffiFFI.modulemap" "$out/include/module.modulemap"
    rm -rf "$tmp"
  fi
}

xcb() { # <scheme> <destination> <args...>: generates the project and builds it, both in the queue
  local scheme="$1" dest="$2"; shift 2
  ./scripts/deps.sh
  mkdir -p project
  # What Settings > About shows.
  local corev
  corev="$(sed -n 's/^version = "\(.*\)"/\1/p' .deps/core/Cargo.toml | head -1) ($(git -C .deps/core/ rev-parse --short HEAD))"
  queue bash -c 'xcodegen generate --quiet --spec project.yml --project project --project-root project && exec xcodebuild "$@"' xcb \
    -quiet -project project/Drive.xcodeproj -scheme "$scheme" -destination "$dest" -derivedDataPath "$XB" \
    ARCHS=arm64 ${API_BASE:+BB_API_BASE="$API_BASE"} BB_CORE_VERSION="$corev" "$@"
}

live_check() {
  local folder="${1:?usage: build.sh live-check <Folder>}" work=.build/live-check
  local products="$XB/Build/Products/Debug-iphonesimulator" maps="$XB/Build/Intermediates.noindex/GeneratedModuleMaps-iphonesimulator"
  [ -d "Live/$folder" ] || { echo "no such folder: Live/$folder" >&2; exit 64; }
  [ -f Vendor/Core/beebeeb_uniffi.swift ] || { echo "run build.sh core first" >&2; exit 2; }
  mkdir -p "$work"

  # The package modules are built once, through Xcode, and again only when their sources change.
  stale() { [ ! -f "$work/deps.stamp" ] || [ -n "$(find Core Package.swift project.yml .deps/apple-kit/Sources .deps/apple-kit/Package.swift -newer "$work/deps.stamp" 2>/dev/null | head -1)" ]; }
  if stale; then
    until mkdir "$work/lock" 2>/dev/null; do sleep 3; done
    trap 'rmdir "$N/.build/live-check/lock" 2>/dev/null' EXIT
    if stale; then
      touch "$work/stamp.new"
      # DriveLive builds after its dependencies, so its own errors do not matter here.
      xcb DriveLive 'generic/platform=iOS Simulator' build >"$work/deps.log" 2>&1 || true
      if [ -d "$products/DriveCore.swiftmodule" ] && ! grep -qE '(/Core/|/apple-kit/).*: error:' "$work/deps.log"; then
        mv "$work/stamp.new" "$work/deps.stamp"
      else
        grep -E 'error:' "$work/deps.log" | sort -u | head -30 || true
        # A failure without an "error:" line is shown by the end of the log.
        grep -q 'error:' "$work/deps.log" || tail -30 "$work/deps.log"
        echo "live-check: the packages do not build, see $N/$work/deps.log"; exit 2
      fi
    fi
    rmdir "$work/lock"; trap - EXIT
  fi

  local files=() flags=() f m rc=0
  while IFS= read -r f; do files+=("$f"); done < <(
    find "$N/Live" -name '*.swift'
    grep -rLE '^import (ExpoModulesCore|VisionCamera)' --include='*.swift' --exclude=beebeeb_uniffi.swift "$N/../modules/beebeeb-crypto/ios")
  for m in "$maps"/*.modulemap; do [ -f "$m" ] && flags+=(-Xcc "-fmodule-map-file=$N/$m"); done
  for m in "$XB"/SourcePackages/checkouts/*/include "$XB"/SourcePackages/checkouts/*/*/include; do [ -d "$m" ] && flags+=(-Xcc "-I$N/$m"); done
  swiftc -typecheck -enable-batch-mode -j 6 -swift-version 5 -parse-as-library -module-name DriveLive -D DEBUG \
    -target arm64-apple-ios26.2-simulator -sdk "$(xcrun --sdk iphonesimulator --show-sdk-path)" \
    -module-cache-path "$work/modules" -I "$products" -F "$products/PackageFrameworks" \
    -I Vendor/Core/include -I Vendor/ManifestSQLite "${flags[@]}" \
    "$N/Vendor/Core/beebeeb_uniffi.swift" "${files[@]}" >"$work/$folder.log" 2>&1 || rc=$?

  local errors here
  errors="$(grep -E '(^|: )(fatal )?error: ' "$work/$folder.log" | sort -u || true)"
  here="$(printf '%s\n' "$errors" | grep -F "$N/Live/$folder/" || true)"
  [ -n "$here" ] && printf '%s\n' "${here//$N\//}"
  if [ "$rc" -ne 0 ] && [ -z "$errors" ]; then tail -20 "$work/$folder.log"; exit 2; fi
  # A module that does not load stops everything, so it is shown wherever it is.
  printf '%s\n' "$errors" | grep -E '^(<unknown>:0: )?(fatal )?error: |no such module|missing required module|could not build' || true
  echo "errors elsewhere: $(printf '%s\n' "$errors" | grep -v -F "$N/Live/$folder/" | grep -c . || true)"
  [ -z "$here" ]
}

case "${1:-}" in
  core) core ;;
  live) xcb DriveLive 'generic/platform=iOS Simulator' build ;;
  live-check) live_check "${2:-}" ;;
  sim) xcb Drive 'generic/platform=iOS Simulator' build ;;
  device)
    if [ "${SIGN:-}" = 1 ]; then xcb Drive 'generic/platform=iOS' -configuration Release build
    else xcb Drive 'generic/platform=iOS' -configuration Release CODE_SIGNING_ALLOWED=NO build; fi ;;
  test) xcb Drive "platform=iOS Simulator,name=${SIM:-iPhone 17}" test ;;
  *) sed -n '2,7p' "$0"; exit 64 ;;
esac
