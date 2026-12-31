#!/bin/bash
# Exit test (needs GitHub and gh, run by hand): a dry-run dispatch of package.yml on a pushed branch builds all
# three packages, uploads nothing and shows the step markers. Usage: s4890-real.sh <branch>
set -euo pipefail
branch=${1:?branch}
gh workflow run package.yml --ref "$branch" -f version=1.0.0 -f build=1 -f dry_run=true
sleep 10
run=$(gh run list --workflow package.yml --branch "$branch" --limit 1 --json databaseId --jq '.[0].databaseId')
gh run watch "$run" --exit-status
log=$(mktemp); gh run view "$run" --log > "$log"
for m in "check-secrets" linux windows macos; do grep -q "::release-step $m done" "$log" || { echo "missing marker: $m"; exit 1; }; done
! grep -q "::release-step upload" "$log" || { echo "upload ran on a dry run"; exit 1; }
echo "OK: dry run built all three packages, no upload"
