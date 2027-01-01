package app.univpn.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.univpn.application.EngineRegistry
import app.univpn.application.Readiness
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniTheme
import app.univpn.desktop.model.DashboardState
import app.univpn.desktop.model.Destination
import app.univpn.desktop.model.Guides
import app.univpn.desktop.model.TransferState
import app.univpn.desktop.screens.DashboardScreen
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.engine.EngineEvent
import app.univpn.desktop.model.UpdateState
import app.univpn.domain.AppSettings
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import app.univpn.domain.FieldKeys
import app.univpn.domain.ThemeMode
import app.univpn.domain.TrafficStats
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.LocalProxyInfo
import app.univpn.domain.TunnelInfo
import app.univpn.domain.VpnProtocol
import app.univpn.desktop.screens.CredentialDialog
import app.univpn.persistence.SqliteProfileRepository
import app.univpn.platform.NetworkStatus
import app.univpn.platform.SystemVpnState
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Image
import org.junit.jupiter.api.io.TempDir

/** Draws every page offscreen to `app/build/screenshots` for design review, and fails if one cannot be drawn. */
@OptIn(ExperimentalTestApi::class)
class ScreenshotTest {
    @TempDir
    lateinit var dir: Path
    private val target = Files.createDirectories(Path.of(System.getProperty("univpn.screenshots")))

    private fun ComposeUiTest.capture(name: String) {
        waitForIdle()
        val image = onAllNodes(isRoot()).onFirst().captureToImage()
        Files.write(target.resolve("$name.png"), checkNotNull(Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData()).bytes)
        assertTrue(image.width > 0)
    }

    private fun pages(theme: ThemeMode) = TestApp(dir, AppSettings(onboardingCompleted = true, theme = theme, reduceMotion = true)).use { app ->
        seed(app)
        runDesktopComposeUiTest(1140, 780) {
            setContent { App(app.models, app.desktop, dir) }
            waitUntil(timeoutMillis = 8_000) { app.models.dashboard.state.value.selected != null }
            Destination.entries.forEach { page ->
                app.models.navigator.open(page)
                waitUntil(timeoutMillis = 8_000) { onAllNodes(hasText(page.title)).fetchSemanticsNodes().size >= 2 }
                if (page == Destination.DIAGNOSTICS) waitUntil(timeoutMillis = 8_000) { app.models.diagnostics.state.value.database != null }
                capture("${theme.name.lowercase()}-${page.name.lowercase()}")
            }
            app.models.navigator.open(Destination.ADD)
            app.models.addVpn.chooseProtocol(VpnProtocol.WIREGUARD)
            app.models.addVpn.next()
            capture("${theme.name.lowercase()}-add-form")
            app.models.navigator.open(Destination.ADD)
            app.models.addVpn.chooseProtocol(VpnProtocol.L2TP)
            waitForIdle()
            onNode(hasText("Show options")).performClick()
            capture("${theme.name.lowercase()}-add-network")
            app.models.navigator.open(Destination.ADD)
            app.models.addVpn.chooseProtocol(VpnProtocol.SSH)
            app.models.addVpn.next()
            capture("${theme.name.lowercase()}-add-ssh")
            app.models.navigator.open(Destination.PROFILES)
            app.models.profiles.edit(app.models.profiles.state.value.selected!!)
            waitUntil(timeoutMillis = 8_000) { onAllNodes(hasText("Edit profile")).fetchSemanticsNodes().isNotEmpty() }
            capture("${theme.name.lowercase()}-edit")
        }
    }

    @Test
    fun `light pages`() = pages(ThemeMode.LIGHT)

    @Test
    fun `dark pages`() = pages(ThemeMode.DARK)

    @Test
    fun `many profiles`() {
        for (theme in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) TestApp(Files.createTempDirectory(dir, "many"), AppSettings(onboardingCompleted = true, theme = theme, reduceMotion = true), EngineRegistry(listOf(ScriptedEngine()))).use { app ->
            seed(app)
            seedMany(app)
            for ((name, width, height) in listOf(Triple("wide", 1140, 780), Triple("narrow", 900, 1100))) runDesktopComposeUiTest(width, height) {
                setContent { App(app.models, app.desktop, dir) }
                waitUntil(timeoutMillis = 8_000) { app.models.dashboard.state.value.profiles.size == SEEDS + MANY }
                capture("many-${theme.name.lowercase()}-$name-idle")
                app.models.dashboard.switchTo(app.models.dashboard.state.value.profiles.first { it.name == "Branch 09" }.id)
                waitUntil(timeoutMillis = 8_000) { app.models.connections.state.value is ConnectionState.Connected }
                capture("many-${theme.name.lowercase()}-$name-connected")
                app.models.connections.disconnect()
                waitUntil(timeoutMillis = 8_000) { !app.models.connections.state.value.isActive }
            }
        }
    }

    /** For the README, which shows them from docs/images. All names and numbers are made up. */
    @Test
    fun `pictures for the README`() {
        for (theme in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
            val engine = ScriptedEngine(ipv6Bypasses = false, traffic = EngineEvent.Traffic(48_200_000, 6_100_000, true))
            TestApp(Files.createTempDirectory(dir, "readme"), AppSettings(onboardingCompleted = true, theme = theme, reduceMotion = true), EngineRegistry(listOf(engine))).use { app ->
                seed(app)
                runDesktopComposeUiTest(1140, 700) {
                    setContent { App(app.models, app.desktop, dir) }
                    waitUntil(timeoutMillis = 8_000) { app.models.dashboard.state.value.profiles.size == SEEDS }
                    val office = app.models.dashboard.state.value.profiles.first { it.name == "Office" }.id
                    runBlocking { app.vault.put(office, SecretName.PASSWORD, SecretValue.of("right"), "Office") }
                    app.models.dashboard.switchTo(office)
                    waitUntil(timeoutMillis = 8_000) { (app.models.connections.state.value as? ConnectionState.Connected)?.stats?.receivedBytes == 48_200_000L }
                    capture("readme-${theme.name.lowercase()}")
                }
            }
        }
    }

    /** A maximized window on a large screen, a very large one, and one in between. */
    @Test
    fun `large windows`() {
        for ((name, width, height) in listOf(Triple("large", 1918, 1040), Triple("huge", 2560, 1400), Triple("medium", 1400, 860))) {
            TestApp(Files.createTempDirectory(dir, name), AppSettings(onboardingCompleted = true, theme = ThemeMode.LIGHT, reduceMotion = true), EngineRegistry(listOf(ScriptedEngine()))).use { app ->
                seed(app)
                if (name == "huge") seedMany(app)
                runDesktopComposeUiTest(width, height) {
                    setContent { App(app.models, app.desktop, dir) }
                    waitUntil(timeoutMillis = 8_000) { app.models.dashboard.state.value.selected != null }
                    Destination.entries.forEach { page ->
                        app.models.navigator.open(page)
                        waitUntil(timeoutMillis = 8_000) { onAllNodes(hasText(page.title)).fetchSemanticsNodes().size >= 2 }
                        if (page == Destination.DIAGNOSTICS) waitUntil(timeoutMillis = 8_000) { app.models.diagnostics.state.value.database != null }
                        capture("$name-${page.name.lowercase()}")
                    }
                    app.models.navigator.open(Destination.GUIDE)
                    app.models.guide.open("forticlient")
                    waitUntil(timeoutMillis = 8_000) { onAllNodes(hasText("What you need")).fetchSemanticsNodes().isNotEmpty() }
                    capture("$name-guide-detail")
                }
            }
        }
    }

    @Test
    fun `wrong type and missing package`() {
        for (theme in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) TestApp(dir.resolve(theme.name).also(Files::createDirectories), AppSettings(onboardingCompleted = true, theme = theme), EngineRegistry(listOf(ScriptedEngine().apply { installed = false }))).use { app ->
            runDesktopComposeUiTest(1140, 900) {
                setContent { App(app.models, app.desktop, dir) }
                waitUntil(timeoutMillis = 8_000) { app.models.shell.state.value != null }
                app.models.navigator.open(Destination.ADD)
                val wizard = app.models.addVpn
                wizard.chooseProtocol(VpnProtocol.SSTP)
                wizard.setName("Office")
                for ((key, value) in listOf(FieldKeys.HOST to ScriptedEngine.FORTIGATE, FieldKeys.PORT to "8443", FieldKeys.USERNAME to "sam")) wizard.setField(wizard.state.value.fields.first { it.key == key }, value)
                wizard.next(); wizard.next()
                waitUntil(timeoutMillis = 8_000) { wizard.state.value.betterType != null && wizard.state.value.vault != null }
                capture("wrong-type-${theme.name.lowercase()}")
                wizard.useBetterType()
                waitUntil(timeoutMillis = 8_000) { wizard.state.value.readiness is Readiness.Blocked }
                capture("missing-package-${theme.name.lowercase()}")
                wizard.next()
                waitUntil(timeoutMillis = 8_000) { wizard.state.value.saved != null }
                app.models.navigator.open(Destination.DASHBOARD)
                waitUntil(timeoutMillis = 8_000) { app.models.dashboard.state.value.readiness is Readiness.Blocked }
                capture("missing-package-dashboard-${theme.name.lowercase()}")
            }
        }
    }

    /** Tall, so that a whole guide fits. */
    @Test
    fun guides() = TestApp(dir).use { app ->
        runDesktopComposeUiTest(1000, 2600) {
            setContent { App(app.models, app.desktop, dir) }
            waitUntil(timeoutMillis = 8_000) { app.models.shell.state.value != null }
            app.models.navigator.open(Destination.GUIDE)
            waitUntil(timeoutMillis = 8_000) { onAllNodes(hasText("How it works")).fetchSemanticsNodes().isNotEmpty() }
            capture("guide-list")
            Guides.ALL.forEach { guide ->
                app.models.guide.open(guide.id)
                waitUntil(timeoutMillis = 8_000) { app.models.guide.state.value.readiness.size == guide.ways.map { it.protocol }.toSet().size }
                capture("guide-${guide.id}")
            }
        }
    }

    @Test
    fun `first run`() = TestApp(dir, AppSettings(theme = ThemeMode.LIGHT)).use { app ->
        runDesktopComposeUiTest(1140, 780) {
            setContent { App(app.models, app.desktop, dir) }
            waitUntil(timeoutMillis = 8_000) { app.models.diagnostics.state.value.report != null }
            capture("light-onboarding")
        }
    }

    @Test
    fun `long diagnostics and a foreign VPN`() = TestApp(dir).use { app ->
        seed(app)
        app.network.value = NetworkStatus.Available(sampleNetwork(vpn = SystemVpnState.ACTIVE))
        runDesktopComposeUiTest(1140, 1640) {
            setContent { App(app.models, app.desktop, dir) }
            waitUntil(timeoutMillis = 8_000) { app.models.dashboard.state.value.selected != null }
            capture("state-system-vpn")
            app.models.navigator.open(Destination.DIAGNOSTICS)
            waitUntil(timeoutMillis = 8_000) { app.models.diagnostics.state.value.database != null }
            waitUntil(timeoutMillis = 8_000) { onAllNodes(hasText("Your data")).fetchSemanticsNodes().isNotEmpty() }
            capture("light-diagnostics-full")
        }
    }

    /** Drawn from fixed data to review the design. */
    @Test
    fun `connection states`() = TestApp(dir).use { app ->
        seed(app)
        val all = runBlocking { SqliteProfileRepository(app.database).all() }
        val id = all.first().id
        val states = mapOf(
            "connected" to ConnectionState.Connected(id, Instant.now().minusSeconds(4_271), TrafficStats(912_000_000, 48_000_000, 4_820_000, 312_000), TunnelInfo("tun0", listOf("10.8.0.6"), carriesInternet = true, ipv6Bypasses = false, dns = listOf("10.8.0.1"), killSwitch = true)),
            "no-websites" to ConnectionState.Connected(id, Instant.now().minusSeconds(31), TrafficStats(0, 84_000, 0, 1_900, responding = false), TunnelInfo("tun0", listOf("10.8.0.6"), carriesInternet = true, ipv6Bypasses = false, dns = listOf("10.8.0.1"))),
            "proxy" to ConnectionState.Connected(id, Instant.now().minusSeconds(75), TrafficStats(4_800_000, 312_000, 48_000, 3_100), TunnelInfo(null, emptyList(), false, false, LocalProxyInfo("127.0.0.1:1080", systemWide = false))),
            "connecting" to ConnectionState.InProgress(ConnectionPhase.CONNECTING, id),
            "failed" to ConnectionState.Failed(id, "The server didn't accept your password. Check it and try again."),
            "blocked" to ConnectionState.Failed(id, "The connection to the server was lost."),
        )
        for ((name, connection) in states) runDesktopComposeUiTest(900, 720) {
            setContent {
                Framed { DashboardScreen(DashboardState(true, all, emptyList(), all.first(), connection, Readiness.Ready, blocked = name == "blocked", noWebsites = name == "no-websites"), {}, {}, {}, {}, {}, {}, {}, {}, {}, {}) }
            }
            mainClock.autoAdvance = false
            mainClock.advanceTimeBy(700)
            val image = onAllNodes(isRoot()).onFirst().captureToImage()
            Files.write(target.resolve("state-$name.png"), checkNotNull(Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData()).bytes)
        }
    }

    @Test
    fun `question about a new server`() = runDesktopComposeUiTest(1000, 720) {
        val prompt = CredentialPrompt(
            emptyList(), question = "Is this the right server?", accept = "Trust and connect",
            message = "This is the first connection to shell.example.com:22. Compare its fingerprint with the one from the server's owner:\n\n" +
                "SHA256:Zq0zUOlwzD5pJ0Yb0tGqU0zkHs2v0oIbmJpzQqvA1Wk\n\nIf they differ, someone may be intercepting the connection.",
        )
        setContent { Framed { CredentialDialog("Home server", prompt, { _, _ -> }, {}) } }
        mainClock.advanceTimeBy(500)
        val image = onAllNodes(isRoot()).onLast().captureToImage()
        Files.write(target.resolve("state-new-server.png"), checkNotNull(Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData()).bytes)
    }

    @Test
    fun `sign-in question`() = TestApp(dir, engines = EngineRegistry(listOf(ScriptedEngine()))).use { app ->
        seed(app)
        runDesktopComposeUiTest(1000, 720) {
            setContent { App(app.models, app.desktop, dir) }
            waitUntil(timeoutMillis = 8_000) { app.models.dashboard.state.value.readiness == Readiness.Ready }
            app.models.dashboard.toggleConnection()
            waitUntil(timeoutMillis = 8_000) { onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty() }
            mainClock.advanceTimeBy(500)
            val image = onAllNodes(isRoot()).onLast().captureToImage()
            Files.write(target.resolve("state-sign-in.png"), checkNotNull(Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData()).bytes)
        }
    }

    /** From the notice in the menu to the end, with the real buttons. */
    @Test
    fun `update from inside`() {
        for ((name, theme, size) in listOf(Triple("light", ThemeMode.LIGHT, 1140 to 780), Triple("dark", ThemeMode.DARK, 1140 to 780), Triple("small", ThemeMode.LIGHT, 900 to 600))) {
            val website = FakeUpdates()
            TestApp(Files.createDirectory(dir.resolve("update-$name")), AppSettings(onboardingCompleted = true, theme = theme, reduceMotion = true), updates = website, lookAfter = Duration.ZERO).use { app ->
                seed(app)
                runDesktopComposeUiTest(size.first, size.second) {
                    setContent { App(app.models, app.desktop, dir) }
                    fun see(text: String) = waitUntil(timeoutMillis = 8_000) { onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }
                    see("Update available")
                    capture("update-$name-menu")
                    onNode(hasText("Update available")).performClick()
                    see("Update now")
                    capture("update-$name-available")
                    onNode(hasText("Update now")).performClick()
                    waitUntil(timeoutMillis = 8_000) { (app.models.update.state.value as? UpdateState.Downloading)?.let { it.share > 0.4f } == true }
                    capture("update-$name-download")
                    website.refusal = "The update needs an administrator's permission, which wasn't given. Nothing was changed."
                    website.gate.countDown()
                    see("Try again")
                    capture("update-$name-failed")
                    website.refusal = null
                    onNode(hasText("Try again")).performClick()
                    waitUntil(timeoutMillis = 8_000) { app.models.background.window.value.finished }
                }
            }
        }
    }

    /** Also in the smallest window, where the dialog has to scroll. */
    @Test
    fun `export and import`() {
        for ((name, theme, size) in listOf(Triple("light", ThemeMode.LIGHT, 1140 to 860), Triple("dark", ThemeMode.DARK, 1140 to 860), Triple("small", ThemeMode.LIGHT, 900 to 600))) {
            val folder = Files.createDirectory(dir.resolve(name))
            val file = folder.resolve("move.univpn")
            TestApp(folder, AppSettings(onboardingCompleted = true, theme = theme, reduceMotion = true)).use { app ->
                if (name == "dark") seedMany(app)
                seed(app)
                runDesktopComposeUiTest(size.first, size.second) {
                    setContent { App(app.models, app.desktop, dir) }
                    fun dialog(part: String) {
                        waitUntil(timeoutMillis = 8_000) { onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty() }
                        mainClock.advanceTimeBy(500)
                        waitForIdle()
                        val image = onAllNodes(isRoot()).onLast().captureToImage()
                        Files.write(target.resolve("transfer-$name-$part.png"), checkNotNull(Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData()).bytes)
                    }
                    waitUntil(timeoutMillis = 8_000) { app.models.profiles.state.value.all.isNotEmpty() }
                    app.models.navigator.open(Destination.PROFILES)
                    capture("transfer-$name-page")
                    app.models.transfer.startExport()
                    dialog("export")
                    app.models.transfer.changeExport { it.copy(withSecrets = false) }
                    dialog("export-plain")
                    app.models.transfer.changeExport { it.copy(withSecrets = true, password = "three green apples", repeated = "three green apples") }
                    app.models.transfer.export(file)
                    waitUntil(timeoutMillis = 8_000) { app.models.transfer.state.value == null }
                    app.models.profiles.delete(app.models.profiles.state.value.all.first { it.name == "Office" })
                    waitUntil(timeoutMillis = 8_000) { app.models.profiles.state.value.all.none { it.name == "Office" } }
                    app.models.transfer.open(file)
                    waitUntil(timeoutMillis = 8_000) { app.models.transfer.state.value is TransferState.Unlock }
                    dialog("password")
                    app.models.transfer.typePassword("three green apples")
                    app.models.transfer.unlock()
                    waitUntil(timeoutMillis = 8_000) { app.models.transfer.state.value is TransferState.Import }
                    dialog("import")
                    app.models.transfer.close()
                }
            }
        }
    }

    @Composable
    private fun Framed(content: @Composable () -> Unit) = UniTheme(dark = false) { Box(Modifier.fillMaxSize().background(Uni.colors.background)) { content() } }
}
