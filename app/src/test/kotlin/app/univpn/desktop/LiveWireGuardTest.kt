package app.univpn.desktop

import app.univpn.domain.ConnectionOutcome
import app.univpn.domain.ConnectionState
import app.univpn.engine.networkmanager.WireGuardEngine
import app.univpn.platform.linux.LinuxPlatformProbe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Like [LiveOpenVpnTest], with a WireGuard server. Only the test networks 10.213.78.0/24 and fd77:78::/64 are routed. */
@EnabledIfEnvironmentVariable(named = "UNIVPN_LIVE_TESTS", matches = "1")
class LiveWireGuardTest {
    @TempDir
    lateinit var dir: Path
    private lateinit var live: LiveApp

    @BeforeTest
    fun start() {
        live = LiveApp(dir, server.out, "10.213.78.", WireGuardEngine(LinuxPlatformProbe()))
    }

    @AfterTest
    fun stop() = live.close()

    @Test
    fun `carries IPv4 and IPv6 and leaves nothing behind`() {
        val before = run("ip", "route") + run("ip", "-6", "route") + run("resolvectl", "dns")
        live.connect(live.profile("good.conf"))
        val connected = live.await<ConnectionState.Connected>()
        assertEquals(listOf("10.213.78.2", "fd77:78::2"), connected.tunnel.addresses)
        assertFalse(connected.tunnel.carriesInternet)
        assertTrue(live.ping("10.213.78.1"))
        assertTrue(live.ping("fd77:78::1"))
        live.disconnect()
        assertEquals(before, run("ip", "route") + run("ip", "-6", "route") + run("resolvectl", "dns"))
        assertEquals(ConnectionOutcome.COMPLETED, live.history().single().outcome)
    }

    @Test
    fun `a server with other keys is never shown as connected`() {
        live.connect(live.profile("wrong-key.conf"))
        val seen = runBlocking {
            withTimeout(40.seconds) {
                live.connections.state.first { it is ConnectionState.Connected || it is ConnectionState.Failed }
            }
        }
        println("Wrong key: $seen")
        assertTrue(seen is ConnectionState.Failed)
    }

    @Test
    fun `silence from the server is noticed, upkeep alone is not`() {
        live.connect(live.profile("keepalive.conf"))
        live.await<ConnectionState.Connected>()
        Thread.sleep(30_000)
        assertTrue((live.connections.state.value as ConnectionState.Connected).stats?.responding == true, "An idle tunnel is fine")
        // Pausing the container would not do: WireGuard runs in the kernel and would go on answering.
        server.inside("ip", "link", "set", "wg0", "down")
        try {
            awaitResponding(false)
        } finally {
            server.inside("ip", "link", "set", "wg0", "up")
            // Linux drops IPv6 addresses when an interface goes down.
            server.inside("ip", "addr", "replace", "fd77:78::1/64", "dev", "wg0")
        }
        awaitResponding(true)
    }

    @Test
    fun `a crash takes the tunnel down`() = live.crash("good.conf")

    private fun awaitResponding(expected: Boolean) = runBlocking {
        withTimeout(60.seconds) {
            live.connections.state.first {
                live.ping("10.213.78.1", count = 1)
                (it as? ConnectionState.Connected)?.stats?.responding == expected
            }
        }
    }

    companion object {
        private val server = TestServer("wireguard-test-server", "univpn-live-wireguard")

        @JvmStatic
        @BeforeAll
        fun startServer() = server.start()

        @JvmStatic
        @AfterAll
        fun stopServer() = server.stop()
    }
}
