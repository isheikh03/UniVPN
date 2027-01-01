package app.univpn.engine.remoteaccess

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
import app.univpn.engine.collect
import app.univpn.platform.PlatformProbe
import app.univpn.platform.WaysOut
import app.univpn.platform.windows.Adapter
import app.univpn.platform.windows.DialStep
import app.univpn.platform.windows.RemoteAccess
import app.univpn.platform.windows.RemoteAccessCounters
import app.univpn.platform.windows.RemoteAccessEntry
import app.univpn.platform.windows.RemoteAccessKind
import app.univpn.platform.windows.WindowsException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Connects IKEv2, L2TP and SSTP with the VPN client that is part of Windows. Needs no administrator rights. */
class RemoteAccessEngine(
    private val protocol: VpnProtocol,
    private val windows: RemoteAccess,
    private val probe: PlatformProbe,
    private val adapters: () -> List<Adapter>,
    private val pause: Duration = 1.seconds,
    private val linkWait: Duration = 40.seconds,
) : VpnEngine {
    private val log = LoggerFactory.getLogger(javaClass)
    private val kind = KINDS.getValue(protocol)
    override val id = "windows-${kind.name.lowercase()}"
    override val displayName = protocol.displayName
    override val protocols = setOf(protocol)
    override val capabilities = EngineCapabilities(
        setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS, EngineFeature.SPLIT_TUNNEL, EngineFeature.CUSTOM_DNS, EngineFeature.IPV6) +
            if (kind == RemoteAccessKind.SSTP) emptySet() else setOf(EngineFeature.KILL_SWITCH),
    )

    override suspend fun checkAvailability(): EngineAvailability = EngineAvailability.Available(null)

    /** What Windows, or UniVPN on Windows, can't do is refused. Leaving it out silently could send traffic where the user doesn't want it. */
    override fun validate(profile: VpnProfile): List<String> = buildList {
        val network = profile.network
        val server = profile.server
        if (server == null) add("Enter the server address of this profile.")
        else if (address(server).length > MAX_SERVER) add("The server address is too long for Windows.")
        if (profile.username.isNullOrBlank()) add("Enter a username for this profile.")
        else if (profile.username.orEmpty().length > MAX_TEXT) add("The username is too long for Windows.")
        if (kind == RemoteAccessKind.L2TP && SecretName.PRESHARED_KEY !in profile.secrets) add("Enter the shared key of this profile.")
        if (!profile.options[FieldKeys.CA_CERTIFICATE].isNullOrBlank()) {
            add("Windows only accepts certificates that are installed on the computer. Install your company's certificate for the local computer, under \"Trusted Root Certification Authorities\", and remove it from this profile.")
        }
        if (!profile.options[FieldKeys.REMOTE_ID].isNullOrBlank() && profile.options[FieldKeys.REMOTE_ID] != server?.host) {
            add("Windows expects the server's certificate to have the name of its address. Use that name as the server address, and leave the remote ID empty.")
        }
        if (network.include.isNotEmpty()) add("\"Also send through the VPN\" doesn't work on Windows yet. Remove the networks there, or send all traffic.")
        if (network.exclude.isNotEmpty()) add("\"Keep outside the VPN\" doesn't work on Windows yet. Remove the networks there.")
        if (network.dns.size > 2 || network.dns.any { ':' in it }) add("On Windows, enter at most two DNS servers, with IPv4 addresses.")
        if (network.killSwitch && kind == RemoteAccessKind.SSTP) add("SSTP has no kill switch. Turn it off in the profile to connect.")
    }

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Getting your sign-in details."))
        val wanted = listOfNotNull(PromptField(SecretName.PASSWORD, "Password"), if (kind == RemoteAccessKind.L2TP) PromptField(SecretName.PRESHARED_KEY, "Shared key") else null)
        val given = credentials.collect(wanted)
        if (given == null) {
            emit(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
            return@flow
        }
        try {
            run(profile, given, guard)
        } catch (e: WindowsException) {
            log.atWarn().addKeyValue("code", e.code).log("{} failed", e.what)
            emit(explain(e.code, reached = false))
        } catch (e: IOException) {
            log.error("Could not prepare the connection", e)
            emit(EngineEvent.Ended(EndReason.SYSTEM, "UniVPN couldn't prepare the connection. Its data folder isn't writable."))
        } finally {
            given.values.forEach(SecretValue::close)
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun FlowCollector<EngineEvent>.run(profile: VpnProfile, given: Map<SecretName, SecretValue>, guard: Guard?) {
        val password = given.getValue(SecretName.PASSWORD)
        if (given.values.any { secret -> secret.use { it.size } > MAX_TEXT }) {
            emit(EngineEvent.Ended(EndReason.CONFIGURATION, "The password or shared key is too long for Windows, which accepts $MAX_TEXT characters."))
            return
        }
        val network = profile.network
        val name = entryName(profile.name)
        var connection: Long? = null
        try {
            val entry = RemoteAccessEntry(name, kind, address(reachable(checkNotNull(profile.server), guard)), network.allTraffic, network.dns)
            val shared = given[SecretName.PRESHARED_KEY]
            if (shared == null) windows.save(entry, null) else shared.use { windows.save(entry, it) }
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Starting ${protocol.displayName}."))
            val steps = Channel<DialStep>(Channel.UNLIMITED)
            val dialed = password.use { windows.dial(name, profile.username.orEmpty(), it) { step -> steps.trySend(step) } }
            connection = dialed
            val failure = dial(dialed, steps, guard)
            if (failure != null) {
                emit(failure)
                return
            }
            val tunnel = tunnel(name, network.allTraffic, guard)
            if (tunnel == null) {
                emit(EngineEvent.Ended(EndReason.SYSTEM, "Windows reported a connection, but it has no network address."))
                return
            }
            if (network.blockIpv6 && tunnel.ipv6Bypasses) {
                emit(IPV6_LEAK)
                return
            }
            if (network.allTraffic && !tunnel.carriesInternet) emit(EngineEvent.Note("The VPN is connected, but Windows still sends internet traffic another way."))
            emit(EngineEvent.Connected(tunnel))
            emit(watch(dialed, name, network.blockIpv6 && guard == null, tunnel.carriesInternet))
        } finally {
            withContext(NonCancellable) {
                try {
                    connection?.let(windows::hangUp)
                    windows.remove(name)
                } catch (e: WindowsException) {
                    log.atWarn().addKeyValue("code", e.code).log("{} failed", e.what)
                }
            }
        }
    }

    /**
     * Names can't be looked up behind the kill switch, so the address takes their place. But for IKEv2 the server's certificate
     * must have the name that Windows was given. There Windows has to remember the address from just before.
     */
    private fun reachable(server: ServerAddress, guard: Guard?): ServerAddress =
        if (guard == null || kind == RemoteAccessKind.IKEV2) server else server.copy(host = guard.resolve(server.host))

    /** Null when connected. Asks Windows too, in case a message about a step gets lost. */
    private suspend fun FlowCollector<EngineEvent>.dial(connection: Long, steps: Channel<DialStep>, guard: Guard?): EngineEvent.Ended? {
        var reached = false
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            val step = withTimeoutOrNull(pause) { steps.receive() } ?: windows.state(connection) ?: DialStep(DialStep.DISCONNECTED, 0)
            if (step.state in DialStep.AUTHENTICATE..DialStep.AUTHENTICATED && !reached) {
                reached = true
                emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "The server answered. Signing in."))
            }
            if (step.connected) return null
            if (step.ended) {
                log.atInfo().addKeyValue("code", step.error).addKeyValue("state", step.state).log("Windows could not connect")
                return if (guard != null && plain(step.error) in NAME_NOT_FOUND) NO_NAMES else explain(step.error, reached)
            }
            // With a wrong shared key the server stays silent, and Windows would try for more than a minute.
            if (kind == RemoteAccessKind.L2TP && !reached && start.elapsedNow() > linkWait) {
                return EngineEvent.Ended(EndReason.UNREACHABLE, "The server didn't set up the secure connection. Check the shared key and the server address in this profile.")
            }
        }
    }

    /** The addresses and routes can take a moment longer than the connection. */
    private suspend fun tunnel(name: String, allTraffic: Boolean, guard: Guard?): TunnelInfo? {
        var best: TunnelInfo? = null
        repeat(10) {
            val adapter = adapters().firstOrNull { it.device.name == name }
            if (adapter != null && adapter.device.addresses.isNotEmpty()) {
                val ways = probe.waysOut()
                val found = TunnelInfo(name, adapter.device.addresses, ways.ipv4 == name, guard == null && ways.bypasses(name), dns = adapter.dns)
                if (found.carriesInternet == allTraffic) return found
                best = found
            }
            delay(pause / 2)
        }
        return best
    }

    private suspend fun FlowCollector<EngineEvent>.watch(connection: Long, name: String, blockIpv6: Boolean, internet: Boolean): EngineEvent.Ended {
        val meter = Meter()
        var round = 0
        while (true) {
            delay(pause)
            val step = windows.state(connection)
            if (step == null || !step.connected) {
                log.atInfo().addKeyValue("code", step?.error).log("Connection ended")
                return if (step?.error == ENDED_BY_USER) EngineEvent.Ended(EndReason.STOPPED_OUTSIDE, "The VPN was turned off outside UniVPN.")
                else EngineEvent.Ended(EndReason.LOST, "The connection to the server was lost.")
            }
            // Into the VPN's own networks, programs also send things that nobody answers. Silence says something only about the internet.
            windows.traffic(connection)?.let { now -> emit(meter.read(now).let { if (internet) it else it.copy(responding = true) }) }
            // Another network can bring IPv6 later.
            if (blockIpv6 && ++round % IPV6_EVERY == 0 && probe.waysOut().bypasses(name)) return IPV6_LEAK
        }
    }

    /** Error numbers: https://learn.microsoft.com/windows/win32/rras/routing-and-remote-access-error-codes, and those of Windows itself. */
    internal fun explain(error: Int, reached: Boolean): EngineEvent.Ended {
        val sstp = kind == RemoteAccessKind.SSTP
        return when (plain(error)) {
            691 -> EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true)
            // For IKEv2, Windows answers a wrong password with "internal authentication error".
            645 if kind == RemoteAccessKind.IKEV2 -> EngineEvent.Ended(EndReason.AUTHENTICATION, "Windows couldn't sign you in. Check your username and password.", canAskAgain = true)
            646 -> EngineEvent.Ended(EndReason.PERMISSION, "Your account may not sign in at this time of the day.")
            647 -> EngineEvent.Ended(EndReason.PERMISSION, "Your account is disabled. Ask your administrator.")
            648, 709 -> EngineEvent.Ended(EndReason.PERMISSION, "Your password has expired. Change it, then connect again.")
            649 -> EngineEvent.Ended(EndReason.PERMISSION, "Your account may not use this VPN. Ask your administrator.")
            812 -> EngineEvent.Ended(EndReason.PERMISSION, "The server's rules don't allow this sign-in. Ask your administrator.")
            868, NO_SUCH_HOST, HOST_NOT_FOUND -> EngineEvent.Ended(EndReason.UNREACHABLE, "The server's name can't be found. Check your internet connection and the server address.")
            718 -> EngineEvent.Ended(EndReason.UNREACHABLE, "The server stopped answering while signing in.")
            789, 811, 13801, 13868 -> when (kind) {
                RemoteAccessKind.L2TP -> EngineEvent.Ended(EndReason.CONFIGURATION, "The secure connection couldn't be set up. Check the shared key in this profile.")
                else -> EngineEvent.Ended(EndReason.CONFIGURATION, if (error == 13868) "The server only offers encryption that Windows doesn't accept." else NOT_TRUSTED)
            }
            800, 807, 809, 678, 13805, TIMED_OUT, UNREACHABLE_NET, UNREACHABLE_HOST, REFUSED -> EngineEvent.Ended(
                EndReason.UNREACHABLE,
                if (kind == RemoteAccessKind.L2TP) "The server can't be reached. Check your internet connection and the server address. Windows also doesn't connect L2TP to a server behind a router, unless the computer is set up for it."
                else "The server can't be reached. Check your internet connection and the server address.",
            )
            RESET, NOT_SSTP -> EngineEvent.Ended(EndReason.CONFIGURATION, if (sstp) "The server doesn't answer like an SSTP server. Check the address and the type of the VPN." else "The server ended the connection.")
            UNTRUSTED_ROOT, WRONG_NAME, CERT_EXPIRED, CERT_CHAIN, CERT_USAGE, 810, 13806 -> EngineEvent.Ended(EndReason.CONFIGURATION, NOT_TRUSTED)
            REVOKED -> EngineEvent.Ended(EndReason.CONFIGURATION, "The server's certificate was withdrawn, so UniVPN did not sign in.")
            REVOCATION_OFFLINE, NO_REVOCATION -> EngineEvent.Ended(EndReason.CONFIGURATION, "Windows couldn't check whether the server's certificate was withdrawn, so UniVPN did not sign in. The company that runs the server must publish its list of withdrawn certificates.")
            0, 619, 628, 629 -> if (reached) EngineEvent.Ended(EndReason.AUTHENTICATION, "The server ended the connection during sign-in. Check your sign-in details.", canAskAgain = true)
            else EngineEvent.Ended(EndReason.UNREACHABLE, "The server ended the connection.")
            else -> {
                val words = windows.message(error)
                EngineEvent.Ended(EndReason.SYSTEM, if (words == null) "Windows couldn't connect. Error ${code(error)}." else "Windows couldn't connect: $words (error ${code(error)})")
            }
        }
    }

    override suspend fun cleanUp() = withContext(Dispatchers.IO) {
        // Every engine of this class shares one list, so one of them is enough.
        if (kind != RemoteAccessKind.IKEV2) return@withContext
        try {
            val left = windows.open()
            left.forEach(windows::hangUp)
            if (left.isNotEmpty()) log.warn("Ended {} connections of an earlier session", left.size)
            windows.clear()
        } catch (e: WindowsException) {
            log.atWarn().addKeyValue("code", e.code).log("{} failed", e.what)
        } catch (e: IOException) {
            log.warn("Could not remove the old list of connections: {}", e.javaClass.simpleName)
        }
    }

    /** Turns the counters of Windows, which start again at 0, into totals, and notices silence from the server. */
    internal class Meter(private val nanos: () -> Long = System::nanoTime) {
        private var last = RemoteAccessCounters(0u, 0u, 0u, 0u)
        private var received = 0L
        private var sent = 0L
        private var heard = nanos()
        private var unanswered = 0L

        fun read(now: RemoteAccessCounters): EngineEvent.Traffic {
            received += (now.receivedBytes - last.receivedBytes).toLong()
            sent += (now.sentBytes - last.sentBytes).toLong()
            if (now.receivedPackets != last.receivedPackets) {
                heard = nanos()
                unanswered = 0
            } else unanswered += (now.sentPackets - last.sentPackets).toLong()
            last = now
            return EngineEvent.Traffic(received, sent, responding = nanos() - heard <= 15_000_000_000 || unanswered < 5)
        }
    }

    companion object {
        private val KINDS = mapOf(VpnProtocol.IKEV2 to RemoteAccessKind.IKEV2, VpnProtocol.L2TP to RemoteAccessKind.L2TP, VpnProtocol.SSTP to RemoteAccessKind.SSTP)

        fun all(windows: RemoteAccess, probe: PlatformProbe, adapters: () -> List<Adapter>): List<VpnEngine> = KINDS.keys.map { RemoteAccessEngine(it, windows, probe, adapters) }

        private const val MAX_SERVER = 128
        private const val MAX_TEXT = 256
        private const val ENDED_BY_USER = 631
        private const val IPV6_EVERY = 10

        private const val TIMED_OUT = 10060
        private const val UNREACHABLE_NET = 10051
        private const val UNREACHABLE_HOST = 10065
        private const val REFUSED = 10061
        private const val HOST_NOT_FOUND = 11001
        private const val NO_SUCH_HOST = 0x80072EE7.toInt()
        private const val RESET = 10054
        private const val NOT_SSTP = 0x8007000D.toInt()
        private const val UNTRUSTED_ROOT = 0x800B0109.toInt()
        private const val WRONG_NAME = 0x800B010F.toInt()
        private const val CERT_EXPIRED = 0x800B0101.toInt()
        private const val CERT_CHAIN = 0x800B010A.toInt()
        private const val CERT_USAGE = 0x800B0110.toInt()
        private const val REVOKED = 0x80092010.toInt()
        private const val NO_REVOCATION = 0x80092012.toInt()
        private const val REVOCATION_OFFLINE = 0x80092013.toInt()

        private const val NOT_TRUSTED = "The server's certificate isn't trusted or belongs to another name, so UniVPN did not sign in. " +
            "If your company uses its own CA, install its certificate for the local computer, under \"Trusted Root Certification Authorities\"."
        private val IPV6_LEAK = EngineEvent.Ended(
            EndReason.CONFIGURATION,
            "Your network has IPv6, which this VPN doesn't carry, and UniVPN can't block it on Windows yet. To connect anyway, set \"IPv6 that the VPN doesn't carry\" in the profile to \"${FieldKeys.IPV6_ALLOW}\".",
        )

        private val NAME_NOT_FOUND = setOf(868, NO_SUCH_HOST, HOST_NOT_FOUND)

        /** Not worth more tries: without the internet, the answer stays the same. Connecting again looks the name up first. */
        private val NO_NAMES = EngineEvent.Ended(EndReason.CONFIGURATION, "The kill switch blocks the internet, so Windows couldn't look up the server's name again. Connect again to continue.")

        private fun WaysOut.bypasses(name: String) = ipv6 != null && ipv6 != name

        private fun address(server: ServerAddress): String = if (server.port == null || server.port == 443) server.host else "$server"

        /** Windows shows it as the name of the network adapter, and doesn't allow every letter. */
        internal fun entryName(profile: String): String = "UniVPN " + profile.map { if (it.isISOControl() || it in "|<>?*\\/:\";") ' ' else it }.joinToString("").trim().take(60)

        /** SSTP wraps the network errors of Windows into longer numbers: 0x8007274C is 10060. */
        private fun plain(error: Int): Int = if (error ushr 16 == 0x8007 && error and 0xffff in 10_000..11_999) error and 0xffff else error

        /** Small numbers are written as usual, and the others the way people search for them. */
        private fun code(error: Int) = if (error in 0..99_999) "$error" else "0x%08X".format(error)
    }
}
