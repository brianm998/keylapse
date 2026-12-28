#!/bin/bash
# Build and test Keylapse with JDK 21. On a Mac it must be an Apple silicon build.
# On Windows, run this from Git Bash.
# Extra arguments go to Gradle. KEYLAPSE_JAVA_HOME overrides the JDK search.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here/.."

# shellcheck source=find-jdk.sh
. "$here/find-jdk.sh"
exec ./gradlew check "$@"
