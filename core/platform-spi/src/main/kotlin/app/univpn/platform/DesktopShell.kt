package app.univpn.platform

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** A square picture with 4 bytes per pixel: alpha, red, green, blue. */
class Pixels(val size: Int, val argb: ByteArray)

/** A line in the tray menu. Without [run] it only informs. */
data class TrayEntry(val label: String, val run: (() -> Unit)? = null) {
    companion object {
        val SEPARATOR = TrayEntry("")
    }
}

data class TrayContent(val summary: String, val icons: List<Pixels>, val menu: List<TrayEntry>)

data class DesktopNotice(val title: String, val body: String, val icon: Pixels? = null, val important: Boolean = false)

/** The parts of the desktop outside UniVPN's own window. Everything here is optional for the user and may be missing. */
interface DesktopShell : AutoCloseable {
    /** True only while the desktop really shows tray icons. */
    val showsTray: StateFlow<Boolean>

    /** The user wants the window: a click on the icon or a notification, or UniVPN was started a second time. */
    val openRequests: SharedFlow<Unit>

    fun updateTray(content: TrayContent)

    /** Replaces the previous notification, so a flaky connection does not fill the screen. */
    fun notify(notice: DesktopNotice)
    fun withdrawNotice()
}
