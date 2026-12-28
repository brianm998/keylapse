package io.github.brianm998.keylapse.app.ui.start

import java.nio.file.Path
import javax.swing.JFileChooser

/** Asks the user for a folder. Behind an interface so tests never open a dialog. */
fun interface FolderChooser {
    /** The chosen folder, or null when the user cancelled. */
    fun choose(): Path?
}

/** The system's folder dialog, through Swing, which is the same on macOS, Linux and Windows. */
object NativeFolderChooser : FolderChooser {
    override fun choose(): Path? = choose("Open a folder of raw photos")

    fun choose(title: String): Path? {
        val dialog = JFileChooser().apply {
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            dialogTitle = title
            isAcceptAllFileFilterUsed = false
        }
        return if (dialog.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) dialog.selectedFile?.toPath() else null
    }
}

/** What dropping on the window means. */
sealed interface DropAction {
    data class ImportFolder(val folder: Path) : DropAction
    data class OpenProject(val file: Path) : DropAction
    data class Refuse(val message: String) : DropAction

    companion object {
        /** A folder is imported; a project file is opened; a photo stands for the folder it is in. */
        fun of(dropped: List<Path>, isDirectory: (Path) -> Boolean = java.nio.file.Files::isDirectory): DropAction {
            val first = dropped.firstOrNull() ?: return Refuse("Nothing was dropped.")
            if (dropped.size > 1) return Refuse("Drop one folder at a time.")
            return when {
                isDirectory(first) -> ImportFolder(first)
                first.fileName.toString().endsWith(".keylapse.json") -> OpenProject(first)
                else -> first.toAbsolutePath().parent?.let { ImportFolder(it) } ?: Refuse("Drop a folder of raw photos.")
            }
        }
    }
}
