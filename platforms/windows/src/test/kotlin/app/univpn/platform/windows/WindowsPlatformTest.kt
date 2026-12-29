package app.univpn.platform.windows

import app.univpn.platform.CheckStatus
import app.univpn.platform.Connectivity
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.IpRoute
import app.univpn.platform.NetworkDevice
import app.univpn.platform.NetworkStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

internal class MemoryRegistry(val values: MutableMap<String, Any> = mutableMapOf()) : UserRegistry {
    override fun text(key: String, name: String) = values["$key|$name"] as? String
    override fun number(key: String, name: String) = values["$key|$name"] as? Int
    override fun bytes(key: String, name: String) = values["$key|$name"] as? ByteArray
    override fun setText(key: String, name: String, value: String) { values["$key|$name"] = value }
    override fun remove(key: String, name: String) { values.remove("$key|$name") }
}

class WindowsPlatformTest {
    private val run = "Software\\Microsoft\\Windows\\CurrentVersion\\Run|UniVPN"
    private val approved = "Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\StartupApproved\\Run|UniVPN"

    @Test
    fun `starts at sign-in, unless the user turned it off in Task Manager`() = runTest {
        val registry = MemoryRegistry()
        val autostart = WindowsAutostart(Path.of("/Program Files/UniVPN/UniVPN.exe"), registry)
        assertNull(autostart.unavailableReason)
        assertFalse(autostart.isEnabled())
        autostart.setEnabled(true)
        assertTrue(Regex("^\".*Program Files.*UniVPN\\.exe\" --background$").matches(registry.values[run] as String))
        assertTrue(autostart.isEnabled())
        registry.values[approved] = byteArrayOf(3, 0, 0, 0)
        assertFalse(autostart.isEnabled())
        autostart.setEnabled(true)
        assertTrue(autostart.isEnabled(), "Turning it on in UniVPN counts")
        registry.values[approved] = byteArrayOf(2, 0, 0, 0)
        assertTrue(autostart.isEnabled())
        autostart.setEnabled(false)
        assertNull(registry.values[run])
        assertNotNull(WindowsAutostart(null, registry).unavailableReason)
    }

    @Test
    fun `follows the app mode`() = runTest {
        val name = "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize|AppsUseLightTheme"
        val registry = MemoryRegistry()
        assertNull(WindowsThemeSource(registry).prefersDark().first())
        registry.values[name] = 0
        assertEquals(true, WindowsThemeSource(registry).prefersDark().first())
        registry.values[name] = 1
        assertEquals(false, WindowsThemeSource(registry).prefersDark().first())
    }

    @Test
    fun `names the version and warns about an old one`() = runTest {
        val key = "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion|"
        val probe = WindowsPlatformProbe(MemoryRegistry(mutableMapOf("${key}DisplayVersion" to "24H2", "${key}CurrentBuildNumber" to "26100"))) { emptyList() }
        assertEquals("24H2 (build 26100)", probe.platformInfo().osVersion)
        assertEquals(CheckStatus.OK, probe.checks().single().status)
        assertEquals(CheckStatus.ATTENTION, WindowsPlatformProbe(MemoryRegistry(mutableMapOf("${key}CurrentBuildNumber" to "9600"))) { emptyList() }.checks().single().status)
    }

    private fun adapter(name: String, kind: DeviceKind, metric: Long, gateway: String?, up: Boolean = true) = Adapter(
        NetworkDevice(name, kind, if (up) DeviceState.CONNECTED else DeviceState.DISCONNECTED, listOf("192.0.2.$metric/24"), listOfNotNull(gateway)),
        listOf("192.0.2.53"), null, metric,
    )

    @Test
    fun `the adapter with a router and the lowest metric carries the internet`() = runTest {
        val adapters = listOf(
            adapter("Ethernet", DeviceKind.ETHERNET, 5, "192.0.2.1", up = false), adapter("vEthernet", DeviceKind.VIRTUAL, 10, null),
            adapter("Mobile", DeviceKind.MOBILE, 55, "192.0.2.3"), adapter("Wi-Fi", DeviceKind.WIFI, 35, "192.0.2.2"), adapter("Work VPN", DeviceKind.TUNNEL, 3, null),
        )
        var failing = false
        val monitor = WindowsNetworkMonitor({ if (failing) throw WindowsException("Reading", 5) else adapters.also { failing = true } }, { Connectivity.FULL }, 1.milliseconds)
        val (first, second) = monitor.status().take(2).toList()
        val snapshot = assertIs<NetworkStatus.Available>(first).snapshot
        assertEquals("Wi-Fi", snapshot.primaryDevice?.name)
        assertEquals(listOf("Work VPN"), snapshot.foreignTunnels)
        assertTrue(snapshot.dns.single { it.device == "Work VPN" }.fromVpn)
        assertIs<NetworkStatus.Unavailable>(second)
        assertEquals(Connectivity.NONE, WindowsNetworkMonitor.snapshot(emptyList(), Connectivity.FULL).connectivity)
    }

    @Test
    fun `reads the list that Windows gives`() = Arena.ofConfined().use { arena ->
        fun socket(vararg address: Int): MemorySegment = arena.allocate(28, 8).also { s ->
            val v6 = address.size == 16
            s.set(ValueLayout.JAVA_SHORT, 0, if (v6) 23 else 2)
            address.forEachIndexed { i, b -> s.set(ValueLayout.JAVA_BYTE, (if (v6) 8L else 4L) + i, b.toByte()) }
        }
        fun holder(size: Long, socket: MemorySegment, next: MemorySegment = MemorySegment.NULL) = arena.allocate(size, 8).also {
            it.set(ValueLayout.ADDRESS, 8, next)
            it.set(ValueLayout.ADDRESS, 16, socket)
        }
        fun adapter(type: Int, name: String, next: MemorySegment = MemorySegment.NULL) = arena.allocate(448, 8).also {
            it.set(ValueLayout.ADDRESS, 8, next)
            it.set(ValueLayout.ADDRESS, 64, arena.wide("Intel Wi-Fi"))
            it.set(ValueLayout.ADDRESS, 72, arena.wide(name))
            it.set(ValueLayout.JAVA_INT, 100, type)
            it.set(ValueLayout.JAVA_INT, 104, 1)
            it.set(ValueLayout.JAVA_INT, 216, 35)
        }
        val wifi = adapter(71, "WLAN ü", adapter(24, "Loopback"))
        val v6 = holder(64, socket(0x20, 1, 0xd, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)).also { it.set(ValueLayout.JAVA_BYTE, 56, 64) }
        val notYet = holder(64, socket(192, 0, 2, 99), v6).also { it.set(ValueLayout.JAVA_INT, 40, 1) }
        wifi.set(ValueLayout.ADDRESS, 24, holder(64, socket(192, 0, 2, 10), notYet).also { it.set(ValueLayout.JAVA_BYTE, 56, 24) })
        wifi.set(ValueLayout.ADDRESS, 48, holder(32, socket(192, 0, 2, 53)))
        wifi.set(ValueLayout.ADDRESS, 208, holder(32, socket(192, 0, 2, 1)))

        val found = Adapters.parse(wifi).single()
        assertEquals(
            NetworkDevice("WLAN ü", DeviceKind.WIFI, DeviceState.CONNECTED, listOf("192.0.2.10/24", "2001:db8:0:0:0:0:0:1/64"), listOf("192.0.2.1"), listOf(IpRoute("0.0.0.0/0", "192.0.2.1", 35))),
            found.device,
        )
        assertEquals(listOf("192.0.2.53"), found.dns)
    }

    @Test
    fun `tunnels are recognized by type or name`() {
        assertEquals(DeviceKind.TUNNEL, Adapters.kind(53, "WireGuard Tunnel"))
        assertEquals(DeviceKind.TUNNEL, Adapters.kind(6, "TAP-Windows Adapter V9"))
        assertEquals(DeviceKind.TUNNEL, Adapters.kind(23, "WAN Miniport"))
        assertEquals(DeviceKind.VIRTUAL, Adapters.kind(6, "Hyper-V Virtual Ethernet Adapter"))
        assertEquals(DeviceKind.ETHERNET, Adapters.kind(6, "Realtek PCIe GbE"))
    }
}

/** Against Windows itself. The registry is only changed under a name that nothing uses, and cleaned up. */
@EnabledOnOs(OS.WINDOWS)
class RealWindowsTest {
    @Test
    fun `writes and reads the registry`() {
        val key = "Software\\UniVPN-test"
        val registry = WindowsRegistry.USER
        try {
            assertNull(registry.text(key, "value"))
            registry.setText(key, "value", "\"C:\\Program Files\\Ünï\" --background")
            assertEquals("\"C:\\Program Files\\Ünï\" --background", registry.text(key, "value"))
            registry.setText(key, "value", "long ".repeat(500))
            assertEquals("long ".repeat(500), registry.text(key, "value"))
            assertNull(registry.number(key, "value"), "Another kind of value")
        } finally {
            registry.remove(key, "value")
        }
        assertNull(registry.text(key, "value"))
        registry.remove(key, "value")
        assertNotNull(WindowsRegistry.COMPUTER.text("SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion", "CurrentBuildNumber")?.toIntOrNull())
    }

    @Test
    fun `reads the network and the system`() = runTest {
        val adapters = Adapters.read()
        println(adapters)
        println(Adapters.connectivity())
        val probe = WindowsPlatformProbe()
        println(probe.platformInfo())
        println(probe.waysOut())
        assertTrue(adapters.any { it.device.state == DeviceState.CONNECTED && it.device.addresses.isNotEmpty() }, "$adapters")
        assertTrue(adapters.all { it.device.name.isNotBlank() })
        assertIs<NetworkStatus.Available>(WindowsNetworkMonitor().status().first())
        probe.waysOut().ipv4?.let { way -> assertTrue(adapters.any { it.device.name == way }) }
        assertEquals(CheckStatus.OK, probe.checks().single().status)
    }
}

/** Against the VPN client of Windows, with a list of its own in a temporary folder. No server is needed for this. */
@EnabledOnOs(OS.WINDOWS)
class RealWindowsRemoteAccessTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `Windows accepts every kind of entry, dials it and forgets it`() {
        val windows = WindowsRemoteAccess(dir.resolve("connections.pbk"))
        assertEquals(emptyList(), windows.open())
        windows.clear()
        for (kind in RemoteAccessKind.entries) {
            val name = "UniVPN test ü ${kind.name}"
            windows.save(RemoteAccessEntry(name, kind, "127.0.0.1", true, listOf("192.0.2.53", "192.0.2.54")), "shared".toCharArray().takeIf { kind == RemoteAccessKind.L2TP })
            println(Files.readString(dir.resolve("connections.pbk")).lines().filter { line -> listOf("[", "VpnStrategy", "IpDnsAddress", "IpDns2Address", "PhoneNumber=1", "IpPrioritizeRemote", "DataEncryption", "Auth", "CustomAuthKey", "PreferredDevice", "Device=").any { line.startsWith(it) } })
            val steps = LinkedBlockingQueue<DialStep>()
            // Nothing listens there, so this must fail, and say so.
            val connection = try { windows.dial(name, "sam", "wrong".toCharArray(), steps::add) } catch (e: WindowsException) { println("$kind: ${e.code}"); null }
            if (connection != null) {
                val last = generateSequence { steps.poll(20, TimeUnit.SECONDS) }.firstOrNull { it.ended || it.connected }
                println("$kind ended with ${last?.error}: ${last?.let { windows.message(it.error) }}")
                // L2TP can take minutes to give up. Then this stops it while it is still dialing.
                if (last == null) assertEquals(RemoteAccessKind.L2TP, kind) else assertTrue(last.error != 0)
                windows.hangUp(connection)
                assertNull(windows.state(connection))
            }
        }
        assertEquals(emptyList(), windows.open())
        windows.clear()
        assertTrue(Files.notExists(dir.resolve("connections.pbk")))
    }
}
