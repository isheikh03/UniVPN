package app.univpn.engine.proxy

import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/** Speaks to the local port the way programs do. The upstream answers with what it was sent. */
class LocalProxyTest {
    private val asked = CopyOnWriteArrayList<String>()
    private val target = ServerSocket(0, 50, LocalProxy.LOOPBACK)
    private val upstream = object : Upstream {
        override val checkEvery: Duration = 1.days
        override fun check() = Unit
        override fun open(host: String, port: Int): Channel {
            asked += authority(host, port)
            if (port == 9) throw IOException("refused")
            return Channel.of(Socket(LocalProxy.LOOPBACK, target.localPort))
        }
    }
    private val proxy = LocalProxy(0)

    @BeforeTest
    fun start() {
        val echo = Thread.ofVirtual().unstarted {
            while (true) {
                val socket = try { target.accept() } catch (_: IOException) { break }
                val serve = Thread.ofVirtual().unstarted {
                    try { socket.use { it.getInputStream().transferTo(it.getOutputStream()) } } catch (_: IOException) { }
                }
                serve.start()
            }
        }
        echo.start()
        proxy.start(upstream)
    }

    @AfterTest
    fun stop() {
        proxy.close()
        target.close()
    }

    private fun client() = Socket(LocalProxy.LOOPBACK, proxy.port).apply { soTimeout = 5_000 }
    private fun Socket.send(vararg bytes: Int) = getOutputStream().write(ByteArray(bytes.size) { bytes[it].toByte() })
    private fun Socket.send(text: String) = getOutputStream().write(text.toByteArray())
    private fun Socket.receive(count: Int) = getInputStream().exactly(count)

    private fun socks(vararg address: Int, command: Int = 1): Pair<Socket, Int> {
        val socket = client()
        socket.send(5, 1, 0)
        assertContentEquals(byteArrayOf(5, 0), socket.receive(2))
        socket.send(5, command, 0, *address)
        return socket to socket.receive(10)[1].toInt()
    }

    @Test
    fun `socks5 passes names on without looking them up`() {
        val name = "intranet.example"
        val (socket, status) = socks(3, name.length, *name.map { it.code }.toIntArray(), 0x1f, 0x90)
        socket.use {
            assertEquals(0, status)
            it.send("hello")
            assertEquals("hello", String(it.receive(5)))
            it.shutdownOutput()
            assertEquals(-1, it.getInputStream().read(), "The end of the data is passed on in both directions")
        }
        socks(1, 192, 0, 2, 7, 0, 80).first.close()
        socks(4, 0x20, 1, 0x0d, 0xb8, *IntArray(11), 1, 1, 187).first.close()
        assertEquals(listOf("intranet.example:8080", "192.0.2.7:80", "[2001:db8:0:0:0:0:0:1]:443"), asked.toList())
        assertEquals(5L to 5L, proxy.sent.get() to proxy.received.get())
    }

    @Test
    fun `socks5 refusals use the right codes`() {
        assertEquals(5, socks(1, 192, 0, 2, 7, 0, 9).also { it.first.close() }.second)
        assertEquals(7, socks(1, 192, 0, 2, 7, 0, 80, command = 3).also { it.first.close() }.second, "UDP is not supported")
        client().use { it.send(5, 1, 2); assertContentEquals(byteArrayOf(5, -1), it.receive(2)) }
    }

    @Test
    fun `http tunnels and plain requests`() {
        client().use {
            it.send("CONNECT [2001:db8::1]:443 HTTP/1.1\r\nHost: x\r\n\r\nearly")
            assertTrue(it.getInputStream().httpHeader().first().startsWith("HTTP/1.1 200"))
            assertEquals("early", String(it.receive(5)), "Data sent together with the request is kept")
        }
        client().use {
            it.send("POST http://site.example/a%20b?c=d HTTP/1.1\r\nHost: site.example\r\nProxy-Authorization: Basic abc\r\nProxy-Connection: keep-alive\r\nContent-Length: 2\r\n\r\nhi")
            assertEquals(listOf("POST /a%20b?c=d HTTP/1.1", "Host: site.example", "Content-Length: 2", "Connection: close"), it.getInputStream().httpHeader())
            assertEquals("hi", String(it.receive(2)))
        }
        assertEquals(listOf("[2001:db8::1]:443", "site.example:80"), asked.toList())
    }

    @Test
    fun `requests from web pages and nonsense are refused`() {
        fun answer(text: String) = client().use { it.send(text); it.getInputStream().httpHeader().first() }
        assertEquals("HTTP/1.1 400 Bad Request", answer("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"))
        assertEquals("HTTP/1.1 400 Bad Request", answer("CONNECT nowhere HTTP/1.1\r\n\r\n"))
        assertEquals("HTTP/1.1 502 Bad Gateway", answer("CONNECT site.example:9 HTTP/1.1\r\n\r\n"))
        client().use { it.send(0, 1, 2); assertEquals(-1, it.getInputStream().read()) }
        assertEquals(listOf("site.example:9"), asked.toList())
    }

    @Test
    fun `it is not reachable from the network and ends open connections`() {
        val outside = NetworkInterface.networkInterfaces().flatMap { it.inetAddresses() }.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }.toList()
        for (address: InetAddress in outside) assertFailsWith<IOException> { Socket(address, proxy.port).close() }
        val (socket, _) = socks(1, 192, 0, 2, 7, 0, 80)
        proxy.close()
        socket.use { assertTrue(try { it.getInputStream().read() < 0 } catch (_: IOException) { true }) }
        // The system may still take a connection in the instant before the port is gone. It must end without being served.
        val late = try { client().use { it.getInputStream().read() } } catch (e: IOException) { if (e is SocketTimeoutException) throw e else -1 }
        assertEquals(-1, late)
    }
}
