package app.univpn.engine.windowsclients

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineEvent
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.NetworkDevice
import app.univpn.platform.PlatformInfo
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemCheck
import app.univpn.platform.WaysOut
import app.univpn.platform.windows.Adapter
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
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val OPENVPN: Path = Path.of("/usr/sbin/openvpn")

/** Starts the real OpenVPN as an ordinary process, where Windows has its service. */
private class PlainOpenVpn(private val trusted: Boolean = true) : OpenVpnProgram {
    val started = mutableListOf<Process>()
    var options = emptyList<String>()
    override fun availability() = EngineAvailability.Available(null)
    override fun start(folder: Path, options: List<String>, input: String): RunningOpenVpn {
        this.options = options
        // Linux doesn't know "stdin" as a file name, but this one is the same.
        val process = ProcessBuilder(listOf("$OPENVPN") + options.map { if (it == "stdin") "/dev/stdin" else it }).directory(folder.toFile())
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.use { it.write(input.toByteArray()) }
        started += process
        return object : RunningOpenVpn {
            override val pid = process.pid()
            override val started = startOf(process.toHandle())
            override val isAlive get() = process.isAlive
            override fun kill() { process.destroyForcibly() }
            override fun listensAt(port: Int) = trusted
            override fun close() = Unit
        }
    }
    override fun end(pid: Long, started: Long) = ProcessHandle.of(pid).filter { startOf(it) == started }.map(ProcessHandle::destroyForcibly).orElse(false)
    private fun startOf(process: ProcessHandle) = process.info().startInstant().get().toEpochMilli()
}

private class Typed(private val stored: Map<SecretName, String>, private val typed: String? = null) : CredentialSource {
    val prompts = mutableListOf<CredentialPrompt>()
    override val rejected = false
    override suspend fun stored(name: SecretName) = stored[name]?.let(SecretValue::of)
    override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? {
        prompts += prompt
        return typed?.let { t -> prompt.fields.associate { it.name to SecretValue.of(t) } }
    }
}

/** Whole sessions between two real OpenVPN programs. They use no network adapter, so they need no rights and change nothing. */
@Timeout(90)
class OpenVpnForWindowsTest {
    @TempDir lateinit var folder: Path
    private val port = DatagramSocket(0).use { it.localPort }
    private val program = PlainOpenVpn()
    private var server: Process? = null
    private var ways = WaysOut("OpenVPN", null)
    private val probe = object : PlatformProbe {
        override fun platformInfo() = PlatformInfo("Windows 11", null, "x86-64", null)
        override suspend fun checks() = emptyList<SystemCheck>()
        override suspend fun vpnSupport() = emptyList<SystemCheck>()
        override suspend fun waysOut() = ways
    }

    @BeforeEach
    fun `needs the real program`() = assumeTrue(Files.isExecutable(OPENVPN))

    @AfterEach
    fun `nothing keeps running`() {
        server?.destroyForcibly()
        assertTrue(program.started.none(Process::isAlive))
    }

    private fun engine(program: OpenVpnProgram = this.program) = OpenVpnForWindows(program, folder, probe) {
        listOf(Adapter(NetworkDevice("OpenVPN", DeviceKind.TUNNEL, DeviceState.CONNECTED, listOf("10.8.0.2/24")), listOf("10.8.0.1"), null, 1))
    }

    private fun certificate(name: String): String {
        val files = listOf("$name.key", "$name.crt").map(folder::resolve)
        assertEquals(0, ProcessBuilder("openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", "${files[0]}", "-out", "${files[1]}", "-days", "2", "-subj", "/CN=$name", "-addext", "keyUsage=digitalSignature,keyCertSign").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor())
        return Files.readString(files[1])
    }

    private fun serve(check: String, push: String = "redirect-gateway def1"): VpnProfile {
        val ca = certificate("server")
        val script = Files.writeString(folder.resolve("check.sh"), "#!/bin/sh\n{ read -r u; read -r p; } < \"$1\"\n$check\n")
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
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
            push "$push"
            keepalive 1 4
        """.trimIndent()
        val log = folder.resolve("server.log")
        server = ProcessBuilder("$OPENVPN", "--config", "${Files.writeString(folder.resolve("server.conf"), config)}").directory(folder.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        repeat(100) { if ("Initialization Sequence Completed" !in Files.readString(log)) Thread.sleep(50) }
        return client(ca)
    }

    private fun client(ca: String, more: String = "") = openVpnProfile("client\ndev null\nproto udp4\nremote 127.0.0.1 $port\nnobind\nauth-user-pass\nroute-noexec\nifconfig-noexec\nkeysize 128\n$more\n<ca>\n$ca</ca>")
    private val right = Typed(mapOf(SecretName.PASSWORD to "pa\"ss \\word"))
    private val onlyRight = "[ \"\$u\" = tester ] && [ \"\$p\" = 'pa\"ss \\word' ]"
    private fun ended(profile: VpnProfile, credentials: CredentialSource = right, program: OpenVpnProgram = this.program) =
        runBlocking { assertIs<EngineEvent.Ended>(engine(program).connect(profile, credentials).toList().last()) }

    @Test
    fun `connects, reports traffic and stops when asked`() = runBlocking {
        val profile = serve(onlyRight)
        val events = mutableListOf<EngineEvent>()
        engine().connect(profile, right).onEach(events::add).first { it is EngineEvent.Traffic }
        val tunnel = events.filterIsInstance<EngineEvent.Connected>().single().tunnel
        assertEquals("OpenVPN", tunnel.device)
        assertTrue(tunnel.carriesInternet)
        assertFalse(program.started.single().isAlive)
        assertFalse(Files.exists(folder.resolve("openvpn.session")))
        assertTrue(Files.walk(folder.resolve("univpn")).use { it.filter(Files::isRegularFile).toList() }.isEmpty())
        assertFalse(program.options.any { "ss \\word" in it })
    }

    @Test
    fun `a wrong password can be typed again`() {
        val end = ended(serve(onlyRight), Typed(mapOf(SecretName.PASSWORD to "wrong")))
        assertEquals(EndReason.AUTHENTICATION, end.reason)
        assertTrue(end.canAskAgain)
    }

    @Test
    fun `a server with another certificate gets no password`() {
        serve("echo \"\$p\" > seen; exit 0")
        assertEquals(EndReason.CONFIGURATION, ended(client(certificate("other"))).reason)
        assertFalse(Files.exists(folder.resolve("seen")))
    }

    @Test
    fun `a server that doesn't answer`() = assertEquals(EndReason.UNREACHABLE, ended(client(certificate("server"), "connect-timeout 2\nhand-window 2")).reason)

    @Test
    fun `a server that goes away ends the connection`() = runBlocking {
        val profile = serve(onlyRight)
        val events = engine().connect(profile, right).onEach { if (it is EngineEvent.Connected) server!!.destroyForcibly().waitFor(5, TimeUnit.SECONDS) }.toList()
        assertEquals(EndReason.LOST, assertIs<EngineEvent.Ended>(events.last()).reason)
    }

    @Test
    fun `the code of a static challenge goes along`() = runBlocking {
        val profile = serve("echo \"\$p\" > seen; exit 0").let { it.copy(config = "static-challenge \"Your code\" 1\n" + it.config) }
        val credentials = Typed(mapOf(SecretName.PASSWORD to "secret"), "123456")
        engine().connect(profile, credentials).first { it is EngineEvent.Connected }
        assertEquals("Your code", credentials.prompts.single().fields.single().label)
        assertEquals("SCRV1:c2VjcmV0:MTIzNDU2", Files.readString(folder.resolve("seen")).trim())
    }

    @Test
    fun `a file that OpenVPN refuses is explained`() {
        val end = ended(client(certificate("server"), "proto nonsense"))
        assertEquals(EndReason.CONFIGURATION, end.reason)
        assertTrue("nonsense" in end.message || "proto" in end.message, end.message)
    }

    /** Ends at once and leaves only [words] in its log. */
    private class Silent(private val words: String) : OpenVpnProgram {
        override fun availability() = EngineAvailability.Available(null)
        override fun end(pid: Long, started: Long) = false
        override fun start(folder: Path, options: List<String>, input: String): RunningOpenVpn {
            val session = Files.list(folder.resolve("univpn")).use { it.toList().single() }
            Files.writeString(session.resolve("openvpn.log"), words)
            return object : RunningOpenVpn {
                override val pid = 1L
                override val started = 1L
                override val isAlive = false
                override fun listensAt(port: Int) = false
                override fun kill() = Unit
                override fun close() = Unit
            }
        }
    }

    @Test
    fun `an unknown reason is shown as OpenVPN wrote it`() {
        fun message(words: String) = ended(client("ca"), program = Silent(words)).message
        val message = message("OpenVPN 2.7.10\nwintun driver error 0x5\nMANAGEMENT: CMD error 'username tester'\nExiting\n")
        assertTrue(message.endsWith("wintun driver error 0x5"), message)
        assertTrue("without a reason" in message("OpenVPN 2.7.10\n"))
        assertTrue("without a reason" in message(""))
        assertEquals(EndReason.CONFIGURATION, ended(client("ca"), program = Silent("Cannot load inline certificate file\n")).reason)
    }

    @Test
    fun `nothing is told to a stranger at the port`() {
        val stranger = PlainOpenVpn(trusted = false)
        assertEquals(EndReason.SYSTEM, ended(client(certificate("server")), program = stranger).reason)
        assertTrue(stranger.started.none(Process::isAlive))
    }

    private val ownNetworks = "route 10.50.0.0 255.255.0.0"
    private fun saved(profile: VpnProfile) = profile.copy(secrets = setOf(SecretName.PASSWORD))
    private fun starts(events: List<EngineEvent>) = events.count { it is EngineEvent.Progress && it.message == "Starting OpenVPN." }
    private fun notes(events: List<EngineEvent>) = events.filterIsInstance<EngineEvent.Note>().map { it.message }
    private suspend fun connect(engine: OpenVpnForWindows, profile: VpnProfile, credentials: CredentialSource = right) =
        mutableListOf<EngineEvent>().also { events -> engine.connect(profile, credentials).onEach(events::add).first { it is EngineEvent.Traffic || it is EngineEvent.Ended } }

    @Test
    fun `a server with only its own networks leaves the internet alone`() = runBlocking {
        ways = WaysOut("Wi-Fi", null)
        val events = connect(engine(), serve(onlyRight, ownNetworks))
        assertFalse(events.filterIsInstance<EngineEvent.Connected>().single().tunnel.carriesInternet)
        assertTrue(notes(events).single().startsWith("This VPN carries only its own networks. Everything else"))
        assertEquals(1, starts(events))
    }

    @Test
    fun `IPv6 is left alone too, after a second start that happens only once`() = runBlocking {
        ways = WaysOut("Wi-Fi", "Wi-Fi")
        val engine = engine()
        val profile = saved(serve(onlyRight, ownNetworks))
        val first = connect(engine, profile)
        assertTrue(first.any { it is EngineEvent.Connected }, "$first")
        assertEquals(2, starts(first))
        assertTrue(notes(first).none { "blocks" in it })
        assertEquals(1, starts(connect(engine, profile)), "It remembers what the server wants")
    }

    @Test
    fun `a password that isn't saved is used only once`() = runBlocking {
        ways = WaysOut("Wi-Fi", "OpenVPN")
        val engine = engine()
        val profile = serve(onlyRight, ownNetworks)
        val events = connect(engine, profile)
        assertTrue(events.any { it is EngineEvent.Connected }, "$events")
        assertEquals(1, starts(events))
        assertTrue(notes(events).any { "blocks" in it })
        assertTrue(notes(connect(engine, profile)).none { "blocks" in it })
    }

    @Test
    fun `IPv6 around the VPN is not accepted`() {
        ways = WaysOut("OpenVPN", "Wi-Fi")
        // Without its own adapter this OpenVPN can't block anything, so the engine has to notice.
        assertEquals(EndReason.CONFIGURATION, ended(serve(onlyRight)).reason)
    }

    @Test
    fun `an OpenVPN that a crash left behind is ended`() = runBlocking {
        val left = ProcessBuilder("sleep", "60").start()
        Files.writeString(folder.resolve("openvpn.session"), "${left.pid()} ${left.info().startInstant().get().toEpochMilli()}")
        engine().cleanUp()
        assertTrue(left.waitFor(5, TimeUnit.SECONDS))
        val other = ProcessBuilder("sleep", "60").start()
        Files.writeString(folder.resolve("openvpn.session"), "${other.pid()} 12345")
        engine().cleanUp()
        assertTrue(other.isAlive)
        other.destroyForcibly()
        assertFalse(Files.exists(folder.resolve("openvpn.session")))
    }
}
