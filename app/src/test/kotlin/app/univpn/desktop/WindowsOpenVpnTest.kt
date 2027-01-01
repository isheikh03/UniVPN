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
import app.univpn.engine.windowsclients.OpenVpnForWindows
import app.univpn.engine.windowsclients.OpenVpnService
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.NetworkDevice
import app.univpn.platform.windows.Adapter
import app.univpn.platform.windows.Adapters
import app.univpn.platform.windows.ChildProcesses
import app.univpn.platform.windows.WindowsPlatformProbe
import app.univpn.platform.windows.WindowsRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.net.DatagramSocket
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Instant
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Whole sessions through the service of the installed official OpenVPN, against a second OpenVPN on the same computer.
 * With `adapter`, the client uses a real network adapter. With `none` it gets by without one, for Wine.
 */
@EnabledOnOs(OS.WINDOWS)
@EnabledIfEnvironmentVariable(named = "UNIVPN_OPENVPN_WINDOWS", matches = "adapter|none")
class WindowsOpenVpnTest {
    @TempDir
    lateinit var dir: Path
    private val real = System.getenv("UNIVPN_OPENVPN_WINDOWS") == "adapter"
    private val port = DatagramSocket(0).use { it.localPort }
    private lateinit var server: Process
    private lateinit var authority: String

    private fun keytool(vararg options: String) = assertEquals(
        0, ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), *options, "-storetype", "PKCS12", "-keystore", "${dir.resolve("server.p12")}", "-storepass", "changeit", "-alias", "server")
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(),
    )

    @BeforeTest
    fun start() {
        keytool("-genkeypair", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=server", "-validity", "2", "-ext", "ku=digitalSignature,keyCertSign", "-ext", "bc=ca:true", "-ext", "eku=serverAuth,clientAuth")
        keytool("-exportcert", "-rfc", "-file", "${dir.resolve("ca.crt")}")
        authority = Files.readString(dir.resolve("ca.crt"))
        Files.writeString(dir.resolve("p"), "changeit\n")
        Files.writeString(dir.resolve("check.bat"), "@findstr /c:\"tester\" %1 >nul || exit /b 0\r\n@findstr /c:\"right password\" %1 >nul\r\n")
        val config = Files.writeString(dir.resolve("server.conf"), """
            mode server
            tls-server
            dev null
            proto udp4
            local 127.0.0.1
            port $port
            pkcs12 server.p12
            askpass p
            dh none
            verify-client-cert none
            script-security 2
            auth-user-pass-verify "C:\\\\Windows\\\\System32\\\\cmd.exe /c check.bat" via-file
            auth-user-pass-optional
            duplicate-cn
            ifconfig 10.213.88.1 255.255.255.0
            ifconfig-noexec
            route-noexec
            topology subnet
            push "topology subnet"
            push "ifconfig 10.213.88.2 255.255.255.0"
            push "route-gateway 10.213.88.1"
            push "route 10.213.89.0 255.255.255.0"
            keepalive 1 5
        """.trimIndent())
        val log = dir.resolve("server.log")
        server = ProcessBuilder(assertNotNull(WindowsRegistry.COMPUTER.text("SOFTWARE\\OpenVPN", "exe_path")), "--config", "$config")
            .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        ChildProcesses.adopt(server)
        repeat(200) { if ("Initialization Sequence Completed" !in Files.readString(log)) Thread.sleep(50) }
        assertTrue(server.isAlive, Files.readString(log))
    }

    @AfterTest
    fun stop() {
        server.destroyForcibly().waitFor()
        assertFalse(Files.exists(dir.resolve("openvpn.session")), "OpenVPN must be gone")
    }

    private val engine by lazy {
        OpenVpnForWindows(OpenVpnService(), dir, WindowsPlatformProbe()) {
            if (real) Adapters.read() else listOf(Adapter(NetworkDevice("none", DeviceKind.TUNNEL, DeviceState.CONNECTED, listOf("10.213.88.2/24")), emptyList(), null, 1))
        }
    }

    /** The server above offers one network and doesn't ask for the internet. This is the official OpenVPN for Windows with UniVPN's usual settings. */
    @Test
    fun `a server with only its own networks leaves the internet alone`() = runBlocking {
        val events = mutableListOf<EngineEvent>()
        engine.connect(profile().copy(options = emptyMap()), Password()).onEach { events += it }.first { it is EngineEvent.Traffic || it is EngineEvent.Ended }
        assertIs<EngineEvent.Traffic>(events.last(), "$events")
        assertFalse(events.filterIsInstance<EngineEvent.Connected>().single().tunnel.carriesInternet)
        assertTrue(events.any { it is EngineEvent.Note && "Everything else uses your normal connection" in it.message }, "$events")
    }

    private fun profile(more: String = "") = VpnProfile(
        ProfileId.new(), "Office", VpnProtocol.OPENVPN, null, "tester", null, false, false, mapOf(FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY),
        "client\n${if (real) "dev tun" else "dev null\nroute-noexec\nifconfig-noexec"}\nproto udp4\nremote 127.0.0.1 $port\nnobind\nauth-user-pass\n$more\n<ca>\n$authority\n</ca>",
        setOf(SecretName.PASSWORD), Instant.EPOCH, Instant.EPOCH, null,
    )

    /** As from AWS: signs in with a certificate and a key only. */
    private fun certificateProfile() = profile("cipher AES-256-GCM\nremote-cert-tls server\nverify-x509-name server name\nreneg-sec 0\n<cert>\n$authority\n</cert>").let {
        it.copy(username = null, config = it.config!!.replace("auth-user-pass\n", ""), secrets = setOf(SecretName.openVpn("key")))
    }

    private fun key(): String {
        val store = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(dir.resolve("server.p12")).use { load(it, "changeit".toCharArray()) } }
        return "-----BEGIN PRIVATE KEY-----\n${Base64.getMimeEncoder().encodeToString(store.getKey("server", "changeit".toCharArray()).encoded)}\n-----END PRIVATE KEY-----\n"
    }

    private class Password(private val password: String = "right password") : CredentialSource {
        override val rejected = false
        override suspend fun stored(name: SecretName) = SecretValue.of(password)
        override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? = null
    }

    @Test
    fun `connects through the service and disconnects`() = runBlocking {
        assertIs<EngineAvailability.Available>(engine.checkAvailability())
        repeat(2) {
            val events = mutableListOf<EngineEvent>()
            engine.connect(profile(), Password()).onEach { events += it }.first { it is EngineEvent.Traffic || it is EngineEvent.Ended }
            assertIs<EngineEvent.Traffic>(events.last(), "$events")
            assertTrue(events.any { it is EngineEvent.Connected })
            if (real) assertFalse(Adapters.read().any { "10.213.88.2/24" in it.device.addresses && it.device.state == DeviceState.CONNECTED }, "The address must be gone")
        }
    }

    @Test
    fun `signs in with a certificate and its key`() = runBlocking<Unit> {
        val events = mutableListOf<EngineEvent>()
        engine.connect(certificateProfile(), Password(key())).onEach { events += it }.first { it is EngineEvent.Traffic || it is EngineEvent.Ended }
        assertIs<EngineEvent.Traffic>(events.last(), "$events")
    }

    /** Java is refused here on an ordinary account, and took a running OpenVPN for one that had ended. */
    @Test
    fun `sees that OpenVPN runs, and can end it`() {
        val input = "client\ndev null\nproto udp4\nremote 127.0.0.1 $port\nmanagement 127.0.0.1 ${ServerSocket(0).use { it.localPort }}\nmanagement-hold\nauth-user-pass\n<ca>\n$authority\n</ca>\n"
        val service = OpenVpnService()
        service.start(dir, listOf("--config", "stdin"), input).use { running ->
            Thread.sleep(1_000)
            assertTrue(running.isAlive)
            assertNotEquals(0, running.started)
            assertFalse(service.end(running.pid, running.started + 1), "This is another process")
            assertTrue(running.isAlive)
            assertTrue(service.end(running.pid, running.started))
            repeat(50) { if (running.isAlive) Thread.sleep(100) }
            assertFalse(running.isAlive)
        }
    }

    @Test
    fun `a wrong password is refused`() = runBlocking {
        assertEquals(EndReason.AUTHENTICATION, assertIs<EngineEvent.Ended>(engine.connect(profile(), Password("wrong")).toList().last()).reason)
    }

    @Test
    fun `notices that the server is gone`() = runBlocking {
        val events = engine.connect(profile(), Password()).onEach { if (it is EngineEvent.Connected) server.destroyForcibly() }.toList()
        assertEquals(EndReason.LOST, assertIs<EngineEvent.Ended>(events.last()).reason, "$events")
    }

    @Test
    fun `a file that OpenVPN refuses is explained`() = runBlocking {
        val end = assertIs<EngineEvent.Ended>(engine.connect(profile("proto nonsense"), Password()).toList().last())
        assertEquals(EndReason.CONFIGURATION, end.reason, end.message)
    }
}
