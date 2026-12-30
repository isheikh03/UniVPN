package app.univpn.engine.windowsclients

import app.univpn.engine.EngineAvailability
import app.univpn.platform.windows.UserRegistry
import app.univpn.platform.windows.WindowsRegistry
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import java.io.IOException
import java.nio.file.Path

/** Runs OpenConnect with the rights that it needs. */
internal interface OpenConnectTunnel {
    fun availability(): EngineAvailability

    /** The program, which needs no such rights for signing in. */
    val program: Path?

    /** Windows won't ask the user again. */
    val isAllowed: Boolean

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

    override val isAllowed: Boolean get() = launcher != null && HelperService(launcher, Helper.COMPANY_VPN).isReady

    override fun availability(): EngineAvailability =
        if (folder != null) EngineAvailability.Available(null)
        else EngineAvailability.Missing("OpenConnect isn't part of this copy of UniVPN", "Install a version of UniVPN for Windows that contains it. Until then you can save this VPN, but not connect it.")

    override fun start(request: OpenConnectRequest): RunningOpenConnect? {
        val part = ElevatedPart.start(checkNotNull(launcher), Helper.COMPANY_VPN) ?: return null
        part.send(request.lines())
        return Running(part)
    }

    private class Running(private val part: ElevatedPart) : RunningOpenConnect {
        override val news = Channel<String>(Channel.UNLIMITED)

        init {
            Thread.ofVirtual().start {
                try { part.line.getInputStream().bufferedReader().forEachLine { news.trySend(it) } } catch (_: IOException) { }
                news.close()
            }
        }

        // The adapter must be gone before the next connection, which has one of the same name.
        override fun close() = part.end(STOP_MILLIS)
    }

    private companion object {
        const val STOP_MILLIS = 15_000
    }
}
