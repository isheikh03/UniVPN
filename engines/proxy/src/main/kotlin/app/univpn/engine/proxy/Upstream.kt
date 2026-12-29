package app.univpn.engine.proxy

import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import kotlin.time.Duration

/** A connection that goes through the server. [finish] says that nothing more will be sent. */
internal class Channel(
    val input: InputStream, val output: OutputStream, val finish: () -> Unit, private val end: () -> Unit,
) : AutoCloseable {
    override fun close() = end()

    companion object {
        fun of(socket: Socket) = Channel(socket.getInputStream(), socket.getOutputStream(), socket::shutdownOutput, socket::close)
    }
}

/** The server that forwards connections. */
internal interface Upstream : AutoCloseable {
    /** How often [check] is repeated while connected. */
    val checkEvery: Duration

    /** False once the session with the server has ended and cannot recover. */
    val isAlive: Boolean get() = true

    /** Connects to [host] as seen from the server, so names are resolved there. */
    fun open(host: String, port: Int): Channel

    /** Proves that the server works and accepts the credentials, or throws [SessionEnded]. */
    fun check()

    override fun close() = Unit
}

/** Stops the session with a message for the user. */
internal class SessionEnded(val ended: EngineEvent.Ended) : IOException(ended.message) {
    constructor(reason: EndReason, message: String, canAskAgain: Boolean = false) : this(EngineEvent.Ended(reason, message, canAskAgain))
}

internal object Dial {
    const val TIMEOUT_MILLIS = 15_000

    /** Never follows a proxy setting, which may point back to UniVPN itself. */
    fun socket(host: String, port: Int): Socket {
        val socket = Socket(Proxy.NO_PROXY)
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = TIMEOUT_MILLIS
            socket.connect(InetSocketAddress(host, port), TIMEOUT_MILLIS)
            return socket
        } catch (e: IOException) {
            socket.close()
            throw e
        }
    }

    /** Runs [setUp] on a new connection and closes it if that fails. */
    inline fun <S : Socket> prepared(socket: S, setUp: (S) -> Unit): S = try {
        setUp(socket)
        socket.soTimeout = 0
        socket
    } catch (e: IOException) {
        socket.close()
        throw e
    }
}

internal fun InputStream.exactly(count: Int): ByteArray = readNBytes(count).also { if (it.size != count) throw IOException("The connection was closed") }
internal fun InputStream.byte(): Int = read().also { if (it < 0) throw IOException("The connection was closed") }

/** Reads up to the empty line that ends an HTTP header. */
internal fun InputStream.httpHeader(first: Int? = null): List<String> {
    val text = StringBuilder()
    first?.let { text.append(it.toChar()) }
    while (!text.endsWith("\r\n\r\n")) {
        if (text.length > MAX_HEADER) throw IOException("The header is too long")
        text.append(byte().toChar())
    }
    return text.dropLast(4).split("\r\n")
}

/** `host:port`, with brackets around IPv6 addresses. */
internal fun authority(host: String, port: Int) = if (':' in host) "[$host]:$port" else "$host:$port"

private const val MAX_HEADER = 64 * 1024
