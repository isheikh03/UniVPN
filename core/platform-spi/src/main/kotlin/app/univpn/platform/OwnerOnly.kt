package app.univpn.platform

import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions

/**
 * Keeps files from other users of the computer. On Windows nothing has to be set: UniVPN's folder is inside the user's
 * profile, and everything there is only open to the user, to Windows itself and to administrators.
 */
object OwnerOnly {
    private val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()

    /** For creating a file that is private from the start. */
    val newFile: Array<FileAttribute<*>> = attributes("rw-------")
    val newFolder: Array<FileAttribute<*>> = attributes("rwx------")

    fun file(path: Path) = restrict(path, "rw-------")
    fun folder(path: Path) = restrict(path, "rwx------")

    private fun attributes(mode: String): Array<FileAttribute<*>> =
        if (posix) arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode))) else emptyArray()

    private fun restrict(path: Path, mode: String) {
        if (posix) Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode))
    }
}
