package app.univpn.desktop

import app.univpn.platform.OwnerOnly
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Properties

data class AppPaths(val data: Path) {
    val database: Path = data.resolve("univpn.db")
    val logs: Path = data.resolve("logs")

    /** New versions of UniVPN while they are installed. */
    val updates: Path = data.resolve("updates")

    /** Creates the folders so that only the current user can open them. */
    fun prepare(): AppPaths = apply {
        Files.createDirectories(logs)
        listOf(data, logs).forEach(OwnerOnly::folder)
    }

    companion object {
        /** `~/.local/share/univpn`, or the equivalent under XDG_DATA_HOME. */
        fun forLinux(environment: Map<String, String> = System.getenv()): AppPaths {
            val base = environment["XDG_DATA_HOME"]?.takeIf { it.startsWith("/") }?.let(Path::of)
                ?: Path.of(System.getProperty("user.home"), ".local", "share")
            return AppPaths(base.resolve("univpn"))
        }

        /** `%LOCALAPPDATA%\UniVPN`, which stays on this computer when the user's profile roams. */
        fun forWindows(environment: Map<String, String> = System.getenv()): AppPaths {
            val base = environment["LOCALAPPDATA"]?.takeIf { it.isNotBlank() }?.let(Path::of)
                ?: Path.of(System.getProperty("user.home"), "AppData", "Local")
            return AppPaths(base.resolve("UniVPN"))
        }

        /** `~/Library/Application Support/UniVPN` */
        fun forMac(home: Path = Path.of(System.getProperty("user.home"))) = AppPaths(home.resolve("Library").resolve("Application Support").resolve("UniVPN"))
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

    /** The SQLite library unpacks itself into the data folder. After a crash, its copy would stay forever. Only the lock's owner may tidy up. */
    fun removeLeftovers(folder: Path) = Files.newDirectoryStream(folder, "sqlite-*sqlitejdbc.*").use { files ->
        files.forEach { file -> try { Files.deleteIfExists(file) } catch (_: IOException) { /* Next time. */ } }
    }

    fun release() = channel.close()
}

object AppVersion {
    val name: String = Properties().apply {
        AppVersion::class.java.getResourceAsStream("/univpn.properties")?.use(::load)
    }.getProperty("version", "unknown")
}
