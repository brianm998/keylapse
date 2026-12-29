package io.github.brianm998.keylapse.app.ui.start

import io.github.brianm998.keylapse.platform.FileDialogKind
import java.awt.Dialog
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Window
import java.io.FilenameFilter
import io.github.brianm998.keylapse.platform.holdsDcim
import io.github.brianm998.keylapse.platform.isDcimName
import java.nio.file.Path
import javax.swing.JFileChooser

/** Asks the user for a folder. Behind an interface so tests never open a dialog. */
fun interface FolderChooser {
    /** The chosen folder, or null when the user cancelled. */
    fun choose(): Path?
}

/** A folder chooser that can also be given a title (used for the export folder). */
interface TitledFolderChooser : FolderChooser {
    val defaultTitle: String get() = "Open a folder of raw photos"
    override fun choose(): Path? = choose(defaultTitle, null)

    /** [startFolder] is where the dialog opens; null means the dialog's own default. */
    fun choose(title: String, startFolder: Path?): Path?

    companion object {
        /** Picks the dialog the system uses. */
        fun of(kind: FileDialogKind, owner: Frame?): TitledFolderChooser = when (kind) {
            FileDialogKind.NATIVE_PANEL -> MacFolderChooser { title, start -> AwtFolderPanel(owner).show(title, start) }
            FileDialogKind.SWING -> SwingFolderChooser
        }
    }
}

/** The Swing dialog, used on Linux and Windows. */
object SwingFolderChooser : TitledFolderChooser {
    /** The dialog, set up but not shown. */
    fun build(title: String, startFolder: Path?): JFileChooser = JFileChooser().apply {
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        dialogTitle = title
        isAcceptAllFileFilterUsed = false
        if (startFolder != null) currentDirectory = startFolder.toFile()
    }

    override fun choose(title: String, startFolder: Path?): Path? {
        val dialog = build(title, startFolder)
        return if (dialog.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) dialog.selectedFile?.toPath() else null
    }
}

/**
 * The folder in the form's text box as a start folder, or null when it is blank, not a valid path,
 * or not an existing folder. Never throws.
 */
fun startFolderOf(text: String?, isDirectory: (Path) -> Boolean = java.nio.file.Files::isDirectory): Path? {
    if (text.isNullOrBlank()) return null
    val path = try { Path.of(text.trim()) } catch (_: java.nio.file.InvalidPathException) { return null }
    return path.takeIf { runCatching { isDirectory(it) }.getOrDefault(false) }
}

/** Name of the AWT property that makes the macOS panel choose folders. */
const val FOLDER_PANEL_PROPERTY = "apple.awt.fileDialogForDirectories"

/**
 * The macOS system panel through `java.awt.FileDialog`. [show] is the blocking step that returns
 * the dialog's chosen files; tests inject it because a `FileDialog` cannot be made headless.
 * The property is global and read when the panel is shown, so it is set only around [show].
 * [UNTESTED] on screen.
 */
class MacFolderChooser(private val show: (title: String, startFolder: Path?) -> List<java.io.File>) : TitledFolderChooser {
    override fun choose(title: String, startFolder: Path?): Path? {
        val previous = System.getProperty(FOLDER_PANEL_PROPERTY)
        System.setProperty(FOLDER_PANEL_PROPERTY, "true")
        val files = try {
            show(title, startFolder)
        } finally {
            if (previous == null) System.clearProperty(FOLDER_PANEL_PROPERTY)
            else System.setProperty(FOLDER_PANEL_PROPERTY, previous)
        }
        return files.firstOrNull()?.toPath()
    }
}

/** The real, blocking `FileDialog`. Never made in tests. */
class AwtFolderPanel(private val owner: Frame?) {
    fun show(title: String, startFolder: Path?): List<java.io.File> {
        val dialog = FileDialog(owner, title, FileDialog.LOAD)
        if (startFolder != null) dialog.directory = startFolder.toString()
        dialog.isVisible = true
        return dialog.files.toList()
    }
}

/**
 * The macOS system panel choosing one file. Folder mode is switched off only around [show], and the
 * earlier value is put back afterwards. [show] is injected for the same reason as in [MacFolderChooser].
 * [UNTESTED] on screen.
 */
class MacFileChooser(private val show: (title: String, accept: FilenameFilter) -> List<java.io.File>) {
    /** The chosen file, or null when the user cancelled. */
    fun choose(title: String, accept: FilenameFilter): Path? {
        val previous = System.getProperty(FOLDER_PANEL_PROPERTY)
        System.setProperty(FOLDER_PANEL_PROPERTY, "false")
        val files = try {
            show(title, accept)
        } finally {
            if (previous == null) System.clearProperty(FOLDER_PANEL_PROPERTY)
            else System.setProperty(FOLDER_PANEL_PROPERTY, previous)
        }
        return files.firstOrNull()?.toPath()
    }
}

/** The real, blocking `FileDialog` for one file. Never made in tests. The owner is a Frame or a Dialog. */
class AwtFilePanel(private val owner: Window?) {
    fun show(title: String, accept: FilenameFilter): List<java.io.File> {
        val dialog = when (owner) {
            is Dialog -> FileDialog(owner, title, FileDialog.LOAD)
            is Frame -> FileDialog(owner, title, FileDialog.LOAD)
            else -> FileDialog(null as Frame?, title, FileDialog.LOAD)
        }
        dialog.isMultipleMode = false
        dialog.filenameFilter = accept
        dialog.isVisible = true
        return dialog.files.toList()
    }
}

/** What dropping on the window means. */
sealed interface DropAction {
    data class ImportFolder(val folder: Path) : DropAction
    /** A card, its `DCIM` folder or a folder in it: the import dialog opens with it as the source. */
    data class ImportCard(val folder: Path) : DropAction
    data class OpenProject(val file: Path) : DropAction
    data class Refuse(val message: String) : DropAction

    companion object {
        /** A card or a folder of a card goes to the card import; a folder is imported; a project file is opened; a photo stands for the folder it is in. */
        fun of(
            dropped: List<Path>,
            holdsDcimFolder: (Path) -> Boolean = ::holdsDcim,
            isDirectory: (Path) -> Boolean = java.nio.file.Files::isDirectory,
        ): DropAction {
            val first = dropped.firstOrNull() ?: return Refuse("Nothing was dropped.")
            if (dropped.size > 1) return Refuse("Drop one folder at a time.")
            return when {
                isDirectory(first) && (holdsDcimFolder(first) || isDcimName(first) || first.parent?.let { isDcimName(it) } == true) -> ImportCard(first)
                isDirectory(first) -> ImportFolder(first)
                first.fileName.toString().endsWith(".keylapse.json") -> OpenProject(first)
                else -> first.toAbsolutePath().parent?.let { ImportFolder(it) } ?: Refuse("Drop a folder of raw photos.")
            }
        }
    }
}
