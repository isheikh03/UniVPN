package app.univpn.platform.linux

import app.univpn.platform.UpdateException
import app.univpn.platform.UpdateInstaller
import app.univpn.platform.UpdateInstaller.FinalStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.PosixFilePermissions

/**
 * Packages are installed by the system's own package manager, after polkit has asked for the administrator. An AppImage only is a file
 * of the user, which is exchanged. [launcher] is UniVPN's program, and [appImage] the AppImage that it runs from.
 */
class LinuxUpdate(private val launcher: Path?, private val appImage: Path?, private val root: Path = Path.of("/")) : UpdateInstaller {
    private val log = LoggerFactory.getLogger(javaClass)
    private fun program(name: String) = root.resolve("usr/bin/$name").takeIf(Files::isExecutable)

    /** What installs a file with the ending, as an administrator. Every question is answered beforehand, because nobody could see it. */
    private val manager: Pair<String, List<String>>? = when {
        appImage != null || launcher == null || launcher != root.resolve(INSTALLED) || program("pkexec") == null -> null
        Files.exists(root.resolve("var/lib/dpkg/info/univpn.list")) -> program("apt-get")?.let { "_amd64.deb" to listOf("$it", "-y", "-o", "DPkg::Lock::Timeout=60", "install") }
        else -> (program("dnf")?.let { listOf("$it", "-y", "install") }
            ?: program("zypper")?.let { listOf("$it", "--non-interactive", "install", "--allow-unsigned-rpm") })?.let { ".x86_64.rpm" to it }
    }

    override val ending: String? =
        if (appImage != null) "-x86_64.AppImage".takeIf { Files.isWritable(appImage) && Files.isWritable(appImage.parent) } else manager?.first

    override suspend fun install(file: Path): FinalStep = withContext(Dispatchers.IO) {
        if (appImage != null) FinalStep {
            // In the same folder, so that there is always either the old or the new one.
            val next = appImage.resolveSibling(".${appImage.fileName}.new")
            Files.deleteIfExists(next)
            Files.copy(file, next)
            Files.setPosixFilePermissions(next, PosixFilePermissions.fromString("rwxr-xr-x"))
            Files.move(next, appImage, ATOMIC_MOVE)
            start(UpdateInstaller.startAgain(appImage))
        } else {
            val (_, command) = checkNotNull(manager) { "This installation can't be updated from inside" }
            // A package manager must not be stopped in the middle.
            withContext(NonCancellable) { asAdministrator(command + "$file") }
            FinalStep { start(UpdateInstaller.startAgain(checkNotNull(launcher))) }
        }
    }

    private fun asAdministrator(command: List<String>) {
        val process = ProcessBuilder(listOf("${program("pkexec")}", "--disable-internal-agent") + command).redirectErrorStream(true).start()
        process.outputStream.close()
        val lines = process.inputStream.bufferedReader().readLines()
        val result = process.waitFor()
        if (result == 0) return
        log.warn("{} ended with {}:\n{}", command.first(), result, lines.takeLast(LAST_LINES).joinToString("\n"))
        throw UpdateException(
            when (result) {
                DISMISSED, REFUSED -> "The update needs an administrator's permission, which wasn't given. Nothing was changed."
                else -> "Your system couldn't install the update. Another installation may be running. Try again later, or install it by hand. The logs have the details."
            },
        )
    }

    /**
     * If systemd runs UniVPN as a service, as after installing the package, it ends everything that UniVPN started together with it.
     * So the new one then gets a place of its own.
     */
    private fun start(command: List<String>) {
        val own = placeOf("self")
        val systemd = program("systemd-run")?.takeIf { own?.trim()?.endsWith(".service") == true }
        if (systemd != null) {
            val next = launch(listOf("$systemd", "--user", "--scope", "--collect", "--quiet", "--slice=app.slice") + command)
            val end = System.nanoTime() + PATIENCE
            while (next.isAlive && System.nanoTime() < end) {
                if (placeOf("${next.pid()}").let { it != null && it != own }) return
                Thread.sleep(50)
            }
            if (next.isAlive) return
            log.warn("systemd-run ended with {}", next.exitValue())
        }
        launch(command)
    }

    private fun placeOf(process: String): String? = try { Files.readString(root.resolve("proc/$process/cgroup")) } catch (_: IOException) { null }

    private fun launch(command: List<String>): Process {
        val next = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        val environment = next.environment()
        // An AppImage and the launcher pass these on, and the next ones must not take them for their own.
        environment.keys.removeAll(setOf("APPIMAGE", "APPDIR", "ARGV0", "OWD", UpdateInstaller.LAUNCHER_MARK))
        val libraries = environment.remove("LD_LIBRARY_PATH")?.split(':')?.filterNot { it.isEmpty() || it.endsWith("/lib/app") }
        if (!libraries.isNullOrEmpty()) environment["LD_LIBRARY_PATH"] = libraries.joinToString(":")
        return next.start()
    }

    private companion object {
        const val INSTALLED = "opt/univpn/bin/UniVPN"
        const val LAST_LINES = 15
        const val PATIENCE = 5_000_000_000

        /** From the manual of pkexec. */
        const val DISMISSED = 126
        const val REFUSED = 127
    }
}
