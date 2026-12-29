package app.univpn.engine.remoteaccess

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import app.univpn.engine.Guard
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.NetworkDevice
import app.univpn.platform.PlatformInfo
import app.univpn.platform.PlatformProbe
import app.univpn.platform.WaysOut
import app.univpn.platform.windows.Adapter
import app.univpn.platform.windows.DialStep
import app.univpn.platform.windows.RemoteAccess
import app.univpn.platform.windows.RemoteAccessCounters
import app.univpn.platform.windows.RemoteAccessEntry
import app.univpn.platform.windows.RemoteAccessKind
import app.univpn.platform.windows.WindowsException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private const val NAME = "UniVPN Office"

/** Plays Windows: goes through [steps], and stays connected if they end that way. */
private class FakeWindows(vararg val steps: DialStep) : RemoteAccess {
    val calls = CopyOnWriteArrayList<String>()
    var saved: RemoteAccessEntry? = null
    var refuse = 0
    @Volatile var now: DialStep? = null
    override fun save(entry: RemoteAccessEntry, presharedKey: CharArray?) { saved = entry; calls += "save ${presharedKey?.concatToString()}" }
    override fun remove(name: String) { calls += "remove $name" }
    override fun clear() { calls += "clear" }
    override fun dial(name: String, user: String, password: CharArray, onStep: (DialStep) -> Unit): Long {
        if (refuse != 0) throw WindowsException("Connecting", refuse)
        calls += "dial $name $user ${password.concatToString()}"
        steps.forEach { now = it; onStep(it) }
        return 7
    }
    override fun state(connection: Long) = now
    override fun traffic(connection: Long) = RemoteAccessCounters(100u, 50u, 2u, 1u)
    override fun hangUp(connection: Long) { calls += "hang up $connection"; now = null }
    override fun open() = listOf(3L, 4L)
    override fun message(error: Int) = if (error == 777) "Something odd." else null
}

private class Answers(private val stored: Map<SecretName, String>, override val rejected: Boolean = false) : CredentialSource {
    override suspend fun stored(name: SecretName) = stored[name]?.let(SecretValue::of)
    override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? = null
}

class RemoteAccessEngineTest {
    private val up = arrayOf(DialStep(0, 0), DialStep(DialStep.AUTHENTICATE, 0), DialStep(DialStep.CONNECTED, 0))
    private var ways = WaysOut(NAME, null)
    private val probe = object : PlatformProbe {
        override fun platformInfo() = PlatformInfo("Windows 11", null, "x86-64", null)
        override suspend fun checks() = emptyList<app.univpn.platform.SystemCheck>()
        override suspend fun vpnSupport() = emptyList<app.univpn.platform.SystemCheck>()
        override suspend fun waysOut() = ways
    }

    private fun engine(windows: RemoteAccess, protocol: VpnProtocol = VpnProtocol.SSTP) = RemoteAccessEngine(
        protocol, windows, probe, { listOf(Adapter(NetworkDevice(NAME, DeviceKind.TUNNEL, DeviceState.CONNECTED, listOf("10.8.0.2/32")), listOf("10.8.0.1"), null, 1)) }, 5.milliseconds, 50.milliseconds,
    )

    private fun profile(protocol: VpnProtocol = VpnProtocol.SSTP, port: Int? = 443, vararg options: Pair<String, String>, secrets: Set<SecretName> = emptySet()) = VpnProfile(
        ProfileId.new(), "Office", protocol, ServerAddress("vpn.example.com", port), "sam", null, false, false, mapOf(*options), null, secrets, Instant.EPOCH, Instant.EPOCH, null,
    )

    private val password = mapOf(SecretName.PASSWORD to "right", SecretName.PRESHARED_KEY to "shared")
    private fun ended(windows: FakeWindows, profile: VpnProfile = profile()) = runBlocking { engine(windows).connect(profile, Answers(password)).toList() }

    @Test
    fun `connects, reports traffic and leaves nothing behind`() = runBlocking {
        val windows = FakeWindows(*up)
        val events = mutableListOf<EngineEvent>()
        engine(windows, VpnProtocol.L2TP).connect(profile(VpnProtocol.L2TP, null), Answers(password)).first { events += it; it is EngineEvent.Traffic }
        val tunnel = events.filterIsInstance<EngineEvent.Connected>().single().tunnel
        assertEquals(listOf("10.8.0.2/32"), tunnel.addresses)
        assertTrue(tunnel.carriesInternet)
        assertEquals(EngineEvent.Traffic(100, 50, true), events.last())
        assertEquals(RemoteAccessEntry(NAME, RemoteAccessKind.L2TP, "vpn.example.com", true), windows.saved)
        assertEquals(listOf("save shared", "dial $NAME sam right", "hang up 7", "remove $NAME"), windows.calls.toList())
    }

    @Test
    fun `behind the kill switch, names are replaced where Windows doesn't need them`() = runBlocking {
        val guard = Guard(mapOf("vpn.example.com" to listOf("192.0.2.7")))
        ways = WaysOut(NAME, "Wi-Fi")
        for ((protocol, address) in mapOf(VpnProtocol.L2TP to "192.0.2.7", VpnProtocol.IKEV2 to "vpn.example.com")) {
            val windows = FakeWindows(*up)
            val event = engine(windows, protocol).connect(profile(protocol, null), Answers(password), guard).first { it is EngineEvent.Connected || it is EngineEvent.Ended }
            assertFalse(assertIs<EngineEvent.Connected>(event).tunnel.ipv6Bypasses, "The kill switch blocks it")
            assertEquals(address, windows.saved?.server)
        }
        val last = engine(FakeWindows(DialStep(0, 868)), VpnProtocol.IKEV2).connect(profile(VpnProtocol.IKEV2, null), Answers(password), guard).toList().last()
        assertEquals(EndReason.CONFIGURATION, assertIs<EngineEvent.Ended>(last).reason, "More tries would give the same answer")
    }

    @Test
    fun `a wrong password for IKEv2 can be typed again`() {
        fun explained(protocol: VpnProtocol) = engine(FakeWindows(), protocol).explain(645, reached = true)
        assertTrue(explained(VpnProtocol.IKEV2).canAskAgain)
        assertEquals(EndReason.SYSTEM, explained(VpnProtocol.L2TP).reason)
    }

    @Test
    fun `is never shown as connected when Windows doesn't say so`() {
        for ((error, reason) in mapOf(691 to EndReason.AUTHENTICATION, 809 to EndReason.UNREACHABLE, 0x800B0109.toInt() to EndReason.CONFIGURATION, 868 to EndReason.UNREACHABLE, 0x8007274C.toInt() to EndReason.UNREACHABLE, 0x80072746.toInt() to EndReason.CONFIGURATION, 649 to EndReason.PERMISSION, 777 to EndReason.SYSTEM)) {
            val windows = FakeWindows(up[0], up[1], DialStep(DialStep.AUTHENTICATE, error))
            val events = ended(windows)
            assertTrue(events.none { it is EngineEvent.Connected })
            assertEquals(reason, assertIs<EngineEvent.Ended>(events.last()).reason, "$error")
            assertEquals(listOf("hang up 7", "remove $NAME"), windows.calls.takeLast(2))
        }
        assertTrue("Something odd." in (ended(FakeWindows(DialStep(0, 777))).last() as EngineEvent.Ended).message)
        assertTrue("0x80071234" in (ended(FakeWindows(DialStep(0, 0x80071234.toInt()))).last() as EngineEvent.Ended).message)
        val refused = FakeWindows().apply { refuse = 868 }
        assertEquals(EndReason.UNREACHABLE, (ended(refused).last() as EngineEvent.Ended).reason)
        assertEquals("remove $NAME", refused.calls.last())
    }

    @Test
    fun `a wrong shared key doesn't leave the user waiting`() {
        val windows = FakeWindows(up[0])
        val events = runBlocking { engine(windows, VpnProtocol.L2TP).connect(profile(VpnProtocol.L2TP, null), Answers(password)).toList() }
        assertTrue("shared key" in assertIs<EngineEvent.Ended>(events.last()).message)
        assertEquals(listOf("hang up 7", "remove $NAME"), windows.calls.takeLast(2))
    }

    @Test
    fun `a lost connection is noticed, and so is one that was ended elsewhere`() {
        for ((last, reason) in listOf(null to EndReason.LOST, DialStep(DialStep.DISCONNECTED, 0) to EndReason.LOST, DialStep(DialStep.DISCONNECTED, 631) to EndReason.STOPPED_OUTSIDE)) runBlocking {
            val windows = FakeWindows(*up)
            var end: EngineEvent? = null
            engine(windows).connect(profile(), Answers(password)).collect { if (it is EngineEvent.Traffic) windows.now = last; end = it }
            assertEquals(reason, assertIs<EngineEvent.Ended>(end).reason)
        }
    }

    @Test
    fun `IPv6 never goes around the VPN unless the user allows it`() = runBlocking {
        ways = WaysOut(NAME, "Wi-Fi")
        val events = ended(FakeWindows(*up))
        assertTrue(events.none { it is EngineEvent.Connected })
        assertTrue("IPv6" in assertIs<EngineEvent.Ended>(events.last()).message)
        val allowed = engine(FakeWindows(*up)).connect(profile(options = arrayOf(FieldKeys.NET_IPV6 to FieldKeys.IPV6_ALLOW)), Answers(password)).first { it is EngineEvent.Connected || it is EngineEvent.Ended }
        assertTrue(assertIs<EngineEvent.Connected>(allowed).tunnel.ipv6Bypasses)
        // It can also turn up later.
        ways = WaysOut(NAME, null)
        var last: EngineEvent? = null
        engine(FakeWindows(*up)).connect(profile(), Answers(password)).collect { if (it is EngineEvent.Connected) ways = WaysOut(NAME, "Wi-Fi"); last = it }
        assertEquals(EndReason.CONFIGURATION, assertIs<EngineEvent.Ended>(last).reason)
    }

    @Test
    fun `what can't be done on Windows is refused, not left out`() {
        fun problems(vararg options: Pair<String, String>, protocol: VpnProtocol = VpnProtocol.SSTP) = engine(FakeWindows(), protocol).validate(profile(protocol, options = options))
        assertEquals(emptyList(), problems())
        assertEquals(emptyList(), problems(FieldKeys.NET_DNS to "10.0.0.1, 10.0.0.2", FieldKeys.REMOTE_ID to "vpn.example.com"))
        val wrong = listOf(
            FieldKeys.CA_CERTIFICATE to "-----BEGIN", FieldKeys.REMOTE_ID to "other.example.com", FieldKeys.NET_EXCLUDE to "192.168.5.0/24",
            FieldKeys.NET_DNS to "10.0.0.1, 10.0.0.2, 10.0.0.3", FieldKeys.NET_DNS to "2001:db8::1", FieldKeys.KILL_SWITCH to FieldKeys.KILL_ON,
        )
        wrong.forEach { assertEquals(1, problems(it).size, "$it") }
        assertEquals(1, problems(FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY, FieldKeys.NET_INCLUDE to "10.20.0.0/16").size)
        assertEquals(1, problems(protocol = VpnProtocol.L2TP).size, "The shared key is missing")
    }

    @Test
    fun `counters that start again and a silent server`() {
        var time = 0L
        val meter = RemoteAccessEngine.Meter { time }
        meter.read(RemoteAccessCounters(4_294_967_000u, 10u, 1u, 1u))
        assertEquals(EngineEvent.Traffic(4_294_967_396, 10, true), meter.read(RemoteAccessCounters(100u, 10u, 2u, 1u)))
        time = 16_000_000_000
        assertTrue(meter.read(RemoteAccessCounters(100u, 10u, 2u, 1u)).responding, "Nothing was sent")
        assertFalse(meter.read(RemoteAccessCounters(100u, 900u, 2u, 9u)).responding)
        assertTrue(meter.read(RemoteAccessCounters(200u, 900u, 3u, 9u)).responding)
    }

    @Test
    fun `names and ports are written the way Windows wants them`() = runBlocking {
        assertEquals("UniVPN Work  Dhaka", RemoteAccessEngine.entryName("Work: Dhaka"))
        val windows = FakeWindows(DialStep(0, 809))
        ended(windows, profile(port = 4433))
        assertEquals("vpn.example.com:4433", windows.saved?.server)
        engine(windows, VpnProtocol.IKEV2).cleanUp()
        assertEquals(listOf("hang up 3", "hang up 4", "clear"), windows.calls.takeLast(3))
    }
}
