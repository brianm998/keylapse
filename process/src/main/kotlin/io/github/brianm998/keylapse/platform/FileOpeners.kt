package io.github.brianm998.keylapse.platform

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

const val FILE_GONE = "This file is no longer there."
const val NO_PROGRAM = "No program could open this file."

object ProcessProgramLauncher : ProgramLauncher {
    private const val WAIT_MILLIS = 2000L

    override fun launch(command: List<String>, trustExit: Boolean): String? = try {
        val p = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        // Still running after a moment means a viewer that stays open: it is not waited for.
        if (!p.waitFor(WAIT_MILLIS, TimeUnit.MILLISECONDS)) null
        else if (trustExit && p.exitValue() != 0) NO_PROGRAM else null
    } catch (e: java.io.IOException) {
        NO_PROGRAM
    }
}

object AwtDesktopOpener : DesktopOpener {
    override fun open(file: java.io.File): Boolean = try {
        val supported = !java.awt.GraphicsEnvironment.isHeadless() && java.awt.Desktop.isDesktopSupported() &&
            java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.OPEN)
        if (supported) java.awt.Desktop.getDesktop().open(file)
        supported
    } catch (e: Exception) {
        false
    }
}

/** Checks the path just before acting, then hands it to the system. */
abstract class CheckedFileOpener(private val exists: (Path) -> Boolean) : FileOpener {
    protected abstract fun doOpen(path: Path): String?

    protected abstract fun doReveal(path: Path): String?

    final override fun open(path: Path): String? = path.toAbsolutePath().let { if (!exists(it)) FILE_GONE else doOpen(it) }

    final override fun reveal(path: Path): String? = path.toAbsolutePath().let { if (!exists(it)) FILE_GONE else doReveal(it) }
}

class MacFileOpener(private val launcher: ProgramLauncher, exists: (Path) -> Boolean = Files::exists) : CheckedFileOpener(exists) {
    override val revealLabel = "Show in Finder"

    override fun doOpen(path: Path) = launcher.launch(listOf("/usr/bin/open", path.toString()), trustExit = true)

    override fun doReveal(path: Path) = launcher.launch(listOf("/usr/bin/open", "-R", path.toString()), trustExit = true)
}

class WindowsFileOpener(
    private val launcher: ProgramLauncher,
    private val desktop: DesktopOpener,
    exists: (Path) -> Boolean = Files::exists,
) : CheckedFileOpener(exists) {
    override val revealLabel = "Show in File Explorer"

    override fun doOpen(path: Path) = if (desktop.open(path.toFile())) null else NO_PROGRAM

    // Explorer's exit code is not 0 even when it works, so it is not read.
    override fun doReveal(path: Path) = launcher.launch(listOf("explorer.exe", "/select,$path"), trustExit = false)
}

class LinuxFileOpener(private val launcher: ProgramLauncher, exists: (Path) -> Boolean = Files::exists) : CheckedFileOpener(exists) {
    override val revealLabel = "Show in folder"

    override fun doOpen(path: Path) = launcher.launch(listOf("xdg-open", path.toString()), trustExit = true)

    override fun doReveal(path: Path): String? {
        val shown = launcher.launch(
            listOf(
                "gdbus", "call", "--session", "--dest", "org.freedesktop.FileManager1",
                "--object-path", "/org/freedesktop/FileManager1", "--method", "org.freedesktop.FileManager1.ShowItems",
                "['${path.toUri()}']", "",
            ),
            trustExit = true,
        )
        if (shown == null) return null
        val parent = path.parent ?: return shown
        return launcher.launch(listOf("xdg-open", parent.toString()), trustExit = true)
    }
}
