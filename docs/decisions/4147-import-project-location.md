# Where an imported sequence's project is saved [DESIGN]

Save the project as `sequence.keylapse.json` in the sequence's working folder, `<cache dir>/<folder name>-<8 hex digits of the full source path hash>`, made by `WorkingFolder.create` so it can never be inside the source folder. The hash keeps two folders with the same name apart. Recent projects are a text file of `label<TAB>path` lines in the data directory, newest first, at most 10; entries whose project file has gone are not shown.

Sequence metadata (camera, size, times) is not stored in the project: it is read again when a project opens, so the left panel and the source-folder report always match the files on disk. Files that cannot be read are not frames of the project, and are not reported as "new" when the project is reopened.
