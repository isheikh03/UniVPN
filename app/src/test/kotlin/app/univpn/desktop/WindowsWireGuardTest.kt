package app.univpn.desktop

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineEvent
import app.univpn.engine.windowsclients.WireGuardForWindows
import app.univpn.engine.windowsclients.WireGuardService
import app.univpn.platform.windows.Adapters
import app.univpn.platform.windows.ServiceState
import app.univpn.platform.windows.Services
import app.univpn.platform.windows.WindowsPlatformProbe
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

/** The installed official WireGuard without a server. Runs as administrator, so nothing asks. */
@EnabledOnOs(OS.WINDOWS)
@EnabledIfEnvironmentVariable(named = "UNIVPN_WIREGUARD_WINDOWS", matches = "driver")
class WindowsWireGuardTest {
    @TempDir
    lateinit var dir: Path
    private val tunnel by lazy { WireGuardService(launcher = null, folder = dir) }
    private val engine by lazy { WireGuardForWindows(tunnel, WindowsPlatformProbe(), Adapters::read) }

    private fun profile(address: String) = VpnProfile(
        ProfileId.new(), "Home", VpnProtocol.WIREGUARD, null, null, null, false, false,
        mapOf(
            FieldKeys.WG_ADDRESS to address, FieldKeys.wgPeer(0, "public-key") to "xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=",
            FieldKeys.wgPeer(0, "endpoint") to "127.0.0.1:9", FieldKeys.wgPeer(0, "allowed-ips") to "10.213.77.0/24",
        ),
        null, setOf(SecretName.WIREGUARD_PRIVATE_KEY), Instant.EPOCH, Instant.EPOCH, null,
    )

    // A key from the manual of WireGuard, so everybody knows it.
    private object Key : CredentialSource {
        override val rejected = false
        override suspend fun stored(name: SecretName) = SecretValue.of("yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk=")
        override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? = null
    }

    private fun ended(address: String = "10.213.77.2/32") = runBlocking { assertIs<EngineEvent.Ended>(engine.connect(profile(address), Key).toList().last()) }

    @AfterTest
    fun stop() {
        assertEquals(ServiceState.STOPPED, tunnel.status()?.state)
        assertFalse(Files.list(dir).use { files -> files.anyMatch { it.fileName.toString().endsWith(".dpapi") } }, "The keys must be gone")
        Services.remove("WireGuardTunnel$" + tunnel.name)
        assertNull(tunnel.status())
    }

    @Test
    fun `WireGuard reads the encrypted settings, and a silent server is not called connected`() {
        assertIs<EngineAvailability.Available>(runBlocking { engine.checkAvailability() })
        assertNull(tunnel.status())
        val end = ended()
        assertEquals(EndReason.UNREACHABLE, end.reason, end.message)
    }

    @Test
    fun `settings that WireGuard refuses are explained`() = assertEquals(EndReason.CONFIGURATION, ended("not an address").reason)
}
