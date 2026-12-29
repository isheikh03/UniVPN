package app.univpn.platform.windows

import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment

/** Makes Windows end helper programs when UniVPN ends, also when it crashes. */
object ChildProcesses {
    /** Windows ends everything in a job when the last program that holds it is gone. UniVPN holds it until then. */
    private val job: MemorySegment by lazy {
        val answer = CREATE_JOB(MemorySegment.NULL, MemorySegment.NULL)
        if (answer.pointer.address() == 0L) throw WindowsException("Creating a job", answer.lastError)
        Arena.ofConfined().use { arena ->
            val limits = arena.allocate(LIMITS_SIZE, 8)
            limits.set(INT, LIMIT_FLAGS, END_WITH_JOB)
            val set = SET_JOB(answer.pointer, EXTENDED_LIMITS, limits, LIMITS_SIZE.toInt())
            if (set.value == 0) throw WindowsException("Setting up a job", set.lastError)
        }
        answer.pointer
    }

    fun adopt(process: Process) {
        val handle = OPEN(TERMINATE or SET_QUOTA, 0, process.pid().toInt())
        if (handle.pointer.address() == 0L) {
            // It has ended by itself already.
            if (!process.isAlive) return
            throw WindowsException("Opening a program", handle.lastError)
        }
        try {
            val assigned = ASSIGN(job, handle.pointer)
            if (assigned.value == 0 && process.isAlive) throw WindowsException("Adding a program to a job", assigned.lastError)
        } finally {
            CLOSE(handle.pointer)
        }
    }

    /** The process that started this one, or null. Unlike Java's own way, it also works for programs with more rights. */
    fun parent(pid: Long): Long? {
        val list = SNAPSHOT(PROCESSES, 0).pointer
        if (list.address() == -1L) return null
        try {
            Arena.ofConfined().use { arena ->
                val entry = arena.allocate(ENTRY_SIZE, 8)
                entry.set(INT, 0, ENTRY_SIZE.toInt())
                var more = FIRST(list, entry).value
                while (more != 0) {
                    if (entry.int(8).toUInt().toLong() == pid) return entry.int(32).toUInt().toLong()
                    more = NEXT(list, entry).value
                }
            }
        } finally {
            CLOSE(list)
        }
        return null
    }

    /**
     * Presses Ctrl+C for a program that has no window, so that it can end properly. UniVPN joins the program's invisible
     * console for that and gets the signal too, which it ignores from then on. So only a UniVPN that ends soon may do this.
     */
    fun interrupt(process: Process): Boolean {
        LEAVE_CONSOLE()
        if (JOIN_CONSOLE(process.pid().toInt()).value == 0) return false
        IGNORE_SIGNALS(MemorySegment.NULL, 1)
        return SIGNAL(CTRL_C, 0).value != 0
    }

    private const val PROCESSES = 0x2
    private const val ENTRY_SIZE = 568L
    private const val CTRL_C = 0
    private val SNAPSHOT = WinFunction("kernel32", "CreateToolhelp32Snapshot", POINTER, INT, INT)
    private val FIRST = WinFunction("kernel32", "Process32FirstW", INT, POINTER, POINTER)
    private val NEXT = WinFunction("kernel32", "Process32NextW", INT, POINTER, POINTER)
    private val JOIN_CONSOLE = WinFunction("kernel32", "AttachConsole", INT, INT)
    private val LEAVE_CONSOLE = WinFunction("kernel32", "FreeConsole", INT)
    private val IGNORE_SIGNALS = WinFunction("kernel32", "SetConsoleCtrlHandler", INT, POINTER, INT)
    private val SIGNAL = WinFunction("kernel32", "GenerateConsoleCtrlEvent", INT, INT, INT)
    private const val LIMITS_SIZE = 144L
    private const val LIMIT_FLAGS = 16L
    private const val END_WITH_JOB = 0x2000
    private const val EXTENDED_LIMITS = 9
    private const val TERMINATE = 0x1
    private const val SET_QUOTA = 0x100
    private val CREATE_JOB = WinFunction("kernel32", "CreateJobObjectW", POINTER, POINTER, POINTER)
    private val SET_JOB = WinFunction("kernel32", "SetInformationJobObject", INT, POINTER, INT, POINTER, INT)
    private val ASSIGN = WinFunction("kernel32", "AssignProcessToJobObject", INT, POINTER, POINTER)
    private val OPEN = WinFunction("kernel32", "OpenProcess", POINTER, INT, INT, INT)
    private val CLOSE = WinFunction("kernel32", "CloseHandle", INT, POINTER)
}
