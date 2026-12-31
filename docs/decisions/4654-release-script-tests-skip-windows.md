# 4654: release-script tests skip Windows

Decision: the fake-gh tests of `scripts/release-mac-local.sh` run on macOS and
Linux only.

Why: the script is the owner's macOS release fallback (it runs `package-mac.sh`
and `gh`); it is not a Windows target. On the windows-2022 runner a bare `bash`
resolves to the WSL stub, so all 8 tests failed (run 53041815290).

Rejected: making the tests portable on Windows (full bash path, path separators,
`as_posix`, python name). It would need several unverified Windows CI rounds for
a script that never runs there.
