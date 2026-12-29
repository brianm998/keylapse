# Where an imported sequence's project is saved [DESIGN]

Save the project as `sequence.keylapse.json` in `<data dir>/projects/<folder name>-<8 hex digits of the full source path hash>`, checked so it can never be inside the source folder. The hash keeps two folders with the same name apart. The working folder has the same name under the cache dir and holds only what can be made again, plus interrupted exports.

Changed on 2026-12-28: the project used to be in the working folder, where clearing the cache removed the edits, and opening the same folder again replaced it. Now opening a folder that has a project opens that project. A project still in the cache is moved when it is opened. One that cannot be read is reported and left alone.

Recent projects are a text file of `label<TAB>path` lines in the data directory, newest first, at most 10; entries whose project file has gone are not shown.

Sequence metadata (camera, size, times) is not stored in the project: it is read again when a project opens, so the left panel and the source-folder report always match the files on disk. Files that cannot be read are not frames of the project, and are not reported as "new" when the project is reopened.
