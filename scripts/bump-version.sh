#!/bin/bash
# Writes the next version and build number: scripts/bump-version.sh <MAJOR.MINOR.PATCH> <build>
# Changes VERSION and BUILD_NUMBER at the repository root and nothing else. Runs under bash 3.2 and Git Bash.
set -eu
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
fail() { echo "bump-version: $*" >&2; exit 1; }
[ $# -eq 2 ] || fail "usage: bump-version.sh <MAJOR.MINOR.PATCH> <build>"
NEW_VERSION=$1
NEW_BUILD=$2
OLD_VERSION=$(tr -d '\r' < "$ROOT/VERSION" | head -n 1)
OLD_BUILD=$(tr -d '\r' < "$ROOT/BUILD_NUMBER" | head -n 1)
printf '%s' "$NEW_VERSION" | grep -Eq '^[1-9][0-9]*\.[0-9]+\.[0-9]+$' || fail "version must be MAJOR.MINOR.PATCH with a major of 1 or more: $NEW_VERSION"
printf '%s' "$NEW_BUILD" | grep -Eq '^[1-9][0-9]*$' || fail "build must be a whole number of 1 or more: $NEW_BUILD"
printf '%s' "$OLD_VERSION" | grep -Eq '^[1-9][0-9]*\.[0-9]+\.[0-9]+$' || fail "VERSION file is malformed: $OLD_VERSION"
printf '%s' "$OLD_BUILD" | grep -Eq '^[1-9][0-9]*$' || fail "BUILD_NUMBER file is malformed: $OLD_BUILD"
# Numeric comparison per component (10# stops a leading zero from reading as octal).
IFS=. read -r n1 n2 n3 <<< "$NEW_VERSION"
IFS=. read -r o1 o2 o3 <<< "$OLD_VERSION"
for pair in "$n1 $o1" "$n2 $o2" "$n3 $o3"; do
    set -- $pair
    if [ $((10#$1)) -gt $((10#$2)) ]; then break; fi
    if [ $((10#$1)) -lt $((10#$2)) ]; then fail "version $NEW_VERSION is below the current $OLD_VERSION"; fi
done
[ $((10#$NEW_BUILD)) -gt $((10#$OLD_BUILD)) ] || fail "build $NEW_BUILD must be above the current $OLD_BUILD"
printf '%s\n' "$NEW_VERSION" > "$ROOT/VERSION"
printf '%s\n' "$NEW_BUILD" > "$ROOT/BUILD_NUMBER"
echo "version $OLD_VERSION -> $NEW_VERSION, build $OLD_BUILD -> $NEW_BUILD"
