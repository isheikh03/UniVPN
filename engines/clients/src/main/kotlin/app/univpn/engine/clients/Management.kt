package app.univpn.engine.clients

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import java.nio.CharBuffer

/**
 * The line that controls a running OpenVPN. https://github.com/OpenVPN/openvpn/blob/master/doc/management-notes.txt
 * [lines] ends when OpenVPN does.
 */
abstract class Management {
    protected val received = Channel<String>(Channel.UNLIMITED)
    val lines: ReceiveChannel<String> get() = received

    /** Sends the first [size] of the [bytes], which are one line without its end. Does nothing when OpenVPN has ended, as the end of the [lines] says that too. */
    protected abstract fun write(bytes: ByteArray, size: Int)

    fun send(command: String) = send(command.toCharArray())

    /** [command] is overwritten afterwards, as it can hold a password. */
    fun send(command: CharArray) {
        val bytes = Charsets.UTF_8.encode(CharBuffer.wrap(command))
        try {
            write(bytes.array(), bytes.limit())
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
}
