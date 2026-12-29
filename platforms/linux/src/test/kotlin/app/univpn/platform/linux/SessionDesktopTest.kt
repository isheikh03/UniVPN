package app.univpn.platform.linux

import app.univpn.platform.DesktopNotice
import app.univpn.platform.Pixels
import app.univpn.platform.TrayContent
import app.univpn.platform.TrayEntry
import app.univpn.platform.linux.dbus.DesktopApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A private session bus with a stand-in tray. GNOME's gdbus reads the icon, so the format is checked by other software. */
class SessionDesktopTest {
    @TempDir
    lateinit var dir: Path
    private lateinit var daemon: Process
    private val address get() = "unix:path=${dir.resolve("bus")}"

    @BeforeTest
    fun start() {
        assumeTrue(listOf("/usr/bin/dbus-daemon", "/usr/bin/gdbus").all { Files.isExecutable(Path.of(it)) }, "D-Bus tools are not installed")
        daemon = ProcessBuilder("/usr/bin/dbus-daemon", "--session", "--nofork", "--nopidfile", "--address=$address", "--print-address").start()
        checkNotNull(daemon.inputStream.bufferedReader().readLine())
    }

    @AfterTest
    fun stop() { if (::daemon.isInitialized) daemon.destroy() }

    private fun connect(): DBusConnection = DBusConnectionBuilder.forAddress(address).withShared(false).build()

    private fun gdbus(service: String, path: String, method: String, vararg arguments: String): String {
        val process = ProcessBuilder("/usr/bin/gdbus", "call", "--address", address, "--dest", service, "--object-path", path, "--method", method, *arguments).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText().trim()
        assertEquals(0, process.waitFor(), text)
        return text
    }

    private inner class Desk : AutoCloseable {
        val bus = connect()
        val items = CopyOnWriteArrayList<String>()
        val notices = CopyOnWriteArrayList<List<Any>>()

        init {
            bus.exportObject("/StatusNotifierWatcher", object : DesktopApi.Watcher, Properties {
                override fun getObjectPath() = "/StatusNotifierWatcher"
                override fun RegisterStatusNotifierItem(service: String) { items += service }
                @Suppress("UNCHECKED_CAST")
                override fun <A : Any?> Get(owner: String, name: String): A = true as A
                override fun <A : Any?> Set(owner: String, name: String, value: A) = Unit
                override fun GetAll(owner: String): Map<String, Variant<*>> = emptyMap()
            })
            bus.exportObject("/org/freedesktop/Notifications", object : DesktopApi.Notifications {
                override fun getObjectPath() = "/org/freedesktop/Notifications"
                override fun Notify(
                    app: String, replaces: UInt32, icon: String, summary: String, body: String, actions: List<String>, hints: Map<String, Variant<*>>, timeout: Int,
                ): UInt32 { notices += listOf(replaces.toInt(), summary, body, hints.keys); return UInt32(41) }
                override fun CloseNotification(id: UInt32) { notices += listOf(id.toInt(), "closed") }
            })
            bus.requestBusName("org.freedesktop.Notifications")
            bus.requestBusName("org.kde.StatusNotifierWatcher")
        }

        override fun close() = bus.close()
    }

    private val clicks = AtomicInteger()
    private val pixels = Pixels(2, byteArrayOf(-1, 1, 2, 3, -1, 1, 2, 3, -1, 1, 2, 3, 0, 1, 2, 3))
    private val content = TrayContent(
        "Not connected", listOf(pixels), listOf(TrayEntry("Not connected"), TrayEntry.SEPARATOR, TrayEntry("Connect my_office") { clicks.incrementAndGet() }),
    )

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!condition()) { assertTrue(System.nanoTime() < deadline, "Timed out"); Thread.sleep(10) }
    }

    @Test
    fun `the icon appears when a tray does, and its menu works`() = SessionDesktop(::connect).use { desktop ->
        desktop.updateTray(content)
        Thread.sleep(300)
        assertFalse(desktop.showsTray.value)
        Desk().use { desk ->
            waitUntil { desktop.showsTray.value }
            val item = desk.items.single()
            val all = gdbus(item, "/StatusNotifierItem", "org.freedesktop.DBus.Properties.GetAll", "org.kde.StatusNotifierItem")
            assertTrue("'Menu': <objectpath '/app/univpn/UniVPN/Menu'>" in all, all)
            assertTrue("'IconPixmap': <[(2, 2, " in all, all)
            assertTrue("'ToolTip': <('', @a(iiay) [], 'UniVPN', 'Not connected')>" in all, all)
            val layout = gdbus(item, "/app/univpn/UniVPN/Menu", "com.canonical.dbusmenu.GetLayout", "0", "--", "-1", "[]")
            assertTrue("'label': <'Connect my__office'>" in layout && "'type': <'separator'>" in layout && "'enabled': <false>" in layout, layout)
            gdbus(item, "/app/univpn/UniVPN/Menu", "com.canonical.dbusmenu.Event", "3", "clicked", "<''>", "0")
            gdbus(item, "/app/univpn/UniVPN/Menu", "com.canonical.dbusmenu.Event", "1", "clicked", "<''>", "0")
            assertEquals(1, clicks.get())
            assertTrue("(3, {" in gdbus(item, "/app/univpn/UniVPN/Menu", "com.canonical.dbusmenu.GetGroupProperties", "[3]", "[]"))
        }
        waitUntil { !desktop.showsTray.value }
        Desk().use { again -> waitUntil { again.items.size == 1 && desktop.showsTray.value } }
    }

    @Test
    fun `a second start, the icon and a notification open the window`() = SessionDesktop(::connect).use { desktop ->
        Desk().use { desk ->
            fun opensWhen(action: () -> Unit) = runBlocking {
                withTimeout(10.seconds) {
                    val request = async(start = CoroutineStart.UNDISPATCHED) { desktop.openRequests.first() }
                    action()
                    request.await()
                }
            }
            opensWhen { assertTrue(SessionDesktop.openRunning(::connect)) }
            waitUntil { desktop.showsTray.value }
            opensWhen { gdbus(desk.items.single(), "/StatusNotifierItem", "org.kde.StatusNotifierItem.Activate", "0", "0") }
            desktop.notify(DesktopNotice("Office", "a <b> & c", pixels, important = true))
            waitUntil { desk.notices.size == 1 }
            assertEquals(listOf(0, "Office", "a &lt;b&gt; &amp; c", setOf("urgency", "desktop-entry", "image-data")), desk.notices.single())
            // Sent after the reply with the id has arrived.
            Thread.sleep(200)
            opensWhen { desk.bus.sendMessage(DesktopApi.Notifications.ActionInvoked("/org/freedesktop/Notifications", UInt32(41), "default")) }
            desktop.notify(DesktopNotice("Office", "again"))
            desktop.withdrawNotice()
            waitUntil { desk.notices.size == 3 }
            assertEquals(41, desk.notices[1].first(), "The earlier notification is replaced")
            assertEquals(listOf(41, "closed"), desk.notices[2])
        }
    }

    @Test
    fun `without a running UniVPN or a session bus nothing breaks`() {
        assertFalse(SessionDesktop.openRunning(::connect))
        val none = { DBusConnectionBuilder.forAddress("unix:path=${dir.resolve("none")}").withShared(false).build() }
        assertFalse(SessionDesktop.openRunning(none))
        SessionDesktop(none).use { it.updateTray(content); it.notify(DesktopNotice("a", "b")); assertFalse(it.showsTray.value) }
    }
}
