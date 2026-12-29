package app.univpn.engine.macclients

import app.univpn.domain.FieldKeys
import app.univpn.domain.SecretName
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.domain.WireGuardPlan
import app.univpn.domain.network
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import app.univpn.engine.clients.Block
import app.univpn.platform.WaysOut
import app.univpn.platform.macos.Link
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Timeout(30)
class WireGuardForMacTest {
    private val key = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
    private val secrets = Stored(SecretName.WIREGUARD_PRIVATE_KEY to key)
    private val probe = FakeProbe(WaysOut("utun5", null))

    private fun profile(allowed: String = "0.0.0.0/0", vararg options: Pair<String, String>) = profile(
        VpnProtocol.WIREGUARD,
        mapOf(
            FieldKeys.WG_ADDRESS to "10.7.0.2/24", FieldKeys.WG_DNS to "10.7.0.1, corp.example", FieldKeys.wgPeer(0, "public-key") to key, FieldKeys.wgPeer(0, "endpoint") to "192.0.2.1:51820",
            FieldKeys.wgPeer(0, "allowed-ips") to allowed, FieldKeys.wgPeer(0, "keepalive") to "25", *options,
        ),
        secrets = setOf(SecretName.WIREGUARD_PRIVATE_KEY),
    )

    private fun engine(tunnels: Tunnels) = MacHelper(null) { line(tunnels) }.let { helper ->
        helper to WireGuardForMac(helper, null, probe, { listOf(Link("utun5", true, listOf("10.7.0.2/32"))) }, 5.milliseconds, 100.milliseconds)
    }

    private fun ended(tunnels: Tunnels, profile: VpnProfile = profile(), credentials: CredentialSource = secrets) =
        runBlocking { assertIs<EngineEvent.Ended>(engine(tunnels).second.connect(profile, credentials).toList().last()) }

    private fun order(profile: VpnProfile, ipv6: Boolean = false) = WireGuardOrder(WireGuardPlan(profile), profile.network, mapOf("192.0.2.1" to "192.0.2.1"), ipv6)
    private fun covers(networks: List<String>, address: String) = networks.any { Block.of(it).contains(Block.of(address)) }

    @Test
    fun `connects, sets the name servers and takes everything back`() = runBlocking {
        val tunnels = FakeTunnels()
        val (helper, engine) = engine(tunnels)
        val events = mutableListOf<EngineEvent>()
        engine.connect(profile(), secrets).onEach {
            events += it
            if (it is EngineEvent.Connected) assertEquals("utun5", helper.device)
        }.first { it is EngineEvent.Traffic }
        val info = events.filterIsInstance<EngineEvent.Connected>().single().tunnel
        assertEquals("utun5", info.device)
        assertTrue(info.carriesInternet)
        assertEquals(listOf("10.7.0.1"), info.dns)
        assertEquals(listOf("wireguard", "dns utun5 [10.7.0.1] [, corp.example]", "stop"), tunnels.calls.toList())
        assertContains(tunnels.settings, "private_key=${"07".repeat(32)}")
        assertNull(helper.device)
    }

    @Test
    fun `a silent server is never called connected`() {
        val tunnels = FakeTunnels(answers = false)
        assertEquals(EndReason.UNREACHABLE, ended(tunnels).reason)
        assertFalse(tunnels.running)
        assertFalse(tunnels.calls.any { it.startsWith("dns") }, "its name servers would stop every lookup")
    }

    @Test
    fun `problems are explained`() {
        assertEquals(EndReason.CONFIGURATION, ended(FakeTunnels(), credentials = Stored()).reason)
        assertEquals(EndReason.CONFIGURATION, ended(FakeTunnels(), credentials = Stored(SecretName.WIREGUARD_PRIVATE_KEY to "short")).reason)
        probe.ways = WaysOut("utun5", "en0")
        assertEquals(EndReason.CONFIGURATION, ended(FakeTunnels()).reason)
    }

    @Test
    fun `a tunnel that ends by itself`() = runBlocking {
        val tunnels = FakeTunnels()
        val events = engine(tunnels).second.connect(profile(), secrets).onEach { if (it is EngineEvent.Traffic) tunnels.running = false }.toList()
        assertEquals(EndReason.STOPPED_OUTSIDE, assertIs<EngineEvent.Ended>(events.last()).reason)
    }

    @Test
    fun `everything but the server goes into the tunnel`() {
        val networks = order(profile()).networks
        listOf("1.1.1.1", "192.0.2.0", "192.0.2.2", "255.0.0.1").forEach { assertTrue(covers(networks, it), it) }
        assertFalse(covers(networks, "192.0.2.1"))
        assertFalse(networks.any { it.endsWith("/0") }, "it would replace the way of everything else")
        val without = order(profile(options = arrayOf(FieldKeys.NET_EXCLUDE to "192.168.0.0/16"))).networks
        assertFalse(covers(without, "192.168.1.1"))
        assertEquals(listOf("10.1.0.0/16"), order(profile("10.1.2.3/16"), ipv6 = true).networks)
    }

    @Test
    fun `IPv6 is stopped only where it could go around the VPN`() {
        assertFalse(covers(order(profile()).networks, "2001:db8::1"))
        val stopped = order(profile(), ipv6 = true)
        assertTrue(covers(stopped.networks, "2001:db8::1"))
        assertTrue(stopped.addresses.any { ':' in it })
        val lines = stopped.lines(mapOf(SecretName.WIREGUARD_PRIVATE_KEY to key))
        assertFalse(lines.any { it.startsWith("set allowed_ip") && ':' in it.substringAfter('=') }, "WireGuard throws away what no server takes")
        assertContains(lines, "set endpoint=192.0.2.1:51820")
        assertFalse(covers(order(profile(options = arrayOf(FieldKeys.NET_IPV6 to FieldKeys.IPV6_ALLOW)), ipv6 = true).networks, "2001:db8::1"))
    }
}
