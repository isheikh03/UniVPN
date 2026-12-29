package app.univpn.platform.macos

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What a VPN's own network interface gets. Networks and addresses are written like `10.0.0.0/8`, with numbers only. */
data class TunnelPlan(val addresses: List<String>, val networks: List<String>, val mtu: Int?)

/**
 * Sets up the network interface of a VPN. Needs administrator rights. Addresses and routes belong to that interface alone and
 * go away with it, also in a crash, so there is nothing of the computer's own network that would have to be restored.
 */
object TunnelSetup {
    /** Returns the networks that macOS already sends through another interface and didn't give to this one. */
    fun apply(device: String, plan: TunnelPlan): List<String> {
        plan.mtu?.let { change(IPV4, SET_MTU, Messages.number(device, it)) }
        plan.addresses.forEach { text ->
            val ip = address(text)
            if (ip.address.size == 4) change(IPV4, ADD_IPV4, Messages.ipv4(device, ip)) else change(IPV6, ADD_IPV6, Messages.ipv6(device, ip))
        }
        change(IPV4, SET_FLAGS, Messages.flags(device, UP or RUNNING))
        val index = Arena.ofConfined().use { INDEX.int(it.allocateFrom(device)) }
        if (index == 0) throw MacException("Finding the VPN's network interface", NO_DEVICE)
        return plan.networks.filterNot { network ->
            try {
                route(Messages.route(ADD, network, device, index))
                true
            } catch (e: MacException) {
                if (e.code != EXISTS) throw e
                false
            }
        }
    }

    /** Takes away the route to a VPN's server that OpenVPN sets outside its own interface, for the case that OpenVPN can't do it any more. */
    fun removeRoute(server: InetAddress) = try {
        route(Messages.route(DELETE, "${server.hostAddress}/${server.address.size * 8}", null, 0))
    } catch (e: MacException) {
        if (e.code != NOT_FOUND) throw e else Unit
    }

    private fun change(family: Int, request: Long, message: ByteArray) = socket(family, DATAGRAM) { number, arena -> CONTROL(number, request, native(arena, message)) }
    private fun route(message: ByteArray) = socket(ROUTES, RAW) { number, arena -> WRITE(number, native(arena, message), message.size.toLong()) }

    private fun socket(family: Int, type: Int, use: (Int, Arena) -> Unit) = Arena.ofConfined().use { arena ->
        val number = SOCKET(family, type, 0).toInt()
        try { use(number, arena) } finally { CLOSE(number) }
        Unit
    }

    private fun native(arena: Arena, message: ByteArray): MemorySegment = arena.allocate(message.size.toLong(), 8).also { MemorySegment.copy(message, 0, it, BYTE, 0, message.size) }

    internal fun address(text: String): InetAddress = InetAddress.ofLiteral(text.substringBefore('/'))

    private const val IPV4 = 2
    private const val IPV6 = 30
    private const val ROUTES = 17
    private const val DATAGRAM = 2
    private const val RAW = 3
    private const val UP = 0x1
    private const val RUNNING = 0x40
    private const val ADD = 1
    private const val DELETE = 2
    private const val NOT_FOUND = 3
    private const val NO_DEVICE = 6
    private const val EXISTS = 17

    // SIOCSIFMTU, SIOCSIFFLAGS, SIOCAIFADDR and SIOCAIFADDR_IN6: a letter, a number, and the size of the message, which is read.
    private const val SET_MTU = 0x80206934
    private const val SET_FLAGS = 0x80206910
    private const val ADD_IPV4 = 0x8040691a
    private const val ADD_IPV6 = 0x8080691a

    private val INDEX = AppleFunction(AppleLibrary.SYSTEM, "if_nametoindex", INT, POINTER)
    private val SOCKET = SystemCall("Talking to the network", "socket", INT, INT, INT)
    private val CONTROL = SystemCall("Setting up the VPN's network interface", "ioctl", INT, LONG, POINTER, fixed = 2)
    private val WRITE = SystemCall("Setting the VPN's routes", "write", INT, POINTER, LONG, result = LONG)
    private val CLOSE = SystemCall("Talking to the network", "close", INT)
}

/** What the core of macOS wants to read. Both kinds of Mac write numbers with the small end first, but addresses are always the other way round. */
internal object Messages {
    private const val NAME = 16
    private const val IPV4: Byte = 2
    private const val IPV6: Byte = 30
    private const val LINK: Byte = 18
    private const val VERSION: Byte = 5
    private const val HEADER = 92
    private const val IS_UP = 0x1
    private const val ONE_COMPUTER = 0x4
    private const val STATIC = 0x800
    private const val HAS_TARGET = 0x1
    private const val HAS_WAY = 0x2
    private const val HAS_MASK = 0x4

    private fun message(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    private fun named(size: Int, device: String): ByteBuffer = message(size).apply {
        val name = device.toByteArray(Charsets.US_ASCII)
        require(name.size < NAME) { "The name of the interface is too long" }
        put(name).position(NAME)
    }

    /** `struct ifreq` with one number. */
    fun number(device: String, value: Int): ByteArray = named(32, device).putInt(value).array()

    /** `struct ifreq` with flags. */
    fun flags(device: String, value: Int): ByteArray = named(32, device).putShort(value.toShort()).array()

    /** `struct ifaliasreq`: the own address, the one of the other end, and the mask. Alone on this network, so other networks come only from the list of routes. */
    fun ipv4(device: String, ip: InetAddress): ByteArray = named(64, device).endpoint(ip.address).endpoint(ip.address).endpoint(mask(32, 4)).array()

    /** `struct in6_aliasreq`: the own address, no other end, the mask, no flags, and valid for ever. */
    fun ipv6(device: String, ip: InetAddress): ByteArray = named(128, device).endpoint(ip.address).apply { position(position() + 28) }.endpoint(mask(128, 16))
        .putInt(120, -1).putInt(124, -1).array()

    /** `struct rt_msghdr` with the network, the interface if there is one, and the mask unless the network is a single computer. */
    fun route(kind: Int, network: String, device: String?, index: Int): ByteArray {
        val target = TunnelSetup.address(network).address
        val bits = network.substringAfter('/').toInt()
        // OpenVPN writes even a single computer as a network, and a route is only found again when it is written in the same way.
        val single = device != null && bits == target.size * 8
        val message = message(HEADER + 2 * 28 + 20)
        message.position(HEADER)
        message.endpoint(target)
        if (device != null) message.link(device, index)
        if (!single) message.endpoint(mask(bits, target.size))
        val size = message.position()
        message.putShort(0, size.toShort()).put(2, VERSION).put(3, kind.toByte())
        message.putInt(8, IS_UP or STATIC or if (single) ONE_COMPUTER else 0)
        message.putInt(12, HAS_TARGET or (if (device != null) HAS_WAY else 0) or if (single) 0 else HAS_MASK)
        message.putInt(20, 1)
        return message.array().copyOf(size)
    }

    /** `struct sockaddr_in` or `struct sockaddr_in6`, each beginning with its own size. */
    private fun ByteBuffer.endpoint(address: ByteArray): ByteBuffer {
        val start = position()
        if (address.size == 4) put(16).put(IPV4).putShort(0).put(address).position(start + 16)
        else put(28).put(IPV6).putShort(0).putInt(0).put(address).position(start + 28)
        return this
    }

    /** `struct sockaddr_dl`. */
    private fun ByteBuffer.link(device: String, index: Int) {
        val start = position()
        val name = device.toByteArray(Charsets.US_ASCII)
        put(20).put(LINK).putShort(index.toShort()).put(1).put(name.size.toByte()).putShort(0).put(name.copyOf(minOf(name.size, 12)))
        position(start + 20)
    }

    private fun mask(bits: Int, size: Int) = ByteArray(size) { i -> (0xff shl (8 - (bits - 8 * i).coerceIn(0, 8))).toByte() }
}
