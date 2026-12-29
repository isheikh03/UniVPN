package app.univpn.engine.windowsclients

import app.univpn.engine.clients.Management
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** The control line of an OpenVPN that listens at a port of this computer. */
internal class SocketManagement private constructor(private val socket: Socket) : Management(), AutoCloseable {
    override fun write(bytes: ByteArray, size: Int) {
        try {
            synchronized(socket) {
                socket.getOutputStream().write(bytes, 0, size)
                socket.getOutputStream().write('\n'.code)
            }
        } catch (_: IOException) {
            // OpenVPN has ended, which the end of the lines says too.
        }
    }

    private fun read() {
        try {
            socket.getInputStream().bufferedReader().forEachLine { received.trySend(it) }
        } catch (_: IOException) {
            // Closed.
        } finally {
            received.close()
        }
    }

    override fun close() = socket.close()

    companion object {
        /** Null when nothing listens there yet. [trusted] is asked before the [password] is sent. */
        fun open(port: Int, password: String, trusted: () -> Boolean): SocketManagement? {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), 1_000)
                if (!trusted()) throw OpenVpnStartException("Another program took the place of OpenVPN on this computer, so UniVPN did not sign in.")
            } catch (e: IOException) {
                socket.close()
                if (e is OpenVpnStartException) throw e
                return null
            }
            return SocketManagement(socket).apply {
                send(password)
                Thread.ofVirtual().name("openvpn").start(::read)
            }
        }
    }
}
