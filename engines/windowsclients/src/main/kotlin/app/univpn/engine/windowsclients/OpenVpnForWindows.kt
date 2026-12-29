package app.univpn.engine.windowsclients

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.OpenVpnSyntax
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.TunnelInfo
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
import java.util.Base64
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
        val given = credentials.collect(
            buildList {
                if (config.needsPassword) add(PromptField(SecretName.PASSWORD, "Password"))
                if (config.needsPassphrase) add(PromptField(SecretName.KEY_PASSPHRASE, "Key passphrase"))
                config.challenge?.let { add(PromptField(CHALLENGE, it.question, it.visible, oneTime = true)) }
            },
        )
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
            Session(profile, config, given, credentials, guard).run(this, config.text(outside), config.secretText(keys.mapValues { it.value.orEmpty() }))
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

    private inner class Session(
        private val profile: VpnProfile, private val config: OpenVpnConfig, private val given: Map<SecretName, SecretValue>, private val credentials: CredentialSource,
        private val guard: Guard?,
    ) {
        private var trouble: EngineEvent.Ended? = null
        private var tunnel: TunnelInfo? = null
        private var challenge: String? = null
        private var tries = 0
        private var signedIn = false
        private val meter = SilenceMeter()

        suspend fun run(out: FlowCollector<EngineEvent>, text: String, secrets: String) {
            val files = RuntimeFiles(folder)
            var running: RunningOpenVpn? = null
            var control: Management? = null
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
                for (message in line.lines) {
                    val end = handle(message, line, out) ?: continue
                    log.atInfo().addKeyValue("reason", end.reason).log("OpenVPN session ended")
                    out.emit(end)
                    return
                }
                out.emit(
                    if (tunnel != null) EngineEvent.Ended(EndReason.LOST, "The connection to the server was lost.")
                    else trouble ?: notStarted(logFile),
                )
            } finally {
                withContext(NonCancellable) {
                    control?.send("signal SIGTERM")
                    running?.let { stop(it, asked = control != null) }
                    control?.close()
                    files.close()
                }
            }
        }

        private suspend fun open(running: RunningOpenVpn, port: Int, password: String): Management? {
            repeat(START_TRIES) {
                Management.open(port, password) { running.listensAt(port) }?.let { return it }
                if (!running.isAlive) return null
                delay(START_PAUSE)
            }
            return null
        }

        /** Null as long as the session goes on. */
        private suspend fun handle(message: String, line: Management, out: FlowCollector<EngineEvent>): EngineEvent.Ended? {
            val kind = message.substringBefore(':')
            val text = message.substringAfter(':', "")
            when (kind) {
                ">HOLD" -> {
                    // It waits like this before the first try and before every other one.
                    if (tries++ == 0) listOf("state on", "log on", "bytecount 1").forEach(line::send)
                    if (tries > config.servers + if (signedIn) 1 else 0) return trouble ?: UNREACHABLE
                    line.send("hold release")
                }
                ">PASSWORD" -> return password(text, line, out)
                ">STATE" -> return state(text.split(','), out)
                ">BYTECOUNT" -> if (tunnel != null) {
                    val (received, sent) = text.split(',').map { it.toLongOrNull() ?: 0 }
                    out.emit(EngineEvent.Traffic(received, sent, meter.responding(received, sent)))
                    // Another network can bring IPv6 later.
                    if (guard == null && profile.network.blockIpv6 && ++rounds % IPV6_EVERY == 0 && bypassed()) return IPV6_LEAK
                }
                ">LOG" -> explain(text)?.let { trouble = it }
                ">FATAL" -> return trouble ?: EngineEvent.Ended(EndReason.SYSTEM, "OpenVPN stopped: ${text.take(200)}")
                ">INFOMSG" -> if ("WEB_AUTH" in text || "OPEN_URL" in text) return EngineEvent.Ended(EndReason.CONFIGURATION, "This server wants you to sign in with a web browser, which UniVPN doesn't support yet.")
            }
            return null
        }

        private var rounds = 0
        private suspend fun bypassed(): Boolean = probe.waysOut().ipv6.let { it != null && it != tunnel?.device }

        private suspend fun password(text: String, line: Management, out: FlowCollector<EngineEvent>): EngineEvent.Ended? {
            when {
                text.startsWith("Need 'Auth'") -> {
                    out.emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "The server answered. Signing in."))
                    signedIn = true
                    line.answer("username", "Auth", profile.username.orEmpty().toCharArray())
                    val reply = challenge?.also { challenge = null }?.toCharArray() ?: signIn(text)
                    line.answer("password", "Auth", reply)
                    reply.fill('\u0000')
                }
                text.startsWith("Need 'Private Key'") -> given[SecretName.KEY_PASSPHRASE]?.use { line.answer("password", "Private Key", it) }
                    ?: return EngineEvent.Ended(EndReason.CONFIGURATION, "The private key of this profile has a passphrase. Import the file again and enter it.")
                text.startsWith("Need ") -> return EngineEvent.Ended(EndReason.CONFIGURATION, "This profile connects through a proxy that needs its own sign-in, which isn't supported.")
                text.startsWith("Verification Failed: 'Private Key'") -> return EngineEvent.Ended(EndReason.AUTHENTICATION, "The key passphrase isn't right.", canAskAgain = true)
                text.startsWith("Verification Failed: 'Auth'") -> {
                    val next = DYNAMIC.find(text) ?: return REFUSED
                    val (flags, state, question) = next.destructured
                    val field = PromptField(CHALLENGE, "Response", visible = 'E' in flags, oneTime = true)
                    val answer = credentials.ask(CredentialPrompt(listOf(field), question)) ?: return EngineEvent.Ended(EndReason.CANCELLED, "Cancelled.")
                    challenge = "CRV1::$state::" + answer.getValue(CHALLENGE).consume { String(it) }
                    tries = 1
                }
            }
            return null
        }

        /** With a static challenge the answer goes along with the password, in one of two formats. */
        private fun signIn(need: String): CharArray {
            val response = given[CHALLENGE]?.use { String(it) }
            return given.getValue(SecretName.PASSWORD).use { password ->
                if (response == null) password.copyOf()
                else if ((STATIC.find(need)?.groupValues?.get(1)?.toIntOrNull() ?: 0) and 2 != 0) (String(password) + response).toCharArray()
                else "SCRV1:${base64(String(password))}:${base64(response)}".toCharArray()
            }
        }

        private suspend fun state(fields: List<String>, out: FlowCollector<EngineEvent>): EngineEvent.Ended? {
            when (fields.getOrNull(1)) {
                "RECONNECTING", "EXITING" -> {
                    if (tunnel != null) return EngineEvent.Ended(EndReason.LOST, "The connection to the server was lost.")
                    if (trouble == null && fields.getOrNull(2).orEmpty().contains("tls-error")) trouble = UNREACHABLE
                }
                "CONNECTED" -> {
                    // One strange route from the server is enough for "with errors", so what Windows did is what counts.
                    val complete = fields.getOrNull(2) == "SUCCESS"
                    val found = tunnel(listOfNotNull(fields.getOrNull(3), fields.getOrNull(8)).filter(String::isNotEmpty))
                        ?: return EngineEvent.Ended(EndReason.SYSTEM, "OpenVPN reported a connection, but Windows doesn't show it.")
                    if (profile.network.blockIpv6 && found.ipv6Bypasses) return IPV6_LEAK
                    if (!complete && profile.network.allTraffic && !found.carriesInternet) return EngineEvent.Ended(EndReason.SYSTEM, "The server accepted you, but Windows didn't take the VPN's routes. Restart the computer, or install OpenVPN again.")
                    tunnel = found
                    if (!complete) out.emit(EngineEvent.Note("Windows didn't take every route of this VPN, so some of its networks may not be reachable."))
                    if (profile.network.allTraffic && !found.carriesInternet) out.emit(EngineEvent.Note("The VPN is connected, but Windows still sends internet traffic another way."))
                    out.emit(EngineEvent.Connected(found))
                }
            }
            return null
        }

        /** Reads back from Windows what the connection really does. Routes can take a moment. */
        private suspend fun tunnel(addresses: List<String>): TunnelInfo? {
            var best: TunnelInfo? = null
            repeat(ADDRESS_TRIES) {
                val adapter = adapters().firstOrNull { a -> a.device.addresses.any { it.substringBefore('/') in addresses } }
                if (adapter != null) {
                    val name = adapter.device.name
                    val ways = probe.waysOut()
                    val found = TunnelInfo(name, adapter.device.addresses, ways.ipv4 == name, guard == null && ways.ipv6 != null && ways.ipv6 != name, dns = adapter.dns)
                    if (found.carriesInternet == profile.network.allTraffic && !found.ipv6Bypasses) return found
                    best = found
                }
                delay(START_PAUSE)
            }
            return best
        }

    }

    /** What OpenVPN wrote before its control line was open. Usually it didn't like a line of the file. */
    private fun notStarted(file: Path): EngineEvent.Ended {
        val lines = try { Files.readAllLines(file, Charsets.ISO_8859_1) } catch (_: IOException) { emptyList() }
        lines.firstNotNullOfOrNull(::explain)?.let { return it }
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

    internal companion object {
        val CHALLENGE = SecretName("challenge-response")
        private const val START_TRIES = 60
        private const val STOP_TRIES = 30
        private const val START_PAUSE = 200L
        private const val ADDRESS_TRIES = 40
        private const val IPV6_EVERY = 10
        private val STATIC = Regex(" SC:(\\d+),")
        private val DYNAMIC = Regex("\\['CRV1:([^:]*):([^:]*):[^:]*:(.*)'")
        private val REFUSED = EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true)
        private val UNREACHABLE = EngineEvent.Ended(EndReason.UNREACHABLE, "The server doesn't answer. It may be offline, or your network may block it.")
        private val IPV6_LEAK = EngineEvent.Ended(
            EndReason.CONFIGURATION,
            "Your network has IPv6 that this VPN doesn't carry, and it couldn't be blocked. To connect anyway, set \"IPv6 that the VPN doesn't carry\" in the profile to \"${FieldKeys.IPV6_ALLOW}\".",
        )

        private fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

        /** What a line of OpenVPN's log means for the user, if it says why the connection fails. */
        fun explain(line: String): EngineEvent.Ended? = when {
            "VERIFY ERROR" in line || "certificate verify failed" in line || "VERIFY KU ERROR" in line || "VERIFY EKU ERROR" in line || "VERIFY X509NAME ERROR" in line ->
                EngineEvent.Ended(EndReason.CONFIGURATION, "The server's certificate doesn't match this profile, so UniVPN did not sign in.")
            "Cannot resolve host" in line -> EngineEvent.Ended(EndReason.UNREACHABLE, "The server's name can't be found. Check your internet connection and the server address.")
            "Options error:" in line -> EngineEvent.Ended(EndReason.CONFIGURATION, "OpenVPN doesn't accept this file: ${line.substringAfter("Options error:").trim().take(160)}")
            "adapters on this system are currently in use" in line || "There are no TAP-Windows" in line || "Failed to create" in line && "adapter" in line ->
                EngineEvent.Ended(EndReason.SYSTEM, "OpenVPN has no free network adapter. Close other OpenVPN programs, or install OpenVPN again.")
            "cannot load inline certificate" in line || "Cannot load private key" in line || "private key does not match" in line ->
                EngineEvent.Ended(EndReason.CONFIGURATION, "The certificate and the private key of this profile don't work together. Import the file again.")
            else -> null
        }
    }
}

/** Notices when data goes out but nothing comes back. */
internal class SilenceMeter(private val nanos: () -> Long = System::nanoTime) {
    private var heard = nanos()
    private var received = -1L
    private var sentThen = 0L

    fun responding(received: Long, sent: Long): Boolean {
        if (received != this.received) {
            this.received = received
            heard = nanos()
            sentThen = sent
        }
        return nanos() - heard <= 15_000_000_000 || sent - sentThen < 1_000
    }
}
