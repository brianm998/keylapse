#!/bin/bash
# Trial of the whole-workflow check on the first 40 photos (temporary, task 5034).
set -uo pipefail
cd "$(dirname "$0")/.."
export KEYLAPSE_WORKFLOW_FRAMES=40
./scripts/real-checks.sh --workflow --skip-unit
status=$?
[ -n "${MASON_SCRIPT_OUT:-}" ] && cp app/build/workflow/whole-workflow.md "$MASON_SCRIPT_OUT/" 2>/dev/null
exit $status
