# 4370: Debug behaviours setting and github.env

**Decision [DESIGN].**

- Debug behaviours is off by default, for new and existing users. The first-time notice is remembered by `noticeShown` in `settings.json`, so turning the option off and on again does not repeat it.
- The key is stored only in `~/.config/keylapse/github.env` as `GITHUB_TOKEN=…`, never in `settings.json`, the project or logs. The file and its temp file are owner-only (0600, or an owner-only access list on Windows).
- Saving replaces only the key line; other lines are kept in order.
- The Settings item is in the File menu, because Compose Desktop 1.8 has no app-menu hook here.
