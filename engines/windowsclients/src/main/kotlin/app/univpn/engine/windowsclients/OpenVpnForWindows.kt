package app.univpn.engine.windowsclients

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.OpenVpnSyntax
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineCapabilities
import app.univpn.engine.EngineEvent
import app.univpn.engine.EngineFeature
import app.univpn.engine.Guard
import app.univpn.engine.VpnEngine
import app.univpn.engine.clients.OpenVpnConfig
import app.univpn.engine.clients.OpenVpnHabits
import app.univpn.engine.clients.OpenVpnSession
import app.univpn.engine.clients.TunnelDevice
import app.univpn.engine.collect
import app.univpn.platform.PlatformProbe
import app.univpn.platform.RuntimeFiles
import app.univpn.platform.windows.Adapter
import app.univpn.platform.windows.WindowsException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.HexFormat

/** Connects OpenVPN profiles with the official OpenVPN for Windows. [folder] is UniVPN's own and closed to other users. */
class OpenVpnForWindows(
    private val program: OpenVpnProgram,
    private val folder: Path,
    private val probe: PlatformProbe,
    private val adapters: () -> List<Adapter>,
) : VpnEngine {
    private val log = LoggerFactory.getLogger(javaClass)
    private val habits = OpenVpnHabits()
    private val record = folder.resolve("openvpn.session")
    override val id = "windows-openvpn"
    override val displayName = "OpenVPN"
    override val protocols = setOf(VpnProtocol.OPENVPN)
    override val capabilities = EngineCapabilities(
        setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS, EngineFeature.MFA, EngineFeature.KILL_SWITCH, EngineFeature.SPLIT_TUNNEL, EngineFeature.CUSTOM_DNS, EngineFeature.IPV6),
    )

    override suspend fun checkAvailability(): EngineAvailability = withContext(Dispatchers.IO) { program.availability() }
    override fun validate(profile: VpnProfile): List<String> = OpenVpnConfig(profile).problems
    override fun servers(profile: VpnProfile): List<String> = OpenVpnConfig(profile).serverNames

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        val config = OpenVpnConfig(profile, guard)
        emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Getting your sign-in details."))
        val given = credentials.collect(config.questions)
        if (given == null) {
            emit(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
            return@flow
        }
        try {
            val keys = config.keys.mapValues { (_, name) -> credentials.stored(name)?.consume { String(it) } }
            if (keys.values.any { it == null }) {
                emit(EngineEvent.Ended(EndReason.CONFIGURATION, "A key of this profile is missing from the Windows Credential Manager. Import the file again."))
                return@flow
            }
            val secrets = config.secretText(keys.mapValues { it.value.orEmpty() })
            habits.run(profile.id, config, probe) { expected ->
                val session = OpenVpnSession(profile, config, given, credentials, guard, probe, "Windows", expected) { adapters().map { TunnelDevice(it.device.name, it.device.addresses, it.dns) } }
                run(session, this, config.text(expected.ipv6, expected.internet), secrets)
                session
            }
        } catch (e: OpenVpnStartException) {
            log.warn("OpenVPN did not start: {}", e.message)
            emit(EngineEvent.Ended(if (e.needsPermission) EndReason.PERMISSION else EndReason.SYSTEM, e.message))
        } catch (e: IOException) {
            log.error("Could not start OpenVPN", e)
            emit(EngineEvent.Ended(EndReason.SYSTEM, "OpenVPN couldn't be started. The logs have the details."))
        } finally {
            given.values.forEach(SecretValue::close)
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun run(session: OpenVpnSession, out: FlowCollector<EngineEvent>, text: String, secrets: String) {
        val files = RuntimeFiles(folder)
        var running: RunningOpenVpn? = null
        var control: SocketManagement? = null
        try {
            out.emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Starting OpenVPN."))
            val port = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { it.localPort }
            // Only protects the control line of this one session. The keys go through OpenVPN's input and are never in a file.
            val password = HexFormat.of().formatHex(ByteArray(24).also(SecureRandom()::nextBytes))
            val passwordFile = files.write("control", "$password\n".toByteArray())
            val logFile = passwordFile.resolveSibling("openvpn.log")
            val settings = files.write(
                "settings",
                // The log comes first, so that complaints about the rest get into it.
                (listOf(
                    listOf("log", "$logFile"), listOf("management", "127.0.0.1", "$port", "$passwordFile"),
                    listOf("management-hold"), listOf("management-query-passwords"), listOf("management-signal"), listOf("suppress-timestamps"),
                ).joinToString("") { OpenVpnSyntax.join(it) + "\n" } + text).toByteArray(),
            )
            // Company profiles are too long for the service, so only the keys go this way, and the rest is in the file.
            val openVpn = program.start(folder, listOf("--config", "stdin"), OpenVpnSyntax.join(listOf("config", "${folder.relativize(settings)}")) + "\n" + secrets)
            running = openVpn
            Files.writeString(record, "${openVpn.pid} ${openVpn.started}")
            val line = open(openVpn, port, password)
            control = line
            if (line == null) {
                out.emit(notStarted(logFile))
                return
            }
            val end = session.follow(line, out) ?: notStarted(logFile)
            if (session.startAgain) return
            log.atInfo().addKeyValue("reason", end.reason).log("OpenVPN session ended")
            out.emit(end)
        } finally {
            withContext(NonCancellable) {
                control?.send("signal SIGTERM")
                running?.let { stop(it, asked = control != null) }
                control?.close()
                files.close()
            }
        }
    }

    private suspend fun open(running: RunningOpenVpn, port: Int, password: String): SocketManagement? {
        repeat(START_TRIES) {
            SocketManagement.open(port, password) { running.listensAt(port) }?.let { return it }
            if (!running.isAlive) return null
            delay(START_PAUSE)
        }
        return null
    }

    /** What OpenVPN wrote when it ended without a reason on its control line. Usually it didn't like a line of the file. */
    private fun notStarted(file: Path): EngineEvent.Ended {
        val lines = try { Files.readAllLines(file, Charsets.ISO_8859_1) } catch (_: IOException) { emptyList() }
        lines.firstNotNullOfOrNull(OpenVpnSession::explain)?.let { return it }
        val words = lines.filter(String::isNotBlank).mapNotNull(OpenVpnSession::withoutSecrets).takeLast(LAST_WORDS)
        log.warn("OpenVPN gave no reason that UniVPN knows. The end of its log:\n{}", words.joinToString("\n").ifEmpty { "(empty)" })
        val hint = words.lastOrNull { TROUBLE.containsMatchIn(it) }
        return EngineEvent.Ended(
            EndReason.SYSTEM,
            if (hint != null) "OpenVPN stopped right after its start: ${hint.take(200)}"
            else "OpenVPN stopped right after its start, without a reason. Install the newest version of OpenVPN Community and try again. The logs have the details.",
        )
    }

    private suspend fun stop(running: RunningOpenVpn, asked: Boolean) {
        if (asked) repeat(STOP_TRIES) { if (running.isAlive) delay(START_PAUSE) }
        if (running.isAlive) {
            log.warn("OpenVPN did not stop by itself")
            running.kill()
            repeat(STOP_TRIES) { if (running.isAlive) delay(START_PAUSE) }
        }
        running.close()
        Files.deleteIfExists(record)
    }

    /** Ends an OpenVPN that a crash left behind. */
    override suspend fun cleanUp() = withContext(Dispatchers.IO) {
        try {
            RuntimeFiles(folder).removeLeftovers()
            if (Files.notExists(record)) return@withContext
            val (pid, started) = Files.readString(record).trim().split(' ').map(String::toLong)
            if (program.end(pid, started)) log.warn("Ended an OpenVPN of an earlier session")
            Files.deleteIfExists(record)
            Unit
        } catch (e: IOException) {
            log.warn("Could not clean up after OpenVPN: {}", e.javaClass.simpleName)
        } catch (_: RuntimeException) {
            // Not a record that this version writes.
            Files.deleteIfExists(record)
        } catch (e: WindowsException) {
            log.warn("An OpenVPN of an earlier session can't be ended: {}", e.message)
            Files.deleteIfExists(record)
        }
    }

    private companion object {
        const val START_TRIES = 60
        const val STOP_TRIES = 30
        const val START_PAUSE = 200L
        const val LAST_WORDS = 30
        val TROUBLE = Regex("error|cannot|can't|could not|fail|denied", RegexOption.IGNORE_CASE)
    }
}
