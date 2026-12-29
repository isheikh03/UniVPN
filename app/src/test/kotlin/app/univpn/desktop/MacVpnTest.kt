package app.univpn.desktop

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EngineEvent
import app.univpn.engine.VpnEngine
import app.univpn.engine.macclients.MacHelper
import app.univpn.engine.macclients.OpenVpnForMac
import app.univpn.engine.macclients.WireGuardForMac
import app.univpn.platform.macos.MacPlatformProbe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Real tunnels with the packaged helper, on a throwaway Mac. packaging/macos/vpn-lab.sh starts the servers and this. */
@Timeout(120)
@EnabledOnOs(OS.MAC)
@EnabledIfEnvironmentVariable(named = "UNIVPN_LAB", matches = ".+")
class MacVpnTest {
    private val lab = Path.of(System.getenv("UNIVPN_LAB"))
    private val program = Path.of(System.getenv("UNIVPN_LAB_APP"))
    private val helper = MacHelper(program)

    private fun read(name: String) = Files.readString(lab.resolve(name)).trim()
    private fun profile(protocol: VpnProtocol, options: Map<String, String>, config: String?, secret: SecretName) =
        VpnProfile(ProfileId.new(), "Lab", protocol, null, "tester", null, false, false, options, config, setOf(secret), Instant.EPOCH, Instant.EPOCH, null)

    /** What macOS's own tools say. */
    private fun run(vararg command: String) = ProcessBuilder(*command).redirectErrorStream(true).start().let { p -> p.inputStream.bufferedReader().readText().also { p.waitFor() } }

    /** Returns the connection, and what macOS says about routes and name servers during it and after it. */
    private fun visit(engine: VpnEngine, profile: VpnProfile, vararg secrets: Pair<SecretName, String>): Triple<EngineEvent.Connected, String, String> {
        val credentials = object : CredentialSource {
            override val rejected = false
            override suspend fun stored(name: SecretName) = secrets.toMap()[name]?.let(SecretValue::of)
            override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? = null
        }
        fun state() = run("netstat", "-rn") + run("scutil", "--dns") + run("ifconfig")
        val events = mutableListOf<EngineEvent>()
        var during = ""
        try {
            runBlocking {
                engine.connect(profile, credentials).onEach { events += it; if (it is EngineEvent.Connected) { Thread.sleep(1_000); during = state() } }.first { it is EngineEvent.Traffic || it is EngineEvent.Ended }
            }
        } finally {
            println(events.joinToString("\n"))
        }
        val connected = events.filterIsInstance<EngineEvent.Connected>()
        assertEquals(1, connected.size, "$events")
        println(during)
        Thread.sleep(1_000)
        return Triple(connected.single(), during, state())
    }

    @Test
    fun `a real WireGuard tunnel`() {
        val options = mapOf(
            FieldKeys.WG_ADDRESS to "10.77.0.2/32", FieldKeys.WG_DNS to "10.77.0.53, wg.example", FieldKeys.wgPeer(0, "public-key") to read("server.pub"),
            FieldKeys.wgPeer(0, "endpoint") to "127.0.0.1:51999", FieldKeys.wgPeer(0, "allowed-ips") to "10.77.0.0/16",
        )
        val engine = WireGuardForMac(helper, program.resolveSibling("wireguard-go"), MacPlatformProbe())
        // Twice, to see that the helper takes the next one too.
        repeat(2) {
            val (connected, during, after) = visit(engine, profile(VpnProtocol.WIREGUARD, options, null, SecretName.WIREGUARD_PRIVATE_KEY), SecretName.WIREGUARD_PRIVATE_KEY to read("client.key"))
            val device = connected.tunnel.device!!
            assertFalse(connected.tunnel.carriesInternet)
            assertTrue(during.lines().any { it.startsWith("10.77/16") && device in it }, "the route")
            assertContains(during, "nameserver[0] : 10.77.0.53")
            listOf("10.77/16", "10.77.0.53", "10.77.0.2").forEach { assertFalse(it in after, "$it is still there") }
        }
    }

    @Test
    fun `a real OpenVPN tunnel`() {
        val config = "client\ndev tun\nproto udp4\nremote 127.0.0.1 11999\nnobind\nauth-user-pass\n<ca>\n${read("tls.crt")}\n</ca>"
        val some = mapOf(FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY)
        val (connected, during, after) = visit(OpenVpnForMac(helper, MacPlatformProbe()), profile(VpnProtocol.OPENVPN, some, config, SecretName.PASSWORD), SecretName.PASSWORD to "secret")
        val device = connected.tunnel.device!!
        assertEquals(listOf("10.78.0.1"), connected.tunnel.dns)
        assertTrue(during.lines().any { it.startsWith("10.79/16") && device in it }, "the route")
        assertContains(during, "domain   : lab.example")
        listOf("10.79/16", "10.78.0", "lab.example").forEach { assertFalse(it in after, "$it is still there") }
    }
}
