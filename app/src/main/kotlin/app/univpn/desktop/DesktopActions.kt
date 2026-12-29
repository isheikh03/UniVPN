package app.univpn.desktop

import app.univpn.application.transfer.ProfileTransferService
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.net.URI
import java.nio.file.Path

/** Things only the desktop can do. An interface so the UI can be tested without one. */
interface DesktopActions {
    fun pickConfiguration(): Path?
    fun pickBackup(): Path?
    fun chooseBackupTarget(suggestedName: String): Path?
    fun pickProfiles(): Path?
    fun chooseProfilesTarget(suggestedName: String): Path?
    fun copy(text: String)

    /** Returns false when the desktop has no file manager that can be opened. */
    fun openFolder(folder: Path): Boolean

    /** Opens a web page in the user's browser. Returns false when the desktop can't do that. */
    fun openLink(address: String): Boolean
}

class AwtDesktopActions(private val owner: () -> Frame?) : DesktopActions {
    override fun pickConfiguration() = dialog("Choose a VPN configuration", FileDialog.LOAD) {
        setFilenameFilter { _, name -> name.endsWith(".ovpn", true) || name.endsWith(".conf", true) }
    }

    override fun pickBackup() = dialog("Choose a UniVPN backup", FileDialog.LOAD) { setFilenameFilter { _, name -> name.endsWith(".db", true) } }

    override fun chooseBackupTarget(suggestedName: String) = dialog("Save backup", FileDialog.SAVE) { file = suggestedName }

    override fun pickProfiles() = dialog("Choose a file with exported profiles", FileDialog.LOAD) {
        setFilenameFilter { _, name -> name.endsWith(ProfileTransferService.ENDING, true) }
    }

    override fun chooseProfilesTarget(suggestedName: String) = dialog("Export profiles", FileDialog.SAVE) { file = suggestedName }

    override fun copy(text: String) = Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)

    override fun openFolder(folder: Path): Boolean {
        if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) return false
        return runCatching { Desktop.getDesktop().open(folder.toFile()) }.isSuccess
    }

    override fun openLink(address: String): Boolean {
        if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) return false
        return runCatching { Desktop.getDesktop().browse(URI(address)) }.isSuccess
    }

    private fun dialog(title: String, mode: Int, setup: FileDialog.() -> Unit): Path? {
        val dialog = FileDialog(owner(), title, mode).apply(setup)
        try {
            dialog.isVisible = true // Blocks until closed while the UI keeps drawing.
            return dialog.files.firstOrNull()?.toPath()
        } finally {
            dialog.dispose()
        }
    }
}
