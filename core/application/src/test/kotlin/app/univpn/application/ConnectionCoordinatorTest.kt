package app.univpn.application

import app.univpn.domain.ConnectionOutcome
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProfileId
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.TunnelInfo
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineEvent
import app.univpn.engine.EngineFeature
import app.univpn.platform.Connectivity
import app.univpn.platform.NetworkMonitor
import app.univpn.platform.NetworkSnapshot
import app.univpn.platform.NetworkStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private typealias Script = suspend FlowCollector<EngineEvent>.(CredentialSource) -> Unit

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionCoordinatorTest {
    private val tunnel = TunnelInfo("tun0", listOf("10.0.0.2"), carriesInternet = true, ipv6Bypasses = false)
    private val up: Script = { emit(EngineEvent.Connected(tunnel)); awaitCancellation() }
    private fun ends(reason: EndReason, canAskAgain: Boolean = false): Script = { emit(EngineEvent.Ended(reason, "because", canAskAgain)) }
    private fun upThen(reason: EndReason): Script = {
        emit(EngineEvent.Connected(tunnel))
        emit(EngineEvent.Traffic(100, 50, true))
        emit(EngineEvent.Ended(reason, "dropped"))
    }
    private val passwordPrompt = CredentialPrompt(listOf(PromptField(SecretName.PASSWORD, "Password")))

    private inner class World(private val test: TestScope, vararg scripts: Script) {
        val engine = FakeEngine(*scripts)
        val repository = FakeProfiles()
        val vault = FakeVault()
        val history = FakeHistory()
        val settings = FakeSettings()
        val killSwitch = FakeKillSwitch()
        val network = MutableStateFlow<NetworkStatus>(status(Connectivity.FULL))
        val coordinator = ConnectionCoordinator(
            EngineRegistry(listOf(engine)), ProfileService(repository, FakeGroups(), vault), SettingsService(settings, history), vault, history,
            object : NetworkMonitor { override fun status() = network }, test.backgroundScope, killSwitch,
        )
        val state get() = coordinator.state.value
        val record get() = history.entries.value.values.single()

        suspend fun profile(killSwitch: Boolean = false): VpnProfile {
            val service = ProfileService(repository, FakeGroups(), vault)
            val common = mapOf(FieldKeys.HOST to "vpn.example.com", FieldKeys.USERNAME to "sam")
            val draft = if (killSwitch) ProfileDraft("Office", VpnProtocol.IKEV2, values = common + (FieldKeys.KILL_SWITCH to FieldKeys.KILL_ON))
            else ProfileDraft("Office", VpnProtocol.SSTP, values = common + (FieldKeys.PORT to "443"))
            return assertIs<Outcome.Ok<VpnProfile>>(service.create(draft)).value
        }

        suspend fun connect(killSwitch: Boolean = false): ProfileId = profile(killSwitch).id.also {
            assertTrue(coordinator.connect(it))
            test.runCurrent()
        }
    }

    private fun status(connectivity: Connectivity) = NetworkStatus.Available(NetworkSnapshot(connectivity, null, emptyList(), emptyList(), emptyList(), emptyList()))

    @Test
    fun `without an engine a profile is blocked and never connected`() = runTest {
        val world = World(this)
        assertTrue("WireGuard" in assertIs<Readiness.Blocked>(world.coordinator.readiness(VpnProtocol.WIREGUARD)).title)
        assertEquals(ConnectionState.Disconnected, world.state)
    }

    @Test
    fun `engine availability and profile problems decide readiness`() = runTest {
        val world = World(this)
        val profile = world.profile()
        assertEquals(Readiness.Ready, world.coordinator.readiness(profile))
        // What a manipulated backup could contain, but no form accepts.
        for (bad in listOf(profile.copy(username = "sam\nScript /tmp/evil"), profile.copy(options = mapOf(FieldKeys.IPSEC_GROUP to "a\nb")))) {
            assertIs<Readiness.Blocked>(world.coordinator.readiness(bad))
        }
        assertEquals(Readiness.Ready, world.coordinator.readiness(profile.copy(options = mapOf(FieldKeys.CA_CERTIFICATE to "-----BEGIN\nEND-----"))))
        world.engine.problems = listOf("No key")
        assertEquals(Readiness.Blocked("This profile can't be connected", "No key"), world.coordinator.readiness(profile))
        world.engine.availability = EngineAvailability.Missing("Not installed", "Install it")
        assertEquals(Readiness.Blocked("Not installed", "Install it"), world.coordinator.readiness(profile))
        assertTrue(EngineRegistry(listOf(world.engine)).supports(EngineFeature.TRAFFIC_STATS))
        assertFalse(EngineRegistry(listOf(world.engine)).supports(EngineFeature.KILL_SWITCH))
        assertTrue(world.coordinator.connect(profile.id))
        runCurrent()
        assertIs<ConnectionState.Failed>(world.state)
        assertEquals(0, world.engine.started)
    }

    @Test
    fun `connected cannot be expressed as progress`() {
        assertFailsWith<IllegalArgumentException> { ConnectionState.InProgress(ConnectionPhase.CONNECTED, ProfileId.new()) }
    }

    @Test
    fun `connects once, counts traffic and disconnects after cleaning up`() = runTest {
        val world = World(this, { emit(EngineEvent.Connected(tunnel)); emit(EngineEvent.Traffic(2_000, 700, true)); awaitCancellation() })
        val id = world.connect()
        assertEquals(2_000, assertIs<ConnectionState.Connected>(world.state).stats?.receivedBytes)
        assertFalse(world.coordinator.connect(id), "A second session must not start")
        assertNotNull(world.repository.find(id)?.lastConnectedAt)
        assertEquals(ConnectionOutcome.IN_PROGRESS, world.record.outcome)
        world.coordinator.disconnect()
        assertEquals(ConnectionPhase.DISCONNECTING, world.state.phase)
        runCurrent()
        assertEquals(ConnectionPhase.DISCONNECTING, world.state.phase, "The engine is still cleaning up")
        advanceTimeBy(200)
        assertEquals(ConnectionState.Disconnected, world.state)
        assertEquals(1, world.engine.cleaned)
        assertEquals(ConnectionOutcome.COMPLETED, world.record.outcome)
        assertEquals(2_000 to 700L, world.record.receivedBytes.toInt() to world.record.sentBytes)
    }

    @Test
    fun `a late progress message does not hide a question`() = runTest {
        val world = World(this, { source ->
            coroutineScope {
                val answer = async(start = CoroutineStart.UNDISPATCHED) { source.ask(passwordPrompt) }
                emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Contacting the server."))
                if (answer.await() != null) emit(EngineEvent.Connected(tunnel))
            }
            awaitCancellation()
        })
        world.connect()
        assertIs<ConnectionState.NeedsInput>(world.state)
        world.coordinator.answer(mapOf(SecretName.PASSWORD to SecretValue.of("pw")), remember = false)
        runCurrent()
        assertIs<ConnectionState.Connected>(world.state)
    }

    @Test
    fun `a broken engine is a failure, not a normal disconnect`() = runTest {
        val world = World(this, { throw NoClassDefFoundError("missing") })
        world.connect()
        advanceTimeBy(200)
        assertIs<ConnectionState.Failed>(world.state)
        assertEquals(ConnectionOutcome.FAILED, world.record.outcome)
    }

    @Test
    fun `an attempt that hangs is stopped, but not while the user is typing`() = runTest {
        val world = World(this, { it.ask(passwordPrompt); awaitCancellation() })
        world.connect()
        assertEquals(passwordPrompt, assertIs<ConnectionState.NeedsInput>(world.state).prompt)
        advanceTimeBy(120_000)
        assertIs<ConnectionState.NeedsInput>(world.state)
        world.coordinator.answer(mapOf(SecretName.PASSWORD to SecretValue.of("pw")), remember = false)
        advanceTimeBy(59_000)
        assertIs<ConnectionState.InProgress>(world.state)
        advanceTimeBy(3_000)
        assertIs<ConnectionState.Failed>(world.state)
        assertEquals(1, world.engine.cleaned)
        assertEquals(ConnectionOutcome.FAILED, world.record.outcome)
    }

    @Test
    fun `refused credentials are asked again at most twice and never repeated silently`() = runTest {
        val asks = mutableListOf<Boolean>()
        val refused: Script = {
            asks += it.rejected
            if (it.rejected) it.ask(passwordPrompt.copy(rejected = true))
            emit(EngineEvent.Ended(EndReason.AUTHENTICATION, "Refused", canAskAgain = true))
        }
        val world = World(this, refused, refused, refused, refused)
        world.connect()
        repeat(2) {
            advanceTimeBy(200)
            assertTrue(assertIs<ConnectionState.NeedsInput>(world.state).prompt.rejected)
            world.coordinator.answer(mapOf(SecretName.PASSWORD to SecretValue.of("guess$it")), remember = true)
            runCurrent()
        }
        advanceTimeBy(200)
        assertIs<ConnectionState.Failed>(world.state)
        assertEquals(listOf(false, true, true), asks)
        assertTrue(world.vault.data.isEmpty(), "A refused password must not be saved")
    }

    @Test
    fun `a typed password is saved only when asked, and only after it worked`() = runTest {
        val signIn: Script = { it.ask(passwordPrompt); emit(EngineEvent.Connected(tunnel)); awaitCancellation() }
        val world = World(this, signIn)
        val id = world.connect()
        assertTrue(world.vault.data.isEmpty())
        world.coordinator.answer(mapOf(SecretName.PASSWORD to SecretValue.of("pw")), remember = true)
        runCurrent()
        assertEquals("pw", world.vault.data[id to SecretName.PASSWORD])
        assertEquals(setOf(SecretName.PASSWORD), world.repository.find(id)?.secrets)
    }

    @Test
    fun `a dropped tunnel reconnects with the typed password and adds up traffic`() = runTest {
        var reused: String? = null
        val world = World(
            this,
            { it.ask(passwordPrompt); emit(EngineEvent.Connected(tunnel)); emit(EngineEvent.Traffic(100, 50, true)); emit(EngineEvent.Ended(EndReason.LOST, "dropped")) },
            { source ->
                reused = source.stored(SecretName.PASSWORD)?.consume { String(it) }
                emit(EngineEvent.Connected(tunnel))
                emit(EngineEvent.Traffic(10, 5, true))
                awaitCancellation()
            },
        )
        world.connect()
        world.coordinator.answer(mapOf(SecretName.PASSWORD to SecretValue.of("pw")), remember = false)
        advanceTimeBy(500)
        assertEquals(ConnectionPhase.RECONNECTING, world.state.phase)
        advanceTimeBy(3_000)
        assertEquals(110, assertIs<ConnectionState.Connected>(world.state).stats?.receivedBytes)
        assertEquals("pw", reused)
        assertTrue(world.vault.data.isEmpty())
        assertEquals(1, world.history.entries.value.size)
    }

    @Test
    fun `reconnecting waits for the network and can be cancelled`() = runTest {
        val world = World(this, upThen(EndReason.LOST), up)
        world.network.value = status(Connectivity.NONE)
        world.connect()
        advanceTimeBy(60_000)
        assertEquals(1, world.engine.started)
        world.network.value = status(Connectivity.FULL)
        runCurrent()
        assertIs<ConnectionState.Connected>(world.state)

        val other = World(this, upThen(EndReason.LOST), up)
        other.connect()
        advanceTimeBy(300)
        other.coordinator.disconnect()
        advanceTimeBy(60_000)
        assertEquals(ConnectionState.Disconnected, other.state)
        assertEquals(1, other.engine.started)
    }

    @Test
    fun `reconnecting gives up in the end`() = runTest {
        val world = World(this, upThen(EndReason.LOST), *Array(20) { ends(EndReason.UNREACHABLE) })
        world.connect()
        advanceTimeBy(600_000)
        assertIs<ConnectionState.Failed>(world.state)
        assertEquals(11, world.engine.started)
        assertEquals(ConnectionOutcome.INTERRUPTED, world.record.outcome)
    }

    @Test
    fun `no reconnection when it is off, turned off elsewhere or never connected`() = runTest {
        val off = World(this, upThen(EndReason.LOST), up)
        off.settings.data.value = off.settings.data.value.copy(reconnect = false)
        off.connect()
        advanceTimeBy(60_000)
        assertIs<ConnectionState.Failed>(off.state)

        val elsewhere = World(this, upThen(EndReason.STOPPED_OUTSIDE), up)
        elsewhere.connect()
        advanceTimeBy(60_000)
        assertEquals(ConnectionState.Disconnected, elsewhere.state)

        val never = World(this, ends(EndReason.UNREACHABLE), up)
        never.connect()
        advanceTimeBy(60_000)
        assertIs<ConnectionState.Failed>(never.state)
        assertEquals(listOf(1, 1, 1), listOf(off, elsewhere, never).map { it.engine.started })
    }

    @Test
    fun `an engine fault or a full disk does not hang the state`() = runTest {
        val broken = World(this, { error("bug") }, up)
        val id = broken.connect()
        advanceTimeBy(200)
        assertIs<ConnectionState.Failed>(broken.state)
        assertTrue(broken.coordinator.connect(id), "A failed session can be tried again")
        runCurrent()
        assertIs<ConnectionState.Connected>(broken.state)

        val full = World(this, up)
        full.history.failing = true
        full.connect()
        assertIs<ConnectionState.Connected>(full.state)
        full.coordinator.shutdown()
        assertEquals(ConnectionState.Disconnected, full.state)
    }

    private fun World.withKillSwitch() = apply { engine.features += EngineFeature.KILL_SWITCH }

    @Test
    fun `switching cleans up the old connection before the new one starts`() = runTest {
        var cleaned = false
        val world = World(this, { try { up(it) } finally { cleaned = true } }, { assertTrue(cleaned, "Two VPNs must never overlap"); up(it) })
        val first = world.connect()
        val second = world.profile().id
        assertEquals(Readiness.Ready, world.coordinator.switchTo(second))
        runCurrent()
        assertEquals(second, assertIs<ConnectionState.Connected>(world.state).profileId)
        assertEquals(listOf(first to ConnectionOutcome.COMPLETED, second to ConnectionOutcome.IN_PROGRESS), world.history.entries.value.values.map { it.profileId to it.outcome })
        world.coordinator.disconnect()
        runCurrent()
        world.coordinator.switchTo(first)
        runCurrent()
        assertEquals(first, world.state.profileId, "Also works without a running connection")
    }

    @Test
    fun `switching to a VPN that can't connect keeps the current one`() = runTest {
        val world = World(this, up)
        val first = world.connect()
        val second = world.profile().id
        world.engine.problems = listOf("No key")
        assertIs<Readiness.Blocked>(world.coordinator.switchTo(second))
        assertIs<Readiness.Blocked>(world.coordinator.switchTo(ProfileId.new()))
        runCurrent()
        assertEquals(first, assertIs<ConnectionState.Connected>(world.state).profileId)
        assertEquals(1, world.engine.started)
    }

    @Test
    fun `switching from a VPN with a kill switch to one without leaves no block`() = runTest {
        val world = World(this, up, up).withKillSwitch()
        world.connect(killSwitch = true)
        assertTrue(world.killSwitch.blocking.value)
        world.coordinator.switchTo(world.profile().id)
        runCurrent()
        assertFalse(assertIs<ConnectionState.Connected>(world.state).tunnel.killSwitch || world.killSwitch.blocking.value)
    }

    @Test
    fun `the kill switch is on before the VPN starts and off after disconnecting`() = runTest {
        val world = World(this, up).withKillSwitch()
        world.connect(killSwitch = true)
        assertTrue(assertIs<ConnectionState.Connected>(world.state).tunnel.killSwitch)
        assertEquals(listOf("vpn.example.com"), world.killSwitch.servers)
        assertEquals("192.0.2.10", world.engine.guards.single()?.resolve("vpn.example.com"))
        world.coordinator.disconnect()
        advanceTimeBy(200)
        assertEquals(ConnectionState.Disconnected, world.state)
        assertFalse(world.coordinator.internetBlocked.value)
    }

    @Test
    fun `the kill switch holds while reconnecting and after giving up, until the user decides`() = runTest {
        val world = World(this, upThen(EndReason.LOST), *Array(20) { ends(EndReason.UNREACHABLE) }).withKillSwitch()
        world.connect(killSwitch = true)
        advanceTimeBy(3_000)
        assertEquals(ConnectionPhase.RECONNECTING, world.state.phase)
        assertTrue(world.coordinator.internetBlocked.value)
        world.coordinator.unblock()
        assertTrue(world.coordinator.internetBlocked.value, "Not while a session relies on it")
        advanceTimeBy(600_000)
        assertIs<ConnectionState.Failed>(world.state)
        assertTrue(world.coordinator.internetBlocked.value)
        world.coordinator.unblock()
        assertFalse(world.coordinator.internetBlocked.value)
    }

    @Test
    fun `a first attempt that fails does not leave the internet blocked`() = runTest {
        val world = World(this, ends(EndReason.UNREACHABLE)).withKillSwitch()
        world.connect(killSwitch = true)
        advanceTimeBy(200)
        assertIs<ConnectionState.Failed>(world.state)
        assertFalse(world.coordinator.internetBlocked.value)
    }

    @Test
    fun `without a working kill switch the VPN is not started`() = runTest {
        val world = World(this, up).withKillSwitch()
        world.killSwitch.problem = "It doesn't work here."
        world.connect(killSwitch = true)
        assertEquals("It doesn't work here.", assertIs<ConnectionState.Failed>(world.state).reason)
        assertEquals(0, world.engine.started)
    }

    @Test
    fun `a VPN that the kill switch doesn't let through is never called connected`() = runTest {
        val world = World(this, up, up).withKillSwitch()
        world.connect(killSwitch = true)
        assertEquals(listOfNotNull(tunnel.device), world.killSwitch.opened)
        world.coordinator.disconnect()
        advanceTimeBy(200)
        world.killSwitch.closed = "The adapter is missing."
        world.connect(killSwitch = true)
        assertIsNot<ConnectionState.Connected>(world.state, "Not even while the engine cleans up")
        advanceTimeBy(200)
        assertEquals("The adapter is missing.", assertIs<ConnectionState.Failed>(world.state).reason)
        assertFalse(world.coordinator.internetBlocked.value)
    }

    @Test
    fun `quitting and connecting without the kill switch end an old block`() = runTest {
        val world = World(this, up)
        world.killSwitch.blocking.value = true
        world.coordinator.shutdown()
        assertFalse(world.coordinator.internetBlocked.value)
        world.killSwitch.blocking.value = true
        world.connect()
        assertFalse(assertIs<ConnectionState.Connected>(world.state).tunnel.killSwitch)
        assertFalse(world.coordinator.internetBlocked.value)
    }

    @Test
    fun `a kill switch that was removed from outside is no longer claimed`() = runTest {
        val measured: Script = { emit(EngineEvent.Connected(tunnel)); repeat(25) { delay(1_000); emit(EngineEvent.Traffic(1, 1, true)) }; awaitCancellation() }
        val world = World(this, measured).withKillSwitch()
        world.connect(killSwitch = true)
        advanceTimeBy(5_000)
        world.killSwitch.blocking.value = false
        advanceTimeBy(20_000)
        assertFalse(assertIs<ConnectionState.Connected>(world.state).tunnel.killSwitch)
    }
}
