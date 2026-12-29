package app.univpn.platform.windows

import app.univpn.platform.SystemProxy
import app.univpn.platform.windows.WinFunction.Companion.INT
import app.univpn.platform.windows.WinFunction.Companion.POINTER
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/** "Proxy" in the Windows settings. [flags] says which of the others Windows uses. */
data class ProxySettings(val flags: Int, val server: String, val bypass: String, val script: String) {
    companion object {
        const val DIRECT = 0x1
        const val SERVER = 0x2
    }
}

/** Where Windows keeps them. */
interface ProxyStore {
    fun read(): ProxySettings
    fun write(settings: ProxySettings)
}

/**
 * The proxy setting of the signed-in user. The previous values are written to [journal] first. A second copy of UniVPN then
 * waits until this one ends, which also happens in a crash, and puts them back. After a power failure Windows starts
 * UniVPN for this once at the next sign-in. [launcher] is UniVPN's own program file.
 */
class WindowsProxy internal constructor(
    private val journal: Path,
    private val launcher: Path?,
    private val store: ProxyStore,
    private val user: UserRegistry,
    private val computer: UserRegistry,
    private val startGuard: (Path) -> Process,
) : SystemProxy {
    constructor(journal: Path, launcher: Path?) : this(journal, launcher, WindowsProxyStore, WindowsRegistry.USER, WindowsRegistry.COMPUTER, ::guard)

    override val unavailableReason: String?
        get() = when {
            launcher == null -> "UniVPN changes the proxy setting of Windows only when it is installed from its package. Set up your programs by hand."
            computer.number(POLICY, "ProxySettingsPerUser") == 0 -> "Your organization manages the proxy setting of this computer, so UniVPN didn't change it. Set up your programs by hand."
            else -> null
        }

    override suspend fun use(port: Int): AutoCloseable = withContext(Dispatchers.IO) {
        val program = checkNotNull(launcher) { "Needs an installed launcher" }
        recover()
        windows {
            // Programs without SOCKS support can use it too, as the local port speaks both.
            val mine = ProxySettings(ProxySettings.DIRECT or ProxySettings.SERVER, address("$port"), "localhost;127.*", "")
            val before = store.read()
            Files.write(journal, Entry(UUID.randomUUID().toString(), "$port", before).lines(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC, StandardOpenOption.WRITE)
            try {
                user.setText(AT_SIGN_IN, NAME, "\"$program\" $OPTION")
                awaitGuard(program)
                store.write(mine)
                if (!isMine(store.read(), "$port")) throw IOException("Windows didn't keep the proxy setting")
            } catch (e: Exception) {
                putBack(journal, store, user)
                throw e
            }
        }
        AutoCloseable { windows { putBack(journal, store, user) } }
    }

    /** Nothing is changed before somebody can put it back. */
    private suspend fun awaitGuard(program: Path) {
        val ready = ready(journal)
        Files.deleteIfExists(ready)
        val guard = startGuard(program)
        repeat(GUARD_TRIES) {
            if (Files.deleteIfExists(ready)) return
            if (!guard.isAlive) throw IOException("The program that restores the proxy setting ended")
            delay(GUARD_PAUSE)
        }
        guard.destroy()
        throw IOException("The program that restores the proxy setting didn't start in time")
    }

    override suspend fun recover() = withContext(Dispatchers.IO) { windows { putBack(journal, store, user) } }

    /** Callers know what to do about an [IOException]. */
    private inline fun <T> windows(block: () -> T): T = try { block() } catch (e: WindowsException) { throw IOException(e.message, e) }

    internal class Entry(val id: String, val port: String, val before: ProxySettings) {
        fun lines() = listOf(id, port, "${before.flags}", before.server, before.bypass, before.script)

        companion object {
            /** Null when it isn't complete, so nothing was changed yet. */
            fun read(journal: Path): Entry? {
                val lines = if (Files.exists(journal)) Files.readAllLines(journal) else return null
                val flags = lines.getOrNull(2)?.toIntOrNull() ?: return null
                return if (lines.size == 6) Entry(lines[0], lines[1], ProxySettings(flags, lines[3], lines[4], lines[5])) else null
            }
        }
    }

    companion object {
        /** UniVPN started with this restores the setting and ends. A process number after it means: once that one has ended. */
        const val OPTION = "--restore-proxy"
        private const val NAME = "UniVPN proxy"
        private const val AT_SIGN_IN = "Software\\Microsoft\\Windows\\CurrentVersion\\RunOnce"
        private const val POLICY = "SOFTWARE\\Policies\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"
        private const val GUARD_TRIES = 200
        private const val GUARD_PAUSE = 100L
        private const val WATCH_PAUSE = 1_000L

        /** The other end of [guard]. The result is that of the program. */
        fun run(arguments: List<String>, journal: Path): Int = run(arguments, journal, WindowsProxyStore, WindowsRegistry.USER)

        internal fun run(arguments: List<String>, journal: Path, store: ProxyStore, user: UserRegistry, pause: Long = WATCH_PAUSE): Int = try {
            val watched = arguments.firstOrNull()?.toLong()
            if (watched == null || outlived(watched, journal, pause)) putBack(journal, store, user)
            0
        } catch (e: Exception) {
            // The next start of UniVPN tries again.
            LoggerFactory.getLogger(WindowsProxy::class.java).warn("Could not restore the proxy setting: {}", e.message)
            1
        }

        /** False when the setting was restored already or belongs to a newer session, which has a guard of its own. */
        private fun outlived(process: Long, journal: Path, pause: Long): Boolean {
            val id = Entry.read(journal)?.id ?: return false
            val running = ProcessHandle.of(process)
            Files.write(ready(journal), byteArrayOf())
            while (running.isPresent && running.get().isAlive) {
                if (Entry.read(journal)?.id != id) return false
                Thread.sleep(pause)
            }
            return Entry.read(journal)?.id == id
        }

        /** Restores only while the setting is still ours, so a change the user made meanwhile stays. */
        private fun putBack(journal: Path, store: ProxyStore, user: UserRegistry) {
            if (Files.notExists(journal)) return
            Entry.read(journal)?.let { if (isMine(store.read(), it.port)) store.write(it.before) }
            Files.deleteIfExists(journal)
            user.remove(AT_SIGN_IN, NAME)
        }

        private fun isMine(settings: ProxySettings, port: String) = settings.flags and ProxySettings.SERVER != 0 && settings.server == address(port)
        private fun address(port: String) = "127.0.0.1:$port"
        internal fun ready(journal: Path): Path = journal.resolveSibling("${journal.fileName}.ready")

        private fun guard(program: Path): Process = ProcessBuilder("$program", OPTION, "${ProcessHandle.current().pid()}")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            .also { it.outputStream.close() }
    }
}

/** Through the function that Windows' own settings page uses. Running programs notice the change at once. */
internal object WindowsProxyStore : ProxyStore {
    override fun read(): ProxySettings = Arena.ofConfined().use { arena ->
        val options = arena.allocate(ALL.size * OPTION_SIZE, 8)
        ALL.forEachIndexed { i, kind -> options.set(INT, i * OPTION_SIZE, if (kind == FLAGS) FLAGS_AS_SHOWN else kind) }
        val size = arena.allocate(INT)
        size.set(INT, 0, LIST_SIZE.toInt())
        val answer = QUERY(MemorySegment.NULL, PER_CONNECTION, list(arena, options), size)
        if (answer.value == 0) throw WindowsException("Reading the proxy setting", answer.lastError)
        fun text(index: Int): String {
            val text = options.pointer(index * OPTION_SIZE + 8)
            return try { text.wideText().orEmpty() } finally { if (text.address() != 0L) FREE(text) }
        }
        val (server, bypass, script) = (1..3).map(::text)
        ProxySettings(options.int(8), server, bypass, script)
    }

    override fun write(settings: ProxySettings) = Arena.ofConfined().use { arena ->
        val options = arena.allocate(ALL.size * OPTION_SIZE, 8)
        ALL.forEachIndexed { i, kind -> options.set(INT, i * OPTION_SIZE, kind) }
        options.set(INT, 8, settings.flags)
        listOf(settings.server, settings.bypass, settings.script).forEachIndexed { i, text ->
            if (text.isNotEmpty()) options.set(ValueLayout.ADDRESS, (i + 1) * OPTION_SIZE + 8, arena.wide(text))
        }
        set(PER_CONNECTION, list(arena, options), LIST_SIZE.toInt())
        set(CHANGED, MemorySegment.NULL, 0)
        set(REFRESH, MemorySegment.NULL, 0)
    }

    private fun set(option: Int, value: MemorySegment, size: Int) {
        val answer = SET(MemorySegment.NULL, option, value, size)
        if (answer.value == 0) throw WindowsException("Changing the proxy setting", answer.lastError)
    }

    /** Its size, the connection, which is none for the ordinary network, the number of options, an error, and the options. */
    private fun list(arena: Arena, options: MemorySegment) = arena.allocate(LIST_SIZE, 8).apply {
        set(INT, 0, LIST_SIZE.toInt())
        set(INT, 16, ALL.size)
        set(ValueLayout.ADDRESS, 24, options)
    }

    private const val LIST_SIZE = 32L
    private const val OPTION_SIZE = 16L
    private const val FLAGS = 1
    private const val FLAGS_AS_SHOWN = 10

    /** Flags, server, bypass list and script. */
    private val ALL = listOf(FLAGS, 2, 3, 4)
    private const val REFRESH = 37
    private const val CHANGED = 39
    private const val PER_CONNECTION = 75
    private val QUERY = WinFunction("wininet", "InternetQueryOptionW", INT, POINTER, INT, POINTER, POINTER)
    private val SET = WinFunction("wininet", "InternetSetOptionW", INT, POINTER, INT, POINTER, INT)
    private val FREE = WinFunction("kernel32", "GlobalFree", POINTER, POINTER)
}
