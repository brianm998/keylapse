#!/bin/bash
# Build and test Keylapse with JDK 21. On a Mac it must be an Apple silicon build.
# On Windows, run this from Git Bash.
# Extra arguments go to Gradle. KEYLAPSE_JAVA_HOME overrides the JDK search.
set -euo pipefail
cd "$(dirname "$0")/.."

# A JDK's "release" file states its version and architecture.
# On Windows, JAVA_HOME looks like D:\a\_temp\jdk; Git Bash needs /d/a/_temp/jdk.
usable() {
    local dir="$1"
    [ -n "$dir" ] || return 1
    if command -v cygpath >/dev/null 2>&1; then
        dir="$(cygpath -u "$dir" 2>/dev/null || printf '%s' "$dir")"
    fi
    { [ -x "$dir/bin/java" ] || [ -x "$dir/bin/java.exe" ]; } && [ -f "$dir/release" ] &&
        grep -q '^JAVA_VERSION="21[."]' "$dir/release" &&
        { [ "$(uname -s)" != Darwin ] || grep -q '^OS_ARCH="aarch64"' "$dir/release"; }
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
exec ./gradlew check "$@"
