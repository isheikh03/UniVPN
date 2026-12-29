package app.univpn.engine.proxy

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
import app.univpn.platform.SystemProxy
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.common.Buffer
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.condition.EnabledOnOs

class TunnelEngineTest {
    @TempDir
    lateinit var dir: Path
    private val changes = CopyOnWriteArrayList<String>()

    private inner class Desktop(override val unavailableReason: String? = null) : SystemProxy {
        override suspend fun use(port: Int): AutoCloseable { changes += "use"; return AutoCloseable { changes += "restore" } }
        override suspend fun recover() { changes += "recover" }
    }

    private object NoCredentials : CredentialSource {
        override val rejected = false
        override suspend fun stored(name: SecretName): SecretValue? = null
        override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? = null
    }

    private fun profile(server: Int, local: Int, vararg options: Pair<String, String>, user: String? = null, protocol: VpnProtocol = VpnProtocol.HTTP_PROXY) = VpnProfile(
        ProfileId("p1"), "Proxy", protocol, ServerAddress("127.0.0.1", server), user, null, false, false,
        mapOf(FieldKeys.LOCAL_PORT to "$local") + options, null, emptySet(), Instant.EPOCH, Instant.EPOCH, null,
    )

    private fun freePort() = ServerSocket(0, 1, LocalProxy.LOOPBACK).use { it.localPort }

    /** Answers every request with [status]. */
    private fun server(status: () -> String, use: (Int) -> Unit) = ServerSocket(0, 50, LocalProxy.LOOPBACK).use { server ->
        val accept = Thread.ofVirtual().unstarted {
            while (true) {
                val socket: Socket = try { server.accept() } catch (_: IOException) { break }
                socket.use { it.getInputStream().httpHeader(); it.getOutputStream().write("HTTP/1.1 ${status()}\r\n\r\n".toByteArray()) }
            }
        }
        accept.start()
        use(server.localPort)
    }

    private fun collect(engine: TunnelEngine, profile: VpnProfile): List<EngineEvent> = runBlocking {
        val events = mutableListOf<EngineEvent>()
        withTimeout(20.seconds) { engine.connect(profile, NoCredentials).collect { events += it } }
        events
    }

    @Test
    fun `the system proxy is changed only on request and always restored`() = server({ "403 Forbidden" }) { port ->
        fun session(engine: TunnelEngine, vararg options: Pair<String, String>): List<EngineEvent> = runBlocking {
            val events = Channel<EngineEvent>(Channel.UNLIMITED)
            val seen = mutableListOf<EngineEvent>()
            val job = launch { engine.connect(profile(port, freePort(), *options), NoCredentials).collect(events::send) }
            withTimeout(10.seconds) { do { seen += events.receive() } while (seen.last() !is EngineEvent.Connected) }
            job.cancelAndJoin()
            seen
        }
        val system = FieldKeys.PROXY_USE to FieldKeys.PROXY_SYSTEM
        fun systemWide(events: List<EngineEvent>) = assertIs<EngineEvent.Connected>(events.last()).tunnel.proxy?.systemWide
        assertEquals(false, systemWide(session(ProxyEngine(Desktop()))))
        assertEquals(emptyList(), changes.toList())
        assertEquals(true, systemWide(session(ProxyEngine(Desktop()), system)))
        assertEquals(listOf("use", "restore"), changes.toList())
        val unsupported = session(ProxyEngine(Desktop("Not on this desktop.")), system)
        assertEquals(false, systemWide(unsupported))
        assertTrue(EngineEvent.Note("Not on this desktop.") in unsupported)
    }

    @Test
    fun `only a working proxy is reported as connected`() {
        fun reason(status: String): EndReason {
            var result: EndReason? = null
            server({ status }) { port -> result = assertIs<EngineEvent.Ended>(collect(ProxyEngine(Desktop()), profile(port, freePort())).last()).reason }
            return checkNotNull(result)
        }
        assertEquals(EndReason.CONFIGURATION, reason("405 Method Not Allowed"), "A web server is not a proxy")
        assertEquals(EndReason.CONFIGURATION, reason("407 Proxy Authentication Required"))
        assertEquals(EndReason.UNREACHABLE, assertIs<EngineEvent.Ended>(collect(ProxyEngine(Desktop()), profile(freePort(), freePort())).last()).reason)
    }

    @Test
    fun `a proxy that stops working is reported after several tries`() {
        var status = "403 Forbidden"
        val upstream = object : TunnelEngine(Desktop(), 10.milliseconds) {
            override val id = "test"
            override val displayName = "Test"
            override val protocols = setOf(VpnProtocol.HTTP_PROXY)
            override suspend fun open(profile: VpnProfile, credentials: CredentialSource): Upstream {
                val real = HttpServer(checkNotNull(profile.server), null, null)
                return object : Upstream by real { override val checkEvery = 60.milliseconds }.checked().also { status = "500 Broken" }
            }
        }
        server({ status }) { port ->
            val events = collect(upstream, profile(port, freePort()))
            assertTrue(events.any { it is EngineEvent.Traffic && !it.responding })
            assertEquals(EndReason.LOST, assertIs<EngineEvent.Ended>(events.last()).reason)
        }
    }

    @Test
    fun `a port that is taken is explained`() = ServerSocket(0, 1, LocalProxy.LOOPBACK).use { taken ->
        val ended = assertIs<EngineEvent.Ended>(collect(ProxyEngine(Desktop()), profile(freePort(), taken.localPort)).single())
        assertEquals(EndReason.CONFIGURATION, ended.reason)
        assertTrue("${taken.localPort}" in ended.message)
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `shadowsocks needs an installed program, and the older one lacks new encryption`() {
        fun engine() = ShadowsocksEngine(Desktop(), LinuxShadowsocks(listOf(dir), dir))
        assertIs<EngineAvailability.Missing>(runBlocking { engine().checkAvailability() })
        val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        Files.createFile(dir.resolve("ss-local"), mode).writeText("#!/bin/sh\nexit 1\n")
        assertIs<EngineAvailability.Available>(runBlocking { engine().checkAvailability() })
        fun with(cipher: String) = profile(
            1, freePort(), FieldKeys.SHADOWSOCKS_CIPHER to cipher, FieldKeys.SHADOWSOCKS_TEST to "example.com:80", protocol = VpnProtocol.SHADOWSOCKS,
        )
        assertEquals(emptyList(), engine().validate(with("aes-256-gcm")))
        assertEquals(1, engine().validate(with("2022-blake3-aes-256-gcm")).size)
    }

    private fun key(): PublicKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public
    private fun line(host: String, key: PublicKey) =
        "$host ssh-rsa ${java.util.Base64.getEncoder().encodeToString(Buffer.PlainBuffer().putPublicKey(key).compactData)}\n"

    @Test
    fun `ssh servers are recognised from both lists, and changes are never accepted`() {
        val own = dir.resolve("known_hosts")
        val openSsh = dir.resolve("openssh")
        val (first, second, withdrawn) = List(3) { key() }
        openSsh.writeText(line("work.example", first) + "@revoked " + line("*", withdrawn))
        fun keys() = HostKeys(own, listOf(openSsh, dir.resolve("missing")))
        assertEquals(HostKeys.Verdict.KNOWN, keys().judge("work.example", 22, first))
        assertEquals(HostKeys.Verdict.CHANGED, keys().judge("work.example", 22, second))
        assertEquals(listOf(openSsh), keys().sources("work.example", 22))
        assertEquals(HostKeys.Verdict.UNKNOWN, keys().judge("work.example", 2222, first), "Another port is another server")
        assertEquals(HostKeys.Verdict.REVOKED, keys().judge("new.example", 22, withdrawn))
        val before = Files.readString(openSsh)
        keys().remember("new.example", 2222, second)
        assertEquals(HostKeys.Verdict.KNOWN, keys().judge("new.example", 2222, second))
        assertEquals(HostKeys.Verdict.CHANGED, keys().judge("new.example", 2222, first))
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair().public
        assertEquals(HostKeys.Verdict.CHANGED, keys().judge("new.example", 2222, other), "A new kind of key is a change too")
        assertEquals(before, Files.readString(openSsh), "OpenSSH's own list is only read")
        if (OS.current() == OS.LINUX) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(own)))
    }
}
