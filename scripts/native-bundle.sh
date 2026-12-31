#!/bin/bash
# The native-tools checks of a Mac (MASON suite `native-bundle`), the same steps as the `native`
# job of .github/workflows/ci.yml, whose macOS leg runs only by hand: the bundling tests, the app image and CLI with bundled tools,
# the relocation and licence check, and the video tests on the bundled FFmpeg.
# Needs cmake, ninja, pkg-config, a JDK 21 for Apple silicon that is not Homebrew's (Compose refuses
# to package with that one) and an Apple silicon Python 3.12 or newer (the runner uses
# 3.13); it installs none of them.
# Output goes under build/ and */build/ of this checkout. Nothing opens a window.
# Prints one `test <name> ... ok|FAILED` line per step and stops at the first failure.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
# find-jdk.sh takes Homebrew's JDK first, so look for another one here.
jdk_value() { sed -n "s/^$2=\"\(.*\)\"$/\1/p" "$1/release" 2>/dev/null; }
packaging_jdk() {
    case "$(jdk_value "$1" JAVA_VERSION)" in 21 | 21.*) ;; *) return 1 ;; esac
    [ "$(jdk_value "$1" OS_ARCH)" = aarch64 ] && [ "$(jdk_value "$1" IMPLEMENTOR)" != Homebrew ] &&
        [ -x "$1/bin/jpackage" ]
}
if [ -z "${KEYLAPSE_JAVA_HOME:-}" ]; then
    for candidate in "${JAVA_HOME:-}" /Library/Java/JavaVirtualMachines/*/Contents/Home \
        "$HOME"/Library/Java/JavaVirtualMachines/*/Contents/Home; do
        if [ -n "$candidate" ] && packaging_jdk "$candidate"; then export KEYLAPSE_JAVA_HOME="$candidate"; break; fi
    done
fi
if ! packaging_jdk "${KEYLAPSE_JAVA_HOME:-}"; then
    echo "native-bundle: no Apple silicon JDK 21 other than Homebrew's (install Temurin 21, or set KEYLAPSE_JAVA_HOME)" >&2
    exit 1
fi
# shellcheck source=find-jdk.sh
. scripts/find-jdk.sh || exit 1

# bundle.py names its target after Python's own processor, so an Intel Python will not do.
usable_python() {
    "$1" -c 'import platform, sys; sys.exit(not (sys.version_info >= (3, 12) and platform.machine() == "arm64"))' >/dev/null 2>&1
}
if [ -z "${KEYLAPSE_PYTHON:-}" ]; then
    for candidate in python3.13 python3; do
        if usable_python "$candidate"; then KEYLAPSE_PYTHON=$candidate; break; fi
    done
fi
if ! usable_python "${KEYLAPSE_PYTHON:-}"; then
    echo "native-bundle: no Apple silicon Python 3.12 or newer (python3.13, python3 or KEYLAPSE_PYTHON)" >&2
    exit 1
fi
export KEYLAPSE_PYTHON
echo "Using Python: $KEYLAPSE_PYTHON $("$KEYLAPSE_PYTHON" -V 2>&1)"
for tool in cmake ninja pkg-config; do
    command -v "$tool" >/dev/null 2>&1 || { echo "native-bundle: $tool is not installed" >&2; exit 1; }
done

# Every JVM gets a cap on heap, metaspace and direct memory, and no window server.
export JAVA_TOOL_OPTIONS="-Xmx2g -XX:MaxMetaspaceSize=768m -XX:MaxDirectMemorySize=512m -Djava.awt.headless=true"

step() {
    local name=$1
    shift
    if "$@"; then
        echo "test $name ... ok"
    else
        echo "test $name ... FAILED"
        exit 1
    fi
}
# The native builds themselves use four jobs each (packaging/ffmpeg.sh, packaging/bundle.py).
gradle() { ./gradlew --no-daemon --max-workers=4 "$@"; }

step bundle_tests "$KEYLAPSE_PYTHON" -B packaging/test_bundle.py
step bundle_build gradle :app:createDistributable :cli:installDist -Pkeylapse.bundleTools
step bundle_smoke "$KEYLAPSE_PYTHON" -B packaging/smoke.py
step bundled_video gradle :video:testBundledVideo

# The default version comes from VERSION and BUILD_NUMBER, and -P overrides it.
version_default() { [ "$(gradle -q :app:keylapseVersion)" = "$(tr -d '\r' < VERSION | head -n 1) $(tr -d '\r' < BUILD_NUMBER | head -n 1)" ]; }
version_override() { [ "$(gradle -q :app:keylapseVersion -Pkeylapse.version=2.3.4 -Pkeylapse.build=9)" = "2.3.4 9" ]; }
step version_default version_default
step version_override version_override
bundle_build_number() {
    [ "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' app/build/compose/binaries/main/app/Keylapse.app/Contents/Info.plist)" = "$(tr -d '\r' < BUILD_NUMBER | head -n 1)" ]
}
step bundle_build_number bundle_build_number
