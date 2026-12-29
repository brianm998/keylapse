# 4361: one record per engine in the project file (schema 5)

**Decision [DESIGN].** Each engine id has its own record in the project: version, base values, keyframes, deflicker offsets and analysis (D16 in `STARTUP.md`).

- Why: schema 4 shared base, deflicker and analysis between engines, so offsets measured on RawTherapee were still applied after switching to Adobe.
- Migration from 4: the shared values go to the engine that was active; the other engines keep their keyframes with unknown version, no deflicker and default base. An unknown version takes the installed one when the engine becomes active.
- Edits, deflicker runs and stale marking touch the active engine only. Switching back brings back that engine's own result, not marked stale; a changed installed version shows the existing version notice.
- Copying shared values between engines is only a starting point; matching looks is out of scope.
