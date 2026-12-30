package app.univpn.platform.windows

import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Path

/**
 * A program that a service of Windows started for the user. Such a service can allow the user less than Java asks for, as
 * OpenVPN's does, and Java then says that the program has ended while it runs. This asks only for what is needed.
 */
class OtherProcess private constructor(private val handle: MemorySegment) : AutoCloseable {
    val isAlive: Boolean get() = WAIT(handle, 0).value == STILL_RUNNING

    /** When it started, in Windows' own count. With the number of the process, it tells it from every other one. */
    val started: Long = Arena.ofConfined().use { arena ->
        val times = arena.allocate(4 * TIME, TIME)
        val answer = TIMES(handle, times, times.asSlice(TIME), times.asSlice(2 * TIME), times.asSlice(3 * TIME))
        if (answer.value == 0) 0 else times.get(ValueLayout.JAVA_LONG, 0)
    }

    fun kill() {
        val answer = END(handle, 1)
        if (answer.value == 0 && isAlive) throw WindowsException("Ending a program", answer.lastError)
    }

    override fun close() { CLOSE(handle) }

    companion object {
        /** Null if there is no such process any more. */
        fun open(pid: Long): OtherProcess? {
            val answer = OPEN(SYNCHRONIZE or QUERY_INFORMATION or TERMINATE, 0, pid.toInt())
            if (answer.pointer.address() != 0L) return OtherProcess(answer.pointer)
            if (answer.lastError == NO_SUCH_PROCESS) return null
            throw WindowsException("Opening a program", answer.lastError)
        }

        /** The program file of a process, or null when it has ended or this account may not know. */
        fun program(pid: Long): Path? = Arena.ofConfined().use { arena ->
            val process = OPEN(QUERY_LIMITED_INFORMATION, 0, pid.toInt()).pointer
            if (process.address() == 0L) return null
            try {
                val text = arena.allocate(LONGEST_PATH * 2L, 2)
                val size = arena.allocate(INT).also { it.set(INT, 0, LONGEST_PATH) }
                if (IMAGE(process, 0, text, size).value == 0) null else Path.of(text.getString(0, Charsets.UTF_16LE))
            } finally {
                CLOSE(process)
            }
        }

        private const val QUERY_LIMITED_INFORMATION = 0x1000
        private const val LONGEST_PATH = 32_767
        private const val TERMINATE = 0x1
        private const val QUERY_INFORMATION = 0x400
        private const val SYNCHRONIZE = 0x100000
        private const val STILL_RUNNING = 258
        private const val NO_SUCH_PROCESS = 87
        private const val TIME = 8L
        private val OPEN = WinFunction("kernel32", "OpenProcess", POINTER, INT, INT, INT)
        private val IMAGE = WinFunction("kernel32", "QueryFullProcessImageNameW", INT, POINTER, INT, POINTER, POINTER)
        private val WAIT = WinFunction("kernel32", "WaitForSingleObject", INT, POINTER, INT)
        private val TIMES = WinFunction("kernel32", "GetProcessTimes", INT, POINTER, POINTER, POINTER, POINTER, POINTER)
        private val END = WinFunction("kernel32", "TerminateProcess", INT, POINTER, INT)
        private val CLOSE = WinFunction("kernel32", "CloseHandle", INT, POINTER)
    }
}
