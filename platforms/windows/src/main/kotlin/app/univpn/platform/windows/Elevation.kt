package app.univpn.platform.windows

import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Path

/** A program that runs with administrator rights. Closing this doesn't end it, which UniVPN couldn't do anyway. */
interface ElevatedProgram : AutoCloseable {
    val pid: Long
    val isAlive: Boolean

    /** Null when it still runs after this time. */
    fun result(millis: Int): Int?
    override fun close()
}

/** Single steps that need an administrator. Windows asks the user each time. */
object Elevation {
    /** The program's result, or null when the user said no. Waits until it has ended. */
    fun run(program: Path, arguments: List<String>): Int? = start(program, arguments)?.use { it.result(PATIENCE) ?: throw WindowsException("Waiting for a program", TIMEOUT) }

    /** Null when the user said no. Waits only for their answer. */
    fun start(program: Path, arguments: List<String>): ElevatedProgram? = Arena.ofConfined().use { arena ->
        val request = arena.allocate(SIZE, 8)
        request.set(INT, 0, SIZE.toInt())
        request.set(INT, 4, KEEP_PROCESS or WAIT_FOR_START)
        fun text(offset: Long, value: String) = request.set(ValueLayout.ADDRESS, offset, arena.wide(value))
        text(16, "runas")
        text(24, "$program")
        text(32, arguments.joinToString(" ", transform = ::quoted))
        val answer = EXECUTE(request)
        if (answer.value == 0) return if (answer.lastError == CANCELLED) null else throw WindowsException("Asking for administrator rights", answer.lastError)
        Elevated(request.pointer(104))
    }

    private class Elevated(private val process: MemorySegment) : ElevatedProgram {
        override val pid: Long = PID(process).value.toUInt().toLong()
        override val isAlive: Boolean get() = WAIT(process, 0).value != 0

        override fun result(millis: Int): Int? = Arena.ofConfined().use { arena ->
            if (WAIT(process, millis).value != 0) return null
            val code = arena.allocate(INT)
            val read = EXIT_CODE(process, code)
            if (read.value == 0) throw WindowsException("Reading a program's result", read.lastError)
            code.int(0)
        }

        override fun close() { CLOSE(process) }
    }

    /** For Windows' rules of splitting a command line. */
    fun quoted(option: String): String =
        if (option.isNotEmpty() && option.none { it.isWhitespace() || it == '"' }) option
        else "\"" + option.replace(Regex("(\\\\*)\""), "$1$1\\\\\"").replace(Regex("(\\\\+)$"), "$1$1") + "\""

    private const val SIZE = 112L
    private const val KEEP_PROCESS = 0x40
    private const val WAIT_FOR_START = 0x100
    private const val CANCELLED = 1223
    private const val TIMEOUT = 1460
    private const val PATIENCE = 60_000
    private val EXECUTE = WinFunction("shell32", "ShellExecuteExW", INT, POINTER)
    private val WAIT = WinFunction("kernel32", "WaitForSingleObject", INT, POINTER, INT)
    private val PID = WinFunction("kernel32", "GetProcessId", INT, POINTER)
    private val EXIT_CODE = WinFunction("kernel32", "GetExitCodeProcess", INT, POINTER, POINTER)
    private val CLOSE = WinFunction("kernel32", "CloseHandle", INT, POINTER)
}

/** Windows' own encryption for files that only this computer can read. */
object ProtectedData {
    /** [name] is stored with it. Services of this computer can decrypt it too, so the file still has to be in a private folder. */
    fun encrypt(data: ByteArray, name: String): ByteArray = Arena.ofConfined().use { arena ->
        val bytes = arena.allocate(data.size.toLong())
        try {
            MemorySegment.copy(data, 0, bytes, ValueLayout.JAVA_BYTE, 0, data.size)
            val input = blob(arena, data.size, bytes)
            val output = blob(arena, 0, MemorySegment.NULL)
            val answer = PROTECT(input, arena.wide(name), MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, WITHOUT_QUESTIONS or FOR_THIS_COMPUTER, output)
            if (answer.value == 0) throw WindowsException("Encrypting", answer.lastError)
            val result = output.pointer(8)
            try { result.reinterpret(output.int(0).toLong()).toArray(ValueLayout.JAVA_BYTE) } finally { FREE(result) }
        } finally {
            bytes.fill(0)
        }
    }

    private fun blob(arena: Arena, size: Int, data: MemorySegment) = arena.allocate(16, 8).apply { set(INT, 0, size); set(ValueLayout.ADDRESS, 8, data) }

    private const val WITHOUT_QUESTIONS = 0x1
    private const val FOR_THIS_COMPUTER = 0x4
    private val PROTECT = WinFunction("crypt32", "CryptProtectData", INT, POINTER, POINTER, POINTER, POINTER, POINTER, INT, POINTER)
    private val FREE = WinFunction("kernel32", "LocalFree", POINTER, POINTER)
}
