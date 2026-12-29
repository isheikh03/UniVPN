package app.univpn.application

import app.univpn.application.importing.CompanionFiles
import app.univpn.application.importing.ConfigImportService
import app.univpn.application.importing.ImportResult
import app.univpn.application.importing.ImportedConfig
import app.univpn.application.importing.OpenVpnImporter
import app.univpn.domain.FieldKeys
import app.univpn.domain.SecretName
import app.univpn.domain.VpnProtocol
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ConfigImportTest {
    private val service = ConfigImportService()
    private val ca = checkNotNull(javaClass.getResource("/fixtures/ca.crt")).readText().trim()
    private val key = "-----BEGIN PRIVATE KEY-----\nTOPSECRETKEY\n-----END PRIVATE KEY-----"
    private fun wgKey(seed: Int): String = Base64.getEncoder().encodeToString(ByteArray(32) { seed.toByte() })

    private fun result(text: String, name: String = "my_office.ovpn", files: CompanionFiles = CompanionFiles.NONE) =
        service.parse(name, text.toByteArray(), files)

    private fun ok(text: String, name: String = "my_office.ovpn", files: CompanionFiles = CompanionFiles.NONE): ImportedConfig =
        assertIs<ImportResult.Success>(result(text, name, files)).imported

    private fun problems(text: String, name: String = "a.ovpn", files: CompanionFiles = CompanionFiles.NONE): String =
        assertIs<ImportResult.Failure>(result(text, name, files)).problems.joinToString { it.message }

    private fun ovpn(vararg extra: String) =
        "client\ndev tun\nproto udp\nremote vpn.example.com 1194\nremote-cert-tls server\n${extra.joinToString("\n")}\n<ca>\n$ca\n</ca>\n"

    private fun ImportedConfig.secret(name: SecretName) = secrets[name]?.use { String(it) }

    @Test
    fun `OpenVPN secrets leave the config text`() {
        val imported = ok(ovpn("<cert>", ca, "</cert>", "<key>", key, "</key>", "<tls-crypt>", "TLSCRYPTSECRET", "</tls-crypt>"))
        assertEquals(VpnProtocol.OPENVPN, imported.protocol)
        assertEquals("my office", imported.suggestedName)
        assertEquals("vpn.example.com", imported.values[FieldKeys.HOST])
        assertEquals(key, imported.secret(SecretName.openVpn("key")))
        assertEquals("TLSCRYPTSECRET", imported.secret(SecretName.openVpn("tls-crypt")))
        val config = imported.config!!
        assertFalse("SECRET" in config, config)
        assertTrue("BEGIN CERTIFICATE" in config && "remote vpn.example.com 1194" in config)
        assertTrue(imported.notices.isEmpty(), imported.notices.toString())
    }

    @Test
    fun `a file from a Sophos firewall`() {
        val name = "C=GB, ST=Example, L=Example, O=Example Ltd, OU=OU, CN=Appliance_Certificate, emailAddress=it@example.com"
        val imported = ok(
            "client\ndev tun\nproto tcp\nverify-x509-name \"$name\"\nroute remote_host 255.255.255.255 net_gateway\nresolv-retry infinite\nnobind\npersist-key\npersist-tun\n" +
                "<ca>\n$ca\n</ca>\n<cert>\n$ca\n</cert>\n<key>\n$key\n</key>\nauth-user-pass\ncipher AES-256-CBC\nauth SHA256\n;can_save no\n;otp yes\n" +
                "route-delay 4\nverb 3\nreneg-sec 0\nremote vpn.example.com 8443\n",
        )
        assertEquals(listOf("vpn.example.com", "8443", "tcp", "true"), listOf(FieldKeys.HOST, FieldKeys.PORT, FieldKeys.OVPN_TRANSPORT, FieldKeys.OVPN_USER_PASS).map { imported.values[it] })
        assertTrue("verify-x509-name \"$name\"" in imported.config!!)
        assertTrue(imported.blocked.isEmpty() && imported.notices.isEmpty(), imported.notices.toString())
    }

    @Test
    fun `script lines are reported and never kept`() {
        val imported = ok(
            ovpn(
                "script-security 2", "up /etc/openvpn/update-resolv-conf", "--down \"/bin/sh -c evil\"", "plugin /tmp/x.so",
                "setenv opt tls-verify /tmp/evil", "management 127.0.0.1 7505", "<connection>", "remote b.example.com", "ipchange /tmp/evil", "</connection>",
            ),
        )
        assertEquals(
            listOf("script-security", "up", "down", "plugin", "tls-verify", "management", "ipchange"), imported.blocked.map { it.directive },
        )
        listOf("evil", "/bin", "plugin", "update-resolv", "7505").forEach { assertFalse(it in imported.config!!, it) }
        assertTrue("remote b.example.com" in imported.config!!)
    }

    @Test
    fun `quoting cannot hide a directive`() {
        assertEquals(listOf("up"), ok(ovpn("\"up\" /tmp/evil")).blocked.map { it.directive })
        assertEquals(listOf("up"), ok(ovpn("u\\p /tmp/evil")).blocked.map { it.directive })
        assertEquals(listOf("up"), ok(ovpn("UP /tmp/evil")).blocked.map { it.directive })
    }

    @Test
    fun `unknown directives are dropped with a notice`() {
        val imported = ok(ovpn("brand-new-option 1"))
        assertFalse("brand-new-option" in imported.config!!)
        assertTrue(imported.notices.any { "brand-new-option" in it })
    }

    @Test
    fun `asks for sign-in only when the file needs it`() {
        assertEquals(null, ok(ovpn()).values[FieldKeys.OVPN_USER_PASS])
        val saved = ok(ovpn("auth-user-pass /home/me/pass.txt"))
        assertEquals("true", saved.values[FieldKeys.OVPN_USER_PASS])
        assertFalse("pass.txt" in saved.config!!)
        val inline = ok(ovpn("<auth-user-pass>", "sam", "hunter2", "</auth-user-pass>"))
        assertEquals("sam", inline.values[FieldKeys.USERNAME])
        assertEquals("hunter2", inline.secret(SecretName.PASSWORD))
        assertFalse("hunter2" in inline.config!!)
    }

    @Test
    fun `rejects configs that cannot verify the server or are for servers`() {
        assertTrue("no certificate" in problems("client\nremote vpn.example.com 1194\n"))
        assertTrue("server configuration" in problems(ovpn("server 10.8.0.0 255.255.255.0")))
        assertTrue("which server" in problems("client\n<ca>\n$ca\n</ca>\n"))
        assertTrue("never closed" in problems("client\nremote a.example.com\n<ca>\n$ca\n"))
        assertTrue("valid certificate" in problems("client\nremote a.example.com\n<ca>\nnope\n</ca>\n"))
        assertTrue("private key" in problems("client\nremote a.example.com\n<ca>\n$ca\n$key\n</ca>\n"))
    }

    @Test
    fun `warns about expired certificates`() {
        val future = Clock.fixed(Instant.parse("2090-01-01T00:00:00Z"), ZoneOffset.UTC)
        val parsed = assertIs<ImportResult.Success>(OpenVpnImporter(future).parse("a.ovpn", ovpn(), CompanionFiles.NONE))
        assertTrue(parsed.imported.notices.any { "expired" in it })
    }

    @Test
    fun `reads companion files from the same folder only`(@TempDir dir: Path) = runTest {
        val folder = Files.createDirectory(dir.resolve("vpn"))
        Files.writeString(folder.resolve("ca.crt"), ca)
        Files.writeString(folder.resolve("client.key"), key)
        Files.writeString(dir.resolve("outside.key"), key)
        Files.createSymbolicLink(folder.resolve("link.key"), dir.resolve("outside.key"))
        suspend fun load(keyLine: String): ImportResult {
            val file = folder.resolve("a.ovpn")
            Files.writeString(file, "client\nremote a.example.com\nca ca.crt\ncert ca.crt\nkey $keyLine\nremote-cert-tls server\n")
            return service.import(file)
        }
        val good = assertIs<ImportResult.Success>(load("client.key")).imported
        assertEquals(key, good.secret(SecretName.openVpn("key")))
        assertFalse("client.key" in good.config!!)
        // Paths from another folder or a Windows computer: the file next to the configuration counts.
        listOf("\"$folder/client.key\"", "/home/other/vpn/client.key", "\"C:\\\\Program Files\\\\OpenVPN\\\\client.key\"").forEach {
            val imported = assertIs<ImportResult.Success>(load(it), it).imported
            assertEquals(key, imported.secret(SecretName.openVpn("key")))
            assertTrue(imported.notices.any { n -> "client.key" in n } && "/client.key" !in imported.config!!)
        }
        listOf("../outside.key", dir.resolve("outside.key").toString(), "link.key", "missing.key").forEach {
            assertIs<ImportResult.Failure>(load(it), it)
        }
    }

    @Test
    fun `imports WireGuard with several peers`() {
        val imported = ok(
            """
            [Interface]
            PrivateKey = ${wgKey(1)}
            Address = 10.0.0.2/32
            Address = fd00::2/128
            DNS = 1.1.1.1, corp.example  # comment
            PostUp = iptables -A FORWARD -j ACCEPT
            [Peer]
            PublicKey = ${wgKey(2)}
            PresharedKey = ${wgKey(3)}
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = [2001:db8::1]:51820
            PersistentKeepalive = 25
            [Peer]
            PublicKey = ${wgKey(4)}
            AllowedIPs = 10.1.0.0/16
            """.trimIndent(), "wg0.conf",
        )
        assertEquals(VpnProtocol.WIREGUARD, imported.protocol)
        assertEquals("10.0.0.2/32, fd00::2/128", imported.values[FieldKeys.WG_ADDRESS])
        assertEquals("2", imported.values[FieldKeys.WG_PEER_COUNT])
        assertEquals(wgKey(1), imported.secret(SecretName.WIREGUARD_PRIVATE_KEY))
        assertEquals(wgKey(3), imported.secret(SecretName.wireGuardPeerPsk(0)))
        assertEquals(listOf("PostUp"), imported.blocked.map { it.directive })
        assertTrue(imported.values.values.none { it == wgKey(1) || it == wgKey(3) || "iptables" in it })
    }

    @Test
    fun `explains broken WireGuard files without repeating the key`() {
        val text = problems("[Interface]\nPrivateKey = NOTAKEY\nAddress = 10.0.0.2/32\n[Peer]\nPublicKey = ${wgKey(2)}\nAllowedIPs = ::/0\nEndpoint = a.example.com:1\n", "a.conf")
        assertTrue("not a WireGuard key" in text)
        assertFalse("NOTAKEY" in text)
        assertTrue("[Peer]" in problems("[Interface]\nPrivateKey = ${wgKey(1)}\nAddress = 10.0.0.2/32\n", "a.conf"))
    }

    @Test
    fun `rejects other files`() {
        assertIs<ImportResult.Failure>(service.parse("a.ovpn", byteArrayOf(0x7f, 0x45, 0x00, 0x01), CompanionFiles.NONE))
        assertTrue("recognize" in problems("hello", "notes.txt"))
        assertIs<ImportResult.Failure>(service.parse("a.ovpn", ByteArray(4) { 0xFF.toByte() }, CompanionFiles.NONE))
    }

    @Test
    fun `size limit applies`(@TempDir dir: Path) = runTest {
        val file = dir.resolve("big.ovpn")
        Files.write(file, ByteArray(2 * 1024 * 1024) { 'a'.code.toByte() })
        assertTrue("too large" in assertIs<ImportResult.Failure>(service.import(file)).problems.single().message)
    }
}
