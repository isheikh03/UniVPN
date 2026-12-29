package app.univpn.desktop

import app.univpn.domain.network
import app.univpn.desktop.model.WizardStep
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import app.univpn.application.EngineRegistry
import app.univpn.application.Readiness
import app.univpn.application.ports.VaultStatus
import app.univpn.desktop.model.Destination
import app.univpn.domain.AppSettings
import app.univpn.domain.ConnectionState
import app.univpn.domain.VpnProtocol
import app.univpn.engine.VpnEngine
import app.univpn.persistence.SqliteProfileRepository
import app.univpn.platform.Connectivity
import app.univpn.platform.NetworkStatus
import app.univpn.platform.SystemVpnState
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalTestApi::class)
class AppFlowTest {
    @TempDir
    lateinit var dir: Path

    private fun app(
        settings: AppSettings = AppSettings(onboardingCompleted = true), engine: VpnEngine? = null, test: ComposeUiTest.(TestApp) -> Unit,
    ) =
        TestApp(dir, settings, EngineRegistry(listOfNotNull(engine))).use { app ->
            runDesktopComposeUiTest(1140, 1400) {
                setContent { App(app.models, app.desktop, dir) }
                test(app)
            }
        }

    private fun ComposeUiTest.waitFor(matcher: SemanticsMatcher) =
        waitUntil("waiting for ${matcher.description}", 8_000) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }

    private fun ComposeUiTest.click(text: String) {
        val matcher = hasText(text) and hasClickAction()
        waitFor(matcher)
        onAllNodes(matcher).onLast().performClick()
    }

    /** The big button. The list has a button with the same text for each profile, further down. */
    private fun ComposeUiTest.dial(text: String): SemanticsNodeInteraction {
        val matcher = hasText(text) and hasClickAction()
        waitFor(matcher)
        return onAllNodes(matcher).onFirst()
    }

    /** Brings the list into the window, then the profile into the list. */
    private fun ComposeUiTest.pick(button: String) {
        onNode(hasContentDescription("Search profiles")).performScrollTo()
        onAllNodes(hasScrollToNodeAction()).onLast().performScrollToNode(hasContentDescription(button))
        waitForIdle()
        onNode(hasContentDescription(button)).performClick()
    }

    private fun ComposeUiTest.type(label: String, text: String) {
        val matcher = hasContentDescription(label) and hasSetTextAction()
        waitFor(matcher)
        // Dialogs do not scroll; pages do.
        if (onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()) onNode(matcher).performScrollTo()
        onNode(matcher).performTextInput(text)
    }

    private fun profiles(app: TestApp) = runBlocking { SqliteProfileRepository(app.database).all() }

    @Test
    fun `first run leads to an empty dashboard and is remembered`() = app(AppSettings()) { app ->
        click("Get started")
        waitFor(hasText("Version 1.54.3 is running."))
        click("Continue")
        click("Finish setup")
        waitFor(hasText("Add your first VPN"))
        waitUntil(timeoutMillis = 5_000) { app.models.shell.state.value?.settings?.onboardingCompleted == true }
    }

    @Test
    fun `manual profile is validated, saved and its password goes to the vault`() = app { app ->
        app.models.navigator.open(Destination.ADD)
        click("SSTP")
        click("Continue")
        waitFor(hasText("Enter a name."))
        waitFor(hasText("This is required."))
        type("Name", "Office")
        type("Server address", "vpn.example.com")
        click("Continue")
        type("Username", "sam")
        type("Password", "correct horse")
        click("Continue")
        click("Save profile")
        waitFor(hasText("\"Office\" is saved"))
        val saved = profiles(app).single()
        assertEquals("sam", saved.username)
        assertEquals("correct horse", app.vault.data.values.single())
        click("View profile")
        waitFor(hasText("1 in your system keyring"))
    }

    @Test
    fun `a FortiGate entered as SSTP is noticed, changed with one click, and says what to install`() {
        val engine = ScriptedEngine().apply { installed = false }
        app(engine = engine) { app ->
            app.models.navigator.open(Destination.ADD)
            click("SSTP")
            type("Name", "Office")
            type("Server address", ScriptedEngine.FORTIGATE)
            click("Continue")
            type("Username", "sam")
            type("Password", "right")
            click("Continue")
            waitFor(hasText("This server isn't SSTP"))
            click("Change to Fortinet SSL VPN")
            waitFor(hasText("Company VPN support is not installed"))
            onNode(hasContentDescription("Copy the command for Ubuntu, Debian")).performScrollTo().performClick()
            assertEquals("sudo apt install network-manager-openconnect", app.desktop.copied)
            click("Save profile")
            waitFor(hasText("\"Office\" is saved"))
            val saved = profiles(app).single()
            assertEquals(VpnProtocol.FORTINET to "sam", saved.protocol to saved.username)
            assertEquals("right", app.vault.data.values.single())

            app.models.navigator.open(Destination.DASHBOARD)
            waitFor(hasText("Company VPN support is not installed"))
            engine.installed = true
            app.models.navigator.open(Destination.ADD)
            click("Check again")
            click("Connect now")
            waitFor(hasText("Your internet traffic goes through Office."))
        }
    }

    @Test
    fun `without a keyring a password is never saved`() = app { app ->
        app.vault.state = VaultStatus.Unavailable("No system keyring was found.", "Install one.")
        app.models.navigator.open(Destination.ADD)
        click("SSTP")
        type("Name", "Office")
        type("Server address", "vpn.example.com")
        click("Continue")
        type("Username", "sam")
        type("Password", "pw")
        click("Continue")
        waitFor(hasText("No system keyring was found."))
        onNode(hasText("Save profile") and hasClickAction()).assertIsNotEnabled()
        assertTrue(profiles(app).isEmpty())
    }

    @Test
    fun `importing a file that runs commands needs consent, and no key reaches the disk`() = app { app ->
        val privateKey = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        val peerKey = Base64.getEncoder().encodeToString(ByteArray(32) { 9 })
        val source = Files.createDirectory(dir.resolve("downloads")).resolve("home.conf")
        Files.writeString(
            source,
            "[Interface]\nPrivateKey = $privateKey\nAddress = 10.0.0.2/32\nPostUp = touch /tmp/x\n[Peer]\nPublicKey = $peerKey\nAllowedIPs = 0.0.0.0/0\nEndpoint = vpn.example.com:51820\n",
        )
        app.desktop.configuration = source
        app.models.navigator.open(Destination.ADD)
        click("Import a file")
        waitFor(hasText("This file tries to run commands on your computer"))
        onNode(hasText("Continue") and hasClickAction()).assertIsNotEnabled()
        click("Import without these commands")
        onNode(hasText("Continue") and hasClickAction()).assertIsEnabled()
        click("Continue")
        waitFor(hasText("Read from the file. Type to replace it."))
        click("Continue")
        click("Save profile")
        waitFor(hasText("\"home\" is saved"))
        assertEquals(listOf(privateKey), app.vault.data.values.toList())

        // Search every byte UniVPN wrote, including the write-ahead log.
        val written = Files.list(dir).use { files -> files.filter(Files::isRegularFile).toList() }
        assertTrue(written.any { it.fileName.toString() == "univpn.db" })
        written.forEach { file ->
            val bytes = Files.readString(file, Charsets.ISO_8859_1)
            assertFalse(privateKey in bytes, "Private key found in $file")
            assertFalse("touch /tmp/x" in bytes, "Command found in $file")
        }
        assertTrue(written.any { peerKey in Files.readString(it, Charsets.ISO_8859_1) }, "The scan can find values that are stored")
    }

    @Test
    fun `connect stays disabled and explains why`() = app { app ->
        seed(app)
        waitFor(hasText("Fortinet SSL VPN can't connect yet"))
        dial("Connect").assertIsNotEnabled()
        assertTrue(onAllNodesWithText("Connected").fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `connect asks for the password after a refusal, saves the new one and disconnects`() {
        val engine = ScriptedEngine()
        app(engine = engine) { app ->
            seed(app)
            waitUntil(timeoutMillis = 8_000) { app.models.dashboard.state.value.readiness == Readiness.Ready }
            dial("Connect").performClick()
            waitFor(hasText("Sign in to Office"))
            waitFor(hasText("The server didn't accept your sign-in details"))
            click("Continue")
            waitFor(hasText("This is required."))
            type("Password", "right")
            click("Save in your system keyring")
            click("Continue")
            waitFor(hasText("Your internet traffic goes through Office."))
            waitFor(hasText("IPv6 traffic isn't protected"))
            waitFor(hasText("2.0 KB received, 1.0 KB sent"))
            waitUntil(timeoutMillis = 5_000) { "right" in app.vault.data.values }
            val checks = engine.checks.get()

            app.models.navigator.open(Destination.PROFILES)
            app.models.profiles.reveal(app.models.connections.state.value.profileId!!)
            click("Delete")
            waitFor(hasText("Disconnect \"Office\" before you delete it."))
            app.models.navigator.open(Destination.DASHBOARD)
            click("Disconnect")
            waitFor(hasText("UniVPN isn't protecting your traffic."))
            assertTrue(engine.checks.get() - checks < 10, "The system must not be asked again for every update")

            app.models.navigator.open(Destination.HISTORY)
            waitFor(hasText("Completed"))
            onAllNodes(hasText("Office") and hasClickAction()).onFirst().performClick()
            waitFor(hasText("Checking credentials."))
        }
    }

    @Test
    fun `a long list is searched, filtered and switched with one click`() = app(engine = ScriptedEngine()) { app ->
        seed(app)
        seedMany(app)
        waitFor(hasText("${SEEDS + MANY}"))
        type("Search profiles", "branch 17")
        waitFor(hasText("1 of ${SEEDS + MANY}"))
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasContentDescription("Connect Branch 03")).fetchSemanticsNodes().isEmpty() }
        onNode(hasText("Branch 17") and hasClickAction()).performClick()
        waitUntil(timeoutMillis = 5_000) { app.models.dashboard.state.value.selected?.name == "Branch 17" }
        onNode(hasContentDescription("Clear search")).performClick()
        click("Branches")
        waitFor(hasText("$MANY of ${SEEDS + MANY}"))
        pick("Connect Branch 03")
        waitUntil(timeoutMillis = 8_000) { app.models.connections.state.value is ConnectionState.Connected }
        // The list is still there, and leads straight to another VPN.
        pick("Switch to Branch 05")
        waitUntil(timeoutMillis = 8_000) { app.models.connections.state.value.let { it is ConnectionState.Connected && app.models.dashboard.state.value.selected?.name == "Branch 05" } }
        // This type has no engine here. The working connection must survive the attempt.
        click("All")
        type("Search profiles", "berlin")
        waitFor(hasContentDescription("Switch to Berlin datacenter"))
        pick("Switch to Berlin datacenter")
        waitFor(hasText("Your current connection was kept.", substring = true))
        assertEquals("Branch 05", app.models.dashboard.state.value.selected?.name)
        assertTrue(app.models.connections.state.value is ConnectionState.Connected)
    }

    @Test
    fun `closing the sign-in question cancels the attempt`() = app(engine = ScriptedEngine()) { app ->
        seed(app)
        waitUntil(timeoutMillis = 8_000) { app.models.dashboard.state.value.readiness == Readiness.Ready }
        dial("Connect").performClick()
        waitFor(hasText("Sign in to Office"))
        click("Cancel")
        waitFor(hasText("Not connected"))
        waitUntil(timeoutMillis = 5_000) { onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun `dashboard follows the network`() = app { app ->
        seed(app)
        waitFor(hasText("Not connected"))
        assertTrue(onAllNodesWithText("You're offline").fetchSemanticsNodes().isEmpty())
        app.network.value = NetworkStatus.Available(sampleNetwork(Connectivity.NONE))
        waitFor(hasText("You're offline"))
        app.network.value = NetworkStatus.Available(sampleNetwork(vpn = SystemVpnState.ACTIVE))
        waitFor(hasText("\"Head office\" is connected in your system settings"))
        // Someone else's VPN must never look like a UniVPN connection.
        assertTrue(onAllNodesWithText("Connected").fetchSemanticsNodes().isEmpty())
        app.network.value = NetworkStatus.Unavailable("NetworkManager is not running.")
        app.models.navigator.open(Destination.DIAGNOSTICS)
        waitFor(hasText("NetworkManager is not running."))
    }

    @Test
    fun `edit, favorite, group and delete`() = app { app ->
        seed(app)
        app.models.navigator.open(Destination.PROFILES)
        waitFor(hasContentDescription("Add Office to favorites"))
        onNode(hasContentDescription("Add Office to favorites")).performClick()
        waitFor(hasContentDescription("Remove Office from favorites"))
        click("New group")
        type("Group name", "Work")
        click("Create group")
        waitFor(hasText("Work"))
        click("Edit")
        type("Name", "New ")
        click("Save changes")
        waitUntil(timeoutMillis = 5_000) { profiles(app).first { it.isFavorite }.name != "Office" }
        click("Delete")
        waitFor(hasText("Delete profile"))
        click("Delete profile")
        waitUntil(timeoutMillis = 5_000) { profiles(app).size == SEEDS - 1 }
    }

    @Test
    fun `selected profiles move to another computer with their passwords`() {
        val file = dir.resolve("move.univpn")
        app { app ->
            seed(app)
            app.desktop.profiles = file
            app.models.navigator.open(Destination.PROFILES)
            click("Export")
            waitFor(hasText("$SEEDS of $SEEDS selected"))
            // Everything off, then two on.
            click("Select all")
            onNode(hasText("Export 0 profiles") and hasClickAction()).assertIsNotEnabled()
            click("Office")
            click("Jump host")
            waitFor(hasText("2 of $SEEDS selected"))
            click("Export 2 profiles")
            waitFor(hasText("Use at least 10 characters."))
            type("Password for the file", "three green apples")
            type("Repeat the password", "three green")
            click("Export 2 profiles")
            waitFor(hasText("The two passwords are different."))
            assertFalse(Files.exists(file))
            type("Repeat the password", " apples")
            click("Export 2 profiles")
            waitUntil(timeoutMillis = 8_000) { app.models.transfer.state.value == null }
            assertTrue(Files.exists(file))
        }
        TestApp(Files.createDirectory(dir.resolve("other"))).use { other ->
            runDesktopComposeUiTest(1140, 900) {
                setContent { App(other.models, other.desktop, dir) }
                waitUntil(timeoutMillis = 8_000) { other.models.shell.state.value != null }
                other.desktop.profiles = file
                other.models.navigator.open(Destination.PROFILES)
                waitFor(hasText("No profiles yet"))
                click("Import")
                type("Password of the file", "wrong password")
                click("Open")
                waitFor(hasText("This password doesn't open the file.", substring = true))
                onNode(hasContentDescription("Password of the file") and hasSetTextAction()).performTextClearance()
                type("Password of the file", "three green apples")
                click("Open")
                waitFor(hasText("2 of 2 selected"))
                click("Import 2 profiles")
                waitUntil(timeoutMillis = 8_000) { profiles(other).size == 2 }
                val saved = profiles(other)
                assertEquals(setOf("Office", "Jump host"), saved.map { it.name }.toSet())
                assertEquals(setOf("pw"), other.vault.data.values.toSet())
                assertEquals(saved.map { it.id }.toSet(), other.vault.data.keys.map { it.first }.toSet())
                waitUntil(timeoutMillis = 8_000) { other.models.transfer.state.value == null }

                // A second time, nothing is selected, because everything is there.
                click("Import")
                type("Password of the file", "three green apples")
                click("Open")
                waitFor(hasText("0 of 2 selected"))
                assertEquals(2, onAllNodes(hasText("Already here", substring = true)).fetchSemanticsNodes().size)
                click("Office")
                click("Import 1 profile")
                waitUntil(timeoutMillis = 8_000) { profiles(other).any { it.name == "Office (2)" } }
            }
        }
        Files.walk(dir).filter(Files::isRegularFile).forEach { assertFalse("three green apples" in Files.readString(it, Charsets.ISO_8859_1), "$it") }
    }

    @Test
    fun `every page opens`() = app { app ->
        Destination.entries.forEach { page ->
            app.models.navigator.open(page)
            waitFor(hasText(page.title))
            waitForIdle()
        }
        onAllNodes(isRoot()).onFirst().assertExists()
        app.models.navigator.open(Destination.DIAGNOSTICS)
        waitFor(hasText("Copy report") and hasClickAction())
        waitUntil(timeoutMillis = 5_000) { app.models.diagnostics.state.value.database != null }
        click("Copy report")
        waitUntil(timeoutMillis = 5_000) { app.desktop.copied != null }
        val report = app.desktop.copied!!
        assertTrue("NetworkManager" in report)
        assertTrue("System VPNs: 1" in report)
        listOf("Head office", "192.0.2", "wlan0").forEach { assertFalse(it in report, it) }
        assertFalse(dir.toString() in report || Regex("\\b${Regex.escape(System.getProperty("user.name"))}\\b") in report)
    }

    @Test
    fun `the about page names the developer and opens the portfolio`() = app { app ->
        val address = "https://isheikh03.github.io"
        app.models.navigator.open(Destination.ABOUT)
        waitFor(hasText("Ibrahim Sheikh"))
        waitFor(hasText(address))
        click("Open portfolio")
        waitUntil(timeoutMillis = 5_000) { app.desktop.opened == address }
        app.desktop.hasBrowser = false
        click("Open portfolio")
        waitFor(hasText("No browser could be opened. The link was copied instead."))
        assertEquals(address, app.desktop.copied)
    }

    @Test
    fun `the guide leads from a product name to the filled-in form`() = app(engine = ScriptedEngine().apply { installed = false }) { app ->
        app.models.navigator.open(Destination.GUIDE)
        type("Search the guides", "no such thing")
        waitFor(hasText("No guide for \"no such thing\""))
        click("Show all guides")
        type("Search the guides", "fortigate")
        click("FortiClient (Fortinet FortiGate)")
        waitFor(hasText("What you need"))
        waitFor(hasText("Company VPN support is not installed"))
        onAllNodes(hasContentDescription("Copy the command for Ubuntu, Debian")).onFirst().performScrollTo().performClick()
        assertEquals("sudo apt install network-manager-openconnect", app.desktop.copied)
        onNode(hasText("Set up Fortinet SSL VPN") and hasClickAction()).performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { app.models.navigator.current.value == Destination.ADD }
        type("Name", "Office")
        assertEquals(WizardStep.CONFIGURE, app.models.addVpn.state.value.step)
        assertEquals(VpnProtocol.FORTINET, app.models.addVpn.state.value.protocol)
        // And back from the form to its guide, which doesn't lose what was entered.
        click("Guide")
        waitFor(hasText("What you need"))
        click("All guides")
        waitFor(hasText("Search the guides"))
        app.models.navigator.open(Destination.ADD)
        assertEquals("Office", app.models.addVpn.state.value.name)
    }

    @Test
    fun `network options are checked, saved and shown`() = app { app ->
        app.models.navigator.open(Destination.ADD)
        click("IKEv2")
        type("Name", "Office")
        type("Server address", "vpn.example.com")
        click("Show options")
        type("Keep outside the VPN", "10.5.0.0/99")
        click("Use my normal connection")
        click("Block the internet")
        click("Continue")
        assertEquals(WizardStep.CONFIGURE, app.models.addVpn.state.value.step)
        onNode(hasContentDescription("Keep outside the VPN") and hasSetTextAction()).performTextClearance()
        type("Keep outside the VPN", "10.5.0.0/16")
        click("Continue")
        type("Username", "sam")
        click("Continue")
        click("Save profile")
        waitFor(hasText("\"Office\" is saved"))
        val network = profiles(app).single().network
        assertTrue(network.killSwitch && network.blockIpv6)
        assertEquals(listOf("10.5.0.0/16"), network.exclude)
        click("View profile")
        waitFor(hasText("Block the internet"))
        click("Edit")
        waitFor(hasText("Changed: kill switch, networks outside the VPN"))
    }

    @Test
    fun `a block can be ended on the dashboard`() = app { app ->
        seed(app)
        app.killSwitch.blocking.value = true
        waitFor(hasText("The kill switch is blocking your internet"))
        click("Unblock internet")
        waitUntil(timeoutMillis = 5_000) { !app.killSwitch.blocking.value }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("The kill switch is blocking your internet")).fetchSemanticsNodes().isEmpty() }
    }
}
