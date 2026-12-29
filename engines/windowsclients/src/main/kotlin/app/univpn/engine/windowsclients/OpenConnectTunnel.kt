package app.univpn.engine.windowsclients

import app.univpn.engine.EngineAvailability
import app.univpn.platform.windows.ChildProcesses
import app.univpn.platform.windows.Elevation
import app.univpn.platform.windows.LocalPorts
import app.univpn.platform.windows.UserRegistry
import app.univpn.platform.windows.WindowsRegistry
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Path

/** Runs OpenConnect with the rights that it needs. */
internal interface OpenConnectTunnel {
    fun availability(): EngineAvailability

    /** The program, which needs no such rights for signing in. */
    val program: Path?

    /** Null when the user doesn't allow it. */
    fun start(request: OpenConnectRequest): RunningOpenConnect?
}

/** Closing it ends the VPN and waits for that. */
internal interface RunningOpenConnect : AutoCloseable {
    /** What [OpenConnectHelper] reports. Ends when that does. */
    val news: ReceiveChannel<String>
}

/** Starts [OpenConnectHelper] in a second copy of UniVPN. [launcher] is UniVPN's own program file. */
internal class ElevatedOpenConnect(private val launcher: Path?, private val computer: UserRegistry = WindowsRegistry.COMPUTER) : OpenConnectTunnel {
    private val folder by lazy { OpenConnectFiles.folder(launcher, computer) }
    override val program: Path? get() = folder?.resolve("openconnect.exe")

    override fun availability(): EngineAvailability =
        if (folder != null) EngineAvailability.Available(null)
        else EngineAvailability.Missing("OpenConnect isn't part of this copy of UniVPN", "Install a version of UniVPN for Windows that contains it. Until then you can save this VPN, but not connect it.")

    override fun start(request: OpenConnectRequest): RunningOpenConnect? {
        ServerSocket(0, 5, InetAddress.ofLiteral("127.0.0.1")).use { server ->
            val helper = Elevation.start(checkNotNull(launcher), listOf(OpenConnectHelper.OPTION, "${server.localPort}", "${ProcessHandle.current().pid()}")) ?: return null
            try {
                val line = accept(server, helper)
                line.getOutputStream().apply { write((request.lines().joinToString("\n") + "\n").toByteArray()); flush() }
                return Running(line, helper)
            } catch (e: IOException) {
                helper.close()
                throw e
            }
        }
    }

    /** Any program can connect to a port of this computer. Only the one that was just started gets an answer. */
    private fun accept(server: ServerSocket, helper: Elevation.Elevated): Socket {
        server.soTimeout = 500
        val end = System.nanoTime() + PATIENCE
        while (System.nanoTime() < end) {
            val line = try { server.accept() } catch (_: SocketTimeoutException) { null }
            if (line != null) {
                val other = LocalPorts.client(line.port, server.localPort)
                // The program file starts Java in a second process.
                if (other != null && (other == helper.pid || ChildProcesses.parent(other) == helper.pid)) return line
                line.close()
            }
            if (!helper.isAlive) throw IOException("The part with administrator rights ended with ${helper.result(0)}")
        }
        throw IOException("The part with administrator rights didn't answer in time")
    }

    private class Running(private val line: Socket, private val helper: Elevation.Elevated) : RunningOpenConnect {
        override val news = Channel<String>(Channel.UNLIMITED)

        init {
            Thread.ofVirtual().start {
                try { line.getInputStream().bufferedReader().forEachLine { news.trySend(it) } } catch (_: IOException) { }
                news.close()
            }
        }

        override fun close() {
            line.shutdownOutput()
            // The adapter must be gone before the next connection, which has one of the same name.
            helper.use { it.result(STOP_MILLIS) }
            line.close()
        }
    }

    private companion object {
        const val PATIENCE = 30_000_000_000L
        const val STOP_MILLIS = 15_000
    }
}
