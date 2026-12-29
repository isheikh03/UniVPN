package app.univpn.desktop

import app.univpn.application.EngineRegistry
import app.univpn.desktop.model.BackgroundModel
import app.univpn.domain.AppSettings
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.persistence.SqliteSettingsRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Everything outside the window, with the real models and a stand-in desktop. */
class BackgroundTest {
    @TempDir
    lateinit var dir: Path

    private fun with(settings: AppSettings = AppSettings(onboardingCompleted = true), engine: ScriptedEngine = ScriptedEngine(), test: suspend TestApp.(BackgroundModel) -> Unit) =
        TestApp(dir, settings, EngineRegistry(listOf(engine))).use { app ->
            seed(app)
            runBlocking {
                withTimeout(20.seconds) {
                    app.models.dashboard.state.first { it.profiles.size == SEEDS }
                    app.test(app.models.background)
                }
            }
        }

    private suspend fun until(condition: () -> Boolean) { while (!condition()) delay(10.milliseconds) }
    private fun TestApp.office() = models.dashboard.state.value.profiles.first { it.name == "Office" }.id
    private fun TestApp.menu() = shell.tray?.menu.orEmpty()
    private fun TestApp.choose(label: String) = checkNotNull(menu().first { it.label == label }.run) { "$label can't be chosen" }.invoke()
    private suspend fun TestApp.connect(password: String = "right") {
        models.dashboard.connect(office())
        models.connections.state.first { it is ConnectionState.NeedsInput || it is ConnectionState.Connected }
        if (models.connections.state.value is ConnectionState.NeedsInput) models.connections.answer(mapOf(SecretName.PASSWORD to SecretValue.of(password)), false)
        models.connections.state.first { it is ConnectionState.Connected }
    }

    @Test
    fun `closing the window ends UniVPN, hides it, or asks`() = with { background ->
        connect()
        background.closeRequested()
        background.window.first { it.asking }
        background.cancelClosing()
        assertTrue(background.window.value.visible)
        background.closeRequested()
        background.window.first { it.asking }
        background.keepRunning()
        background.window.first { !it.visible }
        assertTrue(models.connections.state.value is ConnectionState.Connected)
        assertTrue(SqliteSettingsRepository(database).get().background, "The answer is remembered")
        until { shell.notices.any { "Start UniVPN again" in it.body } }

        shell.openRequests.emit(Unit)
        val raised = background.window.first { it.visible }.raised
        assertTrue(raised > 0)
        background.closeRequested()
        assertFalse(background.window.first { !it.visible }.finished)
        assertEquals(1, shell.notices.count { "Start UniVPN again" in it.body }, "Explained once")

        background.quit()
        background.window.first { it.finished }
        assertEquals(ConnectionState.Disconnected, models.connections.state.value)
    }

    @Test
    fun `without a connection, closing the window ends UniVPN`() = with { background ->
        background.closeRequested()
        background.window.first { it.finished }
    }

    @Test
    fun `a hidden start needs permission`() {
        with { background -> background.startHidden(); background.window.first { it.visible && it.raised > 0 } }
    }

    @Test
    fun `a permitted hidden start stays hidden`() = with(AppSettings(onboardingCompleted = true, background = true)) { background ->
        background.startHidden()
        delay(300.milliseconds)
        assertFalse(background.window.value.visible)
    }

    @Test
    fun `the tray menu follows the connection`() = with { background ->
        until { menu().any { it.label == "Connect Office" } }
        assertEquals("Not connected", menu().first().label)
        assertNull(menu().first().run)
        choose("Connect Office")
        models.connections.state.first { it is ConnectionState.NeedsInput }
        until { menu().any { it.label == "Cancel" } }
        models.connections.answer(mapOf(SecretName.PASSWORD to SecretValue.of("right")), false)
        until { menu().any { it.label == "Disconnect" } }
        assertEquals("Connected: Office", shell.tray?.summary)
        assertTrue(menu().none { it.label.startsWith("Connect ") })
        choose("Disconnect")
        models.connections.state.first { it == ConnectionState.Disconnected }
        until { menu().any { it.label == "Connect Office" } }
        choose("Quit UniVPN")
        background.window.first { it.finished }
    }

    @Test
    fun `notifications tell what happened, but not to someone who is looking`() = with { background ->
        connect()
        until { shell.notices.any { it.title == "Connected to Office" } }
        assertTrue(shell.notices.first().let { it.title == "Office is waiting for you" && it.important })
        assertTrue(shell.withdrawn.get() > 0, "An answered question disappears")
        models.connections.disconnect()
        until { shell.notices.any { it.title == "Disconnected from Office" } }

        val count = shell.notices.size
        background.focused = true
        connect()
        models.connections.disconnect()
        models.connections.state.first { it == ConnectionState.Disconnected }
        delay(200.milliseconds)
        assertEquals(count, shell.notices.size)
    }

    @Test
    fun `a server that stops answering is reported until it answers again`() {
        val engine = ScriptedEngine()
        with(engine = engine) {
            connect()
            until { shell.notices.any { it.title == "Connected to Office" } }
            engine.responding.value = false
            until { shell.notices.last().let { it.title == "Office isn't answering" && it.important } }
            val before = shell.withdrawn.get()
            engine.responding.value = true
            until { shell.withdrawn.get() > before }
        }
    }

    @Test
    fun `notifications can be turned off`() = with(AppSettings(onboardingCompleted = true, notifications = false)) {
        connect()
        models.connections.disconnect()
        models.connections.state.first { it == ConnectionState.Disconnected }
        delay(200.milliseconds)
        assertEquals(0, shell.notices.size)
    }

    @Test
    fun `wording for drops and failures`() {
        val id = ProfileId.new()
        fun title(state: ConnectionState, wasConnected: Boolean) = BackgroundModel.noticeFor("Office", state, wasConnected)?.title
        assertEquals("Office dropped", title(ConnectionState.InProgress(ConnectionPhase.RECONNECTING, id), true))
        assertNull(title(ConnectionState.InProgress(ConnectionPhase.CONNECTING, id), false))
        assertEquals("Couldn't connect to Office", title(ConnectionState.Failed(id, "Why."), false))
        assertEquals("Office was disconnected", title(ConnectionState.Failed(id, "Why."), true))
        assertNull(title(ConnectionState.Disconnected, false), "Nothing to report after cancelling")
    }

    @Test
    fun `a block shows in the tray, is not opened by accident, and never called a normal connection`() = with { background ->
        killSwitch.blocking.value = true
        until { shell.tray?.summary == "Internet blocked by the kill switch" }
        background.closeRequested()
        background.window.first { it.asking }
        background.cancelClosing()
        choose("Unblock internet")
        until { !killSwitch.blocking.value && menu().none { it.label == "Unblock internet" } }

        val id = ProfileId.new()
        for (state in listOf(ConnectionState.Failed(id, "Gone."), ConnectionState.InProgress(ConnectionPhase.RECONNECTING, id))) {
            assertFalse("normal" in BackgroundModel.noticeFor("Office", state, wasConnected = true, blocked = true)!!.body)
            assertTrue("normal" in BackgroundModel.noticeFor("Office", state, wasConnected = true, blocked = false)!!.body)
        }
    }

    @Test
    fun `the default profile connects at the start only if wanted`() {
        with { models.connections.connectAtStart(); assertEquals(ConnectionState.Disconnected, models.connections.state.value) }
    }

    @Test
    fun `the default profile connects at the start`() = with(AppSettings(onboardingCompleted = true, connectAtStart = true)) {
        models.profiles.makeDefault(models.dashboard.state.value.profiles.first { it.name == "Office" })
        models.dashboard.state.first { s -> s.profiles.any { it.isDefault && it.name == "Office" } }
        models.connections.connectAtStart()
        models.connections.state.first { it is ConnectionState.NeedsInput }
    }
}
