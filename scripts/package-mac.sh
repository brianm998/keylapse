#!/bin/bash
# Builds the Apple silicon Keylapse .dmg. Run on an Apple silicon Mac with JDK 21.
#
#   ./scripts/package-mac.sh                      unsigned test build (the name says so)
#   KEYLAPSE_SIGN_IDENTITY="Developer ID Application: Name (TEAMID)" ./scripts/package-mac.sh
#                                                 signed with the hardened runtime
#   ... KEYLAPSE_NOTARIZE=1 KEYLAPSE_NOTARY_PROFILE=<profile> ./scripts/package-mac.sh
#                                                 also notarizes (sends the build to Apple) and staples
#
#   ... KEYLAPSE_NOTARIZE=1 KEYLAPSE_NOTARY_KEY=<AuthKey.p8> KEYLAPSE_NOTARY_KEY_ID=<id> KEYLAPSE_NOTARY_ISSUER=<uuid> ./scripts/package-mac.sh
#                                                 the same with an App Store Connect API key (CI) instead of a profile
#
# Credentials stay in the keychain: create the profile once with
#   xcrun notarytool store-credentials <profile>
# Nothing secret is read from, or written to, the repository or the log.
set -euo pipefail
cd "$(dirname "$0")/.."
[ "$(uname -s)" = Darwin ] && [ "$(sysctl -n hw.optional.arm64 2>/dev/null)" = 1 ] || { echo "Needs an Apple silicon Mac." >&2; exit 1; }
source scripts/find-jdk.sh
ENT=packaging/macos/entitlements.plist
VERSION=$(tr -d '\r' < VERSION | head -n 1)
BUILD=$(tr -d '\r' < BUILD_NUMBER | head -n 1)
IDENTITY="${KEYLAPSE_SIGN_IDENTITY:-}"
if [ -n "$IDENTITY" ]; then NAME="Keylapse-$VERSION-$BUILD-arm64.dmg"; else NAME="Keylapse-$VERSION-$BUILD-arm64-UNSIGNED-test.dmg"; fi
if [ -z "$IDENTITY" ] && [ "${KEYLAPSE_NOTARIZE:-}" = 1 ]; then
    echo "KEYLAPSE_NOTARIZE needs KEYLAPSE_SIGN_IDENTITY." >&2; exit 1
fi

GRADLE_OPTS_EXTRA=()
case "$JAVA_HOME" in
    /opt/homebrew/*)
        echo "Warning: Homebrew's JDK may package badly; prefer Temurin or Corretto 21 for a release." >&2
        GRADLE_OPTS_EXTRA=(-Pcompose.desktop.packaging.checkJdkVendor=false) ;;
esac
./gradlew --no-daemon ${GRADLE_OPTS_EXTRA[@]+"${GRADLE_OPTS_EXTRA[@]}"} ${KEYLAPSE_GRADLE_ARGS:-} -Pkeylapse.build="$BUILD" :app:createDistributable
APP=$(ls -d app/build/compose/binaries/main/app/Keylapse.app)
OUT=build/mac-release
rm -rf "$OUT"; mkdir -p "$OUT"

is_macho() { file -b "$1" | grep -q 'Mach-O'; }

# 1. No Intel-only program may be inside.
bad=0
while IFS= read -r -d '' f; do
    is_macho "$f" || continue
    # Apple's lipo by path: an old MacPorts one has no -archs option.
    archs=$(/usr/bin/lipo -archs "$f" 2>/dev/null || true)
    case " $archs " in *" arm64 "*) ;; *) echo "Not Apple silicon: $f ($archs)" >&2; bad=1 ;; esac
done < <(find "$APP" -type f -print0)
[ "$bad" = 0 ] || exit 1

# 2. Sign every program and library, innermost first, with the hardened runtime.
#    Compose signs what it knows; this pass also covers FFmpeg, ExifTool and Perl.
if [ -n "$IDENTITY" ]; then
    KC=()
    [ -n "${KEYLAPSE_SIGN_KEYCHAIN:-}" ] && KC=(--keychain "$KEYLAPSE_SIGN_KEYCHAIN")
    sign() { codesign --force --timestamp --options runtime --entitlements "$ENT" --sign "$IDENTITY" ${KC[@]+"${KC[@]}"} "$1"; }
    # Deepest paths first, so nested code is signed before what contains it.
    find "$APP" -type f | awk '{ n = gsub("/", "/"); print n "\t" $0 }' | sort -rn | cut -f2- |
        while IFS= read -r f; do
            if is_macho "$f"; then sign "$f"; fi
        done
    sign "$APP"
    codesign --verify --deep --strict --verbose=2 "$APP"
else
    # Apple silicon needs some signature to run at all; an ad-hoc one makes no identity claim.
    codesign --force --deep --entitlements "$ENT" --sign - "$APP"
fi

# 3. Check the hardened runtime flag on every program.
if [ -n "$IDENTITY" ]; then
    while IFS= read -r -d '' f; do
        is_macho "$f" || continue
        codesign -d --verbose=2 "$f" 2>&1 | grep -q 'flags=.*runtime' || { echo "No hardened runtime: $f" >&2; exit 1; }
    done < <(find "$APP" -type f -print0)
fi
codesign -d --entitlements - "$APP" 2>/dev/null | grep -q 'com.apple.security.automation.apple-events' ||
    { echo "Apple-events entitlement missing." >&2; exit 1; }
grep -q NSAppleEventsUsageDescription "$APP/Contents/Info.plist" || { echo "NSAppleEventsUsageDescription missing." >&2; exit 1; }
[ "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$APP/Contents/Info.plist")" = io.github.brianm998.keylapse ] ||
    { echo "Wrong bundle ID." >&2; exit 1; }

# 4. Disk image.
STAGE=$(mktemp -d)
trap 'rm -rf "$STAGE"' EXIT
cp -R "$APP" "$STAGE/"
ln -s /Applications "$STAGE/Applications"
hdiutil create -volname Keylapse -srcfolder "$STAGE" -ov -format UDZO "$OUT/$NAME" >/dev/null
[ -n "$IDENTITY" ] && codesign --force --timestamp --sign "$IDENTITY" ${KC[@]+"${KC[@]}"} "$OUT/$NAME"

# 5. Notarize and staple, only when asked.
if [ "${KEYLAPSE_NOTARIZE:-}" = 1 ]; then
    if [ -n "${KEYLAPSE_NOTARY_KEY:-}" ]; then
        : "${KEYLAPSE_NOTARY_KEY_ID:?Set KEYLAPSE_NOTARY_KEY_ID with KEYLAPSE_NOTARY_KEY}"
        : "${KEYLAPSE_NOTARY_ISSUER:?Set KEYLAPSE_NOTARY_ISSUER with KEYLAPSE_NOTARY_KEY}"
        xcrun notarytool submit "$OUT/$NAME" --key "$KEYLAPSE_NOTARY_KEY" --key-id "$KEYLAPSE_NOTARY_KEY_ID" --issuer "$KEYLAPSE_NOTARY_ISSUER" --wait
    else
        : "${KEYLAPSE_NOTARY_PROFILE:?Set KEYLAPSE_NOTARY_PROFILE to a notarytool keychain profile, or KEYLAPSE_NOTARY_KEY}"
        xcrun notarytool submit "$OUT/$NAME" --keychain-profile "$KEYLAPSE_NOTARY_PROFILE" --wait
    fi
    xcrun stapler staple "$OUT/$NAME"
    xcrun stapler validate "$OUT/$NAME"
    MNT=$(mktemp -d)
    hdiutil attach "$OUT/$NAME" -mountpoint "$MNT" -nobrowse -readonly >/dev/null
    spctl --assess --type execute --verbose=2 "$MNT/Keylapse.app"; rc=$?
    hdiutil detach "$MNT" >/dev/null
    [ "$rc" = 0 ] || exit 1
fi

# Never trust the exit code: the image must exist and open.
[ -s "$OUT/$NAME" ] && hdiutil verify "$OUT/$NAME" >/dev/null
echo "Built $OUT/$NAME ($(du -h "$OUT/$NAME" | cut -f1))"
[ -n "$IDENTITY" ] || echo "UNSIGNED test build: macOS will block it on other Macs."
