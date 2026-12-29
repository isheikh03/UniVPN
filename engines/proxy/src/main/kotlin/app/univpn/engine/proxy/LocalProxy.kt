package app.univpn.engine.proxy

import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Where programs on this computer connect. It listens on the loopback address only and speaks SOCKS5
 * and HTTP on the same port. Every connection is passed to an [Upstream].
 */
internal class LocalProxy(port: Int) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    private val server = ServerSocket()
    private val open: MutableSet<AutoCloseable> = ConcurrentHashMap.newKeySet()
    @Volatile private var closed = false
    val received = AtomicLong()
    val sent = AtomicLong()
    val port: Int get() = server.localPort

    init {
        try {
            server.bind(InetSocketAddress(LOOPBACK, port), BACKLOG)
        } catch (e: IOException) {
            server.close()
            throw e
        }
    }

    fun start(upstream: Upstream) {
        val accept = Thread.ofVirtual().name("local proxy").unstarted {
            while (!closed) {
                val client = try { server.accept() } catch (_: IOException) { break }
                val serve = Thread.ofVirtual().unstarted { serve(client, upstream) }
                serve.start()
            }
        }
        accept.start()
    }

    private fun <T : AutoCloseable, R> tracked(resource: T, block: (T) -> R): R {
        open += resource
        try {
            if (closed) throw IOException("The proxy is closed")
            return block(resource)
        } finally {
            open -= resource
            quietly { resource.close() }
        }
    }

    private fun serve(client: Socket, upstream: Upstream) = try {
        tracked(client) {
            client.tcpNoDelay = true
            client.soTimeout = Dial.TIMEOUT_MILLIS
            val input = BufferedInputStream(client.getInputStream())
            when (val first = input.byte()) {
                SOCKS5 -> socks(client, input, upstream)
                in 'A'.code..'Z'.code -> http(client, input, first, upstream)
                else -> Unit // Not a protocol this port speaks.
            }
        }
    } catch (e: IOException) {
        log.debug("A connection ended: {}", e.message)
    }

    private fun socks(client: Socket, input: InputStream, upstream: Upstream) {
        val output = client.getOutputStream()
        val methods = input.exactly(input.byte())
        if (NO_LOGIN !in methods) return output.write(byteArrayOf(5, NO_METHOD))
        output.write(byteArrayOf(5, NO_LOGIN))
        val (_, command, _, kind) = input.exactly(4).map { it.toInt() }
        val host = when (kind) {
            1 -> InetAddress.getByAddress(input.exactly(4)).hostAddress
            3 -> String(input.exactly(input.byte()), Charsets.ISO_8859_1)
            4 -> InetAddress.getByAddress(input.exactly(16)).hostAddress
            else -> return output.write(reply(8))
        }
        val port = (input.byte() shl 8) or input.byte()
        if (command != CONNECT) return output.write(reply(7))
        val channel = try { upstream.open(host, port) } catch (e: IOException) {
            log.debug("Could not open a connection: {}", e.message)
            return output.write(reply(5))
        }
        tracked(channel) {
            output.write(reply(0))
            relay(client, input, output, channel)
        }
    }

    private fun reply(code: Int) = byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)

    /** CONNECT for encrypted sites, and `GET http://…` for plain ones. */
    private fun http(client: Socket, input: InputStream, first: Int, upstream: Upstream) {
        val output = client.getOutputStream()
        fun answer(status: String) = output.write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        val lines = input.httpHeader(first)
        val request = lines.first().split(' ')
        if (request.size != 3) return answer("400 Bad Request")
        val (method, target, version) = request
        val connect = method == "CONNECT"
        // Web pages can make a browser send ordinary requests here. Those have no scheme and are refused.
        if (!connect && !target.startsWith("http://", ignoreCase = true)) return answer("400 Bad Request")
        val uri = try { URI(if (connect) "http://$target" else target) } catch (_: URISyntaxException) { return answer("400 Bad Request") }
        val host = uri.host?.removeSurrounding("[", "]") ?: return answer("400 Bad Request")
        val port = uri.port.takeIf { it > 0 } ?: if (connect) return answer("400 Bad Request") else 80
        val channel = try { upstream.open(host, port) } catch (e: IOException) {
            log.debug("Could not open a connection: {}", e.message)
            return answer("502 Bad Gateway")
        }
        tracked(channel) {
            if (connect) output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
            else {
                val path = (uri.rawPath.ifEmpty { "/" }) + (uri.rawQuery?.let { "?$it" } ?: "")
                val headers = lines.drop(1).filterNot { it.substringBefore(':').trim().lowercase() in HOP_HEADERS }
                val head = (listOf("$method $path $version") + headers + "Connection: close").joinToString("\r\n", postfix = "\r\n\r\n")
                channel.output.write(head.toByteArray(Charsets.ISO_8859_1))
                channel.output.flush()
            }
            relay(client, input, output, channel)
        }
    }

    private fun relay(client: Socket, input: InputStream, output: OutputStream, channel: Channel) {
        client.soTimeout = 0
        val up = Thread.ofVirtual().unstarted {
            try {
                copy(input, channel.output, sent)
                channel.finish()
            } catch (_: IOException) {
                quietly { channel.close() } // The program is gone, so nobody waits for the answer.
            }
        }
        up.start()
        try {
            copy(channel.input, output, received)
            client.shutdownOutput()
            up.join(LINGER)
        } finally {
            quietly { client.close() }
            quietly { channel.close() }
        }
    }

    private fun copy(from: InputStream, to: OutputStream, count: AtomicLong) {
        val buffer = ByteArray(BUFFER)
        while (true) {
            val size = from.read(buffer)
            if (size < 0) return
            to.write(buffer, 0, size)
            to.flush()
            count.addAndGet(size.toLong())
        }
    }

    private inline fun quietly(action: () -> Unit) = try { action() } catch (_: IOException) { }

    override fun close() {
        closed = true
        server.close()
        // Not through a copy: making one fails when a connection ends at that moment.
        for (connection in open) quietly { connection.close() }
    }

    companion object {
        /** Always IPv4: programs are told to use this exact address. */
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private const val BACKLOG = 128
        private const val BUFFER = 32 * 1024
        private const val SOCKS5 = 5
        private const val CONNECT = 1
        private const val NO_LOGIN: Byte = 0
        private const val NO_METHOD: Byte = -1

        /** After the server has finished, give the program a moment to send its own end. */
        private val LINGER = java.time.Duration.ofSeconds(30)
        private val HOP_HEADERS = setOf("proxy-authorization", "proxy-connection", "connection", "keep-alive")
    }
}
