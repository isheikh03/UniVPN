package app.univpn.engine.windowsclients

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.domain.WireGuardPlan
import app.univpn.domain.network
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineEvent
import app.univpn.engine.Guard
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.NetworkDevice
import app.univpn.platform.PlatformInfo
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemCheck
import app.univpn.platform.WaysOut
import app.univpn.platform.windows.Adapter
import app.univpn.platform.windows.AdapterCounters
import app.univpn.platform.windows.ServiceState
import app.univpn.platform.windows.ServiceStatus
import app.univpn.platform.windows.UserRegistry
import app.univpn.platform.windows.WindowsException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private const val NAME = "UniVPN-test"

private class FakeTunnel(var ready: Boolean = true, val allowed: Boolean = true, val answers: Boolean = true, val error: Int = 0) : WireGuardTunnel {
    val calls = CopyOnWriteArrayList<String>()
    var config = ""
    @Volatile var now = ServiceStatus(ServiceState.STOPPED, 0)
    private var received = 0L
    override val name = NAME
    override fun availability() = EngineAvailability.Available(null)
    override fun status() = if (ready) now else null
    override fun setUp(): Boolean { calls += "set up"; ready = allowed; return allowed }
    override fun start(config: String) { calls += "start"; this.config = config; now = if (error == 0) ServiceStatus(ServiceState.RUNNING, 0) else ServiceStatus(ServiceState.STOPPED, error) }
    override fun forgetConfig() { calls += "forget" }
    override fun stop() { calls += "stop"; now = ServiceStatus(ServiceState.STOPPED, 0) }
    override fun counters() = AdapterCounters(if (answers) { received += 100; received } else 0, 200)
}

private object Keys : CredentialSource {
    override val rejected = false
    override suspend fun stored(name: SecretName) = SecretValue.of(if (name == SecretName.WIREGUARD_PRIVATE_KEY) "PRIVATE" else "SHARED")
    override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? = null
}

class WireGuardForWindowsTest {
    private var ways = WaysOut(NAME, null)
    private val probe = object : PlatformProbe {
        override fun platformInfo() = PlatformInfo("Windows 11", null, "x86-64", null)
        override suspend fun checks() = emptyList<SystemCheck>()
        override suspend fun vpnSupport() = emptyList<SystemCheck>()
        override suspend fun waysOut() = ways
    }

    private fun engine(tunnel: WireGuardTunnel) = WireGuardForWindows(
        tunnel, probe, { listOf(Adapter(NetworkDevice(NAME, DeviceKind.TUNNEL, DeviceState.CONNECTED, listOf("10.7.0.2/32")), listOf("10.7.0.1"), null, 1)) }, 5.milliseconds, 50.milliseconds,
    )

    private fun profile(allowed: String = "0.0.0.0/0", vararg options: Pair<String, String>) = VpnProfile(
        ProfileId.new(), "Home", VpnProtocol.WIREGUARD, null, null, null, false, false,
        mapOf(
            FieldKeys.WG_ADDRESS to "10.7.0.2/32", FieldKeys.WG_DNS to "10.7.0.1, corp.example", FieldKeys.wgPeer(0, "public-key") to "PUBLIC", FieldKeys.wgPeer(0, "endpoint") to "192.0.2.1:51820",
            FieldKeys.wgPeer(0, "allowed-ips") to allowed, FieldKeys.wgPeer(0, "keepalive") to "25", *options,
        ),
        null, setOf(SecretName.WIREGUARD_PRIVATE_KEY, SecretName.wireGuardPeerPsk(0)), Instant.EPOCH, Instant.EPOCH, null,
    )

    private fun ended(tunnel: FakeTunnel, profile: VpnProfile = profile()) = runBlocking { assertIs<EngineEvent.Ended>(engine(tunnel).connect(profile, Keys).toList().last()) }
    private fun text(profile: VpnProfile, ipv6: Boolean = false) = WireGuardConfig(WireGuardPlan(profile), profile.network, ipv6).text("PRIVATE", mapOf(SecretName.wireGuardPeerPsk(0) to "SHARED")).lines()

    @Test
    fun `sets itself up once, connects and stops`() = runBlocking {
        val tunnel = FakeTunnel(ready = false)
        val events = mutableListOf<EngineEvent>()
        repeat(2) { engine(tunnel).connect(profile(), Keys).onEach { events += it }.first { it is EngineEvent.Traffic } }
        assertEquals(1, tunnel.calls.count { it == "set up" })
        assertEquals(2, tunnel.calls.count { it == "start" })
        assertEquals(ServiceState.STOPPED, tunnel.now.state)
        // The keys are gone before anything else happens.
        assertEquals("forget", tunnel.calls[tunnel.calls.indexOf("start") + 1])
        val info = events.filterIsInstance<EngineEvent.Connected>().first().tunnel
        assertEquals(NAME, info.device)
        assertTrue(info.carriesInternet)
    }

    @Test
    fun `without the permission nothing is started`() {
        val tunnel = FakeTunnel(ready = false, allowed = false)
        assertEquals(EndReason.PERMISSION, ended(tunnel).reason)
        assertFalse("start" in tunnel.calls)
    }

    @Test
    fun `a silent server is never called connected`() = runBlocking {
        val tunnel = FakeTunnel(answers = false)
        val events = engine(tunnel).connect(profile(), Keys).toList()
        assertFalse(events.any { it is EngineEvent.Connected })
        assertEquals(EndReason.UNREACHABLE, assertIs<EngineEvent.Ended>(events.last()).reason)
        assertEquals(ServiceState.STOPPED, tunnel.now.state)
    }

    @Test
    fun `WireGuard's own errors are explained`() {
        assertEquals(EndReason.CONFIGURATION, ended(FakeTunnel(error = 2)).reason)
        assertEquals(EndReason.UNREACHABLE, ended(FakeTunnel(error = 4)).reason)
        assertEquals(EndReason.SYSTEM, ended(FakeTunnel(error = 77)).reason)
        val broken = object : WireGuardTunnel by FakeTunnel() { override fun start(config: String): Unit = throw WindowsException("Starting", 1058) }
        assertTrue("1058" in runBlocking { assertIs<EngineEvent.Ended>(engine(broken).connect(profile(), Keys).toList().last()).message })
    }

    @Test
    fun `a tunnel that is turned off elsewhere or breaks`() = runBlocking {
        for ((error, reason) in listOf(0 to EndReason.STOPPED_OUTSIDE, 9 to EndReason.SYSTEM)) {
            val tunnel = FakeTunnel()
            val events = engine(tunnel).connect(profile(), Keys).onEach { if (it is EngineEvent.Traffic) tunnel.now = ServiceStatus(ServiceState.STOPPED, error) }.toList()
            assertEquals(reason, assertIs<EngineEvent.Ended>(events.last()).reason)
        }
    }

    @Test
    fun `a tunnel that a crash left behind is ended`() = runBlocking {
        val tunnel = FakeTunnel().apply { now = ServiceStatus(ServiceState.RUNNING, 0) }
        engine(tunnel).cleanUp()
        assertEquals(ServiceState.STOPPED, tunnel.now.state)
    }

    @Test
    fun `everything goes through the VPN the way WireGuard's own app does it`() {
        val text = text(profile(), ipv6 = true)
        listOf("PrivateKey = PRIVATE", "PresharedKey = SHARED", "Address = 10.7.0.2/32", "DNS = 10.7.0.1, corp.example", "AllowedIPs = 0.0.0.0/0", "Endpoint = 192.0.2.1:51820", "PersistentKeepalive = 25").forEach { assertContains(text, it) }
        assertContains(text(profile("0.0.0.0/1, 128.0.0.0/1, ::/0")), "AllowedIPs = 0.0.0.0/0, ::/0")
    }

    @Test
    fun `exceptions are left out of the networks`() {
        assertContains(text(profile(options = arrayOf(FieldKeys.NET_IPV6 to FieldKeys.IPV6_ALLOW)), ipv6 = true), "AllowedIPs = 0.0.0.0/1, 128.0.0.0/1")
        val without = text(profile(options = arrayOf(FieldKeys.NET_EXCLUDE to "128.0.0.0/2")), ipv6 = true)
        assertContains(without, "AllowedIPs = 0.0.0.0/1, 192.0.0.0/2, 0:0:0:0:0:0:0:0/1, 8000:0:0:0:0:0:0:0/1")
        assertContains(text(profile("10.0.0.7/8"), ipv6 = true), "AllowedIPs = 10.0.0.0/8")
        assertContains(text(profile(options = arrayOf(FieldKeys.NET_DNS to "9.9.9.9"))), "DNS = 9.9.9.9, corp.example")
    }

    @Test
    fun `every account has its own tunnel, and the step with rights takes nothing else`() {
        val account = "S-1-5-21-1-2-3-1001"
        assertTrue(Regex("UniVPN-[0-9a-f]{8}").matches(WireGuardService.tunnel(account)))
        assertNotEquals(WireGuardService.tunnel(account), WireGuardService.tunnel("S-1-5-21-1-2-3-1002"))
        for (wrong in listOf(emptyList(), listOf(account), listOf(account, "/tmp/other.conf.dpapi"), listOf(account, "relative"), listOf(account, "/tmp/${WireGuardService.tunnel(account)}.conf.dpapi", "more"))) {
            assertEquals(87, WireGuardService.run(wrong, null), "$wrong")
        }
    }

    @Test
    fun `an installed WireGuard goes before the included one, which counts only where it takes an administrator to change it`(@TempDir disk: Path) {
        val computer = object : UserRegistry {
            override fun text(key: String, name: String) = "${disk.resolve("Program Files")}"
            override fun number(key: String, name: String) = null
            override fun bytes(key: String, name: String) = null
            override fun setText(key: String, name: String, value: String) = error("Changes nothing")
            override fun remove(key: String, name: String) = error("Changes nothing")
        }
        fun place(path: String) = disk.resolve(path).also { Files.createDirectories(it.parent); Files.write(it, byteArrayOf(1)) }
        val launcher = place("Program Files/UniVPN/UniVPN.exe")
        val elsewhere = place("Downloads/UniVPN/UniVPN.exe")
        place("Downloads/UniVPN/wireguard/wireguard.exe")
        assertNull(WireGuardService.program(launcher, computer))
        assertNull(WireGuardService.program(elsewhere, computer))
        val included = place("Program Files/UniVPN/wireguard/wireguard.exe")
        assertEquals(included, WireGuardService.program(launcher, computer))
        assertNull(WireGuardService.program(null, computer))
        assertEquals(place("Program Files/WireGuard/wireguard.exe"), WireGuardService.program(launcher, computer))
    }

    @Test
    fun `behind the kill switch the tunnel is opened before the server is asked, and names aren't needed`() = runBlocking {
        val on = arrayOf(FieldKeys.KILL_SWITCH to FieldKeys.KILL_ON, FieldKeys.wgPeer(0, "endpoint") to "vpn.example.com:51820")
        assertEquals(emptyList(), engine(FakeTunnel()).validate(profile(options = on)))
        val opened = mutableListOf<String>()
        val guard = Guard(mapOf("vpn.example.com" to listOf("192.0.2.7"))) { opened += it }
        val tunnel = FakeTunnel(answers = false)
        // The kill switch blocks IPv6 that Windows would still send.
        ways = WaysOut(NAME, "Wi-Fi")
        engine(tunnel).connect(profile(options = on), Keys, guard).toList()
        assertEquals(listOf(NAME), opened)
        assertContains(tunnel.config, "Endpoint = 192.0.2.7:51820")
        assertContains(tunnel.config, "AllowedIPs = 0.0.0.0/1, 128.0.0.0/1")
        val connected = engine(FakeTunnel()).connect(profile(options = on), Keys, guard).first { it is EngineEvent.Connected || it is EngineEvent.Ended }
        assertFalse(assertIs<EngineEvent.Connected>(connected).tunnel.ipv6Bypasses)
    }
}
