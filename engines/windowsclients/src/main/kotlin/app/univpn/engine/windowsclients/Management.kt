package app.univpn.engine.windowsclients

import app.univpn.engine.clients.Management
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * The control line of an OpenVPN that listens at a port of this computer.
 *
 * On Windows, OpenVPN may read on while it still works on an order. What arrives then gets mixed up with that order, and both
 * are lost. OpenVPN would wait forever if one of them was to start it. So every order goes out in one piece, and only when the one before has its answer.
 */
internal class SocketManagement private constructor(private val socket: Socket) : Management(), AutoCloseable {
    private val answered = Semaphore(1)

    override fun write(bytes: ByteArray, size: Int) {
        val line = bytes.copyOf(size + 1)
        line[size] = '\n'.code.toByte()
        try {
            answered.tryAcquire(ANSWER_WAIT, TimeUnit.SECONDS)
            synchronized(socket) { socket.getOutputStream().write(line) }
        } catch (_: IOException) {
            // OpenVPN has ended, which the end of the lines says too.
        } finally {
            line.fill(0)
        }
    }

    /** Only the thread that reads calls this. */
    private fun next() { if (answered.availablePermits() == 0) answered.release() }

    private fun read() {
        try {
            socket.getInputStream().bufferedReader().forEachLine {
                // The question for the password has no end of its line, so the answer follows on the same one.
                if (it.removePrefix("ENTER PASSWORD:").startsWith("SUCCESS:") || it.startsWith("ERROR:")) next()
                received.trySend(it)
            }
        } catch (_: IOException) {
            // Closed.
        } finally {
            next()
            received.close()
        }
    }

    override fun close() = socket.close()

    companion object {
        private const val ANSWER_WAIT = 3L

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
