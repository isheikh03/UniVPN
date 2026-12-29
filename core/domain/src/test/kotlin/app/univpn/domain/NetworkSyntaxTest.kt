package app.univpn.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NetworkSyntaxTest {
    @Test
    fun `accepts real hosts`() = listOf("vpn.example.com", "localhost", "10.0.0.1", "2001:db8::1", "a-b.example", "host.example.com.")
        .forEach { assertTrue(NetworkSyntax.isHost(it), it) }

    @Test
    fun `rejects things that are not hosts`() = listOf(
        "", "https://vpn.example.com", "256.1.1.1", "1.2.3", "a b", "-bad.example", "vpn.example.com/path", "x;reboot",
        "fe80::1%eth0", ":::", "a..b", "01.2.3.4", "a".repeat(64) + ".com",
    ).forEach { assertFalse(NetworkSyntax.isHost(it), it) }

    @Test
    fun `parses endpoints`() {
        assertEquals(ServerAddress("vpn.example.com", 51820), NetworkSyntax.parseEndpoint("vpn.example.com:51820"))
        assertEquals(ServerAddress("2001:db8::1", 51820), NetworkSyntax.parseEndpoint("[2001:db8::1]:51820"))
        assertEquals("[2001:db8::1]:51820", ServerAddress("2001:db8::1", 51820).toString())
        listOf("vpn.example.com", "vpn.example.com:0", "vpn.example.com:99999", "2001:db8::1:51820", "[::1]", ":1").forEach {
            assertNull(NetworkSyntax.parseEndpoint(it), it)
        }
    }

    @Test
    fun `checks address ranges`() {
        listOf("10.0.0.0/8", "0.0.0.0/0", "::/0", "fd00::2/128", "10.0.0.2").forEach { assertTrue(NetworkSyntax.isCidr(it), it) }
        listOf("10.0.0.0/33", "::/129", "10.0.0.0/", "10.0.0.0/-1", "example.com/24").forEach { assertFalse(NetworkSyntax.isCidr(it), it) }
    }

    @Test
    fun `secrets do not appear in text`() {
        val secret = SecretValue.of("hunter2")
        assertFalse("hunter2" in "$secret ${mapOf(SecretName.PASSWORD to secret)}")
        secret.close()
        assertTrue(secret.isBlank)
    }
}
