package app.univpn.platform.windows

import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

enum class ServiceState { STOPPED, STARTING, STOPPING, RUNNING }

/** [error] says why a service stopped by itself. The service gives its own meaning to it, or Windows does. [pid] is 0 when it doesn't run. */
data class ServiceStatus(val state: ServiceState, val error: Int, val pid: Long = 0)

/** The background services of Windows. */
object Services {
    /** Null when this service doesn't exist, or when this account may not start and stop it, or when it runs [command] no longer. */
    fun status(name: String, command: String): ServiceStatus? = use(name, START or STOP or QUERY_STATUS or QUERY_CONFIG) { service, arena ->
        if (command(service, arena) != command) return@use null
        val status = arena.allocate(PROCESS_STATUS, 4)
        check("Asking about a service", STATUS(service, 0, status, PROCESS_STATUS.toInt(), arena.allocate(INT)))
        val state = when (status.int(4)) {
            1 -> ServiceState.STOPPED
            2 -> ServiceState.STARTING
            3 -> ServiceState.STOPPING
            else -> ServiceState.RUNNING
        }
        ServiceStatus(state, if (status.int(12) == ITS_OWN_ERROR) status.int(16) else status.int(12), status.int(28).toUInt().toLong())
    }

    /** The service gets [arguments] after its own name. */
    fun start(name: String, arguments: List<String> = emptyList()) {
        use(name, START) { service, arena ->
            val texts = if (arguments.isEmpty()) MemorySegment.NULL else arena.allocate(POINTER, arguments.size.toLong())
            arguments.forEachIndexed { i, text -> texts.setAtIndex(ValueLayout.ADDRESS, i.toLong(), arena.wide(text)) }
            var answer = START_SERVICE(service, arguments.size, texts)
            // Windows starts one service at a time, so this one may have to wait, above all just after the computer was started.
            for (attempt in 1..LOCKED_TRIES) {
                if (answer.value != 0 || answer.lastError != LOCKED) break
                Thread.sleep(LOCKED_PAUSE)
                answer = START_SERVICE(service, arguments.size, texts)
            }
            if (answer.lastError != ALREADY_RUNNING) check("Starting a service", answer)
        }
    }

    fun stop(name: String) {
        use(name, STOP) { service, arena ->
            val answer = CONTROL(service, 1, arena.allocate(28, 4))
            if (answer.lastError != NOT_RUNNING) check("Stopping a service", answer)
        }
    }

    /**
     * Adds a service that the account [owner] can start and stop, but not change. It never starts by itself.
     * This needs administrator rights. A service of the same name is replaced. [ownIdentity]: WireGuard asks for it.
     */
    fun create(name: String, title: String, command: String, owner: String, ownIdentity: Boolean = false) = Arena.ofConfined().use { arena ->
        val manager = opened("Opening the list of services", MANAGER(MemorySegment.NULL, MemorySegment.NULL, CONNECT or CREATE))
        try {
            remove(manager, name, arena)
            // Two names, and an empty one after the last.
            val needs = arena.wide("Nsi\u0000TcpIp\u0000")
            val service = opened(
                "Adding a service",
                CREATE_SERVICE(manager, arena.wide(name), arena.wide(title), EVERYTHING, OWN_PROCESS, ON_DEMAND, 1, arena.wide(command), MemorySegment.NULL, MemorySegment.NULL, needs, MemorySegment.NULL, MemorySegment.NULL),
            )
            try {
                if (ownIdentity) check("Setting up a service", CONFIG2(service, SID_INFO, arena.allocate(INT).also { it.set(INT, 0, SID_UNRESTRICTED) }))
                val rights = arena.allocate(POINTER)
                check("Reading the rights for a service", FROM_TEXT(arena.wide(rights(owner)), 1, rights, MemorySegment.NULL))
                try {
                    check("Setting the rights of a service", SECURITY(service, DACL, rights.pointer(0)))
                } finally {
                    FREE(rights.pointer(0))
                }
            } catch (e: WindowsException) {
                DELETE_SERVICE(service)
                throw e
            } finally {
                CLOSE(service)
            }
        } finally {
            CLOSE(manager)
        }
    }

    /** Also needs administrator rights. */
    fun remove(name: String) = Arena.ofConfined().use { arena ->
        val manager = opened("Opening the list of services", MANAGER(MemorySegment.NULL, MemorySegment.NULL, CONNECT))
        try { remove(manager, name, arena) } finally { CLOSE(manager) }
    }

    private fun remove(manager: MemorySegment, name: String, arena: Arena) {
        // Windows forgets it only when nobody looks at it any more.
        repeat(20) {
            val old = OPEN(manager, arena.wide(name), STOP or DELETE)
            if (old.pointer.address() == 0L) return if (old.lastError == UNKNOWN) Unit else throw WindowsException("Opening a service", old.lastError)
            CONTROL(old.pointer, 1, arena.allocate(28, 4))
            DELETE_SERVICE(old.pointer)
            CLOSE(old.pointer)
            Thread.sleep(300)
        }
        throw WindowsException("Removing a service", MARKED_FOR_DELETION)
    }

    /** The system and administrators may do what they usually may. The owner may look, start and stop. */
    internal fun rights(owner: String): String {
        require(ACCOUNT.matches(owner)) { "Not an account" }
        return "D:(A;;CCLCSWRPWPDTLOCRRC;;;SY)(A;;CCDCLCSWRPWPDTLOCRSDRCWDWO;;;BA)(A;;CCLCSWRPWPLORC;;;$owner)"
    }

    private fun command(service: MemorySegment, arena: Arena): String? {
        val data = arena.allocate(8_192, 8)
        check("Reading a service", QUERY(service, data, 8_192, arena.allocate(INT)))
        return data.pointer(16).wideText()
    }

    private fun <T> use(name: String, access: Int, block: (MemorySegment, Arena) -> T): T? = Arena.ofConfined().use { arena ->
        val manager = opened("Opening the list of services", MANAGER(MemorySegment.NULL, MemorySegment.NULL, CONNECT))
        try {
            val service = OPEN(manager, arena.wide(name), access)
            if (service.pointer.address() == 0L) {
                if (service.lastError == UNKNOWN || service.lastError == DENIED || service.lastError == MARKED_FOR_DELETION) return null
                throw WindowsException("Opening a service", service.lastError)
            }
            try { block(service.pointer, arena) } finally { CLOSE(service.pointer) }
        } finally {
            CLOSE(manager)
        }
    }

    private fun opened(what: String, answer: WinFunction.Answer): MemorySegment =
        if (answer.pointer.address() == 0L) throw WindowsException(what, answer.lastError) else answer.pointer

    private fun check(what: String, answer: WinFunction.Answer) {
        if (answer.value == 0) throw WindowsException(what, answer.lastError)
    }

    /** People, on this computer, in a company's network or in the cloud. Never a group. */
    private val ACCOUNT = Regex("S-1-(5-21|12-1)(-\\d{1,10}){4}")

    private const val PROCESS_STATUS = 36L
    private const val CONNECT = 0x1
    private const val CREATE = 0x2
    private const val QUERY_CONFIG = 0x1
    private const val QUERY_STATUS = 0x4
    private const val START = 0x10
    private const val STOP = 0x20
    private const val DELETE = 0x10000
    private const val EVERYTHING = 0xF01FF
    private const val OWN_PROCESS = 0x10
    private const val ON_DEMAND = 3
    private const val SID_INFO = 5
    private const val SID_UNRESTRICTED = 1
    private const val DACL = 4
    private const val DENIED = 5
    private const val LOCKED = 1055
    private const val LOCKED_TRIES = 50
    private const val LOCKED_PAUSE = 200L
    private const val ALREADY_RUNNING = 1056
    private const val UNKNOWN = 1060
    private const val NOT_RUNNING = 1062
    private const val ITS_OWN_ERROR = 1066
    private const val MARKED_FOR_DELETION = 1072
    private val MANAGER = WinFunction("advapi32", "OpenSCManagerW", POINTER, POINTER, POINTER, INT)
    private val OPEN = WinFunction("advapi32", "OpenServiceW", POINTER, POINTER, POINTER, INT)
    private val CLOSE = WinFunction("advapi32", "CloseServiceHandle", INT, POINTER)
    private val STATUS = WinFunction("advapi32", "QueryServiceStatusEx", INT, POINTER, INT, POINTER, INT, POINTER)
    private val QUERY = WinFunction("advapi32", "QueryServiceConfigW", INT, POINTER, POINTER, INT, POINTER)
    private val START_SERVICE = WinFunction("advapi32", "StartServiceW", INT, POINTER, INT, POINTER)
    private val CONTROL = WinFunction("advapi32", "ControlService", INT, POINTER, INT, POINTER)
    private val DELETE_SERVICE = WinFunction("advapi32", "DeleteService", INT, POINTER)
    private val CONFIG2 = WinFunction("advapi32", "ChangeServiceConfig2W", INT, POINTER, INT, POINTER)
    private val SECURITY = WinFunction("advapi32", "SetServiceObjectSecurity", INT, POINTER, INT, POINTER)
    private val FROM_TEXT = WinFunction("advapi32", "ConvertStringSecurityDescriptorToSecurityDescriptorW", INT, POINTER, INT, POINTER, POINTER)
    private val FREE = WinFunction("kernel32", "LocalFree", POINTER, POINTER)
    private val CREATE_SERVICE = WinFunction(
        "advapi32", "CreateServiceW", POINTER, POINTER, POINTER, POINTER, INT, INT, INT, INT, POINTER, POINTER, POINTER, POINTER, POINTER, POINTER,
    )
}
