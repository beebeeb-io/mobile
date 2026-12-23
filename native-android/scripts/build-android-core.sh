#!/usr/bin/env bash
# Builds what the Android app needs from https://github.com/beebeeb-io/core: the native library and its functions in Kotlin.
# Both land in build/core-src, where gradle.properties looks for them (beebeeb.core.dir).
#
#   scripts/build-android-core.sh                        core at the revision in CORE_REV
#   BEEBEEB_CORE_SRC=../core scripts/build-android-core.sh   your own checkout; build with -Pbeebeeb.core.dir=<that folder, absolute>
#
# Needs Rust (rustup), cargo-ndk and an Android NDK (ANDROID_NDK_HOME).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

if [ -n "${BEEBEEB_CORE_SRC:-}" ]; then
  SRC="$(cd "$BEEBEEB_CORE_SRC" && pwd)"
else
  SRC="$ROOT/build/core-src"
  REV="$(tr -d '[:space:]' < "$ROOT/CORE_REV")"
  [ -n "$REV" ] || { echo "CORE_REV is empty" >&2; exit 1; }
  if [ ! -d "$SRC/.git" ]; then
    git init -q "$SRC"
    git -C "$SRC" remote add origin "${BEEBEEB_CORE_GIT:-https://github.com/beebeeb-io/core.git}"
  fi
  git -C "$SRC" fetch -q --depth 1 origin "$REV"
  git -C "$SRC" checkout -q --detach --force FETCH_HEAD
fi

echo "core: $(git -C "$SRC" rev-parse HEAD 2>/dev/null || echo unknown) in $SRC"
# The account package keeps the session in the Keystore with two functions that core only gives with its older ones.
(cd "$SRC" && BEEBEEB_LEGACY_BINDINGS=1 bash build-android.sh)

echo "done: $SRC"
