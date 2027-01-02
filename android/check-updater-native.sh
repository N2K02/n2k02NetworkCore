#!/usr/bin/env bash
# Verify the updater-only native ABI; never replace the existing full AAR.
set -euo pipefail
if [ "$#" -ne 3 ]; then echo "usage: $0 nm full.so updater-only.so" >&2; exit 2; fi
nm_tool=$1
full=$2
slim=$3
test -s "$full"
test -s "$slim"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
symbols() {
  "$nm_tool" -D --defined-only "$1" | awk '$NF ~ /^Java_dev_n2k02_networkcore_/ {print $NF}' | LC_ALL=C sort
}
symbols "$full" > "$tmp/full"
symbols "$slim" > "$tmp/slim"
for suffix in adaptiveObserveNative adaptiveSelectNative hash reserve updateShareNative validate; do
  printf 'Java_dev_n2k02_networkcore_RustCore_%s\n' "$suffix"
done | LC_ALL=C sort > "$tmp/expected"
diff -u "$tmp/expected" "$tmp/slim"
# Full build retains every updater export, plus the extended operations.
comm -23 "$tmp/expected" "$tmp/full" > "$tmp/missing"
test ! -s "$tmp/missing"
for suffix in plan cache download workers liveBufferNative liveRecoveryNative; do
  grep -Fx "Java_dev_n2k02_networkcore_RustCore_$suffix" "$tmp/full"
done
grep -Fx Java_dev_n2k02_networkcore_ArnePassiveNative_sampleNative "$tmp/full"
test "$(wc -l < "$tmp/full")" -gt "$(wc -l < "$tmp/slim")"
stat -c '%n %s bytes' "$full" "$slim"
