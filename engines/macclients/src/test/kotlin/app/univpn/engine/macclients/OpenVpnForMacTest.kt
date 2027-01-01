package app.univpn.engine.macclients

import app.univpn.domain.SecretName
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import app.univpn.platform.WaysOut
import app.univpn.platform.macos.Link
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.DatagramSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Whole sessions between two real OpenVPN programs, through the helper. They use no network interface, so they need no rights and change nothing. */
@Timeout(90)
class OpenVpnForMacTest {
    @TempDir lateinit var folder: Path
    private val real = (MacTunnels.OPENVPN + listOf(Path.of("/usr/sbin/openvpn"))).firstOrNull(Files::isExecutable)
    private val port = DatagramSocket(0).use { it.localPort }
    private var server: Process? = null
    private val dns = mutableListOf<String>()

    @BeforeEach
    fun `needs the real program`() = assumeTrue(real != null)

    @AfterEach
    fun `nothing keeps running`() { server?.destroyForcibly() }

    private fun script(name: String, text: String): Path = Files.writeString(folder.resolve(name), "#!/bin/sh\n$text\n").also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------")) }

    private fun engine(): OpenVpnForMac {
        // The options that keep it from changing the network are not ones that a profile may use.
        val program = script("openvpn", "exec $real --ifconfig-noexec --route-noexec \"\$@\"")
        val own = Files.createDirectories(folder.resolve("helper"))
        val tunnels = object : Tunnels by MacTunnels(own, null, listOf(program)) {
            override fun dns(device: String, servers: List<String>, domains: List<String>) { dns += "$device $servers $domains" }
        }
        return OpenVpnForMac(MacHelper(null) { line(tunnels) }, FakeProbe(WaysOut("utun5", null)), { listOf(Link("utun5", true, listOf("10.8.0.2/24"))) }, listOf(program))
    }

    private fun serve(): VpnProfile {
        val made = ProcessBuilder(
            "openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", "${folder.resolve("server.key")}", "-out", "${folder.resolve("server.crt")}",
            "-days", "2", "-subj", "/CN=server", "-addext", "keyUsage=digitalSignature,keyCertSign",
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
        assertEquals(0, made)
        script("check.sh", "{ read -r u; read -r p; } < \"\$1\"\n[ \"\$u\" = tester ] && [ \"\$p\" = 'pa\"ss \\word' ]")
        val config = """
            mode server
            tls-server
            dev null
            proto udp4
            local 127.0.0.1
            port $port
            ca server.crt
            cert server.crt
            key server.key
            dh none
            verify-client-cert none
            username-as-common-name
            script-security 2
            auth-user-pass-verify ./check.sh via-file
            topology subnet
            push "topology subnet"
            push "ifconfig 10.8.0.2 255.255.255.0"
            push "route-gateway 10.8.0.1"
            push "redirect-gateway def1"
            push "dhcp-option DNS 10.8.0.1"
            push "dhcp-option DOMAIN corp.example"
            keepalive 1 4
        """.trimIndent()
        val log = folder.resolve("server.log")
        server = ProcessBuilder("$real", "--config", "${Files.writeString(folder.resolve("server.conf"), config)}").directory(folder.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        repeat(100) { if ("Initialization Sequence Completed" !in Files.readString(log)) Thread.sleep(50) }
        return client(Files.readString(folder.resolve("server.crt")))
    }

    private fun client(ca: String, more: String = "") =
        profile(VpnProtocol.OPENVPN, config = "client\ndev null\nproto udp4\nremote 127.0.0.1 $port\nnobind\nauth-user-pass\n$more\n<ca>\n$ca</ca>")

    private fun password(text: String) = Stored(SecretName.PASSWORD to text)
    private fun ended(profile: VpnProfile, credentials: CredentialSource) = runBlocking { assertIs<EngineEvent.Ended>(engine().connect(profile, credentials).toList().last()) }

    @Test
    fun `connects, passes on the name servers and stops when asked`() = runBlocking {
        val profile = serve()
        val events = mutableListOf<EngineEvent>()
        engine().connect(profile, password("pa\"ss \\word")).onEach(events::add).first { it is EngineEvent.Traffic }
        assertEquals(listOf("10.8.0.1"), events.filterIsInstance<EngineEvent.Connected>().single().tunnel.dns)
        assertEquals(listOf("utun5 [10.8.0.1] [, corp.example]"), dns)
        assertTrue(Files.list(folder.resolve("helper")).use { it.toList() }.isEmpty(), "Nothing stays behind")
    }

    @Test
    fun `a wrong password can be typed again`() {
        val end = ended(serve(), password("wrong"))
        assertEquals(EndReason.AUTHENTICATION, end.reason)
        assertTrue(end.canAskAgain)
    }

    @Test
    fun `a file that OpenVPN refuses is explained`() {
        val end = ended(client("CA\n", "proto nonsense"), password("x"))
        assertEquals(EndReason.CONFIGURATION, end.reason, end.message)
    }

    @Test
    fun `an OpenVPN that outlived its helper is ended`() {
        val left = ProcessBuilder("sleep", "60").start()
        val own = Files.createDirectories(folder.resolve("helper"))
        Files.writeString(own.resolve("running"), "${left.pid()} ${left.info().startInstant().get().toEpochMilli()}")
        MacTunnels(own, null)
        assertTrue(!left.isAlive)
        val other = ProcessBuilder("sleep", "60").start()
        Files.writeString(own.resolve("running"), "${other.pid()} 12345")
        MacTunnels(own, null)
        assertTrue(other.isAlive)
        other.destroyForcibly()
    }
}
