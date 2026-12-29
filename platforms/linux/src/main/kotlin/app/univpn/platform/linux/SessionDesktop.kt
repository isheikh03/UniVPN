package app.univpn.platform.linux

import app.univpn.platform.DesktopNotice
import app.univpn.platform.DesktopShell
import app.univpn.platform.Pixels
import app.univpn.platform.TrayContent
import app.univpn.platform.TrayEntry
import app.univpn.platform.linux.dbus.DesktopApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusSigHandler
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors

/**
 * Tray icon (StatusNotifierItem), notifications, and reacting to a second start, over the session bus.
 * Desktops without a tray, such as plain GNOME, simply never call the icon's methods.
 */
class SessionDesktop internal constructor(connect: () -> DBusConnection) : DesktopShell {
    constructor() : this(Buses::session)

    private val log = LoggerFactory.getLogger(javaClass)
    private val visible = MutableStateFlow(false)
    override val showsTray: StateFlow<Boolean> = visible.asStateFlow()
    private val requests = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val openRequests: SharedFlow<Unit> = requests.asSharedFlow()

    /** Bus calls wait for answers, so they never run on the caller's thread. */
    private val worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("desktop").daemon().factory())
    private val itemName = "org.kde.StatusNotifierItem-${ProcessHandle.current().pid()}-1"
    private var registered = false
    @Volatile private var content = TrayContent("UniVPN", emptyList(), emptyList())
    @Volatile private var revision = 1L
    @Volatile private var notice: UInt32? = null

    private val bus: DBusConnection? = try {
        connect().also(::start)
    } catch (e: DBusException) {
        log.info("No tray and no notifications: {}", e.message)
        null
    }

    private fun start(bus: DBusConnection) {
        bus.exportObject(APP_PATH, Activator())
        bus.exportObject(ITEM_PATH, Item())
        bus.exportObject(MENU_PATH, Menu())
        try {
            bus.requestBusName(APP_NAME)
        } catch (e: DBusException) {
            log.info("Another program already has UniVPN's name on the bus: {}", e.message)
        }
        bus.addSigHandler(DBus.NameOwnerChanged::class.java, DBusSigHandler<DBus.NameOwnerChanged> {
            if (it.name == WATCHER) run("register the tray icon") { register(bus) }
        })
        bus.addSigHandler(DesktopApi.Watcher.StatusNotifierHostRegistered::class.java, DBusSigHandler { run("check the tray") { register(bus) } })
        bus.addSigHandler(DesktopApi.Watcher.StatusNotifierHostUnregistered::class.java, DBusSigHandler { run("check the tray") { register(bus) } })
        bus.addSigHandler(DesktopApi.Notifications.ActionInvoked::class.java, DBusSigHandler<DesktopApi.Notifications.ActionInvoked> {
            if (it.id == notice) requestOpen()
        })
    }

    private fun requestOpen() { requests.tryEmit(Unit) }

    private fun run(what: String, action: () -> Unit) {
        if (!worker.isShutdown) worker.execute {
            try {
                action()
            } catch (e: DBusException) {
                log.debug("Could not {}: {}", what, e.message)
            } catch (e: DBusExecutionException) {
                log.debug("Could not {}: {}", what, e.message)
            }
        }
    }

    private fun register(bus: DBusConnection) {
        if (!owned(bus, WATCHER)) {
            registered = false
            visible.value = false
            return
        }
        if (!registered) {
            if (!owned(bus, itemName)) bus.requestBusName(itemName)
            bus.getRemoteObject(WATCHER, WATCHER_PATH, DesktopApi.Watcher::class.java).RegisterStatusNotifierItem(itemName)
            registered = true
        }
        visible.value = bus.getRemoteObject(WATCHER, WATCHER_PATH, Properties::class.java).Get<Any>(WATCHER, "IsStatusNotifierHostRegistered") == true
    }

    override fun updateTray(content: TrayContent) {
        val bus = bus ?: return
        run("update the tray icon") {
            val menuChanged = content.menu.map { it.label to (it.run != null) } != this.content.menu.map { it.label to (it.run != null) }
            this.content = content
            if (!registered) register(bus)
            if (!registered) return@run
            bus.sendMessage(DesktopApi.Item.NewIcon(ITEM_PATH))
            bus.sendMessage(DesktopApi.Item.NewToolTip(ITEM_PATH))
            if (menuChanged) bus.sendMessage(DesktopApi.Menu.LayoutUpdated(MENU_PATH, UInt32(++revision), 0))
        }
    }

    override fun notify(notice: DesktopNotice) {
        val bus = bus ?: return
        run("show a notification") {
            val hints = buildMap<String, Variant<*>> {
                put("urgency", Variant((if (notice.important) 2 else 1).toByte()))
                put("desktop-entry", Variant("univpn-UniVPN"))
                notice.icon?.let { put("image-data", Variant(image(it), "(iiibiiay)")) }
            }
            this.notice = notifications(bus).Notify(
                "UniVPN", this.notice ?: UInt32(0), "", notice.title, escape(notice.body), listOf("default", "Open UniVPN"), hints, -1,
            )
        }
    }

    override fun withdrawNotice() {
        val bus = bus ?: return
        run("remove a notification") {
            notice?.let { notifications(bus).CloseNotification(it) }
            notice = null
        }
    }

    private fun notifications(bus: DBusConnection) =
        bus.getRemoteObject("org.freedesktop.Notifications", "/org/freedesktop/Notifications", DesktopApi.Notifications::class.java)

    /** The body may contain markup, and profile names come from the user. */
    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun image(pixels: Pixels): DesktopApi.NoticeImage {
        val rgba = ByteArray(pixels.argb.size)
        for (i in rgba.indices step 4) {
            pixels.argb.copyInto(rgba, i, i + 1, i + 4)
            rgba[i + 3] = pixels.argb[i]
        }
        return DesktopApi.NoticeImage(pixels.size, pixels.size, pixels.size * 4, true, 8, 4, rgba)
    }

    override fun close() {
        withdrawNotice()
        run("leave the bus") { bus?.close() }
        worker.shutdown()
    }

    private inner class Activator : DesktopApi.Application {
        override fun getObjectPath() = APP_PATH
        override fun Activate(platformData: Map<String, Variant<*>>) = requestOpen()
    }

    private abstract class ReadOnly(private val name: String) : Properties {
        abstract fun values(): Map<String, Variant<*>>

        @Suppress("UNCHECKED_CAST")
        override fun <A : Any?> Get(owner: String, property: String): A =
            (values()[property] ?: throw DBusExecutionException("No property $property")) as A
        override fun <A : Any?> Set(owner: String, property: String, value: A) = throw DBusExecutionException("Read-only")
        override fun GetAll(owner: String): Map<String, Variant<*>> = if (owner == name) values() else emptyMap()
    }

    private inner class Item : ReadOnly(ITEM), DesktopApi.Item {
        override fun getObjectPath() = ITEM_PATH
        override fun Activate(x: Int, y: Int) = requestOpen()
        override fun SecondaryActivate(x: Int, y: Int) = requestOpen()
        override fun ContextMenu(x: Int, y: Int) = Unit
        override fun Scroll(delta: Int, orientation: String) = Unit

        override fun values(): Map<String, Variant<*>> {
            val icons = content.icons.map { DesktopApi.Pixmap(it.size, it.size, it.argb) }
            return mapOf(
                "Category" to Variant("Communications"), "Id" to Variant("univpn"), "Title" to Variant("UniVPN"), "Status" to Variant("Active"),
                "WindowId" to Variant(0), "IconName" to Variant(""), "IconPixmap" to Variant(icons, PIXMAPS), "IconThemePath" to Variant(""),
                "OverlayIconName" to Variant(""), "OverlayIconPixmap" to Variant(emptyList<DesktopApi.Pixmap>(), PIXMAPS),
                "AttentionIconName" to Variant(""), "AttentionIconPixmap" to Variant(emptyList<DesktopApi.Pixmap>(), PIXMAPS), "AttentionMovieName" to Variant(""),
                "ToolTip" to Variant(DesktopApi.ToolTip("", emptyList(), "UniVPN", content.summary), "(sa(iiay)ss)"),
                "ItemIsMenu" to Variant(false), "Menu" to Variant(DBusPath(MENU_PATH)),
            )
        }
    }

    /** One level of entries. Entry number n of the content has the id n + 1; the root is 0. */
    private inner class Menu : ReadOnly(MENU), DesktopApi.Menu {
        override fun getObjectPath() = MENU_PATH
        override fun values(): Map<String, Variant<*>> = mapOf(
            "Version" to Variant(UInt32(3)), "TextDirection" to Variant("ltr"), "Status" to Variant("normal"), "IconThemePath" to Variant(emptyList<String>(), "as"),
        )

        private fun properties(id: Int): Map<String, Variant<*>> {
            if (id == 0) return mapOf("children-display" to Variant("submenu"))
            val entry = content.menu.getOrNull(id - 1) ?: return emptyMap()
            return if (entry === TrayEntry.SEPARATOR) mapOf("type" to Variant("separator"))
            // An underscore would mark a shortcut key.
            else mapOf("label" to Variant(entry.label.replace("_", "__")), "enabled" to Variant(entry.run != null), "visible" to Variant(true))
        }

        private fun node(id: Int, children: List<Variant<*>> = emptyList()) = DesktopApi.Node(id, properties(id), children)

        override fun GetLayout(parent: Int, depth: Int, names: List<String>): DesktopApi.Pair<UInt32, DesktopApi.Node> {
            val children = if (parent != 0 || depth == 0) emptyList() else List(content.menu.size) { Variant(node(it + 1), "(ia{sv}av)") }
            return DesktopApi.Pair(UInt32(revision), node(parent, children))
        }

        override fun GetGroupProperties(ids: List<Int>, names: List<String>) =
            ids.ifEmpty { List(content.menu.size + 1) { it } }.map { DesktopApi.NodeProperties(it, properties(it)) }
        override fun GetProperty(id: Int, name: String): Variant<*> = properties(id)[name] ?: throw DBusExecutionException("No property $name")
        override fun Event(id: Int, event: String, data: Variant<*>, time: UInt32) {
            if (event == "clicked") content.menu.getOrNull(id - 1)?.run?.invoke()
        }
        override fun EventGroup(events: List<DesktopApi.NodeEvent>): List<Int> {
            events.forEach { Event(it.id, it.event, it.data, it.time) }
            return emptyList()
        }
        override fun AboutToShow(id: Int) = false
        override fun AboutToShowGroup(ids: List<Int>) = DesktopApi.Pair(emptyList<Int>(), emptyList<Int>())
    }

    companion object {
        private const val APP_NAME = "app.univpn.UniVPN"
        private const val APP_PATH = "/app/univpn/UniVPN"
        private const val WATCHER = "org.kde.StatusNotifierWatcher"
        private const val WATCHER_PATH = "/StatusNotifierWatcher"
        private const val ITEM = "org.kde.StatusNotifierItem"
        private const val ITEM_PATH = "/StatusNotifierItem"
        private const val MENU = "com.canonical.dbusmenu"
        private const val MENU_PATH = "/app/univpn/UniVPN/Menu"
        private const val PIXMAPS = "a(iiay)"

        private fun owned(bus: DBusConnection, name: String) =
            bus.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java).NameHasOwner(name)

        /** Asks the UniVPN that is already running to show its window. False when it can't be reached. */
        fun openRunning(): Boolean = openRunning(Buses::session)

        internal fun openRunning(connect: () -> DBusConnection): Boolean = try {
            connect().use { bus ->
                owned(bus, APP_NAME).also {
                    if (it) bus.getRemoteObject(APP_NAME, APP_PATH, DesktopApi.Application::class.java).Activate(emptyMap())
                }
            }
        } catch (_: DBusException) {
            false
        } catch (_: DBusExecutionException) {
            false
        }
    }
}
