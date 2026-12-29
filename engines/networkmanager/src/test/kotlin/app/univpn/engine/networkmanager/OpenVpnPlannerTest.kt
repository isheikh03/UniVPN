package app.univpn.engine.networkmanager

import app.univpn.domain.FieldKeys
import app.univpn.domain.SecretName
import app.univpn.engine.EndReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenVpnPlannerTest {
    private val ca = "<ca>\nCERT\n</ca>"
    private val withKey = setOf(SecretName.openVpn("key"), SecretName.openVpn("tls-crypt"))

    private fun plan(text: String, user: String? = "sam", options: Map<String, String> = emptyMap(), secrets: Set<SecretName> = emptySet()) =
        OpenVpnPlanner.plan("client\ndev tun\nremote vpn.example.com 1194 udp\n$ca\n$text", user, options, secrets)

    @Test
    fun `a typical company file`() {
        val plan = plan(
            "auth-user-pass\nremote-cert-tls server\ncipher AES-256-GCM\ndata-ciphers AES-256-GCM:AES-128-GCM\nauth SHA256\nverb 3\nkeepalive 10 60\n" +
                "tls-version-min 1.2 or-highest\nverify-x509-name \"vpn server\" name\nreneg-sec 0\nmssfix\n<cert>\nMINE\n</cert>",
            secrets = withKey,
        )
        assertEquals(emptyList(), plan.problems)
        assertEquals(emptyList(), plan.ignored)
        val expected = mapOf(
            "remote" to "vpn.example.com:1194:udp", "connection-type" to "password-tls", "username" to "sam", "remote-cert-tls" to "server",
            "cipher" to "AES-256-GCM", "data-ciphers" to "AES-256-GCM:AES-128-GCM", "auth" to "SHA256", "ping" to "10", "ping-restart" to "60",
            "tls-version-min" to "1.2", "tls-version-min-or-highest" to "yes", "verify-x509-name" to "name:vpn server", "reneg-seconds" to "0",
            "mssfix" to "yes", "password-flags" to "1", "cert-pass-flags" to "4",
        )
        assertEquals(expected, plan.data)
        assertEquals(setOf("ca", "cert"), plan.files.keys)
        assertEquals(mapOf("key" to SecretName.openVpn("key"), "tls-crypt" to SecretName.openVpn("tls-crypt")), plan.secretFiles)
    }

    @Test
    fun `the cipher of an older file is offered after the modern ones, unless it is outdated or the file has a list`() {
        val older = plan("auth-user-pass\ncipher aes-256-cbc").data
        assertEquals("AES-256-GCM:AES-128-GCM:AES-256-CBC" to "AES-256-CBC", older["data-ciphers"] to older["data-ciphers-fallback"])
        listOf("BF-CBC", "DES-EDE3-CBC", "none", "AES-256-GCM").forEach { assertFalse("data-ciphers" in plan("auth-user-pass\ncipher $it").data, it) }
        assertEquals("AES-256-GCM", plan("auth-user-pass\ncipher AES-256-CBC\ndata-ciphers AES-256-GCM").data["data-ciphers"])
    }

    @Test
    fun `with the kill switch, server names become addresses`() {
        val plan = plan("remote vpn.example.com 443 tcp\nremote 2001:db8::7 1195 udp6\nauth-user-pass").pinned { if (it == "vpn.example.com") "192.0.2.7" else it }
        assertEquals("192.0.2.7:1194:udp, 192.0.2.7:443:tcp, [2001:db8::7]:1195:udp6", plan.data["remote"])
        assertEquals(setOf("vpn.example.com", "2001:db8::7"), plan.servers.toSet())
    }

    @Test
    fun `a server that needs a random name is looked up with one`() {
        val plan = plan("remote 192.0.2.9 443\nauth-user-pass\nremote-random-hostname")
        assertEquals(listOf("univpn.vpn.example.com", "192.0.2.9"), plan.servers)
        assertEquals("vpn.example.com:1194:udp, 192.0.2.9:443:udp", plan.data["remote"])
        assertEquals("192.0.2.7:1194:udp, 192.0.2.9:443:udp", plan.pinned { if (it == "univpn.vpn.example.com") "192.0.2.7" else it }.data["remote"])
    }

    @Test
    fun `several servers keep their order, protocol and IPv6 form`() {
        val plan = plan("auth-user-pass\nremote 2001:db8::1 443 tcp-client\n<connection>\nremote c.example.com\nproto tcp\nport 8443\n</connection>")
        assertEquals("vpn.example.com:1194:udp, [2001:db8::1]:443:tcp, c.example.com:8443:tcp", plan.data["remote"])
        val tcp = OpenVpnPlanner.plan("proto tcp\nport 443\nremote a.example.com\nauth-user-pass\n$ca", "sam", emptyMap(), emptySet())
        assertEquals("a.example.com:443:tcp" to "yes", tcp.data["remote"] to tcp.data["proto-tcp"])
    }

    @Test
    fun `a server check that cannot be applied blocks the connection`() {
        listOf(
            "<peer-fingerprint>\nAA\n</peer-fingerprint>", "remote-cert-ku a0", "remote-cert-eku \"1.2.3\"", "remote-cert-tls client", "tls-cert-profile suiteb",
        ).forEach { line -> assertTrue(plan("auth-user-pass\n$line").problems.isNotEmpty(), line) }
        assertEquals("server", plan("auth-user-pass\nremote-cert-eku \"TLS Web Server Authentication\"").data["remote-cert-tls"])
    }

    @Test
    fun `missing sign-in details and unsupported modes are explained`() {
        assertTrue(plan("").problems.single().startsWith("The file has neither"))
        assertTrue(plan("auth-user-pass", user = null).problems.single().startsWith("Enter a username"))
        assertTrue(plan("<cert>\nMINE\n</cert>").problems.single().startsWith("The private key"))
        assertTrue(plan("auth-user-pass", secrets = setOf(SecretName.openVpn("secret"))).problems.single().contains("static key"))
        assertTrue(plan("auth-user-pass\nhttp-proxy p.example.com 3128 auto").problems.single().contains("proxy"))
        val noCa = OpenVpnPlanner.plan("remote a.example.com\nauth-user-pass", "sam", emptyMap(), emptySet())
        assertTrue(noCa.problems.single().contains("check the server"))
    }

    @Test
    fun `routes, DNS and the choice of traffic`() {
        val plan = plan(
            "auth-user-pass\nroute-nopull\nroute 10.1.0.0 255.255.0.0\nroute 10.2.3.4\nroute 10.3.0.0 255.0.255.0\nroute 10.4.0.0 255.255.0.0 net_gateway\n" +
                "route-ipv6 fd00::/64\ndhcp-option DNS 10.0.0.53\ndhcp-option DOMAIN corp.example\nblock-ipv6",
            options = mapOf(FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY),
        )
        assertEquals(listOf(PlannedRoute("10.1.0.0", 16, null), PlannedRoute("10.2.3.4", 32, null)), plan.routes4)
        assertEquals(listOf(PlannedRoute("fd00::", 64, null)), plan.routes6)
        assertEquals(listOf("10.0.0.53") to listOf("corp.example"), plan.dns to plan.searchDomains)
        assertTrue(plan.ignoreServerRoutes)
        assertEquals(listOf("route 10.3.0.0 255.0.255.0", "route 10.4.0.0 255.255.0.0 net_gateway", "block-ipv6"), plan.ignored)
    }

    @Test
    fun `a certificate bundle fills all three settings`() {
        val bundle = SecretName.openVpn("pkcs12")
        val plan = OpenVpnPlanner.plan("remote a.example.com", null, mapOf(FieldKeys.OVPN_KEY_ENCRYPTED to "true"), setOf(bundle))
        assertEquals(mapOf("ca" to bundle, "cert" to bundle, "key" to bundle), plan.secretFiles)
        assertEquals(emptyList(), plan.problems)
        assertTrue(plan.needsPassphrase)
        assertEquals("tls" to "1", plan.data["connection-type"] to plan.data["cert-pass-flags"])
    }

    @Test
    fun `a static challenge is encoded the way OpenVPN expects`() {
        val challenge = plan("auth-user-pass\nstatic-challenge \"Enter your code\" 1").challenge
        assertEquals(Challenge("Enter your code", true), challenge)
        assertEquals("SCRV1:cHc=:MTIzNDU2", OpenVpnEngine.staticResponse("pw", "123456"))
    }

    @Test
    fun `reasons become advice`() {
        assertEquals(EndReason.LOST, EndReasons.of(4, wasConnected = true).reason)
        assertEquals(EndReason.UNREACHABLE, EndReasons.of(4, wasConnected = false).reason)
        assertEquals(EndReason.STOPPED_OUTSIDE, EndReasons.of(2, wasConnected = true).reason)
        assertTrue(EndReasons.of(10, wasConnected = false).canAskAgain)
        assertEquals(EndReason.LOST, EndReasons.of(10, wasConnected = true).reason, "A running session that ends is no reason to ask for the password again")
    }
}
