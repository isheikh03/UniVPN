package app.univpn.engine.windowsclients

import org.junit.jupiter.api.Timeout
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Timeout(20)
class SocketManagementTest {
    /** What has arrived so far. Fails when nothing comes. */
    private fun Socket.next() = ByteArray(256).let { String(it, 0, getInputStream().read(it)) }
    private fun Socket.say(text: String) = getOutputStream().write(text.toByteArray())

    @Test
    fun `an order goes out in one piece, and only when the one before has its answer`() {
        ServerSocket(0, 1, InetAddress.ofLiteral("127.0.0.1")).use { server ->
            SocketManagement.open(server.localPort, "secret") { true }!!.use { line ->
                server.accept().use { openVpn ->
                    openVpn.soTimeout = 300
                    openVpn.say("ENTER PASSWORD:")
                    assertEquals("secret\n", openVpn.next())
                    val sending = thread { listOf("state on", "hold release", "signal SIGTERM").forEach(line::send) }
                    assertFailsWith<SocketTimeoutException> { openVpn.next() }
                    openVpn.say("SUCCESS: password is correct\r\n>INFO:OpenVPN\r\n")
                    assertEquals("state on\n", openVpn.next())
                    openVpn.say(">STATE:1,WAIT\r\n")
                    assertFailsWith<SocketTimeoutException> { openVpn.next() }
                    openVpn.say("SUCCESS: real-time state notification set to ON\r\n")
                    assertEquals("hold release\n", openVpn.next())
                    // An answer that never comes must not keep the VPN from being stopped.
                    openVpn.soTimeout = 6_000
                    assertEquals("signal SIGTERM\n", openVpn.next())
                    sending.join()
                }
            }
        }
    }
}
