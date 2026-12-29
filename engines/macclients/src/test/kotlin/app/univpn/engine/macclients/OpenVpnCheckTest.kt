package app.univpn.engine.macclients

import app.univpn.domain.VpnProtocol
import app.univpn.engine.clients.OpenVpnConfig
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OpenVpnCheckTest {
    @Test
    fun `everything that UniVPN writes itself is allowed`() {
        val config = "client\ndev tun\nremote vpn.example.com 1194 udp\nauth-user-pass\nhttp-proxy 192.0.2.1 8080\nsetenv UV_ID 7\nstatic-challenge \"Your code\" 1\n<connection>\nremote b.example 443 tcp\n</connection>\n<ca>\nCA\n</ca>"
        val clean = OpenVpnCheck.clean(OpenVpnConfig(profile(VpnProtocol.OPENVPN, config = config), windows = false).text(blockIpv6 = true) + "<key>\nK\n</key>")
        listOf("remote vpn.example.com 1194 udp", "static-challenge \"Your code\" 1", "<connection>\nremote b.example 443 tcp\n</connection>", "<ca>\nCA\n</ca>", "<key>\nK\n</key>", "block-ipv6").forEach { assertContains(clean, it) }
    }

    @Test
    fun `nothing else is`() {
        val wrong = listOf(
            "up /tmp/x", "script-security 2", "plugin /tmp/x.so", "config /tmp/x", "log /etc/passwd", "management 127.0.0.1 1", "dns-updown /tmp/x", "iproute /tmp/x", "engine x", "providers x",
            "ca /tmp/x", "key /tmp/x", "auth-user-pass /tmp/x", "http-proxy a 1 /tmp/x", "socks-proxy a 1 /tmp/x", "dev /dev/disk0", "dev tap", "mode server", "setenv PATH /tmp", "setenv opt up /tmp/x",
            "--up /tmp/x", "<up>\n/tmp/x\n</up>", "<connection>\nup /tmp/x\n</connection>",
            // For OpenVPN the section would already end at the second line.
            "<ca>\nCA\n</ca>x\nup /tmp/x\n</ca>", "<ca>\n${"x".repeat(255)}</ca>\n</ca>",
        )
        for (one in wrong) assertFailsWith<IllegalArgumentException>(one) { OpenVpnCheck.clean("client\n$one\n") }
        assertEquals("client\n", OpenVpnCheck.clean("client # up /tmp/x\n; up /tmp/x\n"))
    }

    @Test
    fun `finds the name servers that come with a connection`() {
        fun offered(vararg said: String) = OfferedDns().apply { said.forEach(::heard) }.let { it.servers to it.domains }
        val old = arrayOf(">UPDOWN:UP", ">UPDOWN:ENV,foreign_option_1=dhcp-option DNS 10.8.0.1", ">UPDOWN:ENV,foreign_option_2=dhcp-option DOMAIN corp.example", ">UPDOWN:ENV,END")
        assertEquals(listOf("10.8.0.1") to listOf("corp.example"), offered(*old))
        assertEquals(listOf("10.8.0.1") to listOf("corp.example"), offered(*old, *old))
        val reply = ">LOG:1700000000,,PUSH: Received control message: 'PUSH_REPLY,route 10.0.0.0 255.0.0.0,dns search-domains a.example b.example,dns server 5 address 9.9.9.9,dns server 1 address 10.8.0.2:53 [fd00::1]:53,peer-id 0'"
        assertEquals(listOf("10.8.0.2", "fd00::1") to listOf("a.example", "b.example"), offered(reply))
        assertEquals(emptyList<String>() to emptyList(), offered(">UPDOWN:UP", ">UPDOWN:ENV,foreign_option_1=dhcp-option DNS nonsense", ">LOG:1,,dns server 0 address 1.1.1.1"))
    }
}
