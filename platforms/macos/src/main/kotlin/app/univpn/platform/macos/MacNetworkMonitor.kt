package app.univpn.platform.macos

import app.univpn.platform.Connectivity
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.DnsServers
import app.univpn.platform.IpRoute
import app.univpn.platform.NetworkDevice
import app.univpn.platform.NetworkMonitor
import app.univpn.platform.NetworkSnapshot
import app.univpn.platform.NetworkStatus
import app.univpn.platform.SystemVpn
import app.univpn.platform.SystemVpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.slf4j.LoggerFactory
import java.io.IOException
import java.lang.foreign.MemorySegment
import java.net.Inet6Address
import java.net.NetworkInterface
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A network interface as programs see it. [addresses] have their prefix, and leave out those that only work on one cable. */
data class Link(val name: String, val up: Boolean, val addresses: List<String>)

/** Reads what macOS knows about the network, and changes nothing. */
object MacNetwork {
    /** The tables in which macOS keeps the current state and the settings of the network, by their names. */
    internal fun tables(): Map<String, Map<*, *>> = AppleValues().use { apple ->
        val found = apple.own(TABLES.pointer(MemorySegment.NULL, MemorySegment.NULL, apple.of(PATTERNS)))
        val all = apple.read(found) as? Map<*, *> ?: throw MacException("Reading the network state", LAST_ERROR.int())
        all.entries.mapNotNull { (name, table) -> (table as? Map<*, *>)?.let { name as String to it } }.toMap()
    }

    /** Which hardware an interface is, in Apple's words, such as "Ethernet" for `en0`. */
    internal fun hardware(): Map<String, String> = AppleValues().use { apple ->
        val all = apple.own(INTERFACES.pointer())
        if (all.address() == 0L) return emptyMap()
        apple.items(all).mapNotNull { one -> (apple.read(NAME.pointer(one)) as? String)?.let { name -> (apple.read(TYPE.pointer(one)) as? String)?.let { name to it } } }.toMap()
    }

    fun links(): List<Link> = NetworkInterface.networkInterfaces().use { all -> all.toList() }.mapNotNull { link ->
        try {
            if (link.isLoopback) null
            else Link(link.name, link.isUp, link.interfaceAddresses.filterNot { it.address is Inet6Address && it.address.isLinkLocalAddress }.map { "${it.address.hostAddress.substringBefore('%')}/${it.networkPrefixLength}" })
        } catch (_: IOException) {
            null // It disappeared in this moment.
        }
    }

    private val PATTERNS = listOf(
        "State:/Network/Global/(IPv4|IPv6|DNS)", "State:/Network/Service/[^/]+/(IPv4|IPv6|DNS)",
        "Setup:/Network/Service/[^/]+", "Setup:/Network/Service/[^/]+/Interface",
    )
    private val TABLES = AppleFunction(AppleLibrary.SYSTEM_CONFIGURATION, "SCDynamicStoreCopyMultiple", POINTER, POINTER, POINTER, POINTER)
    private val LAST_ERROR = AppleFunction(AppleLibrary.SYSTEM_CONFIGURATION, "SCError", INT)
    private val INTERFACES = AppleFunction(AppleLibrary.SYSTEM_CONFIGURATION, "SCNetworkInterfaceCopyAll", POINTER)
    private val NAME = AppleFunction(AppleLibrary.SYSTEM_CONFIGURATION, "SCNetworkInterfaceGetBSDName", POINTER, POINTER)
    private val TYPE = AppleFunction(AppleLibrary.SYSTEM_CONFIGURATION, "SCNetworkInterfaceGetInterfaceType", POINTER, POINTER)
}

/** Looks at the network every few seconds, which costs next to nothing. */
class MacNetworkMonitor internal constructor(
    private val tables: () -> Map<String, Map<*, *>>, private val links: () -> List<Link>, private val hardware: () -> Map<String, String>, private val pause: Duration,
    private val own: () -> String?,
) : NetworkMonitor {
    /** [own] is the name of the interface that UniVPN's own VPN uses now, if there is one. */
    constructor(own: () -> String? = { null }) : this(MacNetwork::tables, MacNetwork::links, MacNetwork::hardware, 3.seconds, own)

    private val log = LoggerFactory.getLogger(javaClass)

    override fun status(): Flow<NetworkStatus> = flow {
        // Looking through the hardware takes longer, and is only needed when something was plugged in or out.
        var known: Pair<Set<String>, Map<String, String>>? = null
        while (true) {
            emit(
                try {
                    val links = links()
                    val names = links.map { it.name }.toSet()
                    val hardware = known?.takeIf { it.first == names } ?: (names to hardware()).also { known = it }
                    NetworkStatus.Available(snapshot(tables(), links, hardware.second, own()))
                } catch (e: MacException) {
                    log.warn("{}", e.message)
                    NetworkStatus.Unavailable("macOS doesn't answer questions about the network")
                } catch (e: IOException) {
                    log.warn("Could not read the network interfaces", e)
                    NetworkStatus.Unavailable("macOS doesn't answer questions about the network")
                },
            )
            delay(pause)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    internal companion object {
        private const val SERVICE = "Setup:/Network/Service/"
        private const val STATE = "State:/Network/Service/"
        private const val GLOBAL = "State:/Network/Global/"

        fun snapshot(tables: Map<String, Map<*, *>>, links: List<Link>, hardware: Map<String, String>, own: String? = null): NetworkSnapshot {
            /** The interface and router of each running service, for both kinds of address. */
            val running = tables.filterKeys { it.startsWith(STATE) && (it.endsWith("/IPv4") || it.endsWith("/IPv6")) }
                .map { (name, table) -> Running(name.removePrefix(STATE).substringBefore('/'), table["InterfaceName"] as? String, table["Router"] as? String) }
            // Java can leave out interfaces that have no address.
            val absent = hardware.keys - links.map { it.name }.toSet()
            val devices = (links + absent.sorted().map { Link(it, up = false, emptyList()) }).mapNotNull { link ->
                val kind = kind(link.name, hardware[link.name])
                // macOS always has some interfaces of its own, for AirDrop and the like. They have no address that others can reach.
                if (link.addresses.isEmpty() && (link.name !in hardware || kind !in HARDWARE)) return@mapNotNull null
                val routers = running.filter { it.device == link.name }.mapNotNull { it.router }.distinct()
                NetworkDevice(
                    link.name, kind, if (link.up && link.addresses.isNotEmpty()) DeviceState.CONNECTED else DeviceState.DISCONNECTED,
                    link.addresses, routers, routers.map { IpRoute(if (':' in it) "::/0" else "0.0.0.0/0", it, null) },
                )
            }
            val main = tables["${GLOBAL}IPv4"] ?: tables["${GLOBAL}IPv6"]
            val primary = (main?.get("PrimaryInterface") as? String)?.let { name -> devices.firstOrNull { it.name == name } }
            val vpns = vpns(tables, running)
            val fromSettings = running.filter { r -> vpns.any { it.id == r.service } }.mapNotNull { it.device }
            return NetworkSnapshot(
                when {
                    devices.none { it.state == DeviceState.CONNECTED } -> Connectivity.NONE
                    primary == null -> Connectivity.LIMITED
                    // macOS knows whether the internet can be reached, but tells only its own programs.
                    else -> Connectivity.UNKNOWN
                },
                primary, devices, dns(tables, running, devices, primary, main?.get("PrimaryService") as? String), vpns,
                foreignTunnels = devices.filter { it.kind == DeviceKind.TUNNEL && it.state == DeviceState.CONNECTED && it.name != own && it.name !in fromSettings }.map { it.name },
            )
        }

        private class Running(val service: String, val device: String?, val router: String?)

        private fun dns(tables: Map<String, Map<*, *>>, running: List<Running>, devices: List<NetworkDevice>, primary: NetworkDevice?, primaryService: String?): List<DnsServers> {
            fun servers(table: Map<*, *>, device: String?): DnsServers? = texts(table["ServerAddresses"]).ifEmpty { null }?.let { servers ->
                val domains = (listOfNotNull(table["DomainName"] as? String) + texts(table["SearchDomains"])).distinct()
                DnsServers(device, servers, domains, fromVpn = devices.any { it.name == device && it.kind == DeviceKind.TUNNEL })
            }
            val others = tables.filterKeys { it.startsWith(STATE) && it.endsWith("/DNS") }.mapNotNull { (name, table) ->
                val service = name.removePrefix(STATE).substringBefore('/')
                if (service == primaryService) null else servers(table, running.firstOrNull { it.service == service }?.device ?: table["InterfaceName"] as? String)
            }
            return listOfNotNull(tables["${GLOBAL}DNS"]?.let { servers(it, primary?.name) }) + others
        }

        private fun vpns(tables: Map<String, Map<*, *>>, running: List<Running>): List<SystemVpn> = tables.filterKeys { it.startsWith(SERVICE) && it.endsWith("/Interface") }.mapNotNull { (name, table) ->
            val id = name.removePrefix(SERVICE).substringBefore('/')
            val type = when (table["Type"]) {
                "VPN" -> "VPN"
                "IPSec" -> "IPsec"
                // Dial-up modems and some home connections also use PPP.
                "PPP" -> (table["SubType"] as? String)?.takeIf { it == "L2TP" || it == "PPTP" }
                else -> null
            } ?: return@mapNotNull null
            SystemVpn(id, tables["$SERVICE$id"]?.get("UserDefinedName") as? String ?: type, type, if (running.any { it.service == id }) SystemVpnState.ACTIVE else SystemVpnState.INACTIVE)
        }

        private fun texts(value: Any?): List<String> = (value as? List<*>).orEmpty().filterIsInstance<String>()

        fun kind(name: String, hardware: String?): DeviceKind = when {
            TUNNELS.any(name::startsWith) -> DeviceKind.TUNNEL
            hardware == "Ethernet" -> DeviceKind.ETHERNET
            hardware == "IEEE80211" -> DeviceKind.WIFI
            hardware == "WWAN" -> DeviceKind.MOBILE
            hardware in setOf("Bridge", "Bond", "VLAN") || VIRTUAL.any(name::startsWith) -> DeviceKind.VIRTUAL
            else -> DeviceKind.OTHER
        }

        private val HARDWARE = setOf(DeviceKind.ETHERNET, DeviceKind.WIFI, DeviceKind.MOBILE)
        private val TUNNELS = listOf("utun", "ppp", "ipsec", "tun", "tap")
        private val VIRTUAL = listOf("bridge", "vmnet", "vmenet", "feth")
    }
}
