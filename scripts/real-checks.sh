#!/bin/bash
# Milestone 2 acceptance on the coordinator Mac: real DNG Converter, RawTherapee and (opt-in) Photoshop runs.
# Writes docs/results/milestone-2.md. Needs JDK 21 (Apple silicon on a Mac), ExifTool, FFmpeg and a folder of raws.
#
#   ./scripts/real-checks.sh                 DNG Converter, RawTherapee and the unit suite; Photoshop is left alone
#   ./scripts/real-checks.sh --photoshop     also drives Photoshop. IT APPEARS ON THE SCREEN: run it when that is fine
#   ./scripts/real-checks.sh --refused       only the "automation refused" check. First remove the terminal's
#                                            permission: System Settings > Privacy & Security > Automation
#   --skip-unit    do not run ./scripts/test.sh first (its rows are then "not run")
#   --fresh        forget results from earlier runs before starting
#
# The raws folder is KEYLAPSE_TEST_SEQUENCE, or the one line in ~/.config/keylapse/test-sequence. It is only read.
# Nothing here writes the folder's path anywhere in the repository; the report hides it.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here/.."

photoshop=0 refused=0 unit=1 fresh=0
for arg in "$@"; do
    case "$arg" in
        --photoshop) photoshop=1 ;;
        --refused) refused=1 ;;
        --skip-unit) unit=0 ;;
        --fresh) fresh=1 ;;
        -h|--help) sed -n 2,13p "$0"; exit 0 ;;
        *) echo "Unknown option: $arg" >&2; exit 2 ;;
    esac
done

if [ -z "${KEYLAPSE_TEST_SEQUENCE:-}" ] && [ -f "$HOME/.config/keylapse/test-sequence" ]; then
    KEYLAPSE_TEST_SEQUENCE="$(head -n 1 "$HOME/.config/keylapse/test-sequence")"
fi
if [ -z "${KEYLAPSE_TEST_SEQUENCE:-}" ]; then
    echo "Set KEYLAPSE_TEST_SEQUENCE, or put the folder of raws on one line in ~/.config/keylapse/test-sequence." >&2
    exit 2
fi
if [ ! -d "$KEYLAPSE_TEST_SEQUENCE" ]; then
    echo "The test sequence is not a folder." >&2
    exit 2
fi
export KEYLAPSE_TEST_SEQUENCE

# shellcheck source=find-jdk.sh
. "$here/find-jdk.sh"

state="cli/build/milestone2"
[ "$fresh" = 1 ] && rm -rf "$state"

unit_result=""
if [ "$unit" = 1 ] && [ "$refused" = 0 ]; then
    if ./scripts/test.sh; then unit_result=passed; else unit_result=failed; fi
fi
export KEYLAPSE_UNIT_SUITE="$unit_result"
export KEYLAPSE_M2_PHOTOSHOP="$photoshop"
export KEYLAPSE_M2_REFUSED="$refused"
if [ "$photoshop" = 1 ]; then
    echo "Photoshop will open on this Mac's screen for the next several minutes. Do not quit it."
fi

status=0
./gradlew :cli:milestone2Real || status=$?

mkdir -p docs/results
if [ -f "$state/milestone-2.md" ]; then
    cp "$state/milestone-2.md" docs/results/milestone-2.md
    echo "Report written to docs/results/milestone-2.md. Read it for personal paths before committing."
fi
exit "$status"
