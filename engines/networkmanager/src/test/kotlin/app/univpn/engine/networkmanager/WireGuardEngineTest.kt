package app.univpn.engine.networkmanager

import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.domain.WireGuardPlan
import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The tunnel address is on the loopback network, so the packet that wakes the tunnel stays on this computer. */
class WireGuardEngineTest {
    @TempDir
    lateinit var dir: Path
    private lateinit var bus: PrivateBus

    @BeforeTest
    fun startBus() {
        bus = PrivateBus(dir)
    }

    @AfterTest
    fun stopBus() {
        if (::bus.isInitialized) bus.close()
    }

    private val psk = SecretName.wireGuardPeerPsk(0)
    private val saved = mapOf(SecretName.WIREGUARD_PRIVATE_KEY to "PRIVATE", psk to "SHARED")

    private fun profile(options: Map<String, String> = emptyMap(), secrets: Set<SecretName> = saved.keys) = VpnProfile(
        ProfileId("p1"), "Home", VpnProtocol.WIREGUARD, null, null, null, false, false,
        mapOf(
            FieldKeys.WG_ADDRESS to "127.9.9.2/32", FieldKeys.WG_PEER_COUNT to "1", FieldKeys.wgPeer(0, "public-key") to "PUBLIC",
            FieldKeys.wgPeer(0, "endpoint") to "vpn.example.com:51820", FieldKeys.wgPeer(0, "allowed-ips") to "127.9.9.0/24",
        ) + options,
        null, secrets, Instant.EPOCH, Instant.EPOCH, null,
    )

    private fun engine(): WireGuardEngine {
        val system = TunnelSystem(devices = dir.resolve("net"))
        return WireGuardEngine(testProbe, NetworkManagerSession(bus::connect, system, handshakeTimeout = 2.seconds), system)
    }

    private fun FakeNetworkManager.counters(received: Long) {
        val device = Values.plain(settings.getValue("connection")["interface-name"])
        val folder = Files.createDirectories(dir.resolve("net/$device/statistics"))
        mapOf("rx_bytes" to received, "tx_bytes" to 148L, "rx_packets" to received.coerceAtMost(1), "tx_packets" to 1L)
            .forEach { (name, value) -> folder.resolve(name).writeText("$value\n") }
    }

    private fun collect(credentials: Credentials = Credentials(saved)): List<EngineEvent> = runBlocking {
        val events = mutableListOf<EngineEvent>()
        withTimeout(20.seconds) { engine().connect(profile(), credentials).collect { events += it } }
        events
    }

    @Test
    fun `is connected only after the server answered`() {
        var secrets: Map<*, *>? = null
        FakeNetworkManager(bus, "wireguard") {
            secrets = askAgent()
            counters(received = 0)
            plain(2)
            Thread.sleep(1_000)
            counters(received = 92)
        }.use { manager ->
            runBlocking {
                val events = Channel<EngineEvent>(Channel.UNLIMITED)
                val job = launch { engine().connect(profile(), Credentials(saved)).collect(events::send) }
                withTimeout(15.seconds) {
                    val started = System.nanoTime()
                    while (true) {
                        val event = events.receive()
                        if (event is EngineEvent.Connected) {
                            assertTrue(checkNotNull(event.tunnel.device).startsWith("univpn"))
                            assertFalse(event.tunnel.carriesInternet)
                            break
                        }
                    }
                    assertTrue(System.nanoTime() - started > 900_000_000, "NetworkManager calls the interface active at once; that is not enough")
                    job.cancelAndJoin()
                }
            }
            assertEquals(mapOf("private-key" to "PRIVATE", "peers" to listOf(mapOf("public-key" to "PUBLIC", "preshared-key" to "SHARED"))), secrets)
            assertEquals(listOf("activate persist=volatile, bind-activation=dbus-client", "deactivate", "delete", "unregister"), manager.calls.toList())
            val sent = Values.plain(manager.settings.values.flatMap { it.values }).toString()
            assertFalse("PRIVATE" in sent || "SHARED" in sent, "Keys are only given on request")
            assertTrue(isOwn(manager.settings))
        }
    }

    @Test
    fun `a silent server is reported and the interface removed`() {
        FakeNetworkManager(bus, "wireguard") { askAgent(); counters(received = 0); plain(2) }.use { manager ->
            val events = collect()
            assertTrue(events.none { it is EngineEvent.Connected })
            assertEquals(EndReason.UNREACHABLE, assertIs<EngineEvent.Ended>(events.last()).reason)
            assertTrue("deactivate" in manager.calls && "delete" in manager.calls)
        }
    }

    @Test
    fun `a key missing from the keyring stops before anything is changed`() {
        FakeNetworkManager(bus, "wireguard").use { manager ->
            val ended = assertIs<EngineEvent.Ended>(collect(Credentials(saved - psk)).single())
            assertEquals(EndReason.CONFIGURATION, ended.reason)
            assertEquals(emptyList(), manager.calls.toList())
        }
    }

    private fun ranges(value: String, vararg more: Pair<String, String>) =
        WireGuardPlan(profile(mapOf(FieldKeys.wgPeer(0, "allowed-ips") to value, FieldKeys.WG_ADDRESS to "10.8.0.2/32, fd00:8::2/128") + more))

    @Test
    fun `all traffic is recognised, also when written as two halves`() {
        with(ranges("0.0.0.0/0, ::/0")) { assertTrue(coversIpv4 && coversIpv6) }
        with(ranges("0.0.0.0/1, 128.0.0.0/1")) { assertTrue(coversIpv4 && !coversIpv6) }
        with(ranges("10.0.0.0/8")) { assertFalse(coversIpv4 || coversIpv6) }
    }

    @Test
    fun `the waking packet always goes into the tunnel`() {
        fun target(plan: WireGuardPlan) = plan.knockTarget()?.hostAddress
        assertEquals("10.8.0.1", target(ranges("10.8.0.0/24")))
        assertEquals("10.8.0.1", target(ranges("0.0.0.0/0")))
        assertEquals("10.8.0.53", target(ranges("10.8.0.0/24", FieldKeys.WG_DNS to "10.8.0.53, corp.example")))
        assertEquals("192.168.40.1", target(ranges("192.168.40.0/24", FieldKeys.WG_DNS to "9.9.9.9")), "A DNS server outside the tunnel is not used")
        assertEquals("172.16.5.9", target(ranges("172.16.5.9/32")))
        assertNull(target(ranges("")))
    }

    @Test
    fun `incomplete profiles are explained`() {
        assertEquals(emptyList(), WireGuardPlan(profile()).problems)
        assertEquals(1, WireGuardPlan(profile(secrets = emptySet())).problems.size)
        assertEquals(2, WireGuardPlan(profile(mapOf(FieldKeys.WG_ADDRESS to "", FieldKeys.WG_PEER_COUNT to "0"))).problems.size)
    }
}
