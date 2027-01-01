package app.univpn.platform

import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WebsitesTest {
    @Test
    fun `one server that answers is enough`() = runBlocking {
        val closed = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            assertTrue(PublicWebsites(listOf("127.0.0.1"), listOf(closed, server.localPort), 3.seconds).open())
        }
        assertFalse(PublicWebsites(listOf("127.0.0.1"), listOf(closed), 3.seconds).open())
    }
}
