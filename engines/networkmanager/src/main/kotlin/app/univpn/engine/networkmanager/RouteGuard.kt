package app.univpn.engine.networkmanager

import app.univpn.domain.NetworkSyntax
import app.univpn.engine.Guard
import app.univpn.engine.KillSwitch
import app.univpn.engine.KillSwitchException
import app.univpn.engine.networkmanager.dbus.ControlApi
import app.univpn.platform.linux.Addresses
import app.univpn.platform.linux.Buses
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A kill switch made of routing rules, enforced by the kernel. The rules belong to a small connection of their
 * own without any device behind it, so they stay when the VPN drops and even when UniVPN crashes. Programs can't
 * get around them without administrator rights. NetworkManager sets them up, so UniVPN needs no such rights.
 *
 * It lets through: the VPN's servers, the local network, networks the user excluded, and the VPN itself.
 */
class RouteGuard internal constructor(private val connect: () -> DBusConnection, private val system: TunnelSystem) : KillSwitch {
    constructor() : this(Buses::system, TunnelSystem())

    private val log = LoggerFactory.getLogger(javaClass)
    private val mutable = MutableStateFlow(false)
    override val blocking: StateFlow<Boolean> = mutable.asStateFlow()

    override suspend fun enable(servers: List<String>, exclude: List<String>): Guard = withContext(Dispatchers.IO) {
        disable() // An older block would stop the lookup, and might let other servers through.
        val addresses = servers.distinct().associateWith { lookUp(it) }
        try {
            connect().use { bus ->
                val manager = bus.getRemoteObject(NM, ROOT, ControlApi.Manager::class.java)
                // Unlike a VPN, this is not bound to UniVPN's lifetime: a crash must not open the way.
                manager.AddAndActivateConnection2(settings(addresses.values.flatten() + exclude), DBusPath("/"), DBusPath("/"), mapOf("persist" to Variant("volatile")))
            }
            mutable.value = true
            withTimeoutOrNull(EFFECT) { while (!system.isBlocked()) delay(POLL) } ?: run {
                log.warn("Traffic still finds a way out")
                throw KillSwitchException("The kill switch doesn't work on this computer, because another VPN or network rule lets traffic out. UniVPN did not connect.")
            }
            Guard(addresses)
        } catch (e: DBusException) {
            throw refused(e)
        } catch (e: DBusExecutionException) {
            throw refused(e)
        } catch (e: KillSwitchException) {
            disable()
            throw e
        } catch (e: CancellationException) {
            withContext(NonCancellable) { disable() }
            throw e
        }
    }

    override suspend fun disable() = withContext(Dispatchers.IO) {
        try {
            connect().use { bus -> guards(bus).forEach { it.Delete() } }
            withTimeoutOrNull(EFFECT) { while (isThere()) delay(POLL) } ?: log.warn("The kill switch's interface is still there")
        } catch (e: DBusException) {
            log.warn("Could not remove the kill switch: {}", e.message)
        } catch (e: DBusExecutionException) {
            log.warn("Could not remove the kill switch: {}", e.message)
        }
        mutable.value = isThere()
    }

    override suspend fun find() = withContext(Dispatchers.IO) { mutable.value = isThere() }

    private fun isThere() = system.names().any { it.startsWith(DEVICE) }

    private fun guards(bus: DBusConnection) = bus.getRemoteObject(NM, "$ROOT/Settings", ControlApi.Settings::class.java).ListConnections()
        .map { bus.getRemoteObject(NM, it.path, ControlApi.Connection::class.java) }
        .filter {
            try {
                (Values.plain(it.GetSettings()["user"]?.get("data")) as? Map<*, *>)?.containsKey(MARK) == true
            } catch (_: DBusExecutionException) {
                false // Another user's connection.
            }
        }

    /** Tries for a moment: right after an older block was removed, the system still has to go back to its usual DNS servers. */
    private suspend fun lookUp(host: String): List<String> {
        if (NetworkSyntax.isIp(host)) return listOf(host)
        return withTimeoutOrNull(EFFECT) {
            while (true) {
                try {
                    // IPv4 first: every VPN type supports it.
                    return@withTimeoutOrNull InetAddress.getAllByName(host).map(Addresses::text).sortedBy { ':' in it }
                } catch (_: UnknownHostException) {
                    delay(LOOKUP_PAUSE)
                }
            }
            @Suppress("UNREACHABLE_CODE") emptyList()
        } ?: throw KillSwitchException("The address of $host couldn't be found. Check your internet connection and the server address.")
    }

    private fun refused(e: Exception): KillSwitchException {
        log.warn("NetworkManager refused the kill switch: {}", e.message)
        return KillSwitchException("Your system didn't allow the kill switch, so UniVPN did not connect.")
    }

    private fun settings(open: List<String>): NmSettings {
        fun rules(family: Family) = Values.maps(Rules.except(family, open) + Rules.tunnel(family) + Rules.block(family))
        return mapOf(
            "connection" to mapOf(
                "id" to Variant("UniVPN kill switch"), "uuid" to Variant(UUID.randomUUID().toString()), "type" to Variant("dummy"),
                "interface-name" to Variant(system.freeName(DEVICE)), "autoconnect" to Variant(false),
                "permissions" to Values.list(listOf("user:${System.getProperty("user.name")}:")),
            ),
            "dummy" to emptyMap(),
            "ipv4" to mapOf(
                "method" to Variant("manual"),
                "address-data" to Values.maps(listOf(mapOf("address" to Variant("192.0.2.1"), "prefix" to Variant(org.freedesktop.dbus.types.UInt32(32))))),
                "never-default" to Variant(true), "routing-rules" to rules(Family.V4),
                // Without a VPN, name lookups go to an address that doesn't exist instead of the router. A VPN's own servers come first.
                "dns-data" to Values.list(listOf("192.0.2.53")), "dns-priority" to Variant(-40), "dns-search" to Values.list(listOf("~")),
            ),
            "ipv6" to mapOf("method" to Variant("link-local"), "never-default" to Variant(true), "routing-rules" to rules(Family.V6)),
            "user" to mapOf("data" to Values.strings(mapOf(MARK to "1"))),
        )
    }

    private companion object {
        const val NM = "org.freedesktop.NetworkManager"
        const val ROOT = "/org/freedesktop/NetworkManager"
        const val DEVICE = "univpn-guard"
        const val MARK = "univpn.kill-switch"
        val EFFECT = 5.seconds
        val POLL = 50.milliseconds
        val LOOKUP_PAUSE = 300.milliseconds
    }
}
