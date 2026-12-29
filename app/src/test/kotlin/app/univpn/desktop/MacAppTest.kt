package app.univpn.desktop

import app.univpn.application.ports.VaultStatus
import app.univpn.platform.NetworkMonitor
import app.univpn.platform.NetworkStatus
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemThemeSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

@EnabledOnOs(OS.MAC)
class MacAppTest : RealAppTest(MacHost, AppPaths::forMac) {
    @Test
    fun `macOS answers every question`() = runBlocking {
        assertIs<VaultStatus.Ready>(vault.status())
        val network = assertIs<NetworkStatus.Available>(koin.get<NetworkMonitor>().status().first()).snapshot
        println(network)
        val primary = assertNotNull(network.primaryDevice, "A computer that runs tests has a network")
        assertEquals(primary.name, koin.get<PlatformProbe>().waysOut().ipv4)
        assertNotNull(koin.get<SystemThemeSource>().prefersDark().first())
        Unit
    }
}
