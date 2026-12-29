package app.univpn.platform.macos

import app.univpn.platform.Connectivity
import java.net.InetAddress
import java.util.HexFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The core of macOS reads these bytes as they are, so every one of them counts. The layouts come from Apple's own header files. */
class TunnelMessagesTest {
    private fun hex(bytes: ByteArray) = HexFormat.of().formatHex(bytes)
    private val name = "7574756e350000000000000000000000" // utun5

    @Test
    fun `an address`() {
        assertEquals(
            name + "100200000a4d00020000000000000000" + "100200000a4d00020000000000000000" + "10020000ffffffff0000000000000000",
            hex(Messages.ipv4("utun5", InetAddress.ofLiteral("10.77.0.2"))),
        )
        val ipv6 = hex(Messages.ipv6("utun5", InetAddress.ofLiteral("fd15::2")))
        assertEquals(256, ipv6.length)
        assertEquals(name + "1c1e000000000000fd150000000000000000000000000002" + "00000000", ipv6.take(88))
        assertEquals("0".repeat(56), ipv6.substring(88, 144), "no other end")
        assertEquals("1c1e000000000000" + "f".repeat(32) + "00000000", ipv6.substring(144, 200))
        assertEquals("0".repeat(40) + "f".repeat(16), ipv6.substring(200), "valid for ever")
    }

    @Test
    fun `size and state`() {
        assertEquals(name + "8c050000" + "0".repeat(24), hex(Messages.number("utun5", 1_420)))
        assertEquals(name + "4100" + "0".repeat(28), hex(Messages.flags("utun5", 0x41)))
        assertFailsWith<IllegalArgumentException> { Messages.number("x".repeat(16), 1) }
    }

    @Test
    fun `a route`() {
        val network = hex(Messages.route(1, "128.0.0.0/1", "utun5", 9))
        assertEquals("90000501" + "00000000" + "01080000" + "07000000" + "00000000" + "01000000", network.take(48))
        assertEquals("10020000800000000000000000000000" + "14120900010500007574756e3500000000000000" + "10020000800000000000000000000000", network.drop(184))
        val computer = hex(Messages.route(1, "10.1.2.3/32", "utun5", 9))
        assertEquals("05080000" + "03000000", computer.substring(16, 32), "a single computer has no mask")
        assertEquals(2 * (92 + 16 + 20), computer.length)
        val ipv6 = hex(Messages.route(1, "8000::/1", "utun5", 9))
        assertEquals("1c1e0000000000008000000000000000000000000000000000000000", ipv6.substring(184, 240))
        // OpenVPN's own route has a mask even for one computer.
        assertEquals("02" + "00000000" + "01080000" + "05000000", hex(Messages.route(2, "192.0.2.1/32", null, 0)).substring(6, 32))
    }

    @Test
    fun `UniVPN's own tunnel isn't called a stranger, and its name servers belong to it`() {
        val tables = mapOf<String, Map<*, *>>("State:/Network/Service/app.univpn.utun5/DNS" to mapOf("ServerAddresses" to listOf("10.77.0.1"), "InterfaceName" to "utun5"))
        val links = listOf(Link("utun5", true, listOf("10.77.0.2/32")), Link("utun6", true, listOf("10.78.0.2/32")))
        val seen = MacNetworkMonitor.snapshot(tables, links, emptyMap(), own = "utun5")
        assertEquals(listOf("utun6"), seen.foreignTunnels)
        assertEquals(true, seen.dns.single().fromVpn)
        assertEquals(Connectivity.LIMITED, seen.connectivity)
    }
}
