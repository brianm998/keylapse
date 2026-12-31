#!/bin/bash
# Local macOS fallback for a release: builds the signed, notarized dmg on this Apple silicon Mac
# and adds it to the existing DRAFT of <tag>. Use it only when GitHub's macOS runner is down.
#
#   KEYLAPSE_SIGN_IDENTITY="Developer ID Application: ..." KEYLAPSE_NOTARY_PROFILE=<profile> \
#       ./scripts/release-mac-local.sh <version> <build> <tag>
#
# Never creates, edits or publishes a release. Needs `gh` logged in with upload rights.
set -euo pipefail
cd "$(dirname "$0")/.."
echo "::release-step macos-local start"
trap 'rc=$?; rm -rf "${WORK:-}"; if [ "$rc" = 0 ]; then echo "::release-step macos-local done"; else echo "::release-step macos-local fail"; fi; exit "$rc"' EXIT
die() { echo "release-mac-local: $*" >&2; exit 1; }

[ "$#" = 3 ] || die "usage: $0 <version> <build> <tag>"
VER=$1; BLD=$2; TAG=$3
[[ "$VER" =~ ^[1-9][0-9]*\.[0-9]+\.[0-9]+$ ]] || die "bad version: $VER"
[[ "$BLD" =~ ^[1-9][0-9]*$ ]] || die "bad build: $BLD"
[ "$TAG" = "v$VER-$BLD" ] || die "tag must be v$VER-$BLD, got $TAG"
[ "$(tr -d '\r' < VERSION | head -n 1)" = "$VER" ] || die "VERSION differs from $VER"
[ "$(tr -d '\r' < BUILD_NUMBER | head -n 1)" = "$BLD" ] || die "BUILD_NUMBER differs from $BLD"
[ -n "${KEYLAPSE_SIGN_IDENTITY:-}" ] || die "set KEYLAPSE_SIGN_IDENTITY in the environment"
[ -n "${KEYLAPSE_NOTARY_PROFILE:-}" ] || die "set KEYLAPSE_NOTARY_PROFILE in the environment"

# The draft must exist before the long build and before anything goes to Apple.
[ "$(gh release view "$TAG" --json isDraft --jq .isDraft)" = true ] || die "no draft release for $TAG"

export KEYLAPSE_SIGN_IDENTITY KEYLAPSE_NOTARY_PROFILE
KEYLAPSE_NOTARIZE=1 ./scripts/package-mac.sh
NAME="Keylapse-$VER-$BLD-arm64.dmg"
DMG="build/mac-release/$NAME"
[ -s "$DMG" ] || die "$DMG was not built"
SIZE=$(wc -c < "$DMG" | tr -d ' ')

WORK=$(mktemp -d)
mkdir "$WORK/upload" "$WORK/prior"
cp "$DMG" "$WORK/upload/$NAME"
python3 -B packaging/checksums.py write "$WORK/upload" >/dev/null
python3 -B packaging/checksums.py check "$WORK/upload" >/dev/null

# Keep other packages' lines from an existing SHA256SUMS; replace only the dmg's line.
: > "$WORK/SHA256SUMS"
if gh release view "$TAG" --json assets --jq '.assets[].name' | grep -qx SHA256SUMS; then
    gh release download "$TAG" --pattern SHA256SUMS --dir "$WORK/prior"
    awk -v n="$NAME" 'NF && $2 != n' "$WORK/prior/SHA256SUMS" > "$WORK/SHA256SUMS"
fi
cat "$WORK/upload/SHA256SUMS" >> "$WORK/SHA256SUMS"

UP=(gh release upload "$TAG" "$WORK/upload/$NAME" "$WORK/SHA256SUMS" --clobber)
"${UP[@]}"

LISTED=$(gh release view "$TAG" --json assets --jq '.assets[] | "\(.name) \(.size)"')
printf '%s\n' "$LISTED" | awk -v n="$NAME" -v s="$SIZE" '$1 == n && $2 == s { d = 1 } $1 == "SHA256SUMS" { c = 1 } END { exit !(d && c) }' ||
    die "the draft's asset list lacks $NAME ($SIZE bytes) or SHA256SUMS"
echo "uploaded $NAME ($SIZE bytes)"
