package app.univpn.platform.macos

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Path

/** The line to a program that runs with administrator rights. macOS makes it for these two alone, so nothing else can listen or talk on it. */
class AdministratorLine(val input: InputStream, val output: OutputStream, private val end: () -> Unit) : AutoCloseable {
    /** The program notices this as the end of its input. */
    override fun close() = end()
}

/**
 * Starts programs with administrator rights. macOS itself asks for the password, and UniVPN never sees it.
 *
 * Apple calls this function outdated and wants a background service instead, but macOS only takes that from makers with a paid account.
 */
object Administrator {
    /** [reason] is shown above the question for the password. Null when the user says no. Waits for the answer. */
    fun start(program: Path, argument: String, reason: String): AdministratorLine? = Arena.ofConfined().use { arena ->
        val right = items(arena, arena.allocateFrom("system.privilege.admin"), MemorySegment.NULL, 0)
        val text = arena.allocateFrom(reason)
        val prompt = items(arena, arena.allocateFrom("prompt"), text, text.byteSize() - 1)
        val pointer = arena.allocate(POINTER)
        val asked = CREATE.int(right, prompt, INTERACTION or EXTEND or KEEP_FOR_START, pointer)
        if (asked == CANCELLED || asked == DENIED) return null
        if (asked != 0) throw MacException("Asking for administrator rights", asked)
        val permission = pointer.get(ValueLayout.ADDRESS, 0)
        try {
            val arguments = arena.allocate(2 * POINTER.byteSize(), POINTER.byteAlignment())
            arguments.set(ValueLayout.ADDRESS, 0, arena.allocateFrom(argument))
            val started = EXECUTE.int(permission, arena.allocateFrom("$program"), 0, arguments, pointer)
            if (started == CANCELLED || started == DENIED) return null
            if (started != 0) throw MacException("Starting the part with administrator rights", started)
        } finally {
            // Otherwise other programs could use the same permission for some minutes.
            FREE.int(permission, DESTROY)
        }
        line(pointer.get(ValueLayout.ADDRESS, 0))
    }

    /** For the started program itself: at first it only acts as the administrator, and programs that it starts would not. Returns who started it. */
    fun become(): Int {
        val user = USER.int()
        if (ACTING_USER.int() != 0) throw MacException("Working as administrator", NOT_PERMITTED)
        SET_GROUP(0)
        SET_USER(0)
        return user
    }

    /** A table with one entry: its name, the size and place of its value, and flags that are always 0. */
    private fun items(arena: Arena, name: MemorySegment, value: MemorySegment, size: Long): MemorySegment {
        val item = arena.allocate(32, 8)
        item.set(ValueLayout.ADDRESS, 0, name)
        item.set(LONG, 8, size)
        item.set(ValueLayout.ADDRESS, 16, value)
        return arena.allocate(16, 8).also { it.set(INT, 0, 1); it.set(ValueLayout.ADDRESS, 8, item) }
    }

    private fun line(file: MemorySegment): AdministratorLine {
        val number = NUMBER(file).toInt()
        val input = object : InputStream() {
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }

            override fun read(target: ByteArray, offset: Int, length: Int): Int = if (length == 0) 0 else Arena.ofConfined().use { arena ->
                val part = arena.allocate(minOf(length, PART).toLong())
                val size = said { READ(number, part, part.byteSize()) }.toInt()
                MemorySegment.copy(part, BYTE, 0, target, offset, size)
                part.fill(0)
                if (size == 0) -1 else size
            }
        }
        val output = object : OutputStream() {
            override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

            override fun write(source: ByteArray, offset: Int, length: Int) = Arena.ofConfined().use { arena ->
                val all = arena.allocate(maxOf(1, length).toLong())
                MemorySegment.copy(source, offset, all, BYTE, 0, length)
                var done = 0L
                while (done < length) done += said { WRITE(number, all.asSlice(done), length - done) }
                all.fill(0) // It can be a password.
                Unit
            }
        }
        // Only ends the conversation. A number that is given back could soon belong to another file, while something still reads here.
        return AdministratorLine(input, output) { try { SHUTDOWN(number, BOTH_WAYS) } catch (_: MacException) { /* The other side was faster. */ } }
    }

    private fun said(call: () -> Long): Long {
        while (true) {
            try {
                return call()
            } catch (e: MacException) {
                if (e.code != INTERRUPTED) throw IOException(e.message, e)
            }
        }
    }

    private const val INTERACTION = 1
    private const val EXTEND = 2
    private const val DESTROY = 8
    private const val KEEP_FOR_START = 16
    private const val DENIED = -60005
    private const val CANCELLED = -60006
    private const val NOT_PERMITTED = 1
    private const val INTERRUPTED = 4
    private const val BOTH_WAYS = 2
    private const val PART = 16_384

    private val CREATE = AppleFunction(AppleLibrary.SECURITY, "AuthorizationCreate", INT, POINTER, POINTER, INT, POINTER)
    private val EXECUTE = AppleFunction(AppleLibrary.SECURITY, "AuthorizationExecuteWithPrivileges", INT, POINTER, POINTER, INT, POINTER, POINTER)
    private val FREE = AppleFunction(AppleLibrary.SECURITY, "AuthorizationFree", INT, POINTER, INT)
    private val USER = AppleFunction(AppleLibrary.SYSTEM, "getuid", INT)
    private val ACTING_USER = AppleFunction(AppleLibrary.SYSTEM, "geteuid", INT)
    private val SET_GROUP = SystemCall("Working as administrator", "setgid", INT)
    private val SET_USER = SystemCall("Working as administrator", "setuid", INT)
    private val NUMBER = SystemCall("Opening the line", "fileno", POINTER)
    private val READ = SystemCall("Reading", "read", INT, POINTER, LONG, result = LONG)
    private val WRITE = SystemCall("Writing", "write", INT, POINTER, LONG, result = LONG)
    private val SHUTDOWN = SystemCall("Closing the line", "shutdown", INT, INT)
}
