package app.univpn.engine.macclients

import app.univpn.domain.ConnectionPhase
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineEvent
import app.univpn.engine.clients.Management
import app.univpn.platform.macos.Administrator
import app.univpn.platform.macos.AdministratorLine
import app.univpn.platform.macos.MacException
import kotlinx.coroutines.flow.FlowCollector
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The part with administrator rights couldn't do what it was asked. */
class HelperException(message: String) : IOException(message)

/**
 * Talks to [VpnHelper] in a second copy of UniVPN that has administrator rights. macOS asks for a password when a VPN needs it
 * for the first time, and the copy then stays ready until UniVPN ends. It serves one VPN at a time.
 */
class MacHelper internal constructor(
    /** Why it can't be used, if it can't. */
    val missing: EngineAvailability.Missing?,
    /** Null when the user says no. */
    private val start: () -> AdministratorLine?,
) {
    /** [launcher] is UniVPN's own program file. */
    constructor(launcher: Path?) : this(missing(launcher), { Administrator.start(checkNotNull(launcher), VpnHelper.OPTION, "UniVPN needs this to set up VPN connections. It is asked once each time you use UniVPN.") })

    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile private var line: Line? = null

    /** The network interface of the VPN that runs now. */
    @Volatile var device: String? = null
        internal set

    /** Null when it is ready, or else why the connection can't go on. */
    internal suspend fun prepare(out: FlowCollector<EngineEvent>): EngineEvent.Ended? {
        if (line?.isOpen == true) return null
        out.emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "macOS asks for your password, so that UniVPN may set up the VPN."))
        return try {
            line = start()?.let(::Line)
            if (line == null) EngineEvent.Ended(EndReason.PERMISSION, "macOS sets up a VPN only with an administrator's permission. Connect again and enter the name and password of an administrator of this Mac.") else null
        } catch (e: MacException) {
            log.error("Could not start the part with administrator rights: {}, error {}", e.what, e.code)
            EngineEvent.Ended(EndReason.SYSTEM, "macOS couldn't start the part of UniVPN that sets up VPNs (error ${e.code}).")
        } catch (e: NoSuchElementException) {
            // Apple has announced for years that this function will go away.
            log.error("This macOS has no way to start the part with administrator rights", e)
            EngineEvent.Ended(EndReason.SYSTEM, "This version of macOS doesn't let UniVPN set up VPNs any more. Look for a newer version of UniVPN.")
        }
    }

    /** Waits for the answer. [more] are the lines that belong to the [order]. */
    internal fun ask(order: String, more: List<String> = emptyList()): String = current().ask(if (more.isEmpty()) listOf(order) else listOf("$order ${more.size}") + more)

    /** Starts OpenVPN and returns the line that controls it. */
    internal fun openVpn(config: String): Management = current().openVpn(config.trimEnd().lines())

    /** Ends the VPN, if there is one, and everything that belongs to it. */
    internal fun stop() {
        device = null
        try {
            line?.takeIf { it.isOpen }?.ask(listOf("stop"))
        } catch (e: IOException) {
            log.warn("Could not stop the VPN properly: {}", e.message)
        }
    }

    private fun current() = line?.takeIf { it.isOpen } ?: throw HelperException("The part with administrator rights has ended")

    private class Line(private val line: AdministratorLine) {
        private val answers = LinkedBlockingQueue<String>()
        @Volatile var isOpen = true
            private set
        @Volatile private var control: Control? = null

        init {
            Thread.ofPlatform().daemon().name("vpn-helper").start {
                try {
                    line.input.bufferedReader().forEachLine { text ->
                        when {
                            text.startsWith(VpnHelper.SAID) -> control?.said(text.removePrefix(VpnHelper.SAID))
                            text == VpnHelper.GONE -> control?.ended()
                            else -> answers.put(text)
                        }
                    }
                } catch (_: IOException) {
                    // Closed.
                } finally {
                    isOpen = false
                    control?.ended()
                    answers.put("failed The part with administrator rights has ended")
                }
            }
        }

        @Synchronized
        fun ask(lines: List<String>): String {
            answers.clear()
            try {
                write((lines.joinToString("\n") + "\n").toByteArray())
            } catch (_: IOException) {
                // The end of the answers can come a moment later, and the next connection must not use this line.
                isOpen = false
                throw HelperException("The part with administrator rights has ended")
            }
            val answer = answers.poll(PATIENCE, TimeUnit.SECONDS)
            if (answer == null) {
                // A late answer would be taken for the one to the next order.
                isOpen = false
                line.close()
                throw HelperException("The part with administrator rights doesn't answer")
            }
            if (!answer.startsWith("ok")) throw HelperException(answer.removePrefix("failed "))
            return answer.removePrefix("ok").trim()
        }

        fun openVpn(config: List<String>): Management {
            val next = Control().also { control = it }
            ask(listOf("openvpn ${config.size}") + config)
            return next
        }

        private fun write(vararg parts: ByteArray) = synchronized(line) {
            parts.forEach(line.output::write)
            line.output.flush()
        }

        private inner class Control : Management() {
            fun said(text: String) { received.trySend(text) }
            fun ended() { received.close() }

            override fun write(bytes: ByteArray, size: Int) {
                // The end of the line inside a password would begin another order.
                val command = bytes.copyOf(size).also { all -> all.indices.forEach { if (all[it] == LINE_END) all[it] = ' '.code.toByte() } }
                try {
                    write("control ".toByteArray(), command, byteArrayOf(LINE_END))
                } catch (_: IOException) {
                    // The end of the lines says it too.
                } finally {
                    command.fill(0)
                }
            }
        }
    }

    internal companion object {
        private const val PATIENCE = 30L
        private const val LINE_END: Byte = 10

        fun missing(launcher: Path?): EngineAvailability.Missing? = when {
            launcher == null -> EngineAvailability.Missing("Works only in the installed UniVPN", "Install UniVPN from its package, and start it from your Applications folder.")
            // From a disk image, or from a hidden copy that macOS makes of programs that were never moved after their download.
            launcher.startsWith("/Volumes") || launcher.any { "$it" == "AppTranslocation" } ->
                EngineAvailability.Missing("UniVPN isn't in your Applications folder", "Quit UniVPN, move it to your Applications folder and start it from there.")
            else -> null
        }

        /** The first of [places] that has the program. */
        fun find(places: List<Path>): Path? = places.firstOrNull(Files::isExecutable)
    }
}
