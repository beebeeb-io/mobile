#!/usr/bin/env bash
# Fetches what the app builds against into native-ios/.deps (not committed).
# A link or checkout that is already there is left alone. APPLEKIT_REPO / CORE_REPO override the source.
set -euo pipefail
N="$(cd "$(dirname "$0")/.." && pwd)"; D="$N/.deps"; mkdir -p "$D"
REPOS="$(cd "$(git -C "$N" rev-parse --path-format=absolute --git-common-dir)/../.." && pwd)"

fetch() { # <name> <rev file> <override url>
  local dir="$D/$1" url="$3"
  [ -e "$dir" ] && return 0
  if [ -z "$url" ]; then
    url="https://github.com/beebeeb-io/$1.git"
    [ -d "$REPOS/$1/.git" ] && url="$REPOS/$1"
  fi
  rm -rf "$dir.tmp"; git init -q "$dir.tmp"
  git -C "$dir.tmp" fetch -q --depth 1 "$url" "$(cat "$N/$2")"
  git -C "$dir.tmp" checkout -q FETCH_HEAD
  mv "$dir.tmp" "$dir"
}
fetch apple-kit applekit.rev "${APPLEKIT_REPO:-}"
fetch core core.rev "${CORE_REPO:-}"

# expo-sqlite's SQLite copy, the version of ios/Podfile.lock.
if [ ! -f "$D/expo-sqlite/sqlite3.c" ]; then
  T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
  curl -fsSL https://registry.npmjs.org/expo-sqlite/-/expo-sqlite-57.0.2.tgz -o "$T/e.tgz"
  tar -xzf "$T/e.tgz" -C "$T" package/vendor/sqlite3/sqlite3.c package/vendor/sqlite3/sqlite3.h
  (cd "$T/package/vendor/sqlite3" && shasum -a 256 -c - >/dev/null) <<'SUMS'
df16f4f2845488289d416e1d3b928c82ade5256564605b762daf0113fad394c5  sqlite3.c
0d247fd5e5e2fd602f427227bae7bf6349dd3322d6090d9751b21b5b3f51db62  sqlite3.h
SUMS
  mkdir -p "$D/expo-sqlite"
  cp "$T/package/vendor/sqlite3/sqlite3.h" "$T/package/vendor/sqlite3/sqlite3.c" "$D/expo-sqlite/"
fi
