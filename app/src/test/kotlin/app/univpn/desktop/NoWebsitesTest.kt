package app.univpn.desktop

import app.univpn.application.EngineRegistry
import app.univpn.application.Outcome
import app.univpn.application.ProfileService
import app.univpn.desktop.model.DashboardState
import app.univpn.domain.ConnectionState
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileDraft
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.desktop.model.formValues
import app.univpn.engine.EngineEvent
import app.univpn.persistence.SqliteGroupRepository
import app.univpn.persistence.SqliteProfileRepository
import app.univpn.domain.network
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A VPN that is connected but has no internet to offer. */
class NoWebsitesTest {
    @TempDir
    lateinit var dir: Path

    private suspend fun TestApp.signIn() {
        models.connections.state.first { it is ConnectionState.NeedsInput }
        models.connections.answer(mapOf(SecretName.PASSWORD to SecretValue.of("right")), false)
        models.dashboard.state.first { it.connection is ConnectionState.Connected }
    }

    @Test
    fun `the internet can be kept outside from then on`() = TestApp(dir, engines = EngineRegistry(listOf(ScriptedEngine()))).use { app ->
        seed(app)
        app.websitesOpen = false
        runBlocking<Unit> {
            withTimeout(20.seconds) {
                val dashboard = app.models.dashboard
                val office = dashboard.state.first { it.profiles.size == SEEDS }.profiles.first { it.name == "Office" }
                dashboard.connect(office.id)
                app.signIn()
                dashboard.state.first { it.noWebsites }

                app.websitesOpen = true
                dashboard.keepInternetOutside()
                app.signIn()
                val now = dashboard.state.value
                val changed = now.profiles.first { it.id == office.id }
                assertEquals(FieldKeys.ROUTE_VPN_ONLY, changed.options[FieldKeys.ROUTING])
                assertFalse(changed.network.allTraffic)
                assertEquals(listOf(office.name, office.server, office.username, office.secrets), listOf(changed.name, changed.server, changed.username, changed.secrets))
                assertFalse(now.noWebsites)
            }
        }
    }

    /** A server that offers one network of its own, and answers nothing else. */
    private val office = EngineEvent.Traffic(0, 9_000, true)

    /** Connects with a saved password, so that nobody is asked, and returns what the dashboard shows when it has settled. */
    private fun settled(engine: ScriptedEngine, options: Map<String, String> = emptyMap(), saved: Boolean = true): Triple<DashboardState, List<String>, TestApp> {
        val app = TestApp(Files.createTempDirectory(dir, "app"), engines = EngineRegistry(listOf(engine)))
        seed(app)
        app.websites = { (app.models.connections.state.value as? ConnectionState.Connected)?.tunnel?.carriesInternet == false }
        val said = CopyOnWriteArrayList<String>()
        return runBlocking {
            val listening = launch { app.models.messages.flow.collect(said::add) }
            withTimeout(20.seconds) {
                val dashboard = app.models.dashboard
                val profile = dashboard.state.first { it.profiles.size == SEEDS }.profiles.first { it.name == "Office" }
                val service = ProfileService(SqliteProfileRepository(app.database), SqliteGroupRepository(app.database), app.vault)
                assertIs<Outcome.Ok<*>>(service.update(profile.id, ProfileDraft(profile.name, profile.protocol, profile.groupId, profile.formValues() + options, if (saved) mapOf(SecretName.PASSWORD to SecretValue.of("right")) else emptyMap())))
                dashboard.connect(profile.id)
                if (!saved) app.signIn()
                dashboard.state.first { it.noWebsites || (it.connection as? ConnectionState.Connected)?.tunnel?.carriesInternet == false }
                delay(1.seconds)
                Triple(dashboard.state.value, said.toList(), app)
            }.also { listening.cancel() }
        }
    }

    @Test
    fun `a VPN that is only for its own networks leaves the internet alone by itself`() {
        val (now, said, app) = settled(ScriptedEngine(traffic = office, ownNetworks = true))
        app.use {
            val profile = now.profiles.first { it.name == "Office" }
            assertEquals(FieldKeys.ROUTE_VPN_ONLY, profile.options[FieldKeys.ROUTING])
            assertFalse(assertIs<ConnectionState.Connected>(now.connection).tunnel.carriesInternet)
            assertFalse(now.noWebsites)
            assertEquals(listOf("Office carries only its own networks. Websites use your normal connection from now on."), said)
        }
    }

    @Test
    fun `a VPN that had internet before is not gone around by itself`() = TestApp(dir, engines = EngineRegistry(listOf(ScriptedEngine(traffic = office, ownNetworks = true)))).use { app ->
        seed(app)
        runBlocking<Unit> {
            withTimeout(20.seconds) {
                val dashboard = app.models.dashboard
                val profile = dashboard.state.first { it.profiles.size == SEEDS }.profiles.first { it.name == "Office" }
                app.vault.data[profile.id to SecretName.PASSWORD] = "right"
                dashboard.connect(profile.id)
                dashboard.state.first { it.connection is ConnectionState.Connected }
                delay(500.milliseconds)
                app.models.connections.disconnect()
                app.models.connections.state.first { !it.isActive }
                app.websitesOpen = false
                dashboard.connect(profile.id)
                assertTrue(dashboard.state.first { it.noWebsites }.profiles.first { it.id == profile.id }.network.allTraffic)
            }
        }
    }

    @Test
    fun `the user decides whenever it isn't that clear`() {
        val cases = mapOf(
            "something answered" to settled(ScriptedEngine(ownNetworks = true)),
            "the server named no networks" to settled(ScriptedEngine(traffic = office)),
            "the kill switch is on" to settled(ScriptedEngine(traffic = office, ownNetworks = true), mapOf(FieldKeys.KILL_SWITCH to FieldKeys.KILL_ON)),
            "a new connection would ask again" to settled(ScriptedEngine(traffic = office, ownNetworks = true), saved = false),
        )
        for ((case, result) in cases) result.third.use {
            assertTrue(result.first.noWebsites, case)
            assertTrue(result.first.profiles.first { it.name == "Office" }.network.allTraffic, case)
            assertTrue(result.second.isEmpty(), case)
            assertEquals("Websites don't open", it.shell.notices.last().title, case)
        }
    }

    @Test
    fun `nothing is said when websites open`() = TestApp(dir, engines = EngineRegistry(listOf(ScriptedEngine()))).use { app ->
        seed(app)
        runBlocking<Unit> {
            withTimeout(20.seconds) {
                app.models.dashboard.connect(app.models.dashboard.state.first { it.profiles.size == SEEDS }.profiles.first { it.name == "Office" }.id)
                app.signIn()
                delay(3.seconds)
                assertTrue(app.models.dashboard.state.value.let { it.connection is ConnectionState.Connected && !it.noWebsites })
            }
        }
    }
}
