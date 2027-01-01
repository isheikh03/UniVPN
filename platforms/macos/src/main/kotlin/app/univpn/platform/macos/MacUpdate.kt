package app.univpn.platform.macos

import app.univpn.platform.UpdateException
import app.univpn.platform.UpdateInstaller
import app.univpn.platform.UpdateInstaller.FinalStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Exchanges UniVPN.app, which is only a folder. That works where the user may write, as in Programs for administrators. macOS runs a
 * program that was opened from Downloads from a secret place that can't be written to, so there it doesn't.
 */
class MacUpdate(launcher: Path?, private val kind: String = System.getProperty("os.arch")) : UpdateInstaller {
    /** From UniVPN.app/Contents/MacOS/UniVPN. */
    private val app: Path? = launcher?.parent?.parent?.parent?.takeIf { "${it.fileName}".endsWith(".app") }

    override val ending: String? = (if (kind == "aarch64") "-mac-arm64.zip" else "-mac-x64.zip").takeIf { app != null && Files.isWritable(app) && Files.isWritable(app.parent) }

    override suspend fun install(file: Path): FinalStep = withContext(Dispatchers.IO) {
        val app = checkNotNull(app) { "This installation can't be updated from inside" }
        // Next to the old one, so that exchanging them is only a change of names.
        val folder = Files.createTempDirectory(app.parent, ".univpn-update")
        val next = folder.resolve("UniVPN.app")
        val result = ProcessBuilder("/usr/bin/unzip", "-q", "$file", "-d", "$folder").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        if (result != 0 || !Files.isExecutable(next.resolve(PROGRAM))) {
            remove(folder)
            throw UpdateException("The new version couldn't be unpacked. Make sure that there is enough space on your disk, and try again.")
        }
        FinalStep {
            val old = folder.resolve("old.app")
            try {
                Files.move(app, old)
                try {
                    Files.move(next, app)
                } catch (e: IOException) {
                    Files.move(old, app)
                    throw e
                }
                ProcessBuilder(UpdateInstaller.startAgain(app.resolve(PROGRAM))).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .apply { environment().remove(UpdateInstaller.LAUNCHER_MARK) }.start()
            } finally {
                remove(folder)
            }
        }
    }

    private fun remove(folder: Path) = Files.walk(folder).use { files -> files.sorted(Comparator.reverseOrder()).forEach { try { Files.delete(it) } catch (_: IOException) { /* Hidden, and harmless. */ } } }

    private companion object {
        const val PROGRAM = "Contents/MacOS/UniVPN"
    }
}
