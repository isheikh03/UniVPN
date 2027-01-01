package app.univpn.engine.networkmanager

import app.univpn.engine.EngineEvent
import app.univpn.platform.linux.Addresses
import app.univpn.platform.linux.KernelRoutes
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.Variant
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Removes D-Bus wrappers. */
internal object Values {
    fun plain(value: Any?): Any? = when (value) {
        is Variant<*> -> plain(value.value)
        is DBusPath -> value.path
        is Map<*, *> -> value.entries.associate { plain(it.key) to plain(it.value) }
        is List<*> -> value.map(::plain)
        else -> value
    }

    fun strings(map: Map<String, String>) = Variant(map, "a{ss}")
    fun list(items: List<String>) = Variant(items, "as")
    fun maps(items: List<Map<String, Variant<*>>>) = Variant(items, "aa{sv}")
}

internal data class Counters(val receivedBytes: Long, val sentBytes: Long, val receivedPackets: Long, val sentPackets: Long)

/** Identifies one tunnel interface. A recreated interface has another index even if its name is the same. */
internal data class DeviceIdentity(val name: String, val index: Int, val addresses: Set<String>)

/** Read-only facts about network interfaces from the kernel. */
internal open class TunnelSystem(
    private val devices: Path = Path.of("/sys/class/net"),
) {
    fun deviceWith(addresses: List<String>): String? = try {
        addresses.firstNotNullOfOrNull { NetworkInterface.getByInetAddress(InetAddress.getByName(it))?.name }
    } catch (_: SocketException) {
        null
    }

    fun identify(device: String?): DeviceIdentity? = try {
        device?.let(NetworkInterface::getByName)?.let { nic ->
            DeviceIdentity(nic.name, nic.index, nic.inetAddresses.asSequence().map(Addresses::text).filterNot { it.startsWith("fe80:") }.toSet())
        }
    } catch (_: SocketException) {
        null
    }

    /**
     * NetworkManager can call a VPN active although its interface was replaced: OpenVPN recreates it when
     * the server hands out another address, and the routes are gone from then on.
     */
    open fun isIntact(tunnel: DeviceIdentity): Boolean {
        val now = identify(tunnel.name) ?: return false
        return now.index == tunnel.index && now.addresses.containsAll(tunnel.addresses)
    }

    /**
     * An interface name that is not in use, such as univpn0, and wasn't lately. NetworkManager forgets an interface a
     * moment after the kernel does, and crashes when a new one takes the same name in between.
     */
    fun freeName(prefix: String): String = generateSequence { "$prefix${number.getAndUpdate { (it + 1) % 100 }}" }.first { !Files.exists(devices.resolve(it)) }

    /** Null when the interface no longer exists. */
    fun counters(device: String): Counters? = try {
        fun value(name: String) = Files.readString(devices.resolve(device).resolve("statistics").resolve(name)).trim().toLong()
        Counters(value("rx_bytes"), value("tx_bytes"), value("rx_packets"), value("tx_packets"))
    } catch (_: IOException) {
        null
    }

    /** The interface through which the kernel would reach the internet, or null if there is no way. */
    open fun wayOut(ipv6: Boolean): String? = KernelRoutes.wayOut(ipv6)

    fun isBlocked() = wayOut(ipv6 = false) == null && wayOut(ipv6 = true) == null

    /** All interfaces, to find the one a plugin created. */
    open fun names(): Set<String> = try {
        Files.list(devices).use { all -> all.map { it.fileName.toString() }.toList().toSet() }
    } catch (_: IOException) {
        emptySet()
    }

    private companion object {
        /** Shared by everything that makes interfaces, and different after a restart of UniVPN. */
        val number = AtomicInteger(Random.nextInt(100))
    }
}

/** Turns interface counters into traffic since the connection was made, and notices silence from the server. */
internal class Meter(
    private val system: TunnelSystem,
    private val device: String?,
    /** Average packet size up to which sent packets are the protocol's own upkeep and expect no reply. */
    private val chatter: Int = 0,
    /**
     * False for a VPN that carries only its own networks. Programs, and NetworkManager's own check for internet access, send things
     * there that nobody answers, so silence says nothing about the server.
     */
    private val telling: Boolean = true,
    private val nanos: () -> Long = System::nanoTime,
) {
    private val start = read(device)
    private var last = start
    private var heard = nanos()
    private var whenHeard = start

    private fun read(device: String?) = device?.let(system::counters) ?: Counters(0, 0, 0, 0)

    fun read(): EngineEvent.Traffic {
        // An interface that is being removed reads as null. Keep the last totals.
        val now = device?.let(system::counters) ?: last
        if (now.receivedPackets != last.receivedPackets) {
            heard = nanos()
            whenHeard = now
        }
        last = now
        val packets = now.sentPackets - whenHeard.sentPackets
        // A tunnel that never carried an answer has no internet to offer. The dashboard finds that out with websites.
        val silent = telling && (chatter > 0 || now.receivedPackets > start.receivedPackets) && nanos() - heard > SILENCE_NANOS && packets >= SILENT_PACKETS && now.sentBytes - whenHeard.sentBytes > packets * chatter
        return EngineEvent.Traffic(
            (now.receivedBytes - start.receivedBytes).coerceAtLeast(0), (now.sentBytes - start.sentBytes).coerceAtLeast(0), !silent,
        )
    }

    companion object {
        /** WireGuard keepalives are about 40 bytes and are counted, unlike OpenVPN's pings. */
        const val WIREGUARD_CHATTER = 64
        private const val SILENCE_NANOS = 15_000_000_000
        private const val SILENT_PACKETS = 5
    }
}
