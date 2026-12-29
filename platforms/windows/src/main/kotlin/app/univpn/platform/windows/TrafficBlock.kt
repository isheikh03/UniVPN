package app.univpn.platform.windows

import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.UUID

/** What stays possible while everything else is blocked. Networks are written like `10.0.0.0/8`, and single addresses without a size. */
data class Openings(
    val servers: List<String>,
    /** Networks that the user keeps outside the VPN. */
    val exclude: List<String>,
    /** The networks that this computer is part of. Name lookups there are blocked too, as the router would pass them on. */
    val local: List<String>,
    /** Those of them that exist only inside this computer, for virtual machines. */
    val inner: List<String>,
    /** The number of the VPN's network adapter, once there is one. */
    val tunnel: Long? = null,
)

/**
 * Blocks the internet with the filters of Windows itself (the Windows Filtering Platform), which its firewall uses as well.
 * They apply to every program, also to connections that are already open. They belong to no program, so they stay when
 * UniVPN ends or crashes, and are gone after a restart of Windows. All of this needs administrator rights.
 */
class TrafficBlock {
    private var current: Map<FilterKey, List<Condition>> = emptyMap()

    /** Blocks everything but [openings]. Later calls replace only what is different, in one step. */
    fun apply(openings: Openings) = session { engine, arena ->
        val wanted = plan(openings)
        if (current.isEmpty()) removeAll(engine, arena)
        change(engine) {
            if (current.isEmpty()) {
                check("Registering the kill switch", PROVIDER_ADD(engine, provider(arena), MemorySegment.NULL).value)
                check("Preparing the kill switch", SUBLAYER_ADD(engine, sublayer(arena), MemorySegment.NULL).value)
            }
            for ((key, conditions) in current) {
                if (wanted[key] != conditions) check("Changing the kill switch", FILTER_DELETE(engine, arena.guid(key.id)).value)
            }
            for ((key, conditions) in wanted) {
                if (current[key] != conditions) check("Setting up the kill switch", FILTER_ADD(engine, filter(arena, key, conditions), MemorySegment.NULL, MemorySegment.NULL).value)
            }
        }
        current = wanted
    }

    /** Asks Windows whether every filter is still there. */
    fun isComplete(): Boolean = current.isNotEmpty() && session { engine, arena ->
        current.keys.all { key ->
            val found = arena.allocate(POINTER)
            when (val code = FILTER_GET(engine, arena.guid(key.id), found).value) {
                0 -> { FREE(found); true }
                FILTER_NOT_FOUND -> false
                else -> throw WindowsException("Checking the kill switch", code)
            }
        }
    }

    /** Ends the block, also one of an earlier UniVPN. */
    fun remove() {
        session { engine, arena -> removeAll(engine, arena) }
        current = emptyMap()
    }

    /** Goes through every key that any version of UniVPN could have used, instead of trusting a list of them. */
    private fun removeAll(engine: MemorySegment, arena: Arena) {
        for (slot in 0 until SLOTS) gone(FILTER_DELETE(engine, arena.guid(id(FILTERS, slot))).value, FILTER_NOT_FOUND)
        gone(SUBLAYER_DELETE(engine, arena.guid(SUBLAYER)).value, SUBLAYER_NOT_FOUND)
        gone(PROVIDER_DELETE(engine, arena.guid(PROVIDER)).value, PROVIDER_NOT_FOUND)
    }

    private fun gone(code: Int, missing: Int) {
        if (code != missing) check("Removing the kill switch", code)
    }

    /** Either all of it takes effect or nothing. */
    private fun change(engine: MemorySegment, action: () -> Unit) {
        check("Changing the network filters", BEGIN(engine, 0).value)
        var done = false
        try {
            action()
            check("Turning on the kill switch", COMMIT(engine).value)
            done = true
        } finally {
            if (!done) ABORT(engine)
        }
    }

    private fun <T> session(action: (MemorySegment, Arena) -> T): T = Arena.ofConfined().use { arena ->
        val handle = arena.allocate(POINTER)
        check("Opening the network filters", OPEN(MemorySegment.NULL, WINDOWS_SIGN_IN, MemorySegment.NULL, MemorySegment.NULL, handle).value)
        val engine = handle.pointer(0)
        try { action(engine, arena) } finally { CLOSE(engine) }
    }

    private fun check(what: String, code: Int) {
        if (code != 0) throw WindowsException(what, code)
    }

    private fun provider(arena: Arena) = arena.allocate(64, 8).apply { guid(0, PROVIDER); name(arena, "UniVPN") }

    private fun sublayer(arena: Arena) = arena.allocate(72, 8).apply {
        guid(0, SUBLAYER)
        name(arena, "UniVPN kill switch")
        set(ValueLayout.ADDRESS, 40, arena.guid(PROVIDER))
        set(ValueLayout.JAVA_SHORT, 64, HIGHEST)
    }

    private fun filter(arena: Arena, key: FilterKey, conditions: List<Condition>) = arena.allocate(200, 8).apply {
        guid(0, key.id)
        name(arena, "UniVPN kill switch: ${key.rule.title}")
        set(ValueLayout.ADDRESS, 40, arena.guid(PROVIDER))
        guid(64, key.layer.id)
        guid(80, SUBLAYER)
        set(INT, 96, UINT8)
        set(ValueLayout.JAVA_BYTE, 104, key.rule.weight)
        set(INT, 112, conditions.size)
        if (conditions.isNotEmpty()) set(ValueLayout.ADDRESS, 120, conditions(arena, conditions))
        // Windows' firewall can still block what this lets through, but nothing else can let through what this blocks.
        set(INT, 128, if (key.rule.blocks) BLOCK else PERMIT)
    }

    private fun conditions(arena: Arena, conditions: List<Condition>): MemorySegment {
        val list = arena.allocate(CONDITION * conditions.size, 8)
        conditions.forEachIndexed { index, condition ->
            list.asSlice(index * CONDITION, CONDITION).apply {
                guid(0, condition.field.id)
                set(INT, 16, if (condition.field == Field.FLAGS) ALL_OF_THEM else EQUAL)
                value(arena, condition)
            }
        }
        return list
    }

    private fun MemorySegment.value(arena: Arena, condition: Condition) {
        when (condition) {
            is Condition.Number -> {
                set(INT, 24, condition.field.type)
                when (condition.field.type) {
                    UINT8 -> set(ValueLayout.JAVA_BYTE, 32, condition.value.toByte())
                    UINT16 -> set(ValueLayout.JAVA_SHORT, 32, condition.value.toShort())
                    else -> set(INT, 32, condition.value)
                }
            }
            is Condition.Device -> {
                set(INT, 24, UINT64)
                set(ValueLayout.ADDRESS, 32, arena.allocate(8, 8).also { it.set(ValueLayout.JAVA_LONG, 0, condition.adapter) })
            }
            is Condition.Network -> {
                val bytes = InetAddress.ofLiteral(condition.network.substringBefore('/')).address
                val bits = condition.network.substringAfter('/', "${bytes.size * 8}").toInt()
                if (bytes.size == 4) {
                    val mask = if (bits == 0) 0 else -1 shl (32 - bits)
                    val data = arena.allocate(8, 4)
                    // A number here, and not bytes in the order of the network.
                    data.set(INT, 0, ByteBuffer.wrap(bytes).int and mask)
                    data.set(INT, 4, mask)
                    set(INT, 24, V4_NETWORK)
                    set(ValueLayout.ADDRESS, 32, data)
                } else {
                    val data = arena.allocate(17, 4)
                    MemorySegment.copy(bytes, 0, data, ValueLayout.JAVA_BYTE, 0, bytes.size)
                    data.set(ValueLayout.JAVA_BYTE, 16, bits.toByte())
                    set(INT, 24, V6_NETWORK)
                    set(ValueLayout.ADDRESS, 32, data)
                }
            }
        }
    }

    /** Where Windows asks the filters. The numbers must stay the same in later versions, which may have to remove these. */
    internal enum class Layer(val number: Int, id: String, val family: Int, val forwards: Boolean = false) {
        CONNECT_V4(0, "c38d57d1-05a7-4c33-904f-7fbceee60e82", 4),
        CONNECT_V6(1, "4a72393b-319f-44bc-84c3-ba54dcb3b6b4", 6),
        ACCEPT_V4(2, "e1cd9fe7-f4b5-4273-96c0-592e487b8650", 4),
        ACCEPT_V6(3, "a3b42c97-9f04-4672-b87e-cee9c483257f", 6),

        /** What this computer passes on for others, such as virtual machines and Linux inside Windows. */
        FORWARD_V4(4, "a82acc24-4ee1-4ee1-b465-fd1d25cb10a4", 4, forwards = true),
        FORWARD_V6(5, "7b964818-19c7-493a-b71f-832c3684d28c", 6, forwards = true);

        val id: UUID = UUID.fromString(id)
    }

    /** The one with the highest [weight] that fits decides. */
    internal enum class Rule(val number: Int, val title: String, val weight: Byte, val blocks: Boolean = false) {
        LOOPBACK(0, "this computer itself", 15),
        SERVERS(1, "VPN servers", 14),
        TUNNEL(2, "the VPN", 13),
        NAMES(3, "name lookups outside the VPN", 12, blocks = true),
        EXCLUDED(4, "networks outside the VPN", 11),
        DHCP(5, "getting an address", 10),
        LOCAL(6, "the local network", 9),
        EVERYTHING(7, "everything else", 0, blocks = true),
    }

    internal data class FilterKey(val rule: Rule, val layer: Layer) {
        val id: UUID get() = id(FILTERS, rule.number * LAYERS + layer.number)
    }

    internal enum class Field(id: String, val type: Int = 0) {
        REMOTE_ADDRESS("b235ae9a-1d64-49b8-a44c-5ff3d9095045"),
        DESTINATION("2d79133b-b390-45c6-8699-acaceaafed33"),
        ADAPTER("4cd62a49-59c3-4969-b7f3-bda5d32890a4"),
        FORWARD_ADAPTER("1076b8a5-6323-4c5e-9810-e8d3fc9e6136"),
        PROTOCOL("3971ef2b-623e-4f9a-8cb1-6e79b806b9a7", UINT8),
        LOCAL_PORT("0c1ba1af-5765-453f-af22-a8f791ac775b", UINT16),
        REMOTE_PORT("c35a604d-d22b-4e1a-91b4-68f674ee674b", UINT16),
        FLAGS("632ce23b-5167-435c-86d7-e903684aa80c", UINT32);

        val id: UUID = UUID.fromString(id)
    }

    /** Of several in a row for the same field, one has to fit. Different fields all have to fit. */
    internal sealed interface Condition {
        val field: Field

        data class Network(override val field: Field, val network: String) : Condition
        data class Device(override val field: Field, val adapter: Long) : Condition
        data class Number(override val field: Field, val value: Int) : Condition
    }

    companion object {
        /** All filters that [openings] need. A rule without anything to let through is left out, as it would let everything through. */
        internal fun plan(openings: Openings): Map<FilterKey, List<Condition>> = buildMap {
            for (layer in Layer.entries) {
                fun networks(all: List<String>) = all.filter { (':' in it) == (layer.family == 6) }.distinct()
                    .map { Condition.Network(if (layer.forwards) Field.DESTINATION else Field.REMOTE_ADDRESS, it) }
                fun rule(rule: Rule, conditions: List<Condition>) { if (conditions.isNotEmpty()) put(FilterKey(rule, layer), conditions) }

                if (!layer.forwards) {
                    rule(Rule.LOOPBACK, listOf(Condition.Number(Field.FLAGS, IS_LOOPBACK)))
                    rule(Rule.SERVERS, networks(openings.servers))
                }
                openings.tunnel?.let { rule(Rule.TUNNEL, listOf(Condition.Device(if (layer.forwards) Field.FORWARD_ADAPTER else Field.ADAPTER, it))) }
                if (layer == Layer.CONNECT_V4 || layer == Layer.CONNECT_V6) {
                    rule(Rule.NAMES, listOf(Condition.Number(Field.REMOTE_PORT, DNS), Condition.Number(Field.PROTOCOL, UDP), Condition.Number(Field.PROTOCOL, TCP)))
                }
                rule(Rule.EXCLUDED, networks(openings.exclude))
                // The question goes to everyone on the local network, but the answer comes from an address that isn't known yet.
                if (layer == Layer.ACCEPT_V4) {
                    rule(Rule.DHCP, listOf(Condition.Number(Field.PROTOCOL, UDP), Condition.Number(Field.LOCAL_PORT, DHCP_CLIENT), Condition.Number(Field.REMOTE_PORT, DHCP_SERVER)))
                }
                rule(Rule.LOCAL, networks(if (layer.forwards) openings.inner else ALWAYS_LOCAL + openings.local))
                put(FilterKey(Rule.EVERYTHING, layer), emptyList())
            }
        }

        /** Never leaves the local network: addresses that computers give themselves, and messages to everyone there. */
        private val ALWAYS_LOCAL = listOf("169.254.0.0/16", "224.0.0.0/24", "239.0.0.0/8", "255.255.255.255", "fe80::/10", "ff02::/16", "ff05::/16")

        // Made up for UniVPN. They must never change, as a later version may have to remove what this one left behind.
        private val PROVIDER = UUID.fromString("5d0f3a52-9c1e-4b7a-8f56-2f1f6b8c7a10")
        private val SUBLAYER = UUID.fromString("5d0f3a53-9c1e-4b7a-8f56-2f1f6b8c7a10")
        private val FILTERS = UUID.fromString("7be10000-4a6d-4e0b-9d35-c1a7e2904f31")
        private const val LAYERS = 8
        private const val SLOTS = 128

        private fun id(base: UUID, slot: Int) = UUID(base.mostSignificantBits + (slot.toLong() shl 32), base.leastSignificantBits)

        private const val DNS = 53
        private const val DHCP_SERVER = 67
        private const val DHCP_CLIENT = 68
        private const val TCP = 6
        private const val UDP = 17
        private const val IS_LOOPBACK = 0x1

        private const val CONDITION = 40L
        private const val UINT8 = 1
        private const val UINT16 = 2
        private const val UINT32 = 3
        private const val UINT64 = 4
        private const val V4_NETWORK = 0x100
        private const val V6_NETWORK = 0x101
        private const val EQUAL = 0
        private const val ALL_OF_THEM = 6
        private const val BLOCK = 0x1001
        private const val PERMIT = 0x1002
        private const val HIGHEST: Short = -1
        private const val WINDOWS_SIGN_IN = 10
        private const val FILTER_NOT_FOUND = 0x80320003.toInt()
        private const val PROVIDER_NOT_FOUND = 0x80320005.toInt()
        private const val SUBLAYER_NOT_FOUND = 0x80320007.toInt()

        private fun Arena.guid(id: UUID): MemorySegment = allocate(16, 8).also { it.guid(0, id) }

        /** The first three parts are numbers, and the rest is bytes. */
        private fun MemorySegment.guid(offset: Long, id: UUID) {
            set(INT, offset, (id.mostSignificantBits ushr 32).toInt())
            set(ValueLayout.JAVA_SHORT, offset + 4, (id.mostSignificantBits ushr 16).toShort())
            set(ValueLayout.JAVA_SHORT, offset + 6, id.mostSignificantBits.toShort())
            MemorySegment.copy(ByteBuffer.allocate(8).putLong(id.leastSignificantBits).array(), 0, this, ValueLayout.JAVA_BYTE, offset + 8, 8)
        }

        private fun MemorySegment.name(arena: Arena, text: String) = set(ValueLayout.ADDRESS, 16, arena.wide(text))

        private val OPEN = WinFunction("fwpuclnt", "FwpmEngineOpen0", INT, POINTER, INT, POINTER, POINTER, POINTER)
        private val CLOSE = WinFunction("fwpuclnt", "FwpmEngineClose0", INT, POINTER)
        private val BEGIN = WinFunction("fwpuclnt", "FwpmTransactionBegin0", INT, POINTER, INT)
        private val COMMIT = WinFunction("fwpuclnt", "FwpmTransactionCommit0", INT, POINTER)
        private val ABORT = WinFunction("fwpuclnt", "FwpmTransactionAbort0", INT, POINTER)
        private val PROVIDER_ADD = WinFunction("fwpuclnt", "FwpmProviderAdd0", INT, POINTER, POINTER, POINTER)
        private val PROVIDER_DELETE = WinFunction("fwpuclnt", "FwpmProviderDeleteByKey0", INT, POINTER, POINTER)
        private val SUBLAYER_ADD = WinFunction("fwpuclnt", "FwpmSubLayerAdd0", INT, POINTER, POINTER, POINTER)
        private val SUBLAYER_DELETE = WinFunction("fwpuclnt", "FwpmSubLayerDeleteByKey0", INT, POINTER, POINTER)
        private val FILTER_ADD = WinFunction("fwpuclnt", "FwpmFilterAdd0", INT, POINTER, POINTER, POINTER, POINTER)
        private val FILTER_GET = WinFunction("fwpuclnt", "FwpmFilterGetByKey0", INT, POINTER, POINTER, POINTER)
        private val FILTER_DELETE = WinFunction("fwpuclnt", "FwpmFilterDeleteByKey0", INT, POINTER, POINTER)
        private val FREE = WinFunction("fwpuclnt", "FwpmFreeMemory0", null, POINTER)
    }
}

/**
 * Says that the internet is blocked. Every program can read this, while the filters themselves show only to administrators.
 * It is a key that Windows keeps in memory, so a restart removes it together with the filters.
 */
object BlockMarker {
    private const val KEY = "SOFTWARE\\UniVPN kill switch"
    private const val NAME = "State"

    val isSet: Boolean get() = WindowsRegistry.COMPUTER.text(KEY, NAME) != null
    fun set() = WindowsRegistry.COMPUTER.setUntilRestart(KEY, NAME, "blocking")
    fun remove() = WindowsRegistry.COMPUTER.remove(KEY, NAME)
}

/** Tries it like any other program. */
object WayOut {
    /**
     * True when something can still leave for the internet. Windows asks the filters only when a program really sends, so this
     * sends a single byte. The addresses are reserved for documentation and belong to nobody.
     */
    fun isOpen(): Boolean = leaves(StandardProtocolFamily.INET, "192.0.2.1") || leaves(StandardProtocolFamily.INET6, "2001:db8::1")

    private fun leaves(family: StandardProtocolFamily, target: String): Boolean = try {
        DatagramChannel.open(family).use {
            it.connect(InetSocketAddress(InetAddress.ofLiteral(target), DISCARD_PORT))
            it.write(ByteBuffer.allocate(1))
        }
        true
    } catch (_: IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false // This computer has no IPv6.
    }

    private const val DISCARD_PORT = 9
}
