package io.github.brianm998.keylapse.project

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name

/** Result of comparing a project's frame list with the source folder. */
data class FrameDiff(
    val missing: List<FrameRecord>,
    val changed: List<FrameRecord>,
    val added: List<FrameRecord>,
) {
    val isClean: Boolean get() = missing.isEmpty() && changed.isEmpty() && added.isEmpty()

    companion object {
        /** [changed] holds the frames as they are on disk now. */
        fun compare(recorded: List<FrameRecord>, current: List<FrameRecord>): FrameDiff {
            val now = current.associateBy { it.name }
            val before = recorded.associateBy { it.name }
            return FrameDiff(
                missing = recorded.filter { it.name !in now }.sortedBy { it.name },
                changed = current.filter { c -> before[c.name]?.let { it != c } == true }.sortedBy { it.name },
                added = current.filter { it.name !in before }.sortedBy { it.name },
            )
        }

        /** Lists the regular, non-hidden files of [folder] (read only) that [accept] allows. */
        fun scan(folder: Path, accept: (Path) -> Boolean = { true }): List<FrameRecord> =
            Files.list(folder).use { stream ->
                stream.filter { Files.isRegularFile(it) && !it.name.startsWith(".") && accept(it) }
                    .map { FrameRecord(it.name, Files.size(it), Files.getLastModifiedTime(it).toMillis()) }
                    .toList()
            }.sortedBy { it.name }

        fun compare(project: Project, folder: Path, accept: (Path) -> Boolean = { true }): FrameDiff =
            compare(project.frames, scan(folder, accept))
    }
}
