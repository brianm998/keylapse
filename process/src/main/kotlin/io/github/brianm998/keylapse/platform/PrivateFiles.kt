package io.github.brianm998.keylapse.platform

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

/** Files only the current user can read or write. The Windows branch is [UNTESTED] until Windows CI runs it. */
object PrivateFiles {
    /** Creates an empty temporary file in [dir], owner-only before anything is written to it. */
    fun createOwnerOnly(os: OperatingSystem, dir: Path, prefix: String, suffix: String): Path {
        Files.createDirectories(dir)
        return if (os == OperatingSystem.WINDOWS) {
            Files.createTempFile(dir, prefix, suffix).also { restrictToOwner(it) }
        } else {
            Files.createTempFile(dir, prefix, suffix, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        }
    }

    /** The Windows access list: no inheritance, one entry that gives the current user full control. */
    private fun restrictToOwner(file: Path) {
        val view = Files.getFileAttributeView(file, AclFileAttributeView::class.java) ?: return
        val owner = view.owner
        val entry = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(owner)
            .setPermissions(*AclEntryPermission.values())
            .build()
        view.acl = listOf(entry)
    }
}
