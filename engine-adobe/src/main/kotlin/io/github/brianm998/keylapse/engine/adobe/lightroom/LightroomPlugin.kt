package io.github.brianm998.keylapse.engine.adobe.lightroom

import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.text.Normalizer
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** Keylapse's plug-in inside Lightroom's [modules] folder. Any other plug-in there is left alone. */
@OptIn(ExperimentalPathApi::class)
internal class LightroomPlugin(private val modules: Path) {
    private val folder = modules.resolve("Keylapse.lrplugin")
    private var madeModules = false

    /** Puts the plug-in in place, told to work in [exchange] and only while [catalog] is open. */
    fun install(exchange: Path, catalog: Path) {
        remove()
        if (Files.notExists(modules)) {
            Files.createDirectories(modules)
            madeModules = true
        }
        Files.createDirectory(folder)
        // Info.lua comes first: a half-copied plug-in must still be recognised as ours.
        for (name in FILES) checkNotNull(javaClass.getResourceAsStream("/lightroom/$name")).use { Files.copy(it, folder.resolve(name)) }
        // Lightroom may spell an accented letter as one character or as two.
        val spellings = listOf(Normalizer.Form.NFC, Normalizer.Form.NFD).map { Normalizer.normalize(catalog.toString(), it) }.distinct()
        Files.writeString(folder.resolve("session.txt"), (listOf(exchange.toString()) + spellings).joinToString("\n", postfix = "\n"))
    }

    /** Takes the plug-in away again, and the modules folder if [install] made it and nothing else is in it. */
    fun remove() {
        if (Files.exists(folder, NOFOLLOW_LINKS)) {
            if (!isOurs()) throw IOException("$folder was not put there by Keylapse, so it is left alone. Move it away, then try again.")
            folder.deleteRecursively()
        }
        if (madeModules) {
            try {
                Files.deleteIfExists(modules)
            } catch (_: DirectoryNotEmptyException) {
            }
            madeModules = false
        }
    }

    private fun isOurs(): Boolean {
        if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) return false
        return try {
            ID in Files.readString(folder.resolve("Info.lua"))
        } catch (_: NoSuchFileException) {
            false
        }
    }

    internal companion object {
        const val ID = "io.github.brianm998.keylapse.lightroom"
        val FILES = listOf("Info.lua", "Init.lua", "Job.lua", "Menu.lua")
    }
}
