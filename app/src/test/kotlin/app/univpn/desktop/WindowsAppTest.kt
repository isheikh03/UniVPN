package app.univpn.desktop

import app.univpn.application.Outcome
import app.univpn.application.ProfileService
import app.univpn.application.ports.SecretVault
import app.univpn.domain.ConnectionState
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProtocolForm
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.persistence.Database
import app.univpn.persistence.SqliteGroupRepository
import app.univpn.persistence.SqliteProfileRepository
import app.univpn.platform.NetworkMonitor
import app.univpn.platform.NetworkStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.koinApplication
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** UniVPN as it is on Windows: nothing is replaced, except that its data is in a temporary folder. */
@EnabledOnOs(OS.WINDOWS)
class WindowsAppTest {
    @TempDir
    lateinit var dir: Path
    private lateinit var database: Database
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var models: AppModels
    private lateinit var vault: SecretVault

    @BeforeTest
    fun start() {
        val paths = AppPaths.forWindows(mapOf("LOCALAPPDATA" to "$dir")).prepare()
        database = Database.open(paths.database)
        val koin = koinApplication { modules(appModule(database, scope), WindowsHost.module(paths)) }.koin
        models = AppModels(koin)
        vault = koin.get()
        assertIs<NetworkStatus.Available>(runBlocking { koin.get<NetworkMonitor>().status().first() })
    }

    @AfterTest
    fun stop() {
        runBlocking { models.connections.shutdown() }
        models.shellAccess.close()
        scope.cancel()
        database.close()
    }

    private inline fun <reified T : ConnectionState> await(): T = runBlocking {
        withTimeout(40.seconds) { models.connections.state.first { it is T || (T::class != ConnectionState.Failed::class && it is ConnectionState.Failed) } }
    }.let { assertIs<T>(it) }

    /**
     * Against a real SSH server, named by the environment:
     * `UNIVPN_SSH=user@host:port`, the files `UNIVPN_SSH_KEY` and `UNIVPN_SSH_HOST_KEY` (.pub), and a page that the server can open, `UNIVPN_SSH_PAGE`.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "UNIVPN_SSH", matches = ".+")
    fun `connects a real ssh tunnel with a key from the Credential Manager`() {
        val (user, host, server) = checkNotNull(Regex("(.+)@(.+):(\\d+)").matchEntire(System.getenv("UNIVPN_SSH"))).destructured
        val port = ServerSocket(0).use { it.localPort }
        val key = Files.readString(Path.of(System.getenv("UNIVPN_SSH_KEY")))
        val service = ProfileService(SqliteProfileRepository(database), SqliteGroupRepository(database), vault)
        val values = ProtocolForm.fields(VpnProtocol.SSH).mapNotNull { f -> f.default?.let { f.key to it } }.toMap() +
            mapOf(FieldKeys.HOST to host, FieldKeys.PORT to server, FieldKeys.USERNAME to user, FieldKeys.LOCAL_PORT to "$port")
        val id = runBlocking {
            assertIs<Outcome.Ok<VpnProfile>>(service.create(ProfileDraft("Real server", VpnProtocol.SSH, null, values, mapOf(SecretName.PRIVATE_KEY to SecretValue.of(key))))).value.id
        }
        try {
            assertEquals(key, runBlocking { vault.get(id, SecretName.PRIVATE_KEY) }?.use { String(it) })
            Files.walk(dir).use { files -> files.filter(Files::isRegularFile).filter { it.fileName.toString() != "univpn.lock" }.toList() }.forEach { file ->
                assertTrue(key.lines()[1] !in String(Files.readAllBytes(file), Charsets.ISO_8859_1), "The key is in $file")
            }
            assertTrue(models.connections.connect(id))
            val prompt = await<ConnectionState.NeedsInput>().prompt
            val fingerprint = Files.readString(Path.of(System.getenv("UNIVPN_SSH_HOST_KEY"))).split(' ')[1]
                .let { java.security.MessageDigest.getInstance("SHA-256").digest(java.util.Base64.getDecoder().decode(it)) }
                .let { java.util.Base64.getEncoder().withoutPadding().encodeToString(it) }
            assertTrue(fingerprint in prompt.message.orEmpty(), prompt.message)
            models.connections.answer(emptyMap(), false)
            await<ConnectionState.Connected>()
            val page = URI(System.getenv("UNIVPN_SSH_PAGE")).toURL().openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
            assertTrue(page.getInputStream().use { it.readAllBytes() }.isNotEmpty())
            runBlocking {
                models.connections.disconnect()
                withTimeout(20.seconds) { models.connections.state.first { it == ConnectionState.Disconnected } }
            }
        } finally {
            runBlocking { vault.deleteAll(id) }
        }
        assertNull(runBlocking { vault.get(id, SecretName.PRIVATE_KEY) })
    }

    @Test
    fun `vpn types without an engine say so`() {
        val service = ProfileService(SqliteProfileRepository(database), SqliteGroupRepository(database), vault)
        val values = ProtocolForm.fields(VpnProtocol.SSTP).mapNotNull { f -> f.default?.let { f.key to it } }.toMap() + mapOf(FieldKeys.HOST to "vpn.example.com", FieldKeys.USERNAME to "sam")
        val id = runBlocking { assertIs<Outcome.Ok<VpnProfile>>(service.create(ProfileDraft("Later", VpnProtocol.SSTP, null, values, emptyMap()))).value.id }
        assertTrue(!models.connections.connect(id) || await<ConnectionState.Failed>().reason.also(::println).isNotEmpty())
    }
}
