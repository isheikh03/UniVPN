package app.univpn.desktop

import app.univpn.platform.DesktopNotice
import app.univpn.platform.DesktopShell
import app.univpn.platform.Pixels
import app.univpn.platform.TrayContent
import app.univpn.platform.TrayEntry
import java.awt.AWTException
import java.awt.EventQueue
import java.awt.Image
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BaseMultiResolutionImage
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.file.Path
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.slf4j.LoggerFactory

/**
 * Tray icon and notifications through Java, which works well on Windows and macOS. Linux has its own version, because there
 * it doesn't. On macOS a click on the icon opens its menu, so [clickOpens] must be off there.
 */
class AwtShell(folder: Path, private val clickOpens: Boolean = true) : DesktopShell {
    private val log = LoggerFactory.getLogger(javaClass)
    private val visible = MutableStateFlow(false)
    override val showsTray: StateFlow<Boolean> = visible.asStateFlow()
    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val openRequests: SharedFlow<Unit> = requests.asSharedFlow()
    private val secondStart = SecondStart.listen(folder, ::requestOpen)

    /** Only touched on the event thread. */
    private var icon: TrayIcon? = null

    private fun requestOpen() { requests.tryEmit(Unit) }

    override fun updateTray(content: TrayContent) = onEventThread {
        val current = icon ?: create(content)?.also { icon = it } ?: return@onEventThread
        current.image = image(content.icons)
        current.toolTip = "UniVPN: ${content.summary}"
        current.popupMenu = menu(content.menu)
    }

    private fun create(content: TrayContent): TrayIcon? {
        if (!SystemTray.isSupported() || content.icons.isEmpty()) return null
        val created = TrayIcon(image(content.icons), "UniVPN").apply {
            isImageAutoSize = true
            // A double click on the icon, or a click on a notification.
            addActionListener { requestOpen() }
            if (clickOpens) addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) { if (e.button == MouseEvent.BUTTON1) requestOpen() }
            })
        }
        return try {
            SystemTray.getSystemTray().add(created)
            visible.value = true
            created
        } catch (e: AWTException) {
            log.info("No tray icon: {}", e.message)
            null
        }
    }

    private fun menu(entries: List<TrayEntry>) = PopupMenu().apply {
        entries.forEach { entry ->
            if (entry == TrayEntry.SEPARATOR) addSeparator()
            else add(MenuItem(entry.label).apply { entry.run?.let { run -> addActionListener { run() } } ?: run { isEnabled = false } })
        }
    }

    /** Java shows notifications only together with a tray icon. */
    override fun notify(notice: DesktopNotice) = onEventThread {
        icon?.displayMessage(notice.title, notice.body, if (notice.important) TrayIcon.MessageType.WARNING else TrayIcon.MessageType.NONE)
    }

    /** The system removes them by itself after a few seconds. */
    override fun withdrawNotice() = Unit

    override fun close() {
        secondStart.close()
        onEventThread {
            icon?.let(SystemTray.getSystemTray()::remove)
            icon = null
            visible.value = false
        }
    }

    private fun onEventThread(action: () -> Unit) = if (EventQueue.isDispatchThread()) action() else EventQueue.invokeLater(action)

    internal companion object {
        /** The system picks the size that fits the scaling of the screen. */
        fun image(icons: List<Pixels>): Image = BaseMultiResolutionImage(
            *icons.sortedBy { it.size }.map { pixels ->
                val argb = IntArray(pixels.size * pixels.size).also { ByteBuffer.wrap(pixels.argb).asIntBuffer().get(it) }
                BufferedImage(pixels.size, pixels.size, BufferedImage.TYPE_INT_ARGB).apply { setRGB(0, 0, pixels.size, pixels.size, argb, 0, pixels.size) }
            }.toTypedArray(),
        )
    }
}
