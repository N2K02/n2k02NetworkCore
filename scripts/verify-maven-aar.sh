#!/usr/bin/env bash
# Read the exact staged Maven AAR back through the package service. Its GET
# may redirect to object storage. Do not forward registry credentials there.
set -euo pipefail
aar="${1:?local AAR required}"
url="${2:?HTTPS package URL required}"
test -s "$aar"
case "$url" in
    https://maven.pkg.github.com/N2K02/n2k02NetworkCore/*) ;;
    *) echo "Unexpected package origin" >&2; exit 1 ;;
esac
remote="$(mktemp)"
trap 'rm -f "$remote"' EXIT
status="$(curl --fail --silent --show-error --location --max-redirs 5 \
    --proto '=https' --proto-redir '=https' --retry 3 --retry-all-errors \
    --connect-timeout 15 --max-time 120 \
    --user "${GITHUB_ACTOR:?}:${GITHUB_TOKEN:?}" \
    --output "$remote" --write-out '%{http_code}' "$url")"
if [[ "$status" != 200 ]]; then
    echo "Unexpected final package HTTP status: $status" >&2
    exit 1
fi
cmp "$aar" "$remote"
