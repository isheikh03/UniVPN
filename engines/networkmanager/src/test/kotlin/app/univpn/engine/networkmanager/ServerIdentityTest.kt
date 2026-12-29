package app.univpn.engine.networkmanager

import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import app.univpn.engine.openconnect.FortiGate
import app.univpn.engine.openconnect.GatewaySignIn
import app.univpn.engine.openconnect.OpenConnectSignIn
import app.univpn.engine.openconnect.ServerCertificate
import app.univpn.engine.openconnect.TrustedServers
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetAddress
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Servers nobody vouches for: they are recognized, and used only after the user has confirmed their key. */
class ServerIdentityTest {
    @TempDir
    lateinit var dir: Path

    /** Presents a certificate that it made itself, and records what it was sent. */
    private inner class Server(name: String) : AutoCloseable {
        val received = CopyOnWriteArrayList<String>()
        val certificate: X509Certificate
        private val socket: SSLServerSocket
        val address get() = ServerAddress("127.0.0.1", socket.localPort)

        init {
            val file = dir.resolve("${name.filter(Char::isLetterOrDigit)}.p12")
            val tool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
            val process = ProcessBuilder(tool, "-genkeypair", "-alias", "a", "-keyalg", "RSA", "-dname", name, "-storetype", "PKCS12", "-keystore", "$file", "-storepass", "secret").redirectErrorStream(true).start()
            assertEquals(0, process.waitFor(), process.inputStream.bufferedReader().readText())
            val store = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(file).use { load(it, "secret".toCharArray()) } }
            certificate = store.getCertificate("a") as X509Certificate
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "secret".toCharArray()) }
            socket = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }.serverSocketFactory.createServerSocket(0, 5, InetAddress.getLoopbackAddress()) as SSLServerSocket
            thread(isDaemon = true) {
                while (!socket.isClosed) try {
                    (socket.accept() as SSLSocket).use { it.startHandshake(); received += it.inputStream.bufferedReader().readLine() }
                } catch (_: SocketException) {
                    // Closed by the test or the client.
                } catch (_: IOException) {
                    // The client refused, as it should.
                }
            }
        }

        override fun close() = socket.close()
    }

    private val fortinet = "CN=FG000TEST, OU=FortiGate, O=Fortinet, L=Sunnyvale, C=US"

    @Test
    fun `a FortiGate is recognized by its factory certificate, and nothing is sent to it`() {
        Server(fortinet).use {
            assertTrue(FortiGate.answers(it.address))
            assertEquals(it.certificate, ServerCertificate.read(it.address))
            assertEquals(emptyList(), it.received)
        }
        Server("CN=vpn.example.com, O=Not Fortinet").use { assertFalse(FortiGate.answers(it.address)) }
        assertFalse(FortiGate.answers(ServerAddress("127.0.0.1", 1)))
    }

    @Test
    fun `trusted servers are kept in a private file and can be forgotten`() {
        val servers = TrustedServers(dir.resolve("trusted_servers"))
        val one = ServerAddress("192.0.2.1", 443)
        val two = ServerAddress("192.0.2.1", 8443)
        assertNull(servers.find(one))
        servers.remember(one, "pin-sha256:a=")
        servers.remember(two, "pin-sha256:b=")
        servers.remember(one, "pin-sha256:c=")
        assertEquals("pin-sha256:c=" to "pin-sha256:b=", servers.find(one) to servers.find(two))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(servers.file)))
        servers.forget(one)
        assertNull(servers.find(one))
        assertNotNull(servers.find(two))
        assertEquals(listOf("trusted_servers"), Files.list(dir).use { all -> all.map { "${it.fileName}" }.toList() })
    }

    /** Behaves like openconnect 9.12 with a server that has [pin]. The sign-in itself is always refused, which ends the test there. */
    private fun client(pin: String): OpenConnectSignIn {
        val program = Files.writeString(
            dir.resolve("openconnect"),
            """
            #!/bin/sh
            echo "${'$'}@" >> "${'$'}0.arguments"
            read -r password
            echo "Server certificate verify failed: signer not found" >&2
            case "${'$'}*" in
              *--servercert=$pin*) echo "Login failed." >&2; exit 1 ;;
              *--servercert=*) echo "None of the 1 fingerprint(s) specified via --servercert match server's certificate: $pin" >&2; exit 1 ;;
            esac
            printf "Enter 'yes' to accept, 'no' to abort; anything else to view: " >&2
            read -r answer
            echo "${'$'}answer" >> "${'$'}0.answers"
            """.trimIndent(),
        ).also { check(it.toFile().setExecutable(true)) }
        return OpenConnectSignIn("$program")
    }

    private fun connect(server: Server, credentials: Credentials, protocol: VpnProtocol = VpnProtocol.FORTINET, options: Map<String, String> = emptyMap()): EngineEvent.Ended = runBlocking {
        val session = NetworkManagerSession({ error("The sign-in never succeeds here") })
        val engine = OpenConnectEngine(testProbe, session, dir, GatewaySignIn(TrustedServers(dir.resolve("trusted_servers")), client(ServerCertificate.pin(server.certificate))))
        val profile = VpnProfile(
            ProfileId("p1"), "Office", protocol, server.address, "sam", null, false, false, options, null, setOf(SecretName.PASSWORD), Instant.EPOCH, Instant.EPOCH, null,
        )
        assertIs<EngineEvent.Ended>(withTimeout(20.seconds) { engine.connect(profile, credentials, null).last() })
    }

    @Test
    fun `a tunnel that never gets ready ends with its own explanation, and is cleaned up`() = PrivateBus(dir).use { bus ->
        FakeNetworkManager(bus) { vpn(3) }.use { manager ->
            val limit = Limit(1.seconds, EngineEvent.Ended(EndReason.UNREACHABLE, "Not ready"))
            val request = ActivationRequest("u1", mapOf("vpn" to emptyMap()), "vpn", null, ownAccount = true, limit = limit) { _, _ -> SecretAnswer.Stop(limit.ended) }
            assertEquals(limit.ended, runBlocking { withTimeout(10.seconds) { NetworkManagerSession(bus::connect).run(request).last() } })
            assertTrue("deactivate" in manager.calls && "delete" in manager.calls, "${manager.calls}")
        }
    }

    private val saved = mapOf(SecretName.PASSWORD to "right")
    private fun agrees() = Credentials(saved) { emptyMap() }
    private val attempts get() = Files.readAllLines(dir.resolve("openconnect.arguments"))

    @Test
    fun `the user confirms a FortiGate once, by its fingerprint`() = Server(fortinet).use { server ->
        val first = agrees()
        assertEquals(EndReason.AUTHENTICATION, connect(server, first).reason, "The sign-in was tried")
        val prompt = first.prompts.single()
        assertEquals("Is this the right server?", prompt.question)
        assertTrue(ServerCertificate.fingerprint(server.certificate) in prompt.message.orEmpty())
        assertTrue(attempts.last().contains("--servercert=${ServerCertificate.pin(server.certificate)}"))

        val second = agrees()
        assertEquals(EndReason.AUTHENTICATION, connect(server, second).reason)
        assertEquals(0, second.prompts.size)
        assertEquals(3, attempts.size)
        assertFalse(Files.exists(dir.resolve("openconnect.answers")), "openconnect must never be told to accept a server")
    }

    @Test
    fun `declining ends the attempt and is not remembered`() = Server(fortinet).use { server ->
        assertEquals(EndReason.CANCELLED, connect(server, Credentials(saved)).reason)
        assertEquals(1, attempts.size)
        assertFalse(Files.exists(dir.resolve("trusted_servers")))
    }

    @Test
    fun `a server that shows another key than before is refused without a question`() = Server(fortinet).use { server ->
        TrustedServers(dir.resolve("trusted_servers")).remember(server.address, "pin-sha256:old=")
        val credentials = agrees()
        val ended = connect(server, credentials)
        assertEquals(EndReason.CONFIGURATION, ended.reason)
        assertTrue("has changed" in ended.message && "trusted_servers" in ended.message, ended.message)
        assertEquals(0, credentials.prompts.size)
    }

    @Test
    fun `there is no question for other types, or when the profile names an authority`() = Server(fortinet).use { server ->
        val credentials = agrees()
        assertEquals(EndReason.CONFIGURATION, connect(server, credentials, VpnProtocol.ANYCONNECT).reason)
        assertEquals(EndReason.CONFIGURATION, connect(server, credentials, options = mapOf(FieldKeys.CA_CERTIFICATE to "some authority")).reason)
        assertEquals(0, credentials.prompts.size)
    }
}
