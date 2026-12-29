package app.univpn.desktop

import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Properties

data class AppPaths(val data: Path) {
    val database: Path = data.resolve("univpn.db")
    val logs: Path = data.resolve("logs")

    /** Creates the folders so that only the current user can open them. */
    fun prepare(): AppPaths = apply {
        Files.createDirectories(logs)
        val ownerOnly = PosixFilePermissions.fromString("rwx------")
        listOf(data, logs).forEach { Files.setPosixFilePermissions(it, ownerOnly) }
    }

    companion object {
        /** `~/.local/share/univpn`, or the equivalent under XDG_DATA_HOME. */
        fun forLinux(environment: Map<String, String> = System.getenv()): AppPaths {
            val base = environment["XDG_DATA_HOME"]?.takeIf { it.startsWith("/") }?.let(Path::of)
                ?: Path.of(System.getProperty("user.home"), ".local", "share")
            return AppPaths(base.resolve("univpn"))
        }
    }
}

/** Two copies writing the same data would confuse each other, so only one may run. Released on exit. */
class InstanceLock private constructor(private val channel: FileChannel) {
    companion object {
        fun tryAcquire(folder: Path): InstanceLock? {
            val channel = FileChannel.open(folder.resolve("univpn.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            if (lock == null) channel.close()
            return lock?.let { InstanceLock(channel) }
        }
    }

    fun release() = channel.close()
}

object AppVersion {
    val name: String = Properties().apply {
        AppVersion::class.java.getResourceAsStream("/univpn.properties")?.use(::load)
    }.getProperty("version", "unknown")
}
