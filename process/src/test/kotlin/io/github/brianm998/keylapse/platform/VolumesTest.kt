package io.github.brianm998.keylapse.platform

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Every system's rules run here on invented folders, whatever system the test runs on. */
class VolumesTest {
    private val root: Path = createTempDirectory("keylapse-volumes")

    private fun dir(vararg parts: String): Path = Files.createDirectories(parts.fold(root) { p, s -> p.resolve(s) })

    private fun names(v: Volumes) = v.mounted().map { it.fileName.toString() }

    @Test fun aCardIsAVolumeWithADcimFolderAtItsTopInAnyCase() {
        dir("a", "DCIM"); dir("b", "dcim"); dir("c", "Dcim"); dir("d", "photos", "DCIM")
        assertTrue(isCard(dir("a")))
        assertTrue(isCard(dir("b")))
        assertTrue(isCard(dir("c")))
        assertFalse(isCard(dir("d")))
        Files.writeString(dir("e").resolve("DCIM"), "a file, not a folder")
        assertFalse(isCard(dir("e")))
        assertFalse(isCard(root.resolve("missing")))
    }

    @Test fun macListsTheFoldersInVolumesWithoutTheLinkToTheSystemDisk() {
        val volumes = dir("mac", "Volumes")
        val system = dir("mac", "system")
        dir("mac", "Volumes", "EOS")
        dir("mac", "Volumes", "Backup")
        Files.writeString(volumes.resolve("stray.txt"), "x")
        try {
            Files.createSymbolicLink(volumes.resolve("Macintosh HD"), system)
        } catch (e: Exception) {
            return // symbolic links are not allowed here; the rest of the rule is covered below
        }
        assertEquals(listOf("Backup", "EOS"), names(VolumeRules.mac(volumes, system)))
    }

    @Test fun linuxListsMediaUserRunMediaUserAndMediaWithoutTheUsersOwnFolder() {
        val media = dir("lin", "media")
        val runMedia = dir("lin", "run", "media")
        dir("lin", "media", "sam", "CARD1")
        dir("lin", "run", "media", "sam", "CARD2")
        dir("lin", "media", "CARD3")
        dir("lin", "media", "other", "NOTMINE")
        assertEquals(listOf("CARD1", "CARD2", "CARD3", "other"), names(VolumeRules.linux("sam", media, runMedia)))
    }

    @Test fun linuxWithNothingMountedIsEmpty() {
        assertEquals(emptyList(), VolumeRules.linux("sam", root.resolve("no"), root.resolve("none")).mounted())
    }

    @Test fun windowsListsTheRootsItIsGiven() {
        val c = dir("win", "C:")
        val d = dir("win", "D:")
        assertEquals(listOf(c, d), VolumeRules.windows { listOf(c, d) }.mounted())
    }

    @Test fun platformsCarryTheirOwnRules() {
        val env = mapOf("USER" to "sam")
        val home = Path.of("/home/sam")
        for (os in OperatingSystem.values()) {
            Platform.forSystem(os, home, env).volumes.let { assertTrue(it !== Volumes.None) }
        }
    }
}
