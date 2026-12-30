package app.univpn.platform.macos

import app.univpn.platform.CheckStatus
import app.univpn.platform.Connectivity
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.DnsServers
import app.univpn.platform.NetworkStatus
import app.univpn.platform.SystemVpn
import app.univpn.platform.SystemVpnState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class MacPlatformTest {
    private val hardware = mapOf("en0" to "IEEE80211", "en1" to "Ethernet", "bridge0" to "Bridge")
    private val links = listOf(Link("en0", true, listOf("192.0.2.7/24", "2001:db8::7/64")), Link("awdl0", true, emptyList()), Link("utun0", true, emptyList()), Link("bridge0", true, emptyList()))
    private val home = mapOf(
        "State:/Network/Global/IPv4" to mapOf("PrimaryInterface" to "en0", "PrimaryService" to "WIFI", "Router" to "192.0.2.1"),
        "State:/Network/Global/DNS" to mapOf("ServerAddresses" to listOf("192.0.2.1"), "SearchDomains" to listOf("home.example")),
        "State:/Network/Service/WIFI/IPv4" to mapOf("InterfaceName" to "en0", "Router" to "192.0.2.1", "Addresses" to listOf("192.0.2.7")),
        "State:/Network/Service/WIFI/DNS" to mapOf("ServerAddresses" to listOf("192.0.2.1")),
        "Setup:/Network/Service/WIFI" to mapOf("UserDefinedName" to "Wi-Fi"),
        "Setup:/Network/Service/WIFI/Interface" to mapOf("DeviceName" to "en0", "Type" to "Ethernet", "Hardware" to "AirPort"),
        "Setup:/Network/Service/OFFICE" to mapOf("UserDefinedName" to "Office"),
        "Setup:/Network/Service/OFFICE/Interface" to mapOf("Type" to "PPP", "SubType" to "L2TP"),
        "Setup:/Network/Service/MODEM/Interface" to mapOf("Type" to "PPP", "SubType" to "PPPSerial"),
    )

    @Test
    fun `shows the network without the inner workings of macOS`() {
        val seen = MacNetworkMonitor.snapshot(home, links, hardware)
        assertEquals(listOf("en0", "en1"), seen.devices.map { it.name }, "Nothing about AirDrop, idle tunnels and empty bridges")
        assertEquals(DeviceKind.WIFI, seen.primaryDevice?.kind)
        assertEquals(listOf("192.0.2.1"), seen.primaryDevice?.gateways)
        assertEquals(DeviceState.DISCONNECTED, seen.devices.last().state)
        assertEquals(listOf(DnsServers("en0", listOf("192.0.2.1"), listOf("home.example"), fromVpn = false)), seen.dns)
        assertEquals(listOf(SystemVpn("OFFICE", "Office", "L2TP", SystemVpnState.INACTIVE)), seen.vpns)
        assertEquals(emptyList(), seen.foreignTunnels)
        assertEquals(Connectivity.UNKNOWN, seen.connectivity, "UniVPN doesn't claim more than it knows")
    }

    @Test
    fun `tells its VPNs from those of other programs`() {
        val running = home + mapOf(
            "State:/Network/Global/IPv4" to mapOf("PrimaryInterface" to "ppp0", "PrimaryService" to "OFFICE"),
            "State:/Network/Service/OFFICE/IPv4" to mapOf("InterfaceName" to "ppp0", "Router" to "198.51.100.1"),
        )
        val seen = MacNetworkMonitor.snapshot(running, links + listOf(Link("ppp0", true, listOf("198.51.100.9/24")), Link("utun4", true, listOf("203.0.113.9/32"))), hardware)
        assertEquals(SystemVpnState.ACTIVE, seen.vpns.single().state)
        assertEquals("ppp0", seen.primaryDevice?.name)
        assertEquals(listOf("utun4"), seen.foreignTunnels)
        assertTrue(seen.dns.first().fromVpn)
    }

    @Test
    fun `knows when there is no network`() {
        assertEquals(Connectivity.NONE, MacNetworkMonitor.snapshot(emptyMap(), emptyList(), hardware).connectivity)
        assertEquals(Connectivity.LIMITED, MacNetworkMonitor.snapshot(emptyMap(), links, hardware).connectivity)
    }

    @Test
    fun `looks through the hardware only when it changed, and survives errors`() = runTest {
        var asked = 0
        var round = 0
        val monitor = MacNetworkMonitor(
            { if (++round == 2) throw MacException("Reading", 1002) else home }, { if (round < 4) links else links.drop(1) }, { asked++; hardware }, 1.milliseconds, { null },
        )
        // Something changes in the fourth round and never again, so it doesn't matter how far the monitor is ahead when this stops.
        val seen = monitor.status().take(4).toList()
        assertIs<NetworkStatus.Unavailable>(seen[1])
        assertEquals(seen[0], seen[2])
        assertNotEquals(seen[2], seen[3])
        assertEquals(2, asked)
    }

    @Test
    fun `follows the appearance`() = runTest {
        val styles = ArrayDeque(listOf(null, null, "Dark", null))
        assertEquals(listOf<Boolean?>(false, true, false), MacThemeSource({ styles.removeFirstOrNull() }, 1.milliseconds).prefersDark().take(3).toList())
    }

    // Windows writes the paths of a Mac differently.
    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `starts at sign-in only from a place that stays`(@TempDir home: Path) = runTest {
        val agents = home.resolve("Library/LaunchAgents")
        val autostart = MacAutostart(Path.of("/Applications/A & B/UniVPN.app/Contents/MacOS/UniVPN"), agents)
        assertNull(autostart.unavailableReason)
        assertFalse(autostart.isEnabled())
        autostart.setEnabled(true)
        assertTrue(autostart.isEnabled())
        val texts = DocumentBuilderFactory.newInstance().apply { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            .newDocumentBuilder().parse(Files.list(agents).use { it.toList() }.single().toFile()).getElementsByTagName("string")
        assertEquals(listOf("app.univpn.UniVPN", "/Applications/A & B/UniVPN.app/Contents/MacOS/UniVPN", "--background", "Interactive"), List(texts.length) { texts.item(it).textContent })
        autostart.setEnabled(false)
        assertFalse(autostart.isEnabled())
        listOf(null, "/Volumes/UniVPN/UniVPN.app/Contents/MacOS/UniVPN", "/private/var/folders/x/T/AppTranslocation/1/d/UniVPN.app/Contents/MacOS/UniVPN").forEach {
            assertNotNull(MacAutostart(it?.let(Path::of), agents).unavailableReason, "$it")
        }
    }

    @Test
    fun `an old macOS is pointed out`() = runTest {
        assertEquals(listOf(CheckStatus.ATTENTION, CheckStatus.OK, CheckStatus.OK), listOf("11.7.10", "12.0", "26.1").map { MacPlatformProbe(it).checks().single().status })
    }

    /** With items of its own, which it removes again. */
    @Test
    @EnabledOnOs(OS.MAC)
    fun `keeps secrets in the real Keychain`() {
        val keychain = LoginKeychain("UniVPN test ${UUID.randomUUID()}")
        try {
            assertNull(keychain.read("a/password"))
            assertEquals(emptyList(), keychain.accounts())
            for (text in listOf("x", "", "pässwörd 🔑", "k".repeat(100_000), "short again")) {
                keychain.write("a/password", "UniVPN test", text.toByteArray())
                assertContentEquals(text.toByteArray(), keychain.read("a/password"), "${text.length} characters")
            }
            keychain.write("b/ключ", "UniVPN test", byteArrayOf(1))
            assertEquals(setOf("a/password", "b/ключ"), keychain.accounts().toSet())
        } finally {
            keychain.accounts().forEach(keychain::delete)
        }
        assertEquals(emptyList(), keychain.accounts())
        keychain.delete("a/password")
    }

    @Test
    @EnabledOnOs(OS.MAC)
    fun `reads the real network`() = runTest {
        println("${MacNetwork.tables()}\n${MacNetwork.links()}\n${MacNetwork.hardware()}")
        assertIs<NetworkStatus.Available>(MacNetworkMonitor().status().first())
        assertTrue(MacNetwork.hardware().isNotEmpty())
        assertNotNull(MacThemeSource().prefersDark().first())
        AppNap.prevent()
        assertEquals(CheckStatus.OK, MacPlatformProbe().checks().single().status)
    }
}
