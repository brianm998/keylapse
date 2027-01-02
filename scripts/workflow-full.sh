#!/bin/bash
# Full run of the whole-workflow check (temporary, task 5034).
set -uo pipefail
cd "$(dirname "$0")/.."
unset KEYLAPSE_WORKFLOW_FRAMES
./scripts/real-checks.sh --workflow --skip-unit
status=$?
[ -n "${MASON_SCRIPT_OUT:-}" ] && cp app/build/workflow/whole-workflow.md "$MASON_SCRIPT_OUT/" 2>/dev/null
exit $status
