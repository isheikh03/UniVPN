package app.univpn.platform.windows

import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.net.InetAddress

/** What a VPN's own network adapter gets. Networks and addresses are written like `10.0.0.0/8`. */
data class AdapterPlan(val addresses: List<String>, val networks: List<String>, val dns: List<String>, val domain: String?, val mtu: Int?)

/**
 * Sets up the network adapter of a VPN. Needs administrator rights. Everything belongs to that adapter alone and goes away
 * with it, also in a crash, so there is nothing of the computer's own network that would have to be restored.
 */
object AdapterSetup {
    /** [index] is the number Windows gave the adapter. */
    fun apply(index: Int, plan: AdapterPlan) = Arena.ofConfined().use { arena ->
        val luid = arena.allocate(8, 8)
        check("Finding the VPN's network adapter", LUID(index, luid).value)
        val adapter = luid.get(ValueLayout.JAVA_LONG, 0)
        for (family in plan.addresses.map { family(address(it)) }.distinct()) configure(arena, adapter, family, plan.mtu)
        plan.addresses.forEach { addAddress(arena, adapter, it) }
        plan.networks.forEach { addRoute(arena, adapter, it) }
        for (family in listOf(IPV4, IPV6)) {
            val servers = plan.dns.filter { family(InetAddress.ofLiteral(it)) == family }
            if (servers.isNotEmpty() || (family == IPV4 && plan.domain != null)) setDns(arena, luid, family, servers, plan.domain)
        }
    }

    private fun configure(arena: Arena, adapter: Long, family: Short, mtu: Int?) {
        val row = arena.allocate(168, 8)
        INIT_INTERFACE(row)
        row.set(ValueLayout.JAVA_SHORT, 0, family)
        row.set(ValueLayout.JAVA_LONG, 8, adapter)
        var code = GET_INTERFACE(row).value
        // Windows needs a moment before a new adapter takes addresses.
        for (attempt in 1..READY_TRIES) {
            if (code != NOT_FOUND) break
            Thread.sleep(READY_PAUSE)
            code = GET_INTERFACE(row).value
        }
        check("Reading the VPN's network adapter", code)
        row.set(ValueLayout.JAVA_BYTE, 44, 0) // Not a metric that Windows works out.
        row.set(INT, 144, 0) // Windows returns a value here that it doesn't take back.
        row.set(INT, 148, 1)
        mtu?.let { row.set(INT, 152, if (family == IPV6) maxOf(it, SMALLEST_IPV6) else it) }
        check("Setting up the VPN's network adapter", SET_INTERFACE(row).value)
    }

    private fun addAddress(arena: Arena, adapter: Long, address: String) {
        val row = arena.allocate(80, 8)
        INIT_ADDRESS(row)
        val ip = address(address)
        put(row, 0, ip)
        row.set(ValueLayout.JAVA_LONG, 32, adapter)
        // Alone on this network, so other networks come only from the list of routes.
        row.set(ValueLayout.JAVA_BYTE, 60, (ip.address.size * 8).toByte())
        row.set(INT, 64, USABLE)
        val code = ADD_ADDRESS(row).value
        if (code != EXISTS) check("Giving the VPN's network adapter its address", code)
    }

    private fun addRoute(arena: Arena, adapter: Long, network: String) {
        val row = arena.allocate(104, 8)
        INIT_ROUTE(row)
        val ip = address(network)
        row.set(ValueLayout.JAVA_LONG, 0, adapter)
        put(row, 12, ip)
        row.set(ValueLayout.JAVA_BYTE, 40, network.substringAfter('/').toInt().toByte())
        // The next hop stays empty: a tunnel has only one other end.
        row.set(ValueLayout.JAVA_SHORT, 44, family(ip))
        row.set(INT, 84, 0)
        val code = ADD_ROUTE(row).value
        if (code != EXISTS) check("Adding a route of the VPN", code)
    }

    private fun setDns(arena: Arena, luid: MemorySegment, family: Short, servers: List<String>, domain: String?) {
        // Windows takes this one by value. For a value of this size that means a pointer, on the processors that UniVPN runs on.
        val guid = arena.allocate(16, 8)
        check("Finding the VPN's network adapter", GUID(luid, guid).value)
        val settings = arena.allocate(64, 8)
        settings.set(INT, 0, 1)
        settings.set(ValueLayout.JAVA_LONG, 8, (if (servers.isEmpty()) 0L else DNS_SERVERS) or (if (family == IPV6) DNS_IPV6 else 0L) or (if (domain == null) 0L else DNS_DOMAIN or DNS_SEARCH))
        domain?.let { settings.set(ValueLayout.ADDRESS, 16, arena.wide(it)) }
        if (servers.isNotEmpty()) settings.set(ValueLayout.ADDRESS, 24, arena.wide(servers.joinToString(",")))
        domain?.let { settings.set(ValueLayout.ADDRESS, 32, arena.wide(it)) }
        check("Setting the DNS servers of the VPN", SET_DNS(guid, settings).value)
    }

    private fun check(what: String, code: Int) {
        if (code != 0) throw WindowsException(what, code)
    }

    private fun address(network: String): InetAddress = InetAddress.ofLiteral(network.substringBefore('/'))
    private fun family(address: InetAddress): Short = if (address.address.size == 4) IPV4 else IPV6

    /** The family, a port that isn't used, and the address, which for IPv6 comes after another unused number. */
    private fun put(row: MemorySegment, offset: Long, address: InetAddress) {
        val bytes = address.address
        row.set(ValueLayout.JAVA_SHORT, offset, family(address))
        MemorySegment.copy(bytes, 0, row, ValueLayout.JAVA_BYTE, offset + if (bytes.size == 4) 4 else 8, bytes.size)
    }

    private const val IPV4: Short = 2
    private const val IPV6: Short = 23
    private const val SMALLEST_IPV6 = 1_280
    private const val USABLE = 4
    private const val EXISTS = 5010
    private const val NOT_FOUND = 1168
    private const val READY_TRIES = 50
    private const val READY_PAUSE = 100L
    private const val DNS_IPV6 = 0x1L
    private const val DNS_SERVERS = 0x2L
    private const val DNS_SEARCH = 0x4L
    private const val DNS_DOMAIN = 0x20L
    private val LUID = WinFunction("iphlpapi", "ConvertInterfaceIndexToLuid", INT, INT, POINTER)
    private val GUID = WinFunction("iphlpapi", "ConvertInterfaceLuidToGuid", INT, POINTER, POINTER)
    private val INIT_INTERFACE = WinFunction("iphlpapi", "InitializeIpInterfaceEntry", null, POINTER)
    private val GET_INTERFACE = WinFunction("iphlpapi", "GetIpInterfaceEntry", INT, POINTER)
    private val SET_INTERFACE = WinFunction("iphlpapi", "SetIpInterfaceEntry", INT, POINTER)
    private val INIT_ADDRESS = WinFunction("iphlpapi", "InitializeUnicastIpAddressEntry", null, POINTER)
    private val ADD_ADDRESS = WinFunction("iphlpapi", "CreateUnicastIpAddressEntry", INT, POINTER)
    private val INIT_ROUTE = WinFunction("iphlpapi", "InitializeIpForwardEntry", null, POINTER)
    private val ADD_ROUTE = WinFunction("iphlpapi", "CreateIpForwardEntry2", INT, POINTER)

    /** Since Windows 10 version 2004. */
    private val SET_DNS = WinFunction("iphlpapi", "SetInterfaceDnsSettings", INT, POINTER, POINTER)
}
