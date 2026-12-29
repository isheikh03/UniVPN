package app.univpn.desktop

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineEvent
import app.univpn.engine.proxy.ShadowsocksEngine
import app.univpn.engine.proxy.WindowsShadowsocks
import app.univpn.platform.SystemProxy
import app.univpn.platform.windows.ChildProcesses
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The official Shadowsocks programs for Windows, from the folder that the variable names, against each other. */
@EnabledOnOs(OS.WINDOWS)
@EnabledIfEnvironmentVariable(named = "UNIVPN_SHADOWSOCKS_WINDOWS", matches = ".+")
class WindowsShadowsocksTest {
    @TempDir
    lateinit var dir: Path
    private val programs = Path.of(System.getenv("UNIVPN_SHADOWSOCKS_WINDOWS").orEmpty())
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val serverPort = freePort()
    private val localPort = freePort()
    private lateinit var server: Process
    private lateinit var site: HttpServer
    private val clients = CopyOnWriteArrayList<Process>()
    private fun freePort() = ServerSocket(0, 1, loopback).use { it.localPort }

    @BeforeTest
    fun start() {
        site = HttpServer.create(InetSocketAddress(loopback, 0), 0).apply {
            createContext("/") { it.sendResponseHeaders(200, if (it.requestMethod == "HEAD") -1 else 5); if (it.requestMethod != "HEAD") it.responseBody.write("hello".toByteArray()); it.close() }
            start()
        }
        val config = Files.writeString(dir.resolve("server.json"), """{"server":"127.0.0.1","server_port":$serverPort,"method":"chacha20-ietf-poly1305","password":"right \"pass\\word\""}""")
        server = ProcessBuilder("${programs.resolve("ssserver.exe")}", "-c", "$config").redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        ChildProcesses.adopt(server)
    }

    @AfterTest
    fun stop() {
        site.stop(0)
        server.destroyForcibly()
        assertTrue(clients.isNotEmpty() && clients.none(Process::isAlive), "The client must stop with the connection")
        assertTrue(Files.walk(dir).use { files -> files.noneMatch { it.fileName.toString() == "shadowsocks.json" } }, "No settings may stay behind")
    }

    private val engine by lazy { ShadowsocksEngine(NoProxySetting, WindowsShadowsocks(programs, dir, "") { clients += it; ChildProcesses.adopt(it) }) }
    private val profile get() = VpnProfile(
        ProfileId.new(), "Home", VpnProtocol.SHADOWSOCKS, ServerAddress("127.0.0.1", serverPort), null, null, false, false,
        mapOf(FieldKeys.LOCAL_PORT to "$localPort", FieldKeys.SHADOWSOCKS_CIPHER to "chacha20-ietf-poly1305", FieldKeys.SHADOWSOCKS_TEST to "127.0.0.1:${site.address.port}"),
        null, setOf(SecretName.PASSWORD), Instant.EPOCH, Instant.EPOCH, null,
    )

    private class Password(private val text: String) : CredentialSource {
        override val rejected = false
        override suspend fun stored(name: SecretName) = SecretValue.of(text)
        override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? = null
    }

    @Test
    fun `a page arrives through the tunnel`() = runBlocking {
        assertIs<EngineAvailability.Available>(engine.checkAvailability())
        assertEquals(emptyList(), engine.validate(profile))
        val events = mutableListOf<EngineEvent>()
        engine.connect(profile, Password("right \"pass\\word\"")).onEach { events += it }.first { event ->
            if (event is EngineEvent.Connected) {
                val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(loopback, localPort))
                assertEquals("hello", URI("http://127.0.0.1:${site.address.port}/").toURL().openConnection(proxy).getInputStream().use { String(it.readAllBytes()) })
            }
            event is EngineEvent.Connected || event is EngineEvent.Ended
        }
        assertIs<EngineEvent.Connected>(events.last(), "$events")
        Unit
    }

    @Test
    fun `a wrong password is not called connected`() = runBlocking {
        val events = engine.connect(profile, Password("wrong")).toList()
        assertFalse(events.any { it is EngineEvent.Connected })
        assertEquals(EndReason.UNREACHABLE, assertIs<EngineEvent.Ended>(events.last()).reason)
    }
}

/** Tests never touch the setting of the computer they run on. */
private object NoProxySetting : SystemProxy {
    override val unavailableReason = "Not in tests."
    override suspend fun use(port: Int): AutoCloseable = throw UnsupportedOperationException(unavailableReason)
    override suspend fun recover() = Unit
}
