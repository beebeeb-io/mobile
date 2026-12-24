#!/usr/bin/env bash
# typecheck.sh <Area|DriveCore|DriveKit|all>: compiles that target (and what it needs) for the iOS simulator. Errors, else OK.
set -uo pipefail
cd "$(dirname "$0")/.."
T=${1:?usage: typecheck.sh <Area|DriveCore|DriveKit|all>}
[ "$T" = Photos ] && T=PhotosArea
[ -f .deps/apple-kit/Package.swift ] || bash scripts/deps.sh >&2 || exit 1

# At most three at once on this Mac.
slot=
while [ -z "$slot" ]; do
  for i in 1 2 3; do
    d=/tmp/dio-typecheck-$i
    if mkdir "$d" 2>/dev/null; then slot=$d; break; fi
    pid=$(cat "$d/pid" 2>/dev/null)
    if [ -n "$pid" ]; then kill -0 "$pid" 2>/dev/null && continue
    else [ -n "$(find "$d" -maxdepth 0 -mmin +1 2>/dev/null)" ] || continue; fi
    mkdir "$d/dead-${pid:-none}" 2>/dev/null && { slot=$d; break; }
  done
  [ -n "$slot" ] || sleep 3
done
echo $$ >"$slot/pid"
trap 'rm -rf "$slot"' EXIT
trap 'exit 130' INT TERM

args=(--triple arm64-apple-ios26.2-simulator --sdk "$(xcrun --sdk iphonesimulator --show-sdk-path)" --scratch-path .build --disable-index-store -Xswiftc -gnone -j 4)
[ "$T" = all ] || args+=(--target "$T")
out=$(swift build "${args[@]}" 2>&1) && { echo OK; exit 0; }
# The compiler colours its output; drop that, then the lines that only repeat the failed command.
out=$(sed $'s/\x1b\\[[0-9;]*m//g' <<<"$out")
grep -E '^(/[^ ]*: )?(fatal )?error:' <<<"$out" | grep -vE '^error: (Swift[A-Za-z]+ |Build failed)' | sed "s#^$PWD/##" | awk '!seen[$0]++' | grep . || tail -30 <<<"$out"
exit 1
