#!/bin/bash
# Coordinator Mac only. Private logs and samples stay under build/endurance-*.
set -euo pipefail
cd "$(dirname "$0")/.."
[ "$(uname -s)" = Darwin ] || { echo "Requires macOS for libproc sampling" >&2; exit 2; }
if [ -z "${KEYLAPSE_TEST_SEQUENCE:-}" ]; then
    KEYLAPSE_TEST_SEQUENCE=$(head -n 1 "$HOME/.config/keylapse/test-sequence")
fi
export KEYLAPSE_TEST_SEQUENCE
[ -d "$KEYLAPSE_TEST_SEQUENCE" ] || { echo "Missing sequence" >&2; exit 2; }
. scripts/find-jdk.sh
if [ -z "${KEYLAPSE_CLI:-}" ]; then
    ./gradlew --offline :cli:installDist
    KEYLAPSE_CLI="$PWD/cli/build/install/keylapse/bin/keylapse"
fi
export JAVA_OPTS="${JAVA_OPTS:--Xmx2g}"
exec python3 scripts/endurance.py "$KEYLAPSE_CLI"
