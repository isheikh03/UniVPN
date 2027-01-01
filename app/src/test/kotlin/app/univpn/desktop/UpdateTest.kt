package app.univpn.desktop

import app.univpn.application.EngineRegistry
import app.univpn.desktop.model.UpdateState
import app.univpn.domain.AppSettings
import app.univpn.domain.ConnectionState
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class UpdateTest {
    @TempDir
    lateinit var dir: Path
    private val website = FakeUpdates()

    private fun with(settings: AppSettings = AppSettings(onboardingCompleted = true), quietly: Boolean = false, test: suspend TestApp.() -> Unit) =
        TestApp(dir, settings, EngineRegistry(listOf(ScriptedEngine())), updates = website, lookAfter = if (quietly) ZERO else 1.hours).use { app ->
            runBlocking<Unit> { withTimeout(20.seconds) { app.test() } }
        }

    private suspend inline fun <reified T : UpdateState> TestApp.reaches(): T = assertIs<T>(models.update.state.first { it is T })
    private suspend fun TestApp.find() { models.update.check(); reaches<UpdateState.Available>() }

    @Test
    fun `one click disconnects, installs, and starts the new version`() = with {
        seed(this)
        val office = models.dashboard.state.first { it.profiles.size == SEEDS }.profiles.first { it.name == "Office" }
        models.dashboard.connect(office.id)
        models.connections.state.first { it is ConnectionState.NeedsInput }
        models.connections.answer(mapOf(SecretName.PASSWORD to SecretValue.of("right")), false)
        models.connections.state.first { it is ConnectionState.Connected }
        var atTheEnd: ConnectionState? = null
        website.lastStep = { atTheEnd = models.connections.state.value }

        find()
        website.gate.countDown()
        models.update.update()
        models.background.window.first { it.finished }
        assertEquals(1, website.installed.size)
        assertEquals(ConnectionState.Disconnected, atTheEnd)
    }

    @Test
    fun `a new version is announced once, and never installed unasked`() = with(quietly = true) {
        val found = reaches<UpdateState.Available>()
        assertEquals("99.1.0", found.release.version)
        while (shell.notices.isEmpty()) delay(10.milliseconds)
        assertEquals("UniVPN 99.1.0 is available", shell.notices.single().title)
        assertTrue(website.installed.isEmpty())
        assertFalse(Files.exists(dir.resolve("updates")))
    }

    @Test
    fun `nobody is asked before the first steps are done, or when it is turned off`() {
        for ((name, settings) in mapOf("new" to AppSettings(), "off" to AppSettings(onboardingCompleted = true, checkUpdates = false)))
            TestApp(Files.createDirectory(dir.resolve(name)), settings, updates = website, lookAfter = ZERO).use { app ->
                runBlocking<Unit> { delay(300.milliseconds) }
                assertEquals(UpdateState.Unknown, app.models.update.state.value)
            }
    }

    @Test
    fun `without internet, only someone who asked gets a message`() {
        website.online = false
        with(quietly = true) {
            delay(300.milliseconds)
            assertEquals(UpdateState.Unknown, models.update.state.value)
            models.update.check()
            reaches<UpdateState.NoAnswer>()
        }
    }

    @Test
    fun `a download can be cancelled, and leaves nothing behind`() = with {
        find()
        models.update.update()
        models.update.state.first { it is UpdateState.Downloading && it.share > 0.4f }
        models.update.cancel()
        website.gate.countDown()
        reaches<UpdateState.Available>()
        delay(200.milliseconds)
        assertIs<UpdateState.Available>(models.update.state.value)
        assertTrue(website.installed.isEmpty())
        assertFalse(Files.exists(dir.resolve("updates")))
        assertFalse(models.background.window.value.closing)
    }

    @Test
    fun `after a refusal or a failed start, UniVPN stays open and says why`() = with {
        website.gate.countDown()
        website.refusal = "No permission."
        find()
        models.update.update()
        assertEquals("No permission.", (models.update.state.first { (it as? UpdateState.Available)?.failure != null } as UpdateState.Available).failure)

        website.refusal = null
        website.lastStep = { throw IOException("blocked") }
        models.update.update()
        val failure = (models.update.state.first { (it as? UpdateState.Available)?.failure?.contains("blocked") == true } as UpdateState.Available).failure!!
        assertTrue(failure.startsWith("The new version couldn't be started"))
        assertFalse(models.background.window.first { !it.closing }.finished)
    }

    @Test
    fun `a copy that can't replace itself only points to the download page`() {
        website.ending = null
        with {
            find()
            assertTrue(reaches<UpdateState.Available>().byHand)
            models.update.update()
            delay(100.milliseconds)
            assertIs<UpdateState.Available>(models.update.state.value)
        }
    }
}
