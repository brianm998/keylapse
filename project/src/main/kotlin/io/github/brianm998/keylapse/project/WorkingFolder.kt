package io.github.brianm998.keylapse.project

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Thrown when a working folder would be unsafe or cannot be made. */
class WorkingFolderException(message: String) : Exception(message)

/** The app-owned folder for one project, with a separate area for each kind of output. */
class WorkingFolder private constructor(val root: Path) {
    val settings: Path = root.resolve("settings")
    val previews: Path = root.resolve("previews")
    val proxies: Path = root.resolve("proxies")
    val finals: Path = root.resolve("finals")
    val segments: Path = root.resolve("segments")
    val logs: Path = root.resolve("logs")

    companion object {
        /**
         * Creates (or reuses) `[baseFolder]/[name]` with its areas. Refuses if the result,
         * after following symbolic links, lies inside [sourceFolder] or is the source folder.
         * Nothing is created before the check passes.
         */
        fun create(baseFolder: Path, name: String, sourceFolder: Path): WorkingFolder {
            require(name.isNotBlank() && !name.contains('/') && !name.contains('\\') && name != "." && name != "..") {
                "working folder name is not a plain name: '$name'"
            }
            val root = baseFolder.toAbsolutePath().resolve(name)
            requireOutside(root, sourceFolder)
            val folder = WorkingFolder(root)
            for (dir in listOf(folder.settings, folder.previews, folder.proxies, folder.finals, folder.segments, folder.logs)) {
                Files.createDirectories(dir)
            }
            return folder
        }

        /** Throws if [folder], after following symbolic links, is [sourceFolder] or lies inside it. Creates nothing. */
        fun requireOutside(folder: Path, sourceFolder: Path) {
            val source = try {
                sourceFolder.toRealPath()
            } catch (e: IOException) {
                throw WorkingFolderException("The source folder cannot be read: $sourceFolder")
            }
            if (realPathAllowingMissing(folder.toAbsolutePath()).startsWith(source)) {
                throw WorkingFolderException(
                    "The working folder $folder is inside the source folder $source. " +
                        "Choose a cache folder outside your photos.",
                )
            }
        }

        /** Real path of the longest existing prefix of [path], followed by the missing rest. */
        private fun realPathAllowingMissing(path: Path): Path {
            var existing: Path = path.normalize()
            val rest = ArrayDeque<Path>()
            while (!Files.exists(existing)) {
                rest.addFirst(existing.fileName ?: break)
                existing = existing.parent ?: break
            }
            var result = if (Files.exists(existing)) existing.toRealPath() else existing
            for (p in rest) result = result.resolve(p)
            return result
        }
    }
}
