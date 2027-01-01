package app.univpn.engine.clients

import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.Guard
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal fun openVpnProfile(config: String, vararg options: Pair<String, String>, user: String? = "tester", secrets: Set<SecretName> = emptySet()) = VpnProfile(
    ProfileId.new(), "Office", VpnProtocol.OPENVPN, null, user, null, false, false, mapOf(*options), config, secrets, Instant.EPOCH, Instant.EPOCH, null,
)

class OpenVpnConfigTest {
    private val sophos = "client\ndev tun\nremote vpn.example.com 8443 tcp\ncipher AES-128-CBC\nredirect-gateway\nverb 7\nauth-user-pass\ndhcp-option DNS 10.0.0.1\n<ca>\nCA TEXT\n</ca>"
    private fun lines(config: OpenVpnConfig, ipv6: Boolean = false) = config.text(ipv6).lines()

    @Test
    fun `keeps the connection and decides the rest itself`() {
        val text = lines(OpenVpnConfig(openVpnProfile(sophos)))
        assertContains(text, "remote vpn.example.com 8443 tcp")
        assertContains(text, "data-ciphers AES-256-GCM:AES-128-GCM:AES-128-CBC")
        assertContains(text, "redirect-gateway def1")
        assertContains(text, "dhcp-option DNS 10.0.0.1")
        assertFalse("verb 7" in text)
        assertFalse("redirect-gateway" in text)
        assertFalse("block-ipv6" in text)
        assertEquals(1, text.count { it == "auth-user-pass" })
        assertEquals(listOf("<ca>", "CA TEXT", "</ca>"), text.dropWhile { it != "<ca>" }.take(3))
    }

    @Test
    fun `a broken cipher is not offered`() = assertFalse("data-ciphers" in OpenVpnConfig(openVpnProfile("client\ncipher DES-CBC")).text(false))

    @Test
    fun `keys stay apart from the text`() {
        val key = SecretName.openVpn("key")
        val config = OpenVpnConfig(openVpnProfile("client\nremote a\n<cert>\nC\n</cert>", secrets = setOf(key)))
        assertEquals(mapOf("key" to key), config.keys)
        assertEquals("<key>\nK\n</key>\n", config.secretText(mapOf("key" to "K\n")))
        val pem = "-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----"
        assertEquals("<key>\n$pem\n</key>\n", config.secretText(mapOf("key" to "Bag Attributes\n    name: sam\n$pem\n# end\n")))
        assertFalse("<key>" in lines(config))
        assertEquals(emptyList(), config.problems)
    }

    @Test
    fun `blocks IPv6 only where there is some`() {
        assertContains(lines(OpenVpnConfig(openVpnProfile(sophos)), ipv6 = true), "block-ipv6")
        assertFalse("block-ipv6" in lines(OpenVpnConfig(openVpnProfile(sophos, FieldKeys.NET_IPV6 to FieldKeys.IPV6_ALLOW)), ipv6 = true))
    }

    @Test
    fun `the server decides about the internet unless the file or the profile does`() {
        val plain = sophos.replace("redirect-gateway\n", "")
        fun push(text: String) = checkNotNull(OpenVpnConfig.pushed(">LOG:1,,PUSH: Received control message: 'PUSH_REPLY,$text,peer-id 0'"))
        val own = push("route 10.1.0.0 255.255.0.0,route 0.0.0.0 0.0.0.0 net_gateway,redirect-private def1,ifconfig 10.8.0.2 255.255.255.0")
        val config = OpenVpnConfig(openVpnProfile(plain))
        assertEquals(null, config.carriesInternet)
        assertFalse(config.carriesInternet(own))
        for (all in listOf("redirect-gateway def1 bypass-dhcp", "route 0.0.0.0 0.0.0.0", "route 0.0.0.0 128.0.0.0,route 128.0.0.0 128.0.0.0")) assertTrue(config.carriesInternet(push(all)), all)
        assertFalse(config.carriesInternet(push("redirect-gateway ipv6 !ipv4")))
        // It must not ask for the internet itself, or nothing opens where the server has none to offer.
        assertFalse(lines(config).any { it.startsWith("redirect-gateway") })
        assertContains(lines(config), "redirect-private def1")
        assertContains(config.text(ipv6 = true, internet = true).lines(), "redirect-private def1 ipv6")
        assertFalse("block-ipv6" in config.text(ipv6 = true, internet = false))

        assertTrue(OpenVpnConfig(openVpnProfile(sophos)).carriesInternet(own))
        assertTrue(OpenVpnConfig(openVpnProfile("$plain\nroute-nopull")).carriesInternet(own))
        assertFalse(OpenVpnConfig(openVpnProfile(sophos, FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY)).carriesInternet(push("redirect-gateway")))
        assertEquals(null, OpenVpnConfig.pushed(">LOG:1,,something else"))
    }

    @Test
    fun `some networks can go through the VPN or past it`() {
        val some = lines(OpenVpnConfig(openVpnProfile(sophos, FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY, FieldKeys.NET_INCLUDE to "10.1.0.0/16, fd00::/8")), ipv6 = true)
        assertContains(some, "pull-filter ignore redirect-gateway")
        assertContains(some, "route 10.1.0.0 255.255.0.0 vpn_gateway")
        assertContains(some, "route-ipv6 fd00::/8")
        assertFalse(some.any { it.startsWith("redirect-gateway") || it == "block-ipv6" })
        val most = lines(OpenVpnConfig(openVpnProfile(sophos, FieldKeys.NET_EXCLUDE to "192.168.1.7")))
        assertContains(most, "route 192.168.1.7 255.255.255.255 net_gateway")
    }

    @Test
    fun `own name servers replace the others`() {
        val text = lines(OpenVpnConfig(openVpnProfile(sophos, FieldKeys.NET_DNS to "9.9.9.9")))
        assertContains(text, "dhcp-option DNS 9.9.9.9")
        assertContains(text, "pull-filter ignore \"dhcp-option DNS\"")
        assertFalse("dhcp-option DNS 10.0.0.1" in text)
        assertContains(text, "block-outside-dns")
        val split = OpenVpnConfig(openVpnProfile(sophos.replace("redirect-gateway\n", ""), FieldKeys.NET_DNS to "9.9.9.9"))
        assertFalse("block-outside-dns" in split.text(ipv6 = false, internet = false))
    }

    @Test
    fun `says what is missing`() {
        assertTrue(OpenVpnConfig(openVpnProfile("client")).problems.any { "which server" in it })
        assertTrue(OpenVpnConfig(openVpnProfile(sophos, user = null)).problems.any { "username" in it })
        assertTrue(OpenVpnConfig(openVpnProfile("client\nremote a\n<cert>\nC\n</cert>")).problems.any { "private key" in it })
    }

    @Test
    fun `behind the kill switch every server is written as an address`() {
        val config = "client\nremote-random-hostname\nremote vpn.example.com 443 tcp\nremote 192.0.2.9 1194\nhttp-proxy proxy.example.com 8080\n<connection>\nremote other.example.com 1194 udp\n</connection>\n<ca>\nCA\n</ca>"
        val names = OpenVpnConfig(openVpnProfile(config)).serverNames
        assertEquals(setOf("univpn.vpn.example.com", "192.0.2.9", "univpn.proxy.example.com", "univpn.other.example.com"), names.toSet())
        val guard = Guard(names.associateWith { if (it == "192.0.2.9") listOf(it) else listOf("192.0.2.${names.indexOf(it) + 20}", "2001:db8::1") })
        val text = lines(OpenVpnConfig(openVpnProfile(config), guard))
        assertContains(text, "remote 192.0.2.9 1194")
        assertContains(text, "remote ${guard.resolve("univpn.vpn.example.com")} 443 tcp")
        assertContains(text, "http-proxy ${guard.resolve("univpn.proxy.example.com")} 8080")
        assertContains(text, "remote ${guard.resolve("univpn.other.example.com")} 1194 udp")
        assertFalse(text.any { "example.com" in it || "remote-random-hostname" in it })
        assertContains(lines(OpenVpnConfig(openVpnProfile(config))), "remote vpn.example.com 443 tcp")
    }

    @Test
    fun `on macOS it leaves out what only OpenVPN for Windows knows`() {
        val text = lines(OpenVpnConfig(openVpnProfile(sophos, FieldKeys.NET_DNS to "9.9.9.9"), windows = false))
        assertContains(text, "dhcp-option DNS 9.9.9.9")
        assertFalse("block-outside-dns" in text)
        val pem = "-----BEGIN CERTIFICATE-----\nabc\n-----END CERTIFICATE-----"
        assertContains(OpenVpnConfig(openVpnProfile("client\nremote a\n<ca>\nIssuer: <me>\n$pem\n</ca>"), windows = false).text(false), "<ca>\n$pem\n</ca>")
        assertTrue(OpenVpnConfig(openVpnProfile("client\nremote a\nauth-user-pass\ndev tap0"), windows = false).problems.any { "tap" in it })
    }
}
