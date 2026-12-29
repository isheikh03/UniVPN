package app.univpn.desktop

import app.univpn.application.Outcome
import app.univpn.application.ProfileService
import app.univpn.application.importing.CompanionFiles
import app.univpn.application.importing.ConfigImportService
import app.univpn.application.importing.ImportResult
import app.univpn.application.ports.SecretVault
import app.univpn.domain.ConnectionState
import java.io.IOException
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.params.ParameterizedTest
import app.univpn.engine.remoteaccess.RemoteAccessEngine
import app.univpn.platform.windows.Adapters
import app.univpn.platform.windows.RemoteAccessEntry
import app.univpn.platform.windows.RemoteAccessKind
import app.univpn.platform.windows.WindowsRemoteAccess
import app.univpn.platform.DeviceState
import app.univpn.domain.ProfileId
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
import org.koin.core.Koin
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
    private lateinit var koin: Koin

    @BeforeTest
    fun start() {
        val paths = AppPaths.forWindows(mapOf("LOCALAPPDATA" to "$dir")).prepare()
        database = Database.open(paths.database)
        koin = koinApplication { modules(appModule(database, scope), WindowsHost.module(paths)) }.koin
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
        withTimeout(90.seconds) { models.connections.state.first { it is T || (T::class != ConnectionState.Failed::class && it is ConnectionState.Failed) } }
    }.let { assertIs<T>(it, "It is $it") }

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

    private fun save(protocol: VpnProtocol, values: Map<String, String>, secrets: Map<SecretName, String>) = runBlocking {
        val service = ProfileService(SqliteProfileRepository(database), SqliteGroupRepository(database), vault)
        val defaults = ProtocolForm.fields(protocol).mapNotNull { f -> f.default?.let { f.key to it } }.toMap()
        assertIs<Outcome.Ok<VpnProfile>>(service.create(ProfileDraft("Lab ${protocol.displayName.replace('/', ' ')} ${values.size}", protocol, null, defaults + values, secrets.mapValues { SecretValue.of(it.value) }))).value.id
    }

    private fun disconnect() = runBlocking {
        models.connections.disconnect()
        withTimeout(30.seconds) { models.connections.state.first { it == ConnectionState.Disconnected } }
    }

    private fun routes() = ProcessBuilder("route", "print", "-4", "10.*").redirectErrorStream(true).start().inputStream.bufferedReader().readText()

    /** Adapters, addresses and gateways, to compare before and after. */
    private fun system() = Adapters.read().filter { it.device.state == DeviceState.CONNECTED }.map { "${it.device.name} ${it.device.addresses.filter { a -> "." in a }} ${it.device.gateways} ${it.dns}" }.sorted()
    private fun visit(address: String) = try {
        (URI(address).toURL().openConnection(Proxy.NO_PROXY).apply { connectTimeout = 8_000; readTimeout = 8_000 }).getInputStream().use { String(it.readAllBytes()) }
    } catch (e: IOException) { "$e" }

    /** The servers of scripts/vpn-lab, in the Linux that Windows brings along. See packaging/windows/vpn-lab.ps1. */
    @ParameterizedTest
    @EnumSource(VpnProtocol::class, names = ["IKEV2", "L2TP", "SSTP"])
    @EnabledIfEnvironmentVariable(named = "UNIVPN_LAB", matches = "windows")
    fun `connects a real vpn with the client of Windows`(protocol: VpnProtocol) {
        val sstp = protocol == VpnProtocol.SSTP
        val server = mapOf(FieldKeys.HOST to if (sstp) "sstp.lab.test" else "vpn.lab.test", FieldKeys.USERNAME to "sam")
        val shared = if (protocol == VpnProtocol.L2TP) mapOf(SecretName.PRESHARED_KEY to "lab shared key") else emptyMap()
        val inside = when (protocol) { VpnProtocol.IKEV2 -> "10.99.1."; VpnProtocol.L2TP -> "10.99.3."; else -> "10.99.4." }
        val before = system()
        val ids = mutableListOf<ProfileId>()
        try {
            for (routing in listOf(FieldKeys.ROUTE_VPN_ONLY, FieldKeys.ROUTE_ALL)) {
                val id = save(protocol, server + (FieldKeys.ROUTING to routing), shared + (SecretName.PASSWORD to "right-Pass1")).also(ids::add)
                assertTrue(models.connections.connect(id))
                val tunnel = await<ConnectionState.Connected>().tunnel
                println("$protocol, $routing: $tunnel")
                assertTrue(tunnel.addresses.any { it.startsWith(inside) }, "$tunnel")
                assertEquals(routing == FieldKeys.ROUTE_ALL, tunnel.carriesInternet)
                val seen = visit(if (sstp) "http://10.71.2.20/" else "http://10.99.0.1/")
                assertTrue(seen.startsWith(if (sstp) "10.71.2.11" else inside), "The website saw $seen\n${routes()}")
                val stats = runBlocking { withTimeout(20.seconds) { models.connections.state.first { ((it as? ConnectionState.Connected)?.stats?.receivedBytes ?: 0) > 0 } } }
                println("Traffic: ${(stats as ConnectionState.Connected).stats}")
                disconnect()
                assertEquals(before, system(), "Windows must look like before")
            }
            // Switching off and on again quickly.
            repeat(6) {
                assertTrue(models.connections.connect(ids[it % 2]))
                await<ConnectionState.Connected>()
                disconnect()
            }
            assertEquals(before, system())
            // A wrong password is asked again, and the right one then works.
            val id = save(protocol, server, shared + (SecretName.PASSWORD to "wrong-Pass1")).also(ids::add)
            assertTrue(models.connections.connect(id))
            val prompt = await<ConnectionState.NeedsInput>().prompt
            assertTrue(prompt.rejected)
            models.connections.answer(mapOf(SecretName.PASSWORD to SecretValue.of("right-Pass1")), false)
            await<ConnectionState.Connected>()
            disconnect()
            assertEquals(before, system())
            // A server whose certificate has another name never gets the password. L2TP has no certificate, only the shared key.
            val other = if (protocol == VpnProtocol.L2TP) save(protocol, server, mapOf(SecretName.PASSWORD to "right-Pass1", SecretName.PRESHARED_KEY to "wrong key"))
            else save(protocol, server + (FieldKeys.HOST to if (sstp) "other-sstp.lab.test" else "other.lab.test"), mapOf(SecretName.PASSWORD to "right-Pass1"))
            ids += other
            assertTrue(models.connections.connect(other))
            println("$protocol, wrong server: ${await<ConnectionState.Failed>().reason}")
        } finally {
            runBlocking { ids.forEach { vault.deleteAll(it) } }
        }
    }

    private fun imported(file: String, values: Map<String, String>, secrets: Map<SecretName, String>) = runBlocking {
        val bytes = Files.readAllBytes(Path.of(System.getenv("UNIVPN_LAB_FILES"), file))
        val found = assertIs<ImportResult.Success>(ConfigImportService().parse(file, bytes, CompanionFiles.NONE)).imported
        val draft = ProfileDraft("Lab $file ${values.size}", found.protocol, null, found.values + values, found.secrets + secrets.mapValues { SecretValue.of(it.value) }, found.config)
        assertIs<Outcome.Ok<VpnProfile>>(ProfileService(SqliteProfileRepository(database), SqliteGroupRepository(database), vault).create(draft)).value.id
    }

    /** The same servers, with the official programs of packaging/windows/vpn-clients.ps1. */
    @ParameterizedTest
    @ValueSource(strings = ["openvpn.ovpn", "sophos.ovpn", "wireguard4.conf"])
    @EnabledIfEnvironmentVariable(named = "UNIVPN_LAB_FILES", matches = ".+")
    fun `connects a real vpn with its official program`(file: String) {
        val wireGuard = file.endsWith(".conf")
        val signIn = if (wireGuard) emptyMap() else mapOf(FieldKeys.USERNAME to "sam")
        val password = when (file) { "openvpn.ovpn" -> "right-Pass1"; "sophos.ovpn" -> "right-Pass1123456"; else -> null }
        val secrets = password?.let { mapOf(SecretName.PASSWORD to it) }.orEmpty()
        val inside = when (file) { "openvpn.ovpn" -> "10.99.7."; "sophos.ovpn" -> "10.99.10."; else -> "10.99.8." }
        val before = system()
        val ids = mutableListOf<ProfileId>()
        try {
            val some = if (wireGuard) mapOf(FieldKeys.NET_EXCLUDE to "10.200.0.0/16") else mapOf(FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY, FieldKeys.NET_INCLUDE to "10.99.0.0/24")
            for (options in listOf(some, emptyMap())) {
                val id = imported(file, signIn + options, secrets).also(ids::add)
                assertTrue(models.connections.connect(id))
                val tunnel = await<ConnectionState.Connected>().tunnel
                println("$file, $options: $tunnel")
                assertTrue(tunnel.addresses.any { it.startsWith(inside) }, "$tunnel")
                assertEquals(wireGuard || options.isEmpty(), tunnel.carriesInternet, routes())
                val seen = visit("http://10.99.0.1/")
                assertTrue(seen.startsWith(inside), "The website saw $seen\n${routes()}")
                val stats = runBlocking { withTimeout(20.seconds) { models.connections.state.first { ((it as? ConnectionState.Connected)?.stats?.receivedBytes ?: 0) > 0 } } }
                println("Traffic: ${(stats as ConnectionState.Connected).stats}")
                disconnect()
                assertEquals(before, system(), "Windows must look like before")
            }
            repeat(4) {
                assertTrue(models.connections.connect(ids[it % 2]))
                await<ConnectionState.Connected>()
                disconnect()
            }
            if (!wireGuard) {
                val id = imported(file, signIn + mapOf(FieldKeys.NET_DNS to "10.99.0.1"), mapOf(SecretName.PASSWORD to "wrong-Pass1")).also(ids::add)
                assertTrue(models.connections.connect(id))
                assertTrue(await<ConnectionState.NeedsInput>().prompt.rejected)
                models.connections.answer(mapOf(SecretName.PASSWORD to SecretValue.of(checkNotNull(password))), false)
                assertTrue("10.99.0.1" in await<ConnectionState.Connected>().tunnel.dns)
                disconnect()
            }
            assertEquals(before, system())
            Files.walk(dir).use { files -> files.filter(Files::isRegularFile).map { "${it.fileName}" }.toList() }.let { left ->
                assertTrue(left.none { it.endsWith(".dpapi") || it == "control" || it == "openvpn.session" }, "$left")
            }
        } finally {
            runBlocking { ids.forEach { vault.deleteAll(it) } }
        }
    }

    /** As if UniVPN crashed: Windows keeps the connection, and the next start must end it. */
    @Test
    @EnabledIfEnvironmentVariable(named = "UNIVPN_LAB", matches = "windows")
    fun `ends a connection that a crash left behind`() {
        val before = system()
        val book = AppPaths.forWindows(mapOf("LOCALAPPDATA" to "$dir")).data.resolve("connections.pbk")
        val windows = WindowsRemoteAccess(book)
        windows.save(RemoteAccessEntry("UniVPN crashed", RemoteAccessKind.SSTP, "sstp.lab.test", true), null)
        val connection = windows.dial("UniVPN crashed", "sam", "right-Pass1".toCharArray()) {}
        try {
            val step = generateSequence { Thread.sleep(200); windows.state(connection) }.take(150).firstOrNull { it.ended || it.connected }
            assertTrue(step?.connected == true, "$step")
            assertEquals(listOf(connection), WindowsRemoteAccess(book).open())
            runBlocking { RemoteAccessEngine.all(WindowsRemoteAccess(book), koin.get(), Adapters::read).forEach { it.cleanUp() } }
            assertNull(windows.state(connection))
            assertEquals(emptyList(), windows.open())
            assertTrue(Files.notExists(book))
            assertEquals(before, system())
        } finally {
            windows.hangUp(connection)
        }
    }

    @Test
    fun `vpn types without an engine say so`() {
        val service = ProfileService(SqliteProfileRepository(database), SqliteGroupRepository(database), vault)
        val values = ProtocolForm.fields(VpnProtocol.ANYCONNECT).mapNotNull { f -> f.default?.let { f.key to it } }.toMap() + mapOf(FieldKeys.HOST to "vpn.example.com", FieldKeys.USERNAME to "sam")
        val id = runBlocking { assertIs<Outcome.Ok<VpnProfile>>(service.create(ProfileDraft("Later", VpnProtocol.ANYCONNECT, null, values, emptyMap()))).value.id }
        assertTrue(!models.connections.connect(id) || await<ConnectionState.Failed>().reason.also(::println).isNotEmpty())
    }
}
