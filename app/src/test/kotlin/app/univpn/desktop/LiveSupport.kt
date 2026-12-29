package app.univpn.desktop

import app.univpn.application.EngineRegistry
import app.univpn.application.Outcome
import app.univpn.application.ProfileService
import app.univpn.application.importing.CompanionFiles
import app.univpn.application.importing.ConfigImportService
import app.univpn.application.importing.ImportResult
import app.univpn.domain.ConnectionState
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProfileId
import app.univpn.domain.ProtocolForm
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.KillSwitch
import app.univpn.engine.VpnEngine
import app.univpn.persistence.SqliteGroupRepository
import app.univpn.persistence.SqliteHistoryRepository
import app.univpn.persistence.SqliteProfileRepository
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

fun run(vararg command: String): String {
    val process = ProcessBuilder(*command).redirectErrorStream(true).start()
    val text = process.inputStream.bufferedReader().readText().trim()
    check(process.waitFor() == 0) { "${command.joinToString(" ")} failed: $text" }
    return text
}

/** A throwaway VPN server in Docker that writes client files to [out]. */
class TestServer(private val folder: String, private val name: String, private val started: (String) -> Boolean = { true }) {
    val out: Path = Files.createTempDirectory("univpn-live")

    fun start(vararg environment: String) {
        remove()
        Files.deleteIfExists(out.resolve("ready"))
        run("docker", "build", "-q", "-t", name, "${System.getProperty("univpn.root")}/scripts/$folder")
        val settings = (environment.toList() + "OWNER=${run("id", "-u")}").flatMap { listOf("-e", it) }
        run("docker", "run", "-d", "--rm", "--name", name, "--cap-add", "NET_ADMIN", "--device", "/dev/net/tun", *settings.toTypedArray(), "-v", "$out:/out", name)
        val deadline = System.nanoTime() + 30_000_000_000
        while (!Files.exists(out.resolve("ready")) || !started(logs())) {
            check(System.nanoTime() < deadline) { "The test server did not start: ${logs()}" }
            Thread.sleep(200)
        }
    }

    fun docker(vararg arguments: String) = run("docker", *arguments, name)
    fun inside(vararg command: String) = run("docker", "exec", name, *command)
    private fun logs() = docker("logs")
    private fun remove() = ProcessBuilder("docker", "rm", "-f", name).start().waitFor()

    fun stop() {
        remove()
        Files.walk(out).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
}

/** The real application with real engines, a temporary database and a temporary vault. */
class LiveApp(dir: Path, private val out: Path, private val network: String, vararg engines: VpnEngine, killSwitch: KillSwitch? = null) {
    val app = TestApp(dir, engines = EngineRegistry(engines.toList()), realKillSwitch = killSwitch)
    val connections = app.models.connections

    fun close() {
        runBlocking { connections.shutdown() }
        app.close()
        assertEquals(emptyList(), leftovers(), "Nothing may be left behind")
    }

    /** UniVPN's own connections, interfaces and runtime files that still exist. */
    fun leftovers(): List<String> = run("nmcli", "-t", "-f", "NAME", "connection", "show").lines().filter { it.startsWith("UniVPN") } +
        run("ip", "-o", "-4", "addr").lines().filter { network in it } +
        Path.of(System.getenv("XDG_RUNTIME_DIR"), "univpn").let { f -> if (Files.isDirectory(f)) Files.list(f).use { s -> s.map { "$it" }.toList() } else emptyList() }

    fun profile(file: String, values: Map<String, String> = emptyMap(), secrets: Map<SecretName, String> = emptyMap()): ProfileId = runBlocking {
        val imported = assertIs<ImportResult.Success>(ConfigImportService().parse(file, Files.readAllBytes(out.resolve(file)), CompanionFiles.NONE)).imported
        val service = ProfileService(SqliteProfileRepository(app.database), SqliteGroupRepository(app.database), app.vault)
        val draft = ProfileDraft(
            file, imported.protocol, null, imported.values + values, imported.secrets + secrets.mapValues { SecretValue.of(it.value) }, imported.config,
        )
        assertIs<Outcome.Ok<VpnProfile>>(service.create(draft)).value.id
    }

    fun profile(protocol: VpnProtocol, values: Map<String, String>, secrets: Map<SecretName, String> = emptyMap()): ProfileId = runBlocking {
        val service = ProfileService(SqliteProfileRepository(app.database), SqliteGroupRepository(app.database), app.vault)
        val defaults = ProtocolForm.fields(protocol).mapNotNull { f -> f.default?.let { f.key to it } }
        val draft = ProfileDraft("Test ${values.values.first()}", protocol, null, defaults.toMap() + values, secrets.mapValues { SecretValue.of(it.value) })
        assertIs<Outcome.Ok<VpnProfile>>(service.create(draft)).value.id
    }

    inline fun <reified T : ConnectionState> await(seconds: Int = 40): T = runBlocking {
        try {
            withTimeout(seconds.seconds) { connections.state.first { it is T } as T }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("Expected ${T::class.simpleName}, still ${connections.state.value}", e)
        }
    }

    fun connect(id: ProfileId) = assertTrue(connections.connect(id))
    fun history() = runBlocking { SqliteHistoryRepository(app.database).observeRecent(10).first() }

    fun disconnect() = runBlocking {
        connections.disconnect()
        withTimeout(20.seconds) { connections.state.first { it == ConnectionState.Disconnected } }
    }

    /** Kills a separate process while it is connected. NetworkManager must then clean up by itself. */
    fun crash(file: String) {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(
            java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
            "app.univpn.desktop.LiveCrashKt", out.resolve(file).toString(),
        ).redirectErrorStream(true).start()
        try {
            val connected = process.inputStream.bufferedReader().lineSequence().any { it == "CONNECTED" }
            assertTrue(connected, "The child process did not connect")
            assertTrue(leftovers().isNotEmpty())
        } finally {
            process.destroyForcibly().waitFor()
        }
        val deadline = System.nanoTime() + 10_000_000_000
        while (leftovers().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(200)
        assertEquals(emptyList(), leftovers(), "NetworkManager removes the connection of a dead client")
    }

    fun ping(address: String, count: Int = 2) = ProcessBuilder("ping", "-c", "$count", "-W", "2", address).redirectErrorStream(true).start().waitFor() == 0
}
