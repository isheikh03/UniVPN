package app.univpn.engine.windowsclients

import app.univpn.platform.windows.AdapterPlan
import app.univpn.platform.windows.AdapterSetup
import app.univpn.platform.windows.ChildProcesses
import app.univpn.platform.windows.LocalPorts
import app.univpn.platform.windows.SystemFolder
import app.univpn.platform.windows.UserRegistry
import app.univpn.platform.windows.WindowsException
import app.univpn.platform.windows.WindowsRegistry
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** OpenConnect for Windows as it comes with UniVPN. */
internal object OpenConnectFiles {
    /** Null when this copy of UniVPN has none. Its files run with administrator rights, so they count only where it takes such rights to change them. */
    fun folder(launcher: Path?, computer: UserRegistry): Path? = try {
        val programs = computer.text("SOFTWARE\\Microsoft\\Windows\\CurrentVersion", "ProgramFilesDir")?.let(Path::of)
        launcher?.toAbsolutePath()?.normalize()?.takeIf { programs != null && it.startsWith(programs) }?.resolveSibling("openconnect")
            ?.takeIf { folder -> listOf("openconnect.exe", "wintun.dll", "network.js").all { Files.isRegularFile(folder.resolve(it)) } }
    } catch (_: InvalidPathException) {
        null
    }
}

/**
 * The part of a company VPN that needs administrator rights. UniVPN starts itself a second time for it, and Windows asks the
 * user. This runs OpenConnect, gives the VPN's adapter its addresses, and ends with the connection. It takes one request from
 * the UniVPN that started it, over a local connection, and reports one line for each thing that happens:
 *
 *     say <text>       a line that OpenConnect wrote
 *     up <adapter>     the tunnel is there and Windows uses it
 *     lost, back       OpenConnect lost the server and tries again, or has found it
 *     failed <text>    Windows or a check refused something
 *     ended            OpenConnect has stopped
 */
class OpenConnectHelper internal constructor(private val files: Path, private val apply: (Int, AdapterPlan) -> Unit, private val adopt: (Process) -> Unit, private val stop: (Process) -> Unit) {
    internal fun serve(line: Socket, folder: Path) {
        val input = line.getInputStream().bufferedReader()
        val output = line.getOutputStream().writer()
        fun report(text: String) = try {
            synchronized(output) { output.write(text + "\n"); output.flush() }
        } catch (_: IOException) {
            // UniVPN is gone. The end of its input tells the rest of this.
        }
        val request = OpenConnectRequest.read(input::readLine)
        val problem = if (request == null) "incomplete" else request.problem
        if (request == null || problem != null) return report("failed request $problem")

        val script = files.resolve("network.js")
        val process = ProcessBuilder(listOf("${files.resolve("openconnect.exe")}") + request.arguments("$script"))
            // OpenConnect starts Windows' script program by its name alone, which Windows also looks for in this folder.
            .directory(files.toFile()).redirectErrorStream(true).apply { environment()["UNIVPN_FOLDER"] = "$folder" }.start()
        try {
            adopt(process)
            process.outputStream.use { it.write((request.cookie + "\n").toByteArray()) }
            val reader = Thread.ofVirtual().start {
                try { process.inputStream.bufferedReader().forEachLine { report("say ${it.take(LONGEST_LINE)}") } } catch (_: IOException) { }
            }
            // UniVPN says nothing more. The end of the line means that the user disconnects, or that UniVPN is gone.
            val asked = Thread.ofVirtual().start { try { input.forEachLine { } } catch (_: IOException) { } }
            while (process.isAlive && asked.isAlive) {
                news(folder, "connect")?.let { offer ->
                    apply(offer["TUNIDX"]?.toIntOrNull() ?: throw IllegalArgumentException("adapter"), request.plan(offer))
                    report("up ${OpenConnectRequest.ADAPTER}")
                }
                if (news(folder, "attempt-reconnect") != null) report("lost")
                if (news(folder, "reconnect") != null) report("back")
                process.waitFor(PAUSE, TimeUnit.MILLISECONDS)
            }
            if (!process.isAlive) reader.join(READ_REST)
        } catch (e: WindowsException) {
            report("failed ${e.what}, error ${e.code}")
        } catch (e: IllegalArgumentException) {
            report("failed offer ${e.message.orEmpty().take(LONGEST_LINE)}")
        } finally {
            if (process.isAlive) stop(process)
            report("ended")
        }
    }

    /** What the script wrote down for this event, once. */
    private fun news(folder: Path, event: String): Map<String, String>? {
        val file = folder.resolve(event)
        if (Files.notExists(file)) return null
        val lines = Files.readAllLines(file, Charsets.UTF_16)
        Files.delete(file)
        return lines.filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=').trim() }
    }

    companion object {
        /** After it come the port where UniVPN waits, and its process number. */
        const val OPTION = "--run-company-vpn"
        private const val WRONG_ARGUMENTS = 87
        private const val FAILED = 1
        private const val PAUSE = 100L
        private const val READ_REST = 1_000L
        private const val LONGEST_LINE = 300
        private const val CONNECT_MILLIS = 5_000

        fun run(arguments: List<String>, launcher: Path?, computer: UserRegistry = WindowsRegistry.COMPUTER): Int {
            val port = arguments.getOrNull(0)?.toIntOrNull()?.takeIf { it in 1..65_535 }
            val owner = arguments.getOrNull(1)?.toLongOrNull()
            val files = OpenConnectFiles.folder(launcher, computer)
            if (arguments.size != 2 || port == null || owner == null || files == null) return WRONG_ARGUMENTS
            val folder = Files.createTempDirectory(SystemFolder.temporary, "univpn")
            return try {
                Socket().use { line ->
                    line.connect(InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), port), CONNECT_MILLIS)
                    if (LocalPorts.listener(port) != owner) return WRONG_ARGUMENTS
                    OpenConnectHelper(files, AdapterSetup::apply, ChildProcesses::adopt, ::end).serve(line, folder)
                }
                0
            } catch (_: IOException) {
                FAILED
            } catch (e: WindowsException) {
                e.code
            } finally {
                try {
                    Files.walk(folder).use { all -> all.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
                } catch (_: IOException) {
                    // It has no secrets in it, and Windows empties that folder itself.
                }
            }
        }

        /** Asked politely, OpenConnect also signs out of the server. */
        private fun end(process: Process) {
            if (ChildProcesses.interrupt(process) && process.waitFor(5, TimeUnit.SECONDS)) return
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }
}
