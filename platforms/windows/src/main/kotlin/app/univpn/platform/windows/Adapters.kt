package app.univpn.platform.windows

import app.univpn.platform.Connectivity
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.IpRoute
import app.univpn.platform.NetworkDevice
import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.net.InetAddress

/** A network adapter and the DNS servers that Windows uses through it. */
data class Adapter(val device: NetworkDevice, val dns: List<String>, val domain: String?, val metric: Long)

/** What went through an adapter since it exists. */
data class AdapterCounters(val received: Long, val sent: Long)

/** Reads the network adapters. Changes nothing and needs no rights. */
object Adapters {
    private const val MORE_DATA = 111
    private const val NO_DATA = 232
    private const val WITH_GATEWAYS = 0x80
    private const val WITHOUT_ANYCAST_AND_MULTICAST = 0x2 or 0x4
    private val LIST = WinFunction("iphlpapi", "GetAdaptersAddresses", INT, INT, INT, POINTER, POINTER, POINTER)
    private val LUID = WinFunction("iphlpapi", "ConvertInterfaceAliasToLuid", INT, POINTER, POINTER)
    private val ENTRY = WinFunction("iphlpapi", "GetIfEntry2", INT, POINTER)
    private val HINT = WinFunction("iphlpapi", "GetNetworkConnectivityHint", INT, POINTER)

    fun read(): List<Adapter> = Arena.ofConfined().use { arena ->
        val size = arena.allocate(INT)
        var room = 16_384
        repeat(5) {
            val data = arena.allocate(room.toLong(), 8)
            size.set(INT, 0, room)
            when (val code = LIST(0, WITH_GATEWAYS or WITHOUT_ANYCAST_AND_MULTICAST, MemorySegment.NULL, data, size).value) {
                0 -> return parse(data)
                NO_DATA -> return emptyList()
                MORE_DATA -> room = size.int(0) + 4_096
                else -> throw WindowsException("Reading the network adapters", code)
            }
        }
        throw WindowsException("Reading the network adapters", MORE_DATA)
    }

    /** Null when there is no adapter with this name. */
    fun counters(name: String): AdapterCounters? = Arena.ofConfined().use { arena ->
        val row = arena.allocate(1_352, 8)
        if (LUID(arena.wide(name), row).value != 0 || ENTRY(row).value != 0) return null
        AdapterCounters(row.get(ValueLayout.JAVA_LONG, 1_208), row.get(ValueLayout.JAVA_LONG, 1_280))
    }

    /** The number that Windows' own functions know an adapter by. Null when there is none with this name. */
    fun number(name: String): Long? = Arena.ofConfined().use { arena ->
        val luid = arena.allocate(8, 8)
        if (LUID(arena.wide(name), luid).value == 0) luid.get(ValueLayout.JAVA_LONG, 0) else null
    }

    /** False for the adapters of VPNs. Null when the adapter doesn't exist. */
    fun isHardware(number: Long): Boolean? = Arena.ofConfined().use { arena ->
        val row = arena.allocate(1_352, 8)
        row.set(ValueLayout.JAVA_LONG, 0, number)
        if (ENTRY(row).value != 0) null else row.get(ValueLayout.JAVA_BYTE, 1_152).toInt() and 1 != 0
    }

    /** What Windows itself found out about the internet. Older versions can't tell. */
    fun connectivity(): Connectivity = Arena.ofConfined().use { arena ->
        val hint = arena.allocate(16, 8)
        try {
            if (HINT(hint).value != 0) return Connectivity.UNKNOWN
        } catch (_: NoSuchElementException) {
            return Connectivity.UNKNOWN
        }
        when (hint.int(0)) {
            1 -> Connectivity.NONE
            2 -> Connectivity.LIMITED
            3 -> Connectivity.FULL
            4 -> Connectivity.PORTAL
            else -> Connectivity.UNKNOWN
        }
    }

    /** Walks the list of IP_ADAPTER_ADDRESSES structures, for 64-bit Windows. */
    internal fun parse(first: MemorySegment): List<Adapter> = chain(first, 448).filter { it.int(100) != LOOPBACK }.map { adapter ->
        val up = adapter.int(104) == 1
        val name = adapter.pointer(72).wideText().orEmpty()
        val description = adapter.pointer(64).wideText().orEmpty()
        val metric = adapter.int(216).toUInt().toLong()
        val addresses = chain(adapter.pointer(24), 64).filter { it.int(40) != STILL_CHECKED }.mapNotNull { a -> address(a)?.let { "$it/${a.get(ValueLayout.JAVA_BYTE, 56).toUByte()}" } }
        val gateways = chain(adapter.pointer(208), 32).mapNotNull(::address)
        Adapter(
            NetworkDevice(
                name, kind(adapter.int(100), description), if (up) DeviceState.CONNECTED else DeviceState.DISCONNECTED,
                addresses, gateways, gateways.map { IpRoute(if (':' in it) "::/0" else "0.0.0.0/0", it, metric) },
            ),
            dns = if (up) chain(adapter.pointer(48), 32).mapNotNull(::address).filterNot { it.startsWith("fec0:") } else emptyList(),
            domain = adapter.pointer(56).wideText()?.ifEmpty { null }, metric,
        )
    }

    /** These structures all have the pointer to the next one at the same place. */
    private fun chain(first: MemorySegment, size: Long): List<MemorySegment> =
        generateSequence(first.sized(size)) { it.pointer(8).sized(size) }.toList()

    private fun MemorySegment.sized(size: Long) = if (address() == 0L) null else reinterpret(size)

    private fun address(holder: MemorySegment): String? {
        val socket = holder.pointer(16).sized(28) ?: return null
        val bytes = when (socket.get(ValueLayout.JAVA_SHORT, 0).toInt()) {
            2 -> socket.asSlice(4, 4)
            23 -> socket.asSlice(8, 16)
            else -> return null
        }.toArray(ValueLayout.JAVA_BYTE)
        return InetAddress.getByAddress(bytes).hostAddress
    }

    private const val LOOPBACK = 24

    /** Windows first asks around whether another computer has a new address. Until then nothing can use it. */
    private const val STILL_CHECKED = 1

    /** Tunnels of VPN programs call themselves all kinds of things, so their description decides too. */
    internal fun kind(type: Int, description: String): DeviceKind = when {
        type in setOf(23, 131) || TUNNELS.any { it in description.lowercase() } -> DeviceKind.TUNNEL
        VIRTUAL.any { it in description.lowercase() } -> DeviceKind.VIRTUAL
        type == 6 -> DeviceKind.ETHERNET
        type == 71 -> DeviceKind.WIFI
        type == 243 || type == 244 -> DeviceKind.MOBILE
        else -> DeviceKind.OTHER
    }

    private val TUNNELS = listOf("wireguard", "wintun", "openconnect", "tap-windows", "openvpn", "anyconnect", "fortinet", "tailscale", "vpn")
    private val VIRTUAL = listOf("hyper-v", "virtualbox", "vmware", "virtual switch", "wi-fi direct")
}
