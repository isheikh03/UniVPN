package app.univpn.platform.windows

import app.univpn.platform.UpdateInstaller
import app.univpn.platform.UpdateInstaller.FinalStep
import java.nio.file.Path

/**
 * Runs the setup of the new version. It waits until UniVPN has ended, as Windows can't replace a program that is running. Then Windows
 * asks for the administrator, and the setup opens UniVPN again: the new version, or the old one if the user said no.
 */
class WindowsUpdate(private val launcher: Path?) : UpdateInstaller {
    override val ending: String? get() = "-setup.exe".takeIf { launcher != null }

    override suspend fun install(file: Path) = FinalStep {
        ProcessBuilder("$file", "/UPDATE", "/PID=${ProcessHandle.current().pid()}").directory(file.root.toFile())
            .apply { environment().remove(UpdateInstaller.LAUNCHER_MARK) }.start()
    }
}
