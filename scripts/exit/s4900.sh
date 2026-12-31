#!/usr/bin/env bash
# Owner or MASON runs this: the release dry run must show the plan and change nothing.
set -euo pipefail
cd "$(dirname "$0")/../.."
version=$(tr -d '[:space:]' < VERSION)
build=$(tr -d '[:space:]' < BUILD_NUMBER)
mason release version keylapse --json > /dev/null
out=$(mason release start keylapse --dry-run 2>&1) || { echo "$out"; echo "FAIL: dry run refused"; exit 1; }
echo "$out"
echo "$out" | grep -q "$version" || { echo "FAIL: version $version not shown"; exit 1; }
if echo "$out" | grep -Eiq 'created (the )?(tag|draft)|uploaded|pushed tag'; then
  echo "FAIL: the dry run did something"; exit 1
fi
if [ -n "$(git ls-remote --tags origin "v${version}-${build}" 2>/dev/null)" ]; then
  echo "FAIL: tag v${version}-${build} exists"; exit 1
fi
echo "OK: dry run plan shown, nothing created"
