#!/bin/bash
# Build and test Keylapse with JDK 21. On a Mac it must be an Apple silicon build.
# On Windows, run this from Git Bash.
# Extra arguments go to Gradle. KEYLAPSE_JAVA_HOME overrides the JDK search.
set -euo pipefail
cd "$(dirname "$0")/.."

# A JDK's "release" file states its version and architecture.
usable() {
    [ -n "$1" ] && [ -x "$1/bin/java" ] && [ -f "$1/release" ] &&
        grep -q '^JAVA_VERSION="21[."]' "$1/release" &&
        { [ "$(uname -s)" != Darwin ] || grep -q '^OS_ARCH="aarch64"' "$1/release"; }
}

if [ -n "${KEYLAPSE_JAVA_HOME:-}" ] && ! usable "$KEYLAPSE_JAVA_HOME"; then
    echo "KEYLAPSE_JAVA_HOME is not a usable JDK 21 (on a Mac it must be Apple silicon): $KEYLAPSE_JAVA_HOME" >&2
    exit 1
fi

found=""
for candidate in \
    "${KEYLAPSE_JAVA_HOME:-}" \
    "${JAVA_HOME:-}" \
    /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
    /Library/Java/JavaVirtualMachines/*/Contents/Home \
    "$HOME"/Library/Java/JavaVirtualMachines/*/Contents/Home \
    /usr/lib/jvm/*
do
    if usable "$candidate"; then
        found="$candidate"
        break
    fi
done

if [ -z "$found" ]; then
    echo "No usable JDK 21 found. Install one, or set JAVA_HOME." >&2
    echo "On a Mac it must be an Apple silicon build: /opt/homebrew/bin/brew install openjdk@21" >&2
    exit 1
fi

export JAVA_HOME="$found"
echo "Using JDK: $JAVA_HOME"
# The wrapper is added with the first module; until then use the installed Gradle.
if [ -x ./gradlew ]; then
    exec ./gradlew check "$@"
elif command -v gradle >/dev/null; then
    exec gradle check "$@"
fi
echo "No Gradle wrapper and no installed Gradle found. Install Gradle first." >&2
exit 1
