package app.univpn.platform.linux

import app.univpn.platform.CheckStatus
import app.univpn.platform.Connectivity
import app.univpn.platform.NetworkStatus
import app.univpn.platform.SystemVpnState
import app.univpn.platform.linux.dbus.NetworkManagerApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.interfaces.ObjectManager
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val ROOT = "/org/freedesktop/NetworkManager"
private const val NM = "org.freedesktop.NetworkManager"

/** Talks real D-Bus to a stand-in NetworkManager on a private bus. The computer's own network is not involved. */
class NetworkManagerMonitorTest {
    @TempDir
    lateinit var dir: Path
    private lateinit var daemon: Process
    private lateinit var address: String
    private val scope = CoroutineScope(Dispatchers.Default)

    @BeforeTest
    fun startBus() {
        val binary = Path.of("/usr/bin/dbus-daemon")
        assumeTrue(Files.isExecutable(binary), "dbus-daemon is not installed")
        address = "unix:path=${dir.resolve("bus")}"
        daemon = ProcessBuilder("$binary", "--session", "--nofork", "--nopidfile", "--address=$address", "--print-address").start()
        checkNotNull(daemon.inputStream.bufferedReader().readLine()) { "The private bus did not start" }
    }

    @AfterTest
    fun stopBus() {
        scope.cancel()
        if (::daemon.isInitialized) daemon.destroy()
    }

    private fun connect(): DBusConnection = DBusConnectionBuilder.forAddress(address).withShared(false).build()

    private class Service(val bus: DBusConnection) : ObjectManager, AutoCloseable {
        @Volatile var connectivity = 4
        @Volatile var vpnActive = false

        override fun getObjectPath() = "/org/freedesktop"
        override fun GetManagedObjects(): Map<DBusPath, Map<String, Map<String, Variant<*>>>> = buildMap {
            put(DBusPath(ROOT), mapOf(NM to mapOf("Version" to Variant("1.54.3"), "Connectivity" to Variant(UInt32(connectivity.toLong())), "PrimaryConnection" to Variant(DBusPath("/")))))
            put(DBusPath("$ROOT/Settings/1"), mapOf("$NM.Settings.Connection" to mapOf("Unsaved" to Variant(false))))
            put(DBusPath("$ROOT/Settings/2"), mapOf("$NM.Settings.Connection" to mapOf("Unsaved" to Variant(false))))
            put(DBusPath("$ROOT/DnsManager"), mapOf("$NM.DnsManager" to mapOf("Mode" to Variant("systemd-resolved"))))
            if (vpnActive) put(
                DBusPath("$ROOT/ActiveConnection/1"),
                mapOf("$NM.Connection.Active" to mapOf("Uuid" to Variant("u1"), "Type" to Variant("vpn"), "Vpn" to Variant(true), "State" to Variant(UInt32(2)))),
            )
        }

        fun start() = apply {
            bus.exportObject("/org/freedesktop", this)
            bus.exportObject(ROOT, object : NetworkManagerApi.Manager {
                override fun getObjectPath() = ROOT
                override fun GetPermissions() = mapOf("$NM.network-control" to "auth")
            })
            // Settings/2 is announced but cannot be read, like another user's connection.
            bus.exportObject("$ROOT/Settings/1", object : NetworkManagerApi.SavedConnection {
                override fun getObjectPath() = "$ROOT/Settings/1"
                override fun GetSettings(): Map<String, Map<String, Variant<*>>> = mapOf(
                    "connection" to mapOf("uuid" to Variant("u1"), "id" to Variant("Office"), "type" to Variant("vpn")),
                    "vpn" to mapOf("service-type" to Variant("$NM.openvpn")),
                )
            })
            bus.requestBusName(NM)
        }

        fun announce(source: String) = bus.sendMessage(Properties.PropertiesChanged(ROOT, source, mapOf("X" to Variant(1)), emptyList()))
        override fun close() = bus.close()
    }

    private fun collect(): Channel<NetworkStatus> {
        val seen = Channel<NetworkStatus>(Channel.UNLIMITED)
        val monitor = NetworkManagerMonitor(::connect, settle = 50.milliseconds, refresh = 5.minutes, retry = 200.milliseconds)
        scope.launch { monitor.status().collect(seen::send) }
        return seen
    }

    private suspend fun Channel<NetworkStatus>.next() = withTimeout(10.seconds) { receive() }
    private suspend fun Channel<NetworkStatus>.snapshot() = (next() as NetworkStatus.Available).snapshot

    @Test
    fun `follows changes reported by signals`() = runBlocking {
        Service(connect()).start().use { service ->
            val seen = collect()
            val first = seen.snapshot()
            assertEquals(Connectivity.FULL, first.connectivity)
            assertEquals(listOf("Office" to SystemVpnState.INACTIVE), first.vpns.map { it.name to it.state })

            service.vpnActive = true
            service.announce(NM)
            assertEquals(SystemVpnState.ACTIVE, seen.snapshot().vpns.single().state)

            // Signal strength updates are ignored, so this change is only seen after the next real signal.
            service.connectivity = 2
            service.announce("$NM.AccessPoint")
            kotlinx.coroutines.delay(400)
            assertEquals(null, seen.tryReceive().getOrNull())
            service.announce("$NM.Device")
            assertEquals(Connectivity.PORTAL, seen.snapshot().connectivity)
        }
    }

    @Test
    fun `recovers when NetworkManager stops and starts again`() = runBlocking {
        val first = Service(connect()).start()
        val seen = collect()
        seen.snapshot()
        first.close()
        assertEquals(NetworkManagerMonitor.NOT_RUNNING, seen.next())
        Service(connect()).start().use { assertEquals(Connectivity.FULL, seen.snapshot().connectivity) }
    }

    @Test
    fun `the system check reports permission, DNS and a stopped service`() = runBlocking {
        val probe = LinuxPlatformProbe(connect = ::connect)
        assertEquals(CheckStatus.MISSING, probe.checks().first { it.id == "network-manager" }.status)
        Service(connect()).start().use {
            val checks = probe.checks().associateBy { it.id }
            assertEquals(CheckStatus.OK, checks["network-manager"]?.status)
            assertEquals(CheckStatus.ATTENTION, checks["permission"]?.status)
            assertEquals(CheckStatus.OK, checks["dns"]?.status)
        }
    }
}
