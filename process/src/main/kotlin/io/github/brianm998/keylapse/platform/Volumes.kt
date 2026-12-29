package io.github.brianm998.keylapse.platform

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path

/** The volumes mounted on this machine. Only lists folders; reads and writes nothing else. */
interface Volumes {
    /** Mounted volumes, in a stable order. May be slow when a disk is asleep, so call it off the screen thread. */
    fun mounted(): List<Path>

    object None : Volumes {
        override fun mounted(): List<Path> = emptyList()
    }
}

/** True when [folder] has a folder named `DCIM` (any case) at its top. Only lists [folder]. */
fun holdsDcim(folder: Path): Boolean = try {
    Files.newDirectoryStream(folder).use { s -> s.any { isDcimName(it) && Files.isDirectory(it) } }
} catch (e: IOException) {
    false
}

/** True when [path] is named `DCIM`, in any case. */
fun isDcimName(path: Path): Boolean = path.fileName?.toString()?.equals("DCIM", ignoreCase = true) == true

/** A card is a volume with a `DCIM` folder at its top. */
fun isCard(volume: Path): Boolean = holdsDcim(volume)

/** Volumes that are the folders inside [parents]; [skip] drops entries that are not volumes. */
class FolderVolumes(private val parents: List<Path>, private val skip: (Path) -> Boolean = { false }) : Volumes {
    override fun mounted(): List<Path> = parents.flatMap { parent ->
        try {
            Files.newDirectoryStream(parent).use { s ->
                s.filter { Files.isDirectory(it) && !skip(it) }.sortedBy { it.fileName.toString() }
            }
        } catch (e: IOException) {
            emptyList()
        }
    }.distinct()
}

/** Volumes that are the roots given, as on Windows (drive letters). */
class RootVolumes(private val roots: () -> Iterable<Path>) : Volumes {
    override fun mounted(): List<Path> = roots().toList()
}

/** Each system's rules for finding volumes. Every folder is a parameter, so any rule runs on any host. */
object VolumeRules {
    /** macOS: the folders in `/Volumes`, without the link to the system disk. */
    fun mac(volumes: Path = Path.of("/Volumes"), systemDisk: Path = Path.of("/")): Volumes =
        FolderVolumes(listOf(volumes)) { entry ->
            try {
                Files.isSymbolicLink(entry) && entry.toRealPath() == systemDisk.toRealPath()
            } catch (e: IOException) {
                true
            }
        }

    /** Linux: the folders in `/media/<user>`, `/run/media/<user>` and `/media` (not the user's own folder in it). */
    fun linux(user: String, media: Path = Path.of("/media"), runMedia: Path = Path.of("/run/media")): Volumes {
        val parents = listOf(media.resolve(user), runMedia.resolve(user), media)
        return FolderVolumes(parents) { it == parents[0] || it == parents[1] }
    }

    /** Windows: the root of each drive. */
    fun windows(roots: () -> Iterable<Path> = { FileSystems.getDefault().rootDirectories }): Volumes = RootVolumes(roots)
}
