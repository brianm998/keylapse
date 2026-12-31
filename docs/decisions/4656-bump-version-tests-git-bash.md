# 4656: bump-version tests run under Git Bash on Windows

Decision: on Windows, `packaging/test_version.py` runs `scripts/bump-version.sh` under Git Bash.

Rejected: skipping the tests on Windows (as done for release-mac-local in 4654). The script is shipped and documented for Git Bash, so it should be tested there.

Windows result: [UNTESTED] until CI runs.
