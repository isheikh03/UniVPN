package app.univpn.engine.windowsclients

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.FieldKeys
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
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
import app.univpn.engine.clients.SilenceMeter
import app.univpn.engine.collect
import app.univpn.engine.openconnect.FortiGate
import app.univpn.engine.openconnect.GatewaySignIn
import app.univpn.engine.openconnect.OpenConnectSignIn
import app.univpn.engine.openconnect.SignInResult
import app.univpn.engine.openconnect.SignedIn
import app.univpn.engine.openconnect.TrustedServers
import app.univpn.platform.PlatformProbe
import app.univpn.platform.RuntimeFiles
import app.univpn.platform.windows.Adapter
import app.univpn.platform.windows.AdapterCounters
import app.univpn.platform.windows.Adapters
import app.univpn.platform.windows.WindowsException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Connects Cisco AnyConnect and Fortinet SSL VPN gateways with the OpenConnect that comes with UniVPN for Windows. The
 * sign-in runs as the normal user. Only the tunnel needs an administrator, and gets no password. [folder] is private to the user.
 */
class OpenConnectForWindows internal constructor(
    private val tunnel: OpenConnectTunnel,
    private val folder: Path,
    private val signIn: () -> GatewaySignIn,
    private val probe: PlatformProbe,
    private val adapters: () -> List<Adapter>,
    private val counters: (String) -> AdapterCounters?,
    private val tick: Duration = 1.seconds,
) : VpnEngine {
    private constructor(tunnel: OpenConnectTunnel, folder: Path, trusted: Path, probe: PlatformProbe) : this(
        tunnel, folder, { GatewaySignIn(TrustedServers(trusted), OpenConnectSignIn("${tunnel.program}", textOfPrograms())) }, probe, Adapters::read, Adapters::counters,
    )

    /** [launcher] is UniVPN's own program file, and [trusted] the list of servers whose certificate the user has confirmed. */
    constructor(launcher: Path?, folder: Path, trusted: Path, probe: PlatformProbe) : this(ElevatedOpenConnect(launcher), folder, trusted, probe)

    private val log = LoggerFactory.getLogger(javaClass)
    override val id = "windows-openconnect"
    override val displayName = "OpenConnect"
    override val protocols = setOf(VpnProtocol.ANYCONNECT, VpnProtocol.FORTINET)
    override val capabilities = EngineCapabilities(
        setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS, EngineFeature.MFA, EngineFeature.KILL_SWITCH, EngineFeature.SPLIT_TUNNEL, EngineFeature.CUSTOM_DNS, EngineFeature.IPV6),
    )

    override suspend fun checkAvailability(): EngineAvailability = withContext(Dispatchers.IO) { tunnel.availability() }

    override suspend fun recognize(server: ServerAddress): VpnProtocol? =
        withContext(Dispatchers.IO) { VpnProtocol.FORTINET.takeIf { FortiGate.answers(server) } }

    override fun validate(profile: VpnProfile): List<String> = buildList {
        if (profile.server == null) add("Enter the server address of this profile.")
        if (profile.username.isNullOrBlank()) add("Enter a username for this profile.")
    }

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Getting your sign-in details."))
        val given = credentials.collect(listOf(PromptField(SecretName.PASSWORD, "Password")))
        if (given == null) {
            emit(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
            return@flow
        }
        val files = RuntimeFiles(folder)
        try {
            emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Signing in to the server."))
            val authority = profile.options[FieldKeys.CA_CERTIFICATE]?.takeIf { it.isNotBlank() }?.let { files.write("ca", (it.trim() + "\n").toByteArray()) }
            when (val result = signIn().run(profile, authority, given.getValue(SecretName.PASSWORD), credentials) { guard?.resolve(it) }) {
                is SignInResult.Ok -> session(profile, result.session, guard)
                is SignInResult.Stop -> emit(result.ended)
            }
        } catch (e: WindowsException) {
            log.error("Could not run OpenConnect: {}, error {}", e.what, e.code)
            emit(EngineEvent.Ended(EndReason.SYSTEM, "Windows couldn't start the VPN (error ${e.code}). Restart the computer and try again."))
        } catch (e: IOException) {
            log.error("Could not run OpenConnect", e)
            emit(EngineEvent.Ended(EndReason.SYSTEM, "The VPN couldn't be started. The logs have the details."))
        } finally {
            files.close()
            given.values.forEach(SecretValue::close)
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun FlowCollector<EngineEvent>.session(profile: VpnProfile, signedIn: SignedIn, guard: Guard?) {
        val options = profile.network
        val request = OpenConnectRequest(
            GatewaySignIn.protocol(profile), signedIn.gateway.let { if ("://" in it) it else "https://$it" }, signedIn.fingerprint, signedIn.resolve, signedIn.cookie,
            options.allTraffic, stopIpv6 = options.allTraffic && options.blockIpv6 && probe.waysOut().ipv6 != null, options.include, options.exclude, options.dns,
        )
        request.problem?.let {
            log.error("The sign-in gave something unexpected: {}", it)
            return emit(EngineEvent.Ended(EndReason.SYSTEM, "The server accepted your sign-in, but its answer has a form that UniVPN doesn't know ($it)."))
        }
        emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, if (tunnel.isAllowed) "Starting the connection." else "Windows asks for an administrator's permission. This is needed only once."))
        val running = tunnel.start(request) ?: return emit(EngineEvent.Ended(EndReason.PERMISSION, "Windows needs an administrator's permission once for this type of VPN. Connect again and select Yes when it asks."))
        try {
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Setting up the tunnel."))
            emit(follow(profile, running, guard))
        } finally {
            withContext(NonCancellable) {
                try { running.close() } catch (e: IOException) { log.warn("The VPN did not end properly: {}", e.message) }
            }
        }
    }

    private suspend fun FlowCollector<EngineEvent>.follow(profile: VpnProfile, running: RunningOpenConnect, guard: Guard?): EngineEvent.Ended {
        val said = ArrayDeque<String>()
        var tunnel: TunnelInfo? = null
        var internet = false
        var away = false
        var round = 0
        val started = System.nanoTime()
        val meter = SilenceMeter()
        while (true) {
            val news = withTimeoutOrNull(tick) { running.news.receiveCatching() }
            if (news == null) {
                val name = tunnel?.device
                if (name == null) {
                    if (System.nanoTime() - started > TUNNEL_TIME.inWholeNanoseconds) return NO_TUNNEL
                    continue
                }
                counters(name)?.let { emit(EngineEvent.Traffic(it.received, it.sent, !away && meter.responding(it.received, it.sent))) }
                // Another network can bring IPv6 later.
                if (guard == null && internet && profile.network.blockIpv6 && ++round % IPV6_EVERY == 0) probe.waysOut().ipv6.let { if (it != null && it != name) return IPV6_LEAK }
                continue
            }
            val line = news.getOrNull() ?: return ended(said, connected = tunnel != null)
            val text = line.substringAfter(' ', "")
            when (line.substringBefore(' ')) {
                "say" -> { said += text; if (said.size > REMEMBERED) said.removeFirst() }
                "lost" -> away = true
                "back" -> away = false
                "ended" -> return ended(said, connected = tunnel != null)
                "failed" -> {
                    log.error("The part with administrator rights stopped: {}", text)
                    return EngineEvent.Ended(EndReason.SYSTEM, "The server accepted your sign-in, but Windows couldn't set up the VPN ($text).")
                }
                "up" -> {
                    internet = text == "all"
                    val found = info(internet, guard) ?: return EngineEvent.Ended(EndReason.SYSTEM, "OpenConnect reported a connection, but Windows doesn't show it.")
                    if (internet && profile.network.blockIpv6 && found.ipv6Bypasses) return IPV6_LEAK
                    tunnel = found
                    if (internet && !found.carriesInternet) emit(EngineEvent.Note("The VPN is connected, but Windows still sends internet traffic another way."))
                    if (!internet && profile.network.allTraffic) emit(EngineEvent.Note(if (guard == null) OWN_NETWORKS else OWN_NETWORKS_ONLY))
                    emit(EngineEvent.Connected(found))
                }
            }
        }
    }

    /** Reads back from Windows what the connection really does. Addresses and routes can take a moment. */
    private suspend fun info(internet: Boolean, guard: Guard?): TunnelInfo? {
        val name = OpenConnectRequest.ADAPTER
        var best: TunnelInfo? = null
        repeat(ADDRESS_TRIES) {
            adapters().firstOrNull { it.device.name == name && it.device.addresses.any { a -> !a.startsWith("fe80:") } }?.let { adapter ->
                val ways = probe.waysOut()
                val found = TunnelInfo(name, adapter.device.addresses, ways.ipv4 == name, guard == null && ways.ipv6 != null && ways.ipv6 != name, dns = adapter.dns)
                if (found.carriesInternet == internet && !found.ipv6Bypasses) return found
                best = found
            }
            delay(PAUSE)
        }
        return best
    }

    private fun ended(said: List<String>, connected: Boolean): EngineEvent.Ended {
        val known = explain(said)
        if (known == null) log.warn("OpenConnect ended after {} lines", said.size)
        return known ?: if (connected) LOST else NO_SESSION
    }

    override suspend fun cleanUp() = withContext(Dispatchers.IO) { RuntimeFiles(folder).removeLeftovers() }

    internal companion object {
        private const val REMEMBERED = 50
        private const val IPV6_EVERY = 10
        private const val ADDRESS_TRIES = 40
        private val PAUSE = 200.milliseconds
        private val TUNNEL_TIME = 60.seconds
        private val LOST = EngineEvent.Ended(EndReason.LOST, "The connection to the server was lost.")
        private val NO_TUNNEL = EngineEvent.Ended(EndReason.UNREACHABLE, "The server accepted your sign-in, but the VPN tunnel wasn't ready in time. If this happens again, restart your computer.")
        private const val OWN_NETWORKS = "This VPN carries only its own networks. Everything else uses your normal connection."
        private const val OWN_NETWORKS_ONLY = "This VPN carries only its own networks, and the kill switch blocks everything else. To use the internet too, turn the kill switch off in the profile."
        private val NO_SESSION = EngineEvent.Ended(EndReason.UNREACHABLE, "The server ended the session right after the sign-in.")
        private val IPV6_LEAK = EngineEvent.Ended(
            EndReason.CONFIGURATION,
            "Your network has IPv6 that this VPN doesn't carry, and it couldn't be blocked. To connect anyway, set \"IPv6 that the VPN doesn't carry\" in the profile to \"${FieldKeys.IPV6_ALLOW}\".",
        )

        /** Programs like OpenConnect read their input in the language settings of Windows. */
        private fun textOfPrograms(): Charset = System.getProperty("native.encoding")?.let(Charset::forName) ?: Charset.defaultCharset()

        /** What OpenConnect's last lines mean for the user, if they say why it ended. */
        fun explain(lines: List<String>): EngineEvent.Ended? {
            fun said(vararg parts: String) = lines.any { line -> parts.any { line.contains(it, ignoreCase = true) } }
            return when {
                said("Wintun adapter", "Failed to create Wintun", "wintun.dll", "Is the driver installed") ->
                    EngineEvent.Ended(EndReason.SYSTEM, "Windows didn't create the VPN's network adapter. Restart the computer and try again.")
                said("is UP and using our IP") ->
                    EngineEvent.Ended(EndReason.SYSTEM, "Another network adapter of this computer already has the VPN's address. Close other VPN programs and try again.")
                said("specified via --servercert") -> EngineEvent.Ended(EndReason.CONFIGURATION, "The server's certificate changed during the sign-in, so UniVPN stopped.")
                said("Cookie was rejected", "Cookie is no longer valid", "session terminated", "Session expired") ->
                    EngineEvent.Ended(EndReason.LOST, "The server ended the session. Connect again to sign in.")
                else -> null
            }
        }
    }
}
