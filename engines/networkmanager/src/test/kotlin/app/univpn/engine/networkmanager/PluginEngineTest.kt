package app.univpn.engine.networkmanager

import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.domain.network
import app.univpn.engine.EndReason
import java.io.IOException
import java.net.InetAddress
import java.security.KeyStore
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import app.univpn.engine.Guard
import app.univpn.engine.openconnect.TlsCheck
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Settings that decide where traffic goes. The lab tests show that they have this effect. */
class PluginEngineTest {
    @TempDir
    lateinit var dir: Path

    private fun profile(protocol: VpnProtocol, vararg options: Pair<String, String>) = VpnProfile(
        ProfileId("p1"), "Office", protocol, ServerAddress("vpn.example.com", 443), "sam", null, false, false,
        options.toMap(), null, setOf(SecretName.PASSWORD, SecretName.PRESHARED_KEY), Instant.EPOCH, Instant.EPOCH, null,
    )

    private val guard = Guard(mapOf("vpn.example.com" to listOf("192.0.2.7")))
    private fun section(family: Family, guard: Guard? = null, ownRules: Boolean = false, vararg options: Pair<String, String>) =
        Routing(profile(VpnProtocol.L2TP, *options).network, guard, ownRules).section(family).mapValues { Values.plain(it.value) }
    private fun Map<String, Any?>.items(name: String) = (this[name] as? List<*>).orEmpty().map { it as Map<*, *> }

    @Test
    fun `IPv6 is stopped unless the VPN carries it or the user allows it`() {
        val route = section(Family.V6).items("route-data").single()
        assertEquals("unreachable" to "::", route["type"] to route["dest"])
        assertTrue("route-data" !in section(Family.V6, null, false, FieldKeys.NET_IPV6 to FieldKeys.IPV6_ALLOW))
        assertTrue("route-data" !in section(Family.V6, null, false, FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY))
    }

    @Test
    fun `networks can be kept outside or added`() {
        val outside = section(Family.V4, null, false, FieldKeys.NET_EXCLUDE to "10.5.0.0/16, 192.0.2.1, fd00::/8")
        assertEquals(listOf("10.5.0.0", "192.0.2.1"), outside.items("routing-rules").mapNotNull { it["to"] })
        assertEquals("7118", "${outside["route-table"]}")
        assertEquals(listOf<Any?>("fd00::"), section(Family.V6, null, false, FieldKeys.NET_EXCLUDE to "10.5.0.0/16, fd00::/8").items("routing-rules").mapNotNull { it["to"] })

        val added = section(Family.V4, null, false, FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY, FieldKeys.NET_INCLUDE to "10.20.0.0/16")
        assertEquals(true, added["never-default"])
        assertEquals(listOf<Any?>("10.20.0.0"), added.items("route-data").map { it["dest"] })
        assertTrue("routing-rules" !in added)
    }

    @Test
    fun `with the kill switch the rules belong to its own connection`() {
        val guarded = section(Family.V4, guard, false, FieldKeys.NET_EXCLUDE to "10.5.0.0/16")
        assertTrue("routing-rules" !in guarded)
        assertEquals("7118", "${guarded["route-table"]}")
        assertTrue("route-table" !in section(Family.V4, guard, ownRules = true))
    }

    @Test
    fun `chosen DNS servers replace the suggested ones`() {
        val settings = section(Family.V4, null, false, FieldKeys.NET_DNS to "10.0.0.53, fd00::53")
        assertEquals(true, settings["ignore-auto-dns"])
        assertEquals(listOf("10.0.0.53"), settings["dns-data"])
        assertEquals(-50, settings["dns-priority"])
    }

    @Test
    fun `the server's certificate is checked against its name, also when its address is used`() {
        val data = Plugin.IKEV2.data(profile(VpnProtocol.IKEV2), guard)
        assertEquals("192.0.2.7" to "vpn.example.com", data["address"] to data["remote-identity"])
        assertEquals("id.example", Plugin.IKEV2.data(profile(VpnProtocol.IKEV2, FieldKeys.REMOTE_ID to "id.example"), null)["remote-identity"])
        assertEquals("vpn.example.com:443", Plugin.SSTP.data(profile(VpnProtocol.SSTP), null)["gateway"])
    }

    @Test
    fun `no plugin setting contains a secret, and missing values are explained`() {
        Plugin.entries.forEach { plugin ->
            assertTrue(plugin.data(profile(plugin.protocol), null).filterKeys { it.endsWith("-flags") }.values.all { it == "1" })
        }
        for (plugin in listOf(Plugin.L2TP, Plugin.SSTP)) assertEquals("yes", plugin.data(profile(plugin.protocol), null)["refuse-pap"], "It would send the password itself")
        assertEquals(1, Plugin.IPSEC.problems(profile(VpnProtocol.IPSEC)).size)
        assertEquals(1, Plugin.IKEV2.problems(profile(VpnProtocol.IKEV2, FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY)).size)
        assertEquals(emptyList(), Plugin.IKEV2.problems(profile(VpnProtocol.IKEV2)))
    }

    @Test
    fun `failures are explained by what each plugin can know`() {
        val tls = TlsCheck(timeoutMillis = 500)
        fun reason(plugin: Plugin, code: Int, signIn: Boolean = false) =
            plugin.explain(profile(plugin.protocol).copy(server = ServerAddress("127.0.0.1", 1)), code, signIn, tls)?.reason
        assertEquals(EndReason.AUTHENTICATION, reason(Plugin.IPSEC, 0, signIn = true))
        assertEquals(EndReason.UNREACHABLE, reason(Plugin.IPSEC, 0))
        assertEquals(EndReason.UNREACHABLE, reason(Plugin.L2TP, 8))
        assertEquals(EndReason.UNREACHABLE, reason(Plugin.SSTP, 0))
        assertEquals(null, reason(Plugin.IKEV2, 6), "NetworkManager's own reason is clear enough")
    }

    @Test
    fun `a server is checked for its certificate and its name`() {
        val folder = Files.createDirectories(dir.resolve("tls"))
        fun make(name: String, host: String): Path = folder.resolve("$name.p12").also {
            val tool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
            val process = ProcessBuilder(tool, "-genkeypair", "-alias", "a", "-keyalg", "EC", "-dname", "CN=$host", "-ext", "SAN=dns:$host", "-storetype", "PKCS12", "-keystore", "$it", "-storepass", "secret").redirectErrorStream(true).start()
            assertEquals(0, process.waitFor(), process.inputStream.bufferedReader().readText())
        }
        fun check(host: String, trusted: Boolean): TlsCheck.Result {
            val store = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(make(host.filter(Char::isLetterOrDigit) + trusted, host)).use { load(it, "secret".toCharArray()) } }
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "secret".toCharArray()) }
            val server = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket
            thread(isDaemon = true) { try { (server.accept() as SSLSocket).startHandshake() } catch (_: IOException) { /* The client refused. */ } }
            fun pem(s: KeyStore) = "-----BEGIN CERTIFICATE-----\n${Base64.getMimeEncoder().encodeToString(s.getCertificate("a").encoded)}\n-----END CERTIFICATE-----\n"
            val authority = if (trusted) pem(store) else pem(KeyStore.getInstance("PKCS12").apply { Files.newInputStream(make("other", "other")).use { load(it, "secret".toCharArray()) } })
            return server.use { TlsCheck().run(ServerAddress("localhost", it.localPort), authority) }
        }
        assertEquals(TlsCheck.Result.FINE, check("localhost", trusted = true))
        assertEquals(TlsCheck.Result.NOT_TRUSTED, check("localhost", trusted = false))
        assertEquals(TlsCheck.Result.NOT_TRUSTED, check("elsewhere", trusted = true))
    }
}
