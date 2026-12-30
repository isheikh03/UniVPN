package app.univpn.engine.windowsclients

import app.univpn.platform.windows.ChildProcesses
import app.univpn.platform.windows.ElevatedProgram
import app.univpn.platform.windows.LocalPorts
import app.univpn.platform.windows.OtherProcess
import app.univpn.platform.windows.UserRegistry
import app.univpn.platform.windows.WindowsException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * A second copy of UniVPN that has administrator rights and does one kind of work. Windows asks the user the first time ([HelperService]).
 * The two talk over a connection inside this computer, and each checks that the other end is the right program.
 */
internal class ElevatedPart private constructor(val line: Socket, private val helper: ElevatedProgram) {
    /** Sends one line of text for each of [lines]. */
    fun send(lines: List<String>) = try {
        line.getOutputStream().apply { write((lines.joinToString("\n") + "\n").toByteArray()); flush() }
        Unit
    } catch (e: IOException) {
        line.close()
        helper.close()
        throw e
    }

    /** Says that there is no more work, and waits until it has ended. */
    fun end(millis: Int) {
        line.shutdownOutput()
        helper.use { it.result(millis) }
        line.close()
    }

    companion object {
        private const val LOCAL = "127.0.0.1"
        private const val PATIENCE = 30_000_000_000L
        private const val CONNECT_MILLIS = 5_000
        private const val OWNER_TRIES = 20
        private const val OWNER_PAUSE = 100L
        private const val WRONG_ARGUMENTS = 87

        /** `univpn-service.exe` adds it. */
        private const val FROM_SERVICE = "service"
        private const val FAILED = 1

        /** True for a copy of UniVPN in the folder that takes an administrator to change. Others could have been replaced by any program. */
        fun isInstalled(launcher: Path?, computer: UserRegistry): Boolean = try {
            val programs = computer.text("SOFTWARE\\Microsoft\\Windows\\CurrentVersion", "ProgramFilesDir")?.let(Path::of)
            programs != null && launcher != null && launcher.toAbsolutePath().normalize().startsWith(programs)
        } catch (_: InvalidPathException) {
            false
        }

        /** Null when the user doesn't allow it. */
        fun start(launcher: Path, kind: Helper): ElevatedPart? = ServerSocket(0, 5, InetAddress.ofLiteral(LOCAL)).use { server ->
            val helper = HelperService(launcher, kind).start(listOf("${server.localPort}", "${ProcessHandle.current().pid()}")) ?: return null
            try {
                ElevatedPart(accept(server, helper), helper)
            } catch (e: IOException) {
                helper.close()
                throw e
            }
        }

        /** Any program can connect to a port of this computer. Only the one that was just started gets an answer. */
        private fun accept(server: ServerSocket, helper: ElevatedProgram): Socket {
            server.soTimeout = 500
            val end = System.nanoTime() + PATIENCE
            while (System.nanoTime() < end) {
                val line = try { server.accept() } catch (_: SocketTimeoutException) { null }
                if (line != null) {
                    val other = LocalPorts.client(line.port, server.localPort)
                    // A service starts the program file, and that starts Java in another process.
                    if (other != null && generateSequence(other, ChildProcesses::parent).take(3).any { it == helper.pid }) return line
                    line.close()
                }
                if (!helper.isAlive) throw IOException("The part with administrator rights ended with ${helper.result(0)}")
            }
            throw IOException("The part with administrator rights didn't answer in time")
        }

        /** The other end, in the copy with the rights. [arguments] are those that [start] gave it. The result is that of the program. */
        fun serve(arguments: List<String>, launcher: Path?, work: (Socket) -> Unit): Int {
            val port = arguments.getOrNull(0)?.toIntOrNull()?.takeIf { it in 1..65_535 }
            val owner = arguments.getOrNull(1)?.toLongOrNull()
            val asked = arguments.size == 2
            if (!asked && (arguments.size != 3 || arguments[2] != FROM_SERVICE) || port == null || owner == null) return WRONG_ARGUMENTS
            // Nobody was asked this time, so no other program of the user may give the orders.
            if (!asked && !isUniVpn(OtherProcess.program(owner), launcher)) return WRONG_ARGUMENTS
            return try {
                Socket().use { line ->
                    line.connect(InetSocketAddress(InetAddress.ofLiteral(LOCAL), port), CONNECT_MILLIS)
                    if (!belongs(line, owner)) return WRONG_ARGUMENTS
                    work(line)
                }
                0
            } catch (_: IOException) {
                FAILED
            } catch (e: WindowsException) {
                e.code
            }
        }

        private fun isUniVpn(program: Path?, launcher: Path?): Boolean = try {
            program != null && launcher != null && Files.isSameFile(program, launcher)
        } catch (_: IOException) {
            false
        }

        /** The other end stops listening once they are connected, so only the connection itself says whose it is. */
        private fun belongs(line: Socket, owner: Long): Boolean {
            repeat(OWNER_TRIES) {
                if (LocalPorts.client(line.port, line.localPort) == owner) return true
                Thread.sleep(OWNER_PAUSE)
            }
            return false
        }
    }
}
