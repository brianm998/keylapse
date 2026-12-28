package io.github.brianm998.keylapse.platform

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class SourceFolderViolation(message: String) : IllegalArgumentException(message)

/** A folder is a source folder when it, or a parent, holds a file named [markerName]. */
class SourceFolderGuard(
    val markerName: String = ".keylapse-source",
    private val exists: (Path) -> Boolean = { Files.exists(it) },
) {
    fun findSourceFolder(target: Path): Path? {
        var dir: Path? = target.toAbsolutePath().normalize().parent
        while (dir != null) {
            if (exists(dir.resolve(markerName))) return dir
            dir = dir.parent
        }
        return null
    }

    fun check(target: Path) {
        val folder = findSourceFolder(target)
        if (folder != null) throw SourceFolderViolation("Refusing to write inside source folder $folder: $target")
    }
}

object ProcessCommandRunner : CommandRunner {
    override fun run(command: List<String>): Int? = try {
        val p = ProcessBuilder(command).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        p.waitFor()
    } catch (e: java.io.IOException) {
        null
    }
}

/** Tries [cloneCommand] first (if any); falls back to an ordinary copy when it is unavailable or fails. */
abstract class CommandFileCloner(
    private val commands: CommandRunner,
    private val guard: SourceFolderGuard,
) : FileCloner {
    /** The argument list that clones, or null if this system cannot. */
    protected abstract fun cloneCommand(source: Path, target: Path): List<String>?

    override fun clone(source: Path, target: Path): CloneMethod {
        guard.check(target)
        if (Files.exists(target)) throw FileAlreadyExistsException(target.toString())
        val command = cloneCommand(source, target)
        if (command != null) {
            val code = commands.run(command)
            // The exit code is not trusted: the clone must exist and have the right size.
            val ok = code == 0 && Files.isRegularFile(target) && Files.size(target) == Files.size(source)
            if (ok) return CloneMethod.CLONED
            Files.deleteIfExists(target)
        }
        Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
        return CloneMethod.COPIED
    }
}

class MacFileCloner(commands: CommandRunner, guard: SourceFolderGuard) : CommandFileCloner(commands, guard) {
    override fun cloneCommand(source: Path, target: Path) = listOf("cp", "-c", source.toString(), target.toString())
}

class LinuxFileCloner(commands: CommandRunner, guard: SourceFolderGuard) : CommandFileCloner(commands, guard) {
    override fun cloneCommand(source: Path, target: Path) =
        listOf("cp", "--reflink=always", source.toString(), target.toString())
}

/** Windows has no clone command we rely on, so it always copies. */
class WindowsFileCloner(guard: SourceFolderGuard) : CommandFileCloner(CommandRunner { null }, guard) {
    override fun cloneCommand(source: Path, target: Path): List<String>? = null
}

object FileStoreDiskSpace : DiskSpace {
    override fun freeBytes(path: Path): Long? {
        var p: Path? = path.toAbsolutePath().normalize()
        while (p != null && !Files.exists(p)) p = p.parent
        return try {
            p?.let { Files.getFileStore(it).usableSpace }
        } catch (e: java.io.IOException) {
            null
        }
    }
}
