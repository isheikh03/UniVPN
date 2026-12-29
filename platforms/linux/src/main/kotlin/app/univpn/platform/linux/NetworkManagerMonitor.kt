package app.univpn.platform.linux

import app.univpn.platform.NetworkMonitor
import app.univpn.platform.NetworkSnapshot
import app.univpn.platform.NetworkStatus
import app.univpn.platform.linux.NetworkObjects.Companion.NM
import app.univpn.platform.linux.dbus.NetworkManagerApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeoutOrNull
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusSigHandler
import org.freedesktop.dbus.interfaces.ObjectManager
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.matchrules.DBusMatchRuleBuilder
import org.freedesktop.dbus.messages.DBusSignal
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Follows NetworkManager over D-Bus. Signals only say "something changed"; the state is then read again
 * in one call, so a snapshot is always consistent and a missed or forged signal can do no harm.
 */
class NetworkManagerMonitor(
    private val connect: () -> DBusConnection = Buses::system,
    private val settle: Duration = 250.milliseconds,
    private val refresh: Duration = 60.seconds,
    private val retry: Duration = 5.seconds,
) : NetworkMonitor {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun status(): Flow<NetworkStatus> = flow {
        var reported: String? = null
        while (true) {
            val problem = try {
                follow()
            } catch (e: DBusException) {
                "Lost the system bus: ${e.message}"
            } catch (e: DBusExecutionException) {
                "NetworkManager stopped answering: ${e.message}"
            }
            // Tried again every few seconds, possibly for days: the same problem is logged once.
            if (problem != reported) log.info(problem)
            reported = problem
            emit(NOT_RUNNING)
            delay(retry)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private suspend fun FlowCollector<NetworkStatus>.follow(): Nothing = connect().use { bus ->
        val changed = Channel<Unit>(Channel.CONFLATED)
        subscribe(bus) { changed.trySend(Unit) }
        while (true) {
            emit(read(bus))
            // The timeout covers signals lost while the computer slept, and notices a dead bus.
            withTimeoutOrNull(refresh) { changed.receive() }
            // One user action causes a burst of signals. Wait for it to pass.
            delay(settle)
            changed.tryReceive()
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    private fun subscribe(bus: DBusConnection, onChange: () -> Unit) {
        val rule = DBusMatchRuleBuilder.create().withType("signal").withPathNamespace("/org/freedesktop/NetworkManager").build()
        bus.addGenericSigHandler(rule, DBusSigHandler<DBusSignal> { signal -> if (isRelevant(signal)) onChange() })
        bus.addSigHandler(DBus.NameOwnerChanged::class.java, DBusSigHandler<DBus.NameOwnerChanged> { if (it.name == NM) onChange() })
    }

    /** Wi-Fi signal strength and traffic counters change constantly and are not part of a snapshot. */
    private fun isRelevant(signal: DBusSignal): Boolean {
        if (signal.name != "PropertiesChanged") return true
        val source = if (signal is Properties.PropertiesChanged) signal.interfaceName else signal.parameters.firstOrNull() as? String
        return source == null || IGNORED.none(source::startsWith)
    }

    private fun read(bus: DBusConnection): NetworkStatus {
        val snapshot = readNetwork(bus) ?: return NOT_RUNNING
        return NetworkStatus.Available(snapshot)
    }

    companion object {
        /** Key in a connection's `user.data` that marks it as made by UniVPN. */
        const val OWN_MARK = "app.univpn.profile"
        private val log = LoggerFactory.getLogger(NetworkManagerMonitor::class.java)
        private val IGNORED = listOf("$NM.AccessPoint", "$NM.Device.Wireless", "$NM.Device.Statistics", "$NM.WifiP2PPeer")
        internal val NOT_RUNNING = NetworkStatus.Unavailable("NetworkManager is not running.")

        internal fun isRunning(bus: DBusConnection): Boolean =
            bus.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java).NameHasOwner(NM)

        internal fun readObjects(bus: DBusConnection): Map<String, ObjectProperties> =
            bus.getRemoteObject(NM, "/org/freedesktop", ObjectManager::class.java).GetManagedObjects().entries.associate { (path, interfaces) ->
                path.path to interfaces.mapValues { (_, properties) -> properties.mapValues { NetworkObjects.plain(it.value) } }
            }

        /** Null when NetworkManager is not running. */
        internal fun readNetwork(bus: DBusConnection): NetworkSnapshot? {
            if (!isRunning(bus)) return null
            val objects = readObjects(bus)
            val saved = objects.filterValues { "$NM.Settings.Connection" in it }.keys.mapNotNull { savedConnection(bus, it) }
            return NetworkObjects(objects, saved).snapshot()
        }

        private fun savedConnection(bus: DBusConnection, path: String): SavedConnection? = try {
            val settings = bus.getRemoteObject(NM, path, NetworkManagerApi.SavedConnection::class.java).GetSettings()
            fun text(section: String, key: String) = NetworkObjects.plain(settings[section]?.get(key)) as? String
            val uuid = text("connection", "uuid")
            val type = text("connection", "type")
            val marks = NetworkObjects.plain(settings["user"]?.get("data")) as? Map<*, *>
            if (uuid == null || type == null) null
            else SavedConnection(uuid, text("connection", "id") ?: "VPN", type, text("vpn", "service-type"), marks?.containsKey(OWN_MARK) == true)
        } catch (e: DBusExecutionException) {
            // Deleted a moment ago, or it belongs to another user.
            log.debug("Skipping a saved connection: {}", e.message)
            null
        }
    }
}
