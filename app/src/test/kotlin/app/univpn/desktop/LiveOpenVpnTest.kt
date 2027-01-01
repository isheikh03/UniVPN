package app.univpn.desktop

import app.univpn.domain.ConnectionOutcome
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import app.univpn.domain.FieldKeys
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.engine.networkmanager.OpenVpnEngine
import app.univpn.platform.linux.LinuxPlatformProbe
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Connects this computer to a throwaway OpenVPN server in Docker, through the real NetworkManager.
 * Off by default; see docs/BUILD_AND_RUN.md. Only the test network 10.213.77.0/24 is routed.
 */
@EnabledIfEnvironmentVariable(named = "UNIVPN_LIVE_TESTS", matches = "1")
class LiveOpenVpnTest {
    @TempDir
    lateinit var dir: Path
    private lateinit var live: LiveApp

    @BeforeTest
    fun start() {
        live = LiveApp(dir, server.out, "10.213.77.", OpenVpnEngine(LinuxPlatformProbe(), through = "docker0"))
    }

    @AfterTest
    fun stop() = live.close()

    private fun profile(file: String, user: String? = null, password: String? = null, passphrase: String? = null) = live.profile(
        file, mapOf(FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY) + listOfNotNull(user?.let { FieldKeys.USERNAME to it }),
        listOfNotNull(password?.let { SecretName.PASSWORD to it }, passphrase?.let { SecretName.KEY_PASSPHRASE to it }).toMap(),
    )

    private fun ping() = live.ping("10.213.77.1")

    @Test
    fun `certificate sign-in carries traffic and leaves nothing behind`() {
        val before = run("ip", "route")
        live.connect(profile("certificate.ovpn"))
        val connected = live.await<ConnectionState.Connected>()
        assertTrue(connected.tunnel.addresses.any { it.startsWith("10.213.77.") }, "$connected")
        assertFalse(connected.tunnel.carriesInternet)
        assertTrue(ping(), "The server must answer through the tunnel")
        runBlocking { withTimeout(5.seconds) { live.connections.state.first { it is ConnectionState.Connected && (it.stats?.receivedBytes ?: 0) >= 168 } } }
        assertTrue(live.leftovers().none { "/session" in it }, "Key files are deleted once connected: ${live.leftovers()}")
        live.disconnect()
        assertEquals(before, run("ip", "route"))
        val entry = live.history().single()
        assertEquals(ConnectionOutcome.COMPLETED, entry.outcome)
        assertTrue(entry.receivedBytes >= 168)
    }

    @Test
    fun `a locked key, a password, and both`() {
        live.connect(profile("locked-key.ovpn", passphrase = "key-secret"))
        live.await<ConnectionState.Connected>()
        live.disconnect()
        live.connect(profile("password.ovpn", "tester", "right-password"))
        live.await<ConnectionState.Connected>()
        live.disconnect()
        live.connect(profile("both.ovpn", "tester", "right-password"))
        live.await<ConnectionState.Connected>()
    }

    @Test
    fun `a wrong password is asked again and the right one can be saved`() {
        val id = profile("password.ovpn", "tester", "wrong")
        live.connect(id)
        val prompt = live.await<ConnectionState.NeedsInput>().prompt
        assertTrue(prompt.rejected)
        assertEquals(listOf(SecretName.PASSWORD), prompt.fields.map { it.name })
        live.connections.answer(mapOf(SecretName.PASSWORD to SecretValue.of("right-password")), remember = true)
        live.await<ConnectionState.Connected>()
        runBlocking { withTimeout(5.seconds) { while (live.app.vault.data[id to SecretName.PASSWORD] != "right-password") delay(50) } }
    }

    @Test
    fun `a static challenge is asked and sent`() {
        live.connect(profile("challenge.ovpn", "mfa", "right-password"))
        val field = live.await<ConnectionState.NeedsInput>().prompt.fields.single()
        assertEquals("Enter your code", field.label)
        live.connections.answer(mapOf(field.name to SecretValue.of("123456")), remember = false)
        live.await<ConnectionState.Connected>()
    }

    @Test
    fun `cancelling during a prompt and during an attempt`() {
        val id = profile("password.ovpn", "tester")
        live.connect(id)
        live.await<ConnectionState.NeedsInput>()
        live.disconnect()
        live.connect(profile("wrong-ca.ovpn", "tester", "right-password")) // Never completes.
        runBlocking { withTimeout(10.seconds) { live.connections.state.first { it.phase == ConnectionPhase.CONNECTING } }; delay(500) }
        live.disconnect()
        assertEquals(listOf(ConnectionOutcome.INTERRUPTED, ConnectionOutcome.INTERRUPTED), live.history().map { it.outcome })
    }

    @Test
    fun `an untrusted server is refused`() {
        live.connect(profile("wrong-ca.ovpn", "tester", "right-password"))
        val failed = live.await<ConnectionState.Failed>(90)
        assertEquals(ConnectionOutcome.FAILED, live.history().single().outcome)
        println("Untrusted server: ${failed.reason}")
    }

    @Test
    fun `a server that disappears is noticed and reconnected`() {
        server.start("EXTRA=keepalive 5 20")
        live.connect(profile("certificate.ovpn"))
        live.await<ConnectionState.Connected>()
        server.docker("pause")
        try {
            val began = System.nanoTime()
            runBlocking {
                withTimeout(200.seconds) {
                    live.connections.state.first { s ->
                        ProcessBuilder("ping", "-c", "1", "-W", "1", "10.213.77.1").start().waitFor(2, TimeUnit.SECONDS)
                        s !is ConnectionState.Connected || s.stats?.responding == false
                    }
                }
            }
            println("Noticed after ${(System.nanoTime() - began) / 1_000_000_000} s: ${live.connections.state.value}")
        } finally {
            server.docker("unpause")
        }
        runBlocking {
            withTimeout(200.seconds) {
                live.connections.state.first { it is ConnectionState.Connected && it.stats?.responding != false && ping() }
            }
        }
    }

    @Test
    fun `a tunnel that OpenVPN restarts by itself is never shown as healthy`() {
        server.start("EXTRA=keepalive 2 6")
        try {
            live.connect(profile("password.ovpn", "tester", "right-password"))
            live.await<ConnectionState.Connected>()
            val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
            val watcher = kotlin.concurrent.thread {
                try {
                    runBlocking {
                        live.connections.state.collect { s ->
                            val text = "${s.phase} responding=${(s as? ConnectionState.Connected)?.stats?.responding}"
                            if (seen.lastOrNull() != text) seen += text
                        }
                    }
                } catch (_: InterruptedException) {
                    // The test is over.
                }
            }
            server.docker("pause")
            Thread.sleep(25_000)
            server.docker("unpause")
            val back = runCatching {
                runBlocking { withTimeout(60.seconds) { live.connections.state.first { it is ConnectionState.Connected && it.stats?.responding != false && ping() } } }
            }
            watcher.interrupt()
            println("States: $seen")
            assertTrue(back.isSuccess, "$seen")
            assertTrue(seen.any { "RECONNECTING" in it || "false" in it }, "$seen")
        } finally {
            server.start()
        }
    }

    @Test
    fun `a crash takes the tunnel down and the next start cleans up`() = live.crash("certificate.ovpn")

    companion object {
        private val server = TestServer("openvpn-test-server", "univpn-live-openvpn") { "Initialization Sequence Completed" in it }

        @JvmStatic
        @BeforeAll
        fun startServer() = server.start()

        @JvmStatic
        @AfterAll
        fun stopServer() = server.stop()
    }
}
