package app.univpn.engine.windowsclients

import app.univpn.engine.EngineAvailability
import app.univpn.platform.windows.Elevation
import app.univpn.platform.windows.LocalPorts
import app.univpn.platform.windows.UserRegistry
import app.univpn.platform.windows.WindowsRegistry
import org.slf4j.LoggerFactory
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** An OpenVPN that runs. */
interface RunningOpenVpn : AutoCloseable {
    val pid: Long
    val isAlive: Boolean get() = ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)

    /** Whether this process, and no other program, listens at the port. */
    fun listensAt(port: Int): Boolean
    fun kill() { ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly) }

    /** Call this when the process has ended. Returns once everything that was changed for it is put back. */
    override fun close()
}

/** The official OpenVPN, which the user installs. */
interface OpenVpnProgram {
    fun availability(): EngineAvailability

    /** [input] is what OpenVPN reads from its standard input. */
    fun start(folder: Path, options: List<String>, input: String): RunningOpenVpn
}

/** [message] can be shown to the user. */
class OpenVpnStartException(override val message: String, val needsPermission: Boolean = false) : IOException(message)

/**
 * Starts OpenVPN through the service that its installer sets up. OpenVPN runs as the signed-in user, and the service only
 * changes addresses and routes for it, so UniVPN needs no administrator rights.
 * https://github.com/OpenVPN/openvpn/blob/master/doc/interactive-service-notes.rst
 */
class OpenVpnService(private val computer: UserRegistry = WindowsRegistry.COMPUTER, private val pipe: String = "\\\\.\\pipe\\openvpn\\service") : OpenVpnProgram {
    override fun availability(): EngineAvailability {
        val program = computer.text(KEY, "exe_path")
        val installed = try { program != null && Files.isRegularFile(Path.of(program)) } catch (_: InvalidPathException) { false }
        return if (installed) EngineAvailability.Available(null)
        else EngineAvailability.Missing("OpenVPN isn't installed", "Download \"OpenVPN Community\" from openvpn.net/community and install it. Then come back here.")
    }

    /** While the service tidies up after another OpenVPN, it can drop a new request without reading it. So this asks again for a while. */
    override fun start(folder: Path, options: List<String>, input: String): RunningOpenVpn {
        val end = System.nanoTime() + PATIENCE
        while (true) {
            try {
                return request(folder, options, input)
            } catch (e: IOException) {
                if (e is OpenVpnStartException || System.nanoTime() > end) {
                    throw if (e is FileNotFoundException) OpenVpnStartException("OpenVPN's background service isn't running. Restart the computer, or install OpenVPN again.") else e
                }
                Thread.sleep(100)
            }
        }
    }

    private fun request(folder: Path, options: List<String>, input: String): RunningOpenVpn {
        val connection = RandomAccessFile(pipe, "rw")
        try {
            // Three texts in one message, each with a zero at the end. The service keeps OpenVPN's input open for good, so
            // OpenVPN would wait for more. Windows programs take this character as the end of a text.
            connection.write(message(folder, options, input).toByteArray(Charsets.UTF_16LE))
            val answer = ByteArray(4_096)
            val size = connection.read(answer)
            return Running(connection, pid(if (size > 0) String(answer, 0, size, Charsets.UTF_16LE) else ""))
        } catch (e: IOException) {
            connection.close()
            throw e
        }
    }

    private fun message(folder: Path, options: List<String>, input: String): String {
        val message = "$folder\u0000${options.joinToString(" ", transform = Elevation::quoted)}\u0000$input$END_OF_TEXT\u0000"
        // The service would hang up without a word.
        if (message.length > LONGEST_MESSAGE) throw OpenVpnStartException("The key of this profile is too long for OpenVPN on Windows. Ask your administrator for a key of 2048 or 3072 bits, or one with elliptic curves.")
        return message
    }

    /**
     * When OpenVPN has ended, the service still takes back the addresses, routes and name servers that are left, and then hangs up.
     * A connection that starts before that could lose its own.
     */
    internal class Running(private val connection: RandomAccessFile, override val pid: Long) : RunningOpenVpn {
        private val finished = CountDownLatch(1)

        init {
            Thread.ofPlatform().daemon().name("openvpn-service").start {
                try {
                    val rest = ByteArray(1_024)
                    while (connection.read(rest) >= 0) continue
                } catch (_: IOException) {
                    // This is how Windows says that the service has hung up.
                } finally {
                    finished.countDown()
                    connection.close()
                }
            }
        }

        override fun listensAt(port: Int) = LocalPorts.listener(port) == pid
        override fun close() {
            if (!finished.await(TIDY_UP, TimeUnit.SECONDS)) LoggerFactory.getLogger(OpenVpnService::class.java).warn("OpenVPN's service is still tidying up")
        }
    }

    internal companion object {
        private const val KEY = "SOFTWARE\\OpenVPN"

        /** The answer has three lines: an error number, then the process number or where it failed, then a text. */
        fun pid(answer: String): Long {
            val lines = answer.trimEnd('\u0000').lines()
            val error = lines[0].removePrefix("0x").toLongOrNull(16)
            if (error == 0L) lines.getOrNull(1)?.removePrefix("0x")?.toLongOrNull(16)?.let { return it }
            val text = lines.drop(1).joinToString(" ")
            if ("dministrators" in text || error == ACCESS_DENIED) throw OpenVpnStartException(
                "Your Windows account may not start this VPN. An administrator has to add it to the group \"OpenVPN Administrators\". Then sign out of Windows and in again.", needsPermission = true,
            )
            throw OpenVpnStartException("OpenVPN's background service couldn't start the VPN (error ${lines[0].take(12).ifEmpty { "unknown" }}).")
        }

        /** From GetStartupData in the source of OpenVPN's service. */
        private const val LONGEST_MESSAGE = 4_096
        private const val PATIENCE = 3_000_000_000L
        private const val TIDY_UP = 10L
        private const val END_OF_TEXT = '\u001a'
        private const val ACCESS_DENIED = 5L
    }
}
