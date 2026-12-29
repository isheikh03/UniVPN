package app.univpn.engine.windowsclients

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.OpenVpnSyntax
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.domain.network
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineCapabilities
import app.univpn.engine.EngineEvent
import app.univpn.engine.EngineFeature
import app.univpn.engine.Guard
import app.univpn.engine.VpnEngine
import app.univpn.engine.clients.OpenVpnConfig
import app.univpn.engine.clients.OpenVpnSession
import app.univpn.engine.clients.TunnelDevice
import app.univpn.engine.collect
import app.univpn.platform.PlatformProbe
import app.univpn.platform.RuntimeFiles
import app.univpn.platform.windows.Adapter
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
            val outside = probe.waysOut().ipv6 != null
            if (outside && profile.network.blockIpv6) emit(EngineEvent.Note("Your network has IPv6. UniVPN blocks it while this VPN is connected."))
            val session = OpenVpnSession(profile, config, given, credentials, guard, probe, "Windows") { adapters().map { TunnelDevice(it.device.name, it.device.addresses, it.dns) } }
            run(session, this, config.text(outside), config.secretText(keys.mapValues { it.value.orEmpty() }))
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
            remember(openVpn.pid)
            val line = open(openVpn, port, password)
            control = line
            if (line == null) {
                out.emit(notStarted(logFile))
                return
            }
            val end = session.follow(line, out) ?: notStarted(logFile)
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

    /** What OpenVPN wrote before its control line was open. Usually it didn't like a line of the file. */
    private fun notStarted(file: Path): EngineEvent.Ended {
        val lines = try { Files.readAllLines(file, Charsets.ISO_8859_1) } catch (_: IOException) { emptyList() }
        lines.firstNotNullOfOrNull(OpenVpnSession::explain)?.let { return it }
        log.warn("OpenVPN stopped at once, after {} lines in its log", lines.size)
        return EngineEvent.Ended(EndReason.SYSTEM, "OpenVPN stopped right after its start. Install the newest version of OpenVPN Community and try again.")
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

    /** So that the next start can end an OpenVPN that a crash left behind. */
    private fun remember(pid: Long) {
        val started = ProcessHandle.of(pid).flatMap { it.info().startInstant() }.map { it.toEpochMilli() }.orElse(0)
        Files.writeString(record, "$pid $started")
    }

    override suspend fun cleanUp() = withContext(Dispatchers.IO) {
        try {
            RuntimeFiles(folder).removeLeftovers()
            if (Files.notExists(record)) return@withContext
            val (pid, started) = Files.readString(record).trim().split(' ').map(String::toLong)
            // Windows gives the numbers of ended processes to new ones, so the time has to match too.
            val left = ProcessHandle.of(pid).filter { it.info().startInstant().map { t -> t.toEpochMilli() }.orElse(-1) == started }
            if (left.isPresent) {
                log.warn("Ending an OpenVPN of an earlier session")
                left.get().destroyForcibly()
            }
            Files.deleteIfExists(record)
            Unit
        } catch (e: IOException) {
            log.warn("Could not clean up after OpenVPN: {}", e.javaClass.simpleName)
        } catch (_: RuntimeException) {
            Files.deleteIfExists(record)
        }
    }

    private companion object {
        const val START_TRIES = 60
        const val STOP_TRIES = 30
        const val START_PAUSE = 200L
    }
}
