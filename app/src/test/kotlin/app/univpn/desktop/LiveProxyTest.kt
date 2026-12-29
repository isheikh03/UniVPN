package app.univpn.desktop

import app.univpn.domain.ConnectionState
import app.univpn.domain.FieldKeys
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProtocol
import app.univpn.engine.proxy.ProxyEngine
import app.univpn.engine.proxy.LinuxShadowsocks
import app.univpn.engine.proxy.ShadowsocksEngine
import app.univpn.engine.proxy.SshEngine
import app.univpn.platform.SystemProxy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * SSH, proxies and Shadowsocks with real servers in a container. The website used for testing exists only
 * inside it, so a page that arrives went through the tunnel. No system setting is changed.
 */
@EnabledIfEnvironmentVariable(named = "UNIVPN_LIVE_TESTS", matches = "1")
class LiveProxyTest {
    @TempDir
    lateinit var dir: Path
    private lateinit var live: LiveApp
    private val port = ServerSocket(0).use { it.localPort }
    private val host get() = read("address")

    private object NoSystemProxy : SystemProxy {
        override val unavailableReason = "Not used in tests."
        override suspend fun use(port: Int) = error("Not used")
        override suspend fun recover() = Unit
    }

    @BeforeTest
    fun start() {
        live = LiveApp(
            dir, server.out, "10.213.79.", SshEngine(NoSystemProxy, dir.resolve("known_hosts"), emptyList()), ProxyEngine(NoSystemProxy),
            ShadowsocksEngine(NoSystemProxy, LinuxShadowsocks(listOf(System.getenv("UNIVPN_SHADOWSOCKS_CLIENT")?.let(Path::of) ?: server.out.resolve("bin")))),
        )
    }

    @AfterTest
    fun stop() {
        live.close()
        assertNotEquals(0, curl("socks5h").first, "The local port must be closed")
    }

    private fun read(file: String) = Files.readString(server.out.resolve(file)).trim()
    private fun profile(protocol: VpnProtocol, serverPort: Int, vararg values: Pair<String, String>, secrets: Map<SecretName, String> = emptyMap()) = live.profile(
        protocol, mapOf(FieldKeys.HOST to host, FieldKeys.PORT to "$serverPort", FieldKeys.LOCAL_PORT to "$port") + values, secrets,
    )

    private fun curl(scheme: String, vararg options: String, path: String = "index.html"): Pair<Int, String> {
        val process = ProcessBuilder("curl", "-s", "-m", "20", "-x", "$scheme://127.0.0.1:$port", *options, "http://127.0.0.1:8000/$path").redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        return process.waitFor() to text.trim()
    }

    private fun works() = listOf(curl("socks5h"), curl("http"), curl("http", "-p")).forEach { assertEquals(0 to "inside the container", it) }

    private fun failure(): String = live.await<ConnectionState.Failed>().reason.also(::println)
    private fun answer(vararg values: Pair<SecretName, String>, remember: Boolean = false) =
        live.connections.answer(values.associate { it.first to SecretValue.of(it.second) }, remember)

    private fun ssh(user: String, vararg secrets: Pair<SecretName, String>) =
        profile(VpnProtocol.SSH, 22, FieldKeys.USERNAME to user, secrets = secrets.toMap())

    /** The first contact shows the fingerprint. */
    private fun trust() {
        val prompt = live.await<ConnectionState.NeedsInput>().prompt
        assertEquals("Trust and connect", prompt.accept)
        assertTrue(read("fingerprint") in prompt.message.orEmpty(), prompt.message)
        answer()
    }

    private fun awaitConnected() = live.await<ConnectionState.Connected>().also { assertEquals("127.0.0.1:$port", it.tunnel.proxy?.address) }

    @Test
    fun `ssh with a password asks about a new server once`() {
        val id = ssh("alice", SecretName.PASSWORD to "right password")
        live.connect(id)
        trust()
        awaitConnected()
        works()
        live.disconnect()
        live.connect(id)
        awaitConnected()
        live.disconnect()
    }

    @Test
    fun `ssh with every kind of key`() {
        live.connect(ssh("kate", SecretName.PRIVATE_KEY to read("plain")))
        trust()
        awaitConnected()
        live.disconnect()
        for (file in listOf("pem", "plain.ppk")) {
            live.connect(ssh("kate", SecretName.PRIVATE_KEY to read(file)))
            awaitConnected()
            live.disconnect()
        }
        for (file in listOf("locked", "lockedpem", "locked.ppk", "locked2.ppk")) {
            live.connect(ssh("kate", SecretName.PRIVATE_KEY to read(file)))
            assertEquals(SecretName.KEY_PASSPHRASE, live.await<ConnectionState.NeedsInput>().prompt.fields.single().name, file)
            answer(SecretName.KEY_PASSPHRASE to "wrong")
            runBlocking { withTimeout(20.seconds) { live.connections.state.first { "doesn't open" in (it as? ConnectionState.NeedsInput)?.prompt?.message.orEmpty() } } }
            answer(SecretName.KEY_PASSPHRASE to "open sesame")
            awaitConnected()
            works()
            live.disconnect()
        }
    }

    @Test
    fun `ssh asks for a one-time code`() {
        live.connect(ssh("carl", SecretName.PASSWORD to "right password"))
        trust()
        val field = runBlocking {
            withTimeout(20.seconds) { live.connections.state.first { (it as? ConnectionState.NeedsInput)?.prompt?.fields?.isNotEmpty() == true } as ConnectionState.NeedsInput }
        }.prompt.fields.single()
        println("Asked for: ${field.label}")
        assertTrue(field.oneTime)
        answer(field.name to "755224")
        awaitConnected()
        works()
    }

    @Test
    fun `ssh refusals are explained`() {
        live.connect(ssh("nora", SecretName.PASSWORD to "right password"))
        trust()
        assertTrue("doesn't allow tunnels" in failure())

        live.connect(ssh("alice", SecretName.PASSWORD to "wrong"))
        assertTrue(live.await<ConnectionState.NeedsInput>().prompt.rejected)
        answer(SecretName.PASSWORD to "right password", remember = true)
        awaitConnected()
        live.disconnect()

        // Another server at the same address.
        val known = dir.resolve("known_hosts")
        val other = run("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", dir.resolve("other").toString()).let { Files.readString(dir.resolve("other.pub")).split(' ')[1] }
        Files.writeString(known, "$host ssh-ed25519 $other\n")
        live.connect(ssh("alice", SecretName.PASSWORD to "right password"))
        assertTrue("has changed" in failure())
    }

    @Test
    fun `a stalled download does not hold up others, and a lost ssh server is noticed`() {
        live.connect(ssh("alice", SecretName.PASSWORD to "right password"))
        trust()
        awaitConnected()
        val stalled = ProcessBuilder("curl", "-s", "--limit-rate", "1k", "-x", "socks5h://127.0.0.1:$port", "-o", "/dev/null", "http://127.0.0.1:8000/large").start()
        try {
            Thread.sleep(1_500)
            works()
            assertEquals(0, curl("socks5h", "-o", "/dev/null", path = "large").first)
        } finally {
            stalled.destroy()
        }
        assertTrue(runBlocking { live.connections.state.first { ((it as? ConnectionState.Connected)?.stats?.receivedBytes ?: 0) > 20_000_000 } } is ConnectionState.Connected)
        server.docker("pause")
        try {
            val started = System.nanoTime()
            runBlocking { withTimeout(60.seconds) { live.connections.state.first { it !is ConnectionState.Connected } } }
            println("Noticed after ${(System.nanoTime() - started) / 1_000_000_000} s")
        } finally {
            server.docker("unpause")
        }
        awaitConnected()
        works()
    }

    @Test
    fun `socks5 with and without a login`() {
        live.connect(profile(VpnProtocol.SOCKS5, 1080))
        awaitConnected()
        works()
        live.disconnect()
        live.connect(profile(VpnProtocol.SOCKS5, 1081, FieldKeys.USERNAME to "alice"))
        assertFalse(live.await<ConnectionState.NeedsInput>().prompt.rejected)
        answer(SecretName.PASSWORD to "wrong")
        runBlocking { withTimeout(20.seconds) { live.connections.state.first { (it as? ConnectionState.NeedsInput)?.prompt?.rejected == true } } }
        answer(SecretName.PASSWORD to "right password")
        awaitConnected()
        works()
        live.disconnect()
        live.connect(profile(VpnProtocol.SOCKS5, 1081))
        assertTrue("needs a username" in failure())
        live.connect(profile(VpnProtocol.SOCKS5, 22))
        assertTrue("SOCKS5" in failure())
    }

    @Test
    fun `http and https proxies`() {
        live.connect(profile(VpnProtocol.HTTP_PROXY, 8888))
        awaitConnected()
        works()
        live.disconnect()
        val login = arrayOf(FieldKeys.USERNAME to "alice")
        val password = mapOf(SecretName.PASSWORD to "right")
        live.connect(profile(VpnProtocol.HTTP_PROXY, 8889, *login, secrets = password))
        awaitConnected()
        works()
        live.disconnect()
        live.connect(profile(VpnProtocol.HTTPS_PROXY, 8443, *login, FieldKeys.CA_CERTIFICATE to read("ca.pem"), secrets = password))
        awaitConnected()
        works()
        live.disconnect()
        live.connect(profile(VpnProtocol.HTTPS_PROXY, 8443, *login, secrets = password))
        assertTrue("certificate isn't trusted" in failure())
        live.connect(profile(VpnProtocol.HTTP_PROXY, 8889))
        assertTrue("needs a username" in failure())
        live.connect(profile(VpnProtocol.HTTP_PROXY, 8887))
        assertTrue("refused the connection" in failure())
    }

    @Test
    fun `shadowsocks is confirmed by a real answer`() {
        fun shadowsocks(serverPort: Int, cipher: String, password: String) = profile(
            VpnProtocol.SHADOWSOCKS, serverPort, FieldKeys.SHADOWSOCKS_CIPHER to cipher, FieldKeys.SHADOWSOCKS_TEST to "127.0.0.1:8000",
            secrets = mapOf(SecretName.PASSWORD to password),
        )
        val classicOnly = System.getenv("UNIVPN_SHADOWSOCKS_CLIENT") != null
        for (id in listOf(shadowsocks(8388, "chacha20-ietf-poly1305", "right \"password\""), shadowsocks(8389, "2022-blake3-aes-256-gcm", read("ss2022.key"))).take(if (classicOnly) 1 else 2)) {
            live.connect(id)
            awaitConnected()
            assertEquals(emptyList(), live.leftovers(), "The file with the password is deleted at once")
            works()
            live.disconnect()
            assertFalse(ProcessHandle.allProcesses().anyMatch { "sslocal.bin" in it.info().commandLine().orElse("") })
        }
        live.connect(shadowsocks(8388, "chacha20-ietf-poly1305", "wrong"))
        assertTrue("Nothing came back" in failure())
    }

    companion object {
        private val server = TestServer("proxy-test-server", "univpn-live-proxy")

        @JvmStatic
        @BeforeAll
        fun startServer() = server.start()

        @JvmStatic
        @AfterAll
        fun stopServer() = server.stop()
    }
}
