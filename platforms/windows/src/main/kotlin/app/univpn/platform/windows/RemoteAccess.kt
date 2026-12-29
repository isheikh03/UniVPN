package app.univpn.platform.windows

import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.net.InetAddress
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** The VPN types that Windows connects by itself. */
enum class RemoteAccessKind(internal val strategy: Int, internal val device: String) {
    L2TP(3, "WAN Miniport (L2TP)"), SSTP(5, "WAN Miniport (SSTP)"), IKEV2(7, "WAN Miniport (IKEv2)")
}

/** [name] is also what Windows calls the network adapter. [dns] has at most two IPv4 addresses, and replaces the servers of the VPN. */
data class RemoteAccessEntry(val name: String, val kind: RemoteAccessKind, val server: String, val allTraffic: Boolean, val dns: List<String> = emptyList())

/** Where dialing is. [error] is 0 as long as nothing went wrong. */
data class DialStep(val state: Int, val error: Int) {
    val connected: Boolean get() = state == CONNECTED && error == 0
    val ended: Boolean get() = error != 0 || state == DISCONNECTED

    companion object {
        const val AUTHENTICATE = 5
        const val AUTHENTICATED = 14
        const val CONNECTED = 0x2000
        const val DISCONNECTED = 0x2001
    }
}

/** Since the connection was made. Windows has only 32 bits for each number, so they start again at 0 after 4 GiB. */
data class RemoteAccessCounters(val receivedBytes: UInt, val sentBytes: UInt, val receivedPackets: UInt, val sentPackets: UInt)

/** The VPN client of Windows, called Remote Access Service. Ordinary users may use it for connections of their own. */
interface RemoteAccess {
    /** Replaces an entry of the same name. The password is not part of it, but Windows keeps [presharedKey], encrypted, until [remove]. */
    fun save(entry: RemoteAccessEntry, presharedKey: CharArray?)
    fun remove(name: String)

    /** Forgets every entry. No connection may be open. */
    fun clear()

    /** Returns at once. [onStep] is called on a thread of Windows. Every connection must be ended with [hangUp], also after an error. */
    fun dial(name: String, user: String, password: CharArray, onStep: (DialStep) -> Unit): Long

    /** Null when the connection doesn't exist any more. */
    fun state(connection: Long): DialStep?

    /** Null when Windows can't tell. */
    fun traffic(connection: Long): RemoteAccessCounters?

    /** Waits until Windows has taken the connection down. */
    fun hangUp(connection: Long)

    /** Connections made from UniVPN's own list, also by a UniVPN that crashed. */
    fun open(): List<Long>

    /** Windows' own words for an error, in the user's language. */
    fun message(error: Int): String?
}

/** [phonebook] is a list of connections that only UniVPN uses, so those that the user made in Windows are never touched. */
class WindowsRemoteAccess(private val phonebook: Path) : RemoteAccess {
    override fun save(entry: RemoteAccessEntry, presharedKey: CharArray?): Unit = Arena.ofConfined().use { arena ->
        if (Files.notExists(phonebook)) Files.createFile(phonebook)
        val book = arena.wide("$phonebook")
        val name = arena.wide(entry.name)
        val data = arena.allocate(ENTRY_SIZE, 8)
        fill(data, entry, presharedKey != null)
        check("Preparing the connection", SET_ENTRY(book, name, data, ENTRY_SIZE.toInt(), MemorySegment.NULL, 0))
        if (presharedKey == null) return
        val secret = arena.allocate(1_068, 8)
        try {
            secret.set(INT, 0, 1_068)
            secret.set(INT, 4, PRESHARED_KEY)
            secret.put(522, 257, presharedKey)
            check("Saving the shared key", SET_CREDENTIALS(book, name, secret, 0))
        } finally {
            secret.fill(0)
        }
    }

    /** Windows still works on a connection for a moment after it says that it is gone. Another one that starts before that fails with error 720. */
    override fun remove(name: String): Unit = Arena.ofConfined().use { arena ->
        val end = System.nanoTime() + PATIENCE
        while (true) {
            val code = DELETE_ENTRY(arena.wide("$phonebook"), arena.wide(name)).value
            if (code == 0 || code == NO_PHONEBOOK || code == NO_ENTRY) return
            if (code != STILL_CONNECTED || System.nanoTime() > end) throw WindowsException("Removing the connection", code)
            Thread.sleep(50)
        }
    }

    /** Each entry is removed by Windows, so that it forgets the shared keys too. */
    override fun clear() {
        if (Files.notExists(phonebook)) return
        entries().forEach(::remove)
        // Windows may have removed the empty list itself.
        Files.deleteIfExists(phonebook)
    }

    private fun entries(): List<String> = Arena.ofConfined().use { arena ->
        val size = arena.allocate(INT)
        val count = arena.allocate(INT)
        var room = 8
        while (true) {
            val all = arena.allocate(NAME_SIZE * room, 8)
            all.set(INT, 0, NAME_SIZE.toInt())
            size.set(INT, 0, (NAME_SIZE * room).toInt())
            when (val code = ENTRIES(MemorySegment.NULL, arena.wide("$phonebook"), all, size, count).value) {
                0 -> return List(count.int(0)) { all.asSlice(it * NAME_SIZE + 4, 514).getString(0, Charsets.UTF_16LE) }
                TOO_SMALL -> room = (size.int(0) / NAME_SIZE).toInt() + 4
                else -> throw WindowsException("Reading the list of connections", code)
            }
        }
        @Suppress("UNREACHABLE_CODE") emptyList()
    }

    override fun dial(name: String, user: String, password: CharArray, onStep: (DialStep) -> Unit): Long = Arena.ofConfined().use { arena ->
        val id = ids.incrementAndGet()
        listeners[id] = onStep
        val data = arena.allocate(2_120, 8)
        val connection = arena.allocate(POINTER)
        try {
            data.set(INT, 0, 2_120)
            data.put(4, 257, name.toCharArray())
            data.put(1_034, 257, user.toCharArray())
            data.put(1_548, 257, password)
            data.set(ValueLayout.JAVA_LONG_UNALIGNED, 2_100, id)
            val answer = DIAL(MemorySegment.NULL, arena.wide("$phonebook"), data, NOTIFY_WITH_ID, callback, connection)
            val handle = connection.pointer(0).address()
            if (answer.value != 0) {
                listeners.remove(id)
                if (handle != 0L) hangUp(handle)
                throw WindowsException("Connecting", answer.value)
            }
            dialed[handle] = id
            handle
        } finally {
            data.fill(0)
        }
    }

    override fun state(connection: Long): DialStep? = Arena.ofConfined().use { arena ->
        val status = arena.allocate(608, 8)
        status.set(INT, 0, 608)
        if (STATUS(MemorySegment.ofAddress(connection), status).value == 0) DialStep(status.int(4), status.int(8)) else null
    }

    override fun traffic(connection: Long): RemoteAccessCounters? = Arena.ofConfined().use { arena ->
        val data = arena.allocate(60, 8)
        data.set(INT, 0, 60)
        if (STATISTICS(MemorySegment.ofAddress(connection), data).value != 0) return null
        fun number(offset: Long) = data.int(offset).toUInt()
        RemoteAccessCounters(receivedBytes = number(8), sentBytes = number(4), receivedPackets = number(16), sentPackets = number(12))
    }

    override fun hangUp(connection: Long) {
        // An error here means that it is already gone.
        HANG_UP(MemorySegment.ofAddress(connection)).value
        val end = System.nanoTime() + PATIENCE
        while (state(connection) != null && System.nanoTime() < end) Thread.sleep(50)
        dialed.remove(connection)?.let(listeners::remove)
    }

    override fun open(): List<Long> = Arena.ofConfined().use { arena ->
        val size = arena.allocate(INT)
        val count = arena.allocate(INT)
        var room = 8
        while (true) {
            val all = arena.allocate(CONNECTION_SIZE * room, 8)
            all.set(INT, 0, CONNECTION_SIZE.toInt())
            size.set(INT, 0, (CONNECTION_SIZE * room).toInt())
            when (val code = CONNECTIONS(all, size, count).value) {
                0 -> return List(count.int(0)) { all.asSlice(it * CONNECTION_SIZE, CONNECTION_SIZE) }
                    .filter { isOwn(it.asSlice(818, 520).getString(0, Charsets.UTF_16LE)) }.map { it.pointer(4).address() }
                TOO_SMALL -> room = (size.int(0) / CONNECTION_SIZE).toInt() + 4
                else -> throw WindowsException("Reading the connections", code)
            }
        }
        @Suppress("UNREACHABLE_CODE") emptyList()
    }

    /** Windows can write the same path in more than one way, for example with short folder names like RUNNER~1. */
    private fun isOwn(book: String): Boolean = book.equals("$phonebook", ignoreCase = true) || try {
        book.isNotEmpty() && Files.isSameFile(Path.of(book), phonebook)
    } catch (_: IOException) { false } catch (_: InvalidPathException) { false }

    override fun message(error: Int): String? = Arena.ofConfined().use { arena ->
        val text = arena.allocate(1_024, 2)
        if (ERROR_TEXT(error, text, 512).value == 0) text.getString(0, Charsets.UTF_16LE).trim().ifEmpty { null } else null
    }

    private fun check(what: String, answer: WinFunction.Answer) {
        if (answer.value != 0) throw WindowsException(what, answer.value)
    }

    internal companion object {
        const val ENTRY_SIZE = 6_724L
        private const val CONNECTION_SIZE = 1_388L
        private const val NAME_SIZE = 1_048L
        private const val PRESHARED_KEY = 0x10
        private const val NOTIFY_WITH_ID = 2
        private const val TOO_SMALL = 603
        private const val NO_PHONEBOOK = 621
        private const val NO_ENTRY = 623
        private const val STILL_CONNECTED = 817
        private const val PATIENCE = 10_000_000_000

        /** Fills a RASENTRY. Its layout, like the others here, was measured with a C compiler and Microsoft's header, whose structures are packed to 4 bytes. */
        fun fill(data: MemorySegment, entry: RemoteAccessEntry, presharedKey: Boolean) {
            // IKEv2 signs in with EAP and the others with MS-CHAPv2: passwords are never sent themselves, and nothing goes unencrypted.
            var options = 0x1000 or if (entry.kind == RemoteAccessKind.IKEV2) 0x20000 else 0x20000000
            // Others in the VPN can't reach the shared files of this computer, but it can reach theirs.
            var more = 0x1 or 0x4
            if (entry.allTraffic) { options = options or 0x10; more = more or 0x2000 }
            if (entry.dns.isNotEmpty()) options = options or 0x4
            if (presharedKey) more = more or 0x10
            data.set(INT, 0, ENTRY_SIZE.toInt())
            data.set(INT, 4, options)
            data.put(38, 129, entry.server.toCharArray())
            entry.dns.take(2).forEachIndexed { i, address -> MemorySegment.copy(InetAddress.getByName(address).address, 0, data, ValueLayout.JAVA_BYTE, 304L + 4 * i, 4) }
            data.set(INT, 324, 0x4 or 0x8) // IPv4 and IPv6.
            data.set(INT, 328, 1) // PPP.
            data.put(1_892, 17, "vpn".toCharArray())
            data.put(1_926, 129, entry.kind.device.toCharArray())
            data.set(INT, 3_496, 2) // A VPN.
            data.set(INT, 3_500, 1) // Encryption is required.
            if (entry.kind == RemoteAccessKind.IKEV2) data.set(INT, 3_504, 26) // EAP-MSCHAPv2.
            data.set(INT, 4_044, entry.kind.strategy)
            data.set(INT, 4_048, more)
        }

        /** Text in a field with room for [room] letters, the zero at the end included. */
        private fun MemorySegment.put(offset: Long, room: Int, text: CharArray) {
            require(text.size < room) { "Too long for Windows" }
            text.forEachIndexed { i, c -> set(ValueLayout.JAVA_CHAR_UNALIGNED, offset + 2L * i, c) }
        }

        private val ids = AtomicLong()
        private val listeners = ConcurrentHashMap<Long, (DialStep) -> Unit>()
        private val dialed = ConcurrentHashMap<Long, Long>()

        /** Called by Windows. An exception here would end the whole program. */
        @JvmStatic
        @Suppress("unused", "UNUSED_PARAMETER")
        fun onDial(id: Long, part: Int, connection: MemorySegment, message: Int, state: Int, error: Int, extended: Int): Int {
            try { listeners[id]?.invoke(DialStep(state, error)) } catch (_: Exception) { /* The state is also asked for regularly. */ }
            return 1
        }

        private val callback: MemorySegment by lazy {
            val long = Long::class.javaPrimitiveType
            val int = Int::class.javaPrimitiveType
            val target = MethodHandles.lookup().findStatic(
                WindowsRemoteAccess::class.java, "onDial", MethodType.methodType(int, long, int, MemorySegment::class.java, int, int, int, int),
            )
            Linker.nativeLinker().upcallStub(target, FunctionDescriptor.of(INT, ValueLayout.JAVA_LONG, INT, POINTER, INT, INT, INT, INT), Arena.global())
        }

        private const val DLL = "rasapi32"
        private val SET_ENTRY = WinFunction(DLL, "RasSetEntryPropertiesW", INT, POINTER, POINTER, POINTER, INT, POINTER, INT)
        private val DELETE_ENTRY = WinFunction(DLL, "RasDeleteEntryW", INT, POINTER, POINTER)
        private val SET_CREDENTIALS = WinFunction(DLL, "RasSetCredentialsW", INT, POINTER, POINTER, POINTER, INT)
        private val DIAL = WinFunction(DLL, "RasDialW", INT, POINTER, POINTER, POINTER, INT, POINTER, POINTER)
        private val STATUS = WinFunction(DLL, "RasGetConnectStatusW", INT, POINTER, POINTER)
        private val STATISTICS = WinFunction(DLL, "RasGetConnectionStatistics", INT, POINTER, POINTER)
        private val HANG_UP = WinFunction(DLL, "RasHangUpW", INT, POINTER)
        private val CONNECTIONS = WinFunction(DLL, "RasEnumConnectionsW", INT, POINTER, POINTER, POINTER)
        private val ENTRIES = WinFunction(DLL, "RasEnumEntriesW", INT, POINTER, POINTER, POINTER, POINTER, POINTER)
        private val ERROR_TEXT = WinFunction(DLL, "RasGetErrorStringW", INT, INT, POINTER, INT)
    }
}
