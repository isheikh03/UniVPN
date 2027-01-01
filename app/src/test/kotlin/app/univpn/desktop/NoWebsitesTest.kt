package app.univpn.desktop

import app.univpn.application.EngineRegistry
import app.univpn.domain.ConnectionState
import app.univpn.domain.FieldKeys
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.network
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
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
