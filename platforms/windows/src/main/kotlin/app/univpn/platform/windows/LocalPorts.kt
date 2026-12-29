package app.univpn.platform.windows

import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment

/** Which program waits behind a port of this computer. Any program can take a free port, also just before the one that was meant to. */
object LocalPorts {
    /** The process that listens at this IPv4 port, or null. */
    fun listener(port: Int): Long? = Arena.ofConfined().use { arena ->
        val size = arena.allocate(INT)
        var room = 16_384
        while (true) {
            val table = arena.allocate(room.toLong(), 8)
            size.set(INT, 0, room)
            when (val code = TABLE(table, size, 0, IPV4, LISTENERS_WITH_OWNER, 0).value) {
                0 -> return find(table, port)
                TOO_SMALL -> room = maxOf(room * 2, size.int(0))
                else -> throw WindowsException("Reading the open ports", code)
            }
        }
        @Suppress("UNREACHABLE_CODE") null
    }

    /** A count, then for each port: state, own address, own port with its bytes swapped, other address, other port, process. */
    internal fun find(table: MemorySegment, port: Int): Long? = (0 until table.int(0)).map { 4L + it * ROW }.firstOrNull { row ->
        val number = table.int(row + 8)
        (number and 0xff shl 8 or (number shr 8 and 0xff)) == port
    }?.let { table.int(it + 20).toUInt().toLong() }

    private const val ROW = 24L
    private const val IPV4 = 2
    private const val LISTENERS_WITH_OWNER = 3
    private const val TOO_SMALL = 122
    private val TABLE = WinFunction("iphlpapi", "GetExtendedTcpTable", INT, POINTER, POINTER, INT, INT, INT, INT)
}
