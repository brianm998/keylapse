#!/bin/bash
# Gate B of docs/plans/lightroom-finals.md: one unattended export of 1,000 frames or more with Lightroom Classic, and
# 100 frames with Photoshop to compare the speed. BOTH OPEN ON THE SCREEN, so only the owner runs it.
#
#   ./scripts/lightroom-long.sh FOLDER [--frames N] [--repeat] [--skip-photoshop]
#   ./scripts/lightroom-long.sh FOLDER --rehearse --frames 50     RawTherapee instead; nothing opens
#
# FOLDER needs at least 1,000 raws, or any number with --repeat, and is only read. Quit Lightroom and Photoshop first. Logs, the report (gate-b.md)
# and the video go to build/lightroom-long-*; read the report for personal paths before sharing it.
set -euo pipefail
case "${1:-}" in ""|-h|--help) sed -n 2,10p "$0"; exit 0 ;; esac
[ "$(uname -s)" = Darwin ] || { echo "Requires macOS" >&2; exit 2; }
folder="$(cd "$1" && pwd)"; shift
cd "$(dirname "$0")/.."
. scripts/find-jdk.sh
./gradlew --no-daemon --no-watch-fs -q :cli:installDist
export JAVA_OPTS="${JAVA_OPTS:--Xmx2g}"
status=0
python3 scripts/lightroom_long.py "$folder" --cli "$PWD/cli/build/install/keylapse/bin/keylapse" "$@" || status=$?
case " $* " in *" --rehearse "*) exit "$status" ;; esac
report="$(ls -t build/lightroom-long-*/gate-b.md 2>/dev/null | head -1 || true)"
if [ "$status" != 2 ] && [ -n "$report" ]; then
    printf 'Which dialogs or messages did Lightroom or Photoshop show? (Return for none): '
    read -r answer || true
    printf '\nDialogs or messages seen by the owner: %s\n' "${answer:-none}" >> "$report"
fi
exit "$status"
