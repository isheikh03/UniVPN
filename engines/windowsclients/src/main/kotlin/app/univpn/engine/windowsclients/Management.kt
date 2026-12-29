package app.univpn.engine.windowsclients

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The line that controls a running OpenVPN. https://github.com/OpenVPN/openvpn/blob/master/doc/management-notes.txt
 * [lines] ends when OpenVPN does.
 */
internal class Management private constructor(private val socket: Socket) : AutoCloseable {
    private val received = Channel<String>(Channel.UNLIMITED)
    val lines: ReceiveChannel<String> get() = received

    fun send(command: String) = send(command.toCharArray())

    /** [command] is overwritten afterwards, as it can hold a password. */
    fun send(command: CharArray) {
        val bytes = Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(command))
        try {
            synchronized(socket) {
                socket.getOutputStream().write(bytes.array(), 0, bytes.limit())
                socket.getOutputStream().write('\n'.code)
            }
        } catch (_: IOException) {
            // OpenVPN has ended, which the end of the lines says too.
        } finally {
            bytes.array().fill(0)
            command.fill('\u0000')
        }
    }

    /** `password "Auth" "…"`, with the characters escaped that have a meaning there. */
    fun answer(kind: String, name: String, value: CharArray) {
        val command = CharArray(kind.length + name.length + 2 * value.size + 6)
        var n = 0
        fun put(c: Char) { command[n++] = c }
        "$kind \"$name\" \"".forEach(::put)
        value.forEach { if (it == '"' || it == '\\') put('\\'); put(it) }
        put('"')
        send(command.copyOf(n))
        command.fill('\u0000')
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
        fun open(port: Int, password: String, trusted: () -> Boolean): Management? {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), 1_000)
                if (!trusted()) throw OpenVpnStartException("Another program took the place of OpenVPN on this computer, so UniVPN did not sign in.")
            } catch (e: IOException) {
                socket.close()
                if (e is OpenVpnStartException) throw e
                return null
            }
            return Management(socket).apply {
                send(password)
                Thread.ofVirtual().name("openvpn").start(::read)
            }
        }
    }
}
