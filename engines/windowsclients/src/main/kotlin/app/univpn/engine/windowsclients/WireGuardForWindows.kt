package app.univpn.engine.windowsclients

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.FieldKeys
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.SecretName
import app.univpn.domain.TunnelInfo
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.domain.WireGuardPlan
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
import app.univpn.platform.PlatformProbe
import app.univpn.platform.windows.Adapter
import app.univpn.platform.windows.ServiceState
import app.univpn.platform.windows.ServiceStatus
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
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Connects WireGuard profiles with the official WireGuard for Windows. */
class WireGuardForWindows(
    private val tunnel: WireGuardTunnel,
    private val probe: PlatformProbe,
    private val adapters: () -> List<Adapter>,
    private val tick: Duration = 1.seconds,
    private val answerTime: Duration = 25.seconds,
) : VpnEngine {
    private val log = LoggerFactory.getLogger(javaClass)
    override val id = "windows-wireguard"
    override val displayName = "WireGuard"
    override val protocols = setOf(VpnProtocol.WIREGUARD)
    override val capabilities = EngineCapabilities(
        setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS, EngineFeature.KILL_SWITCH, EngineFeature.SPLIT_TUNNEL, EngineFeature.CUSTOM_DNS, EngineFeature.IPV6),
    )

    override suspend fun checkAvailability(): EngineAvailability = withContext(Dispatchers.IO) { tunnel.availability() }

    override fun validate(profile: VpnProfile): List<String> = WireGuardPlan(profile).problems

    override fun servers(profile: VpnProfile) = WireGuardPlan(profile).peers.mapNotNull { it.endpoint?.let(NetworkSyntax::parseEndpoint)?.host }

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        val plan = WireGuardPlan(profile)
        val wanted = listOf(SecretName.WIREGUARD_PRIVATE_KEY) + plan.peers.mapNotNull { it.sharedKey }
        val keys = wanted.mapNotNull { name -> credentials.stored(name)?.consume { String(it) }?.let { name to it } }.toMap()
        if (keys.size != wanted.size) {
            emit(EngineEvent.Ended(EndReason.CONFIGURATION, "A key of this profile is missing from the Windows Credential Manager. Edit the profile and enter it again."))
            return@flow
        }
        try {
            if (tunnel.status() == null) {
                emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Windows asks for permission to set up WireGuard. This is needed only once."))
                if (!tunnel.setUp()) {
                    emit(EngineEvent.Ended(EndReason.PERMISSION, "Windows needs an administrator's permission once to set up WireGuard. Connect again and select Yes when it asks."))
                    return@flow
                }
            }
            session(profile, plan, keys, guard)
        } catch (e: WindowsException) {
            log.error("Could not run WireGuard: {}, error {}", e.what, e.code)
            emit(EngineEvent.Ended(EndReason.SYSTEM, "Windows couldn't start WireGuard (error ${e.code}). Restart the computer, or install WireGuard again."))
        } catch (e: IOException) {
            log.error("Could not run WireGuard", e)
            emit(EngineEvent.Ended(EndReason.SYSTEM, "WireGuard couldn't be started. The logs have the details."))
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun FlowCollector<EngineEvent>.session(profile: VpnProfile, plan: WireGuardPlan, keys: Map<SecretName, String>, guard: Guard?) {
        val config = WireGuardConfig(plan, profile.network, ipv6Outside = probe.waysOut().ipv6 != null, guard)
        try {
            stopped()
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Creating the tunnel."))
            tunnel.start(config.text(keys.getValue(SecretName.WIREGUARD_PRIVATE_KEY), keys))
            val started = started()
            tunnel.forgetConfig()
            if (started.state != ServiceState.RUNNING) return emit(failure(started))

            // WireGuard contacts the server only when something goes into the tunnel, which the kill switch would stop.
            guard?.through(tunnel.name)
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Waiting for the server to answer."))
            if (!answered(plan)) {
                val gone = tunnel.status()?.takeIf { it.state != ServiceState.RUNNING }
                return emit(gone?.let(::failure) ?: UNREACHABLE)
            }
            val info = info(plan, guard) ?: return emit(EngineEvent.Ended(EndReason.SYSTEM, "WireGuard reported a tunnel, but Windows doesn't show it."))
            if (plan.coversIpv4 && profile.network.blockIpv6 && !config.exclusive && info.ipv6Bypasses) return emit(IPV6_LEAK)
            if (config.exclusive) emit(EngineEvent.Note("WireGuard for Windows blocks everything outside this VPN. To reach devices on your own network, enter it under \"Keep outside the VPN\" in the profile."))
            if (plan.coversIpv4 && !info.carriesInternet) emit(EngineEvent.Note("The VPN is connected, but Windows still sends internet traffic another way."))
            emit(EngineEvent.Connected(info))
            emit(watch(profile, plan, config, guard))
        } finally {
            withContext(NonCancellable) {
                tunnel.forgetConfig()
                try {
                    stopped()
                } catch (e: WindowsException) {
                    log.error("Could not stop WireGuard, error {}", e.code)
                }
            }
        }
    }

    /** Reports traffic until the tunnel ends. */
    private suspend fun FlowCollector<EngineEvent>.watch(profile: VpnProfile, plan: WireGuardPlan, config: WireGuardConfig, guard: Guard?): EngineEvent.Ended {
        val meter = SilenceMeter()
        var round = 0
        while (true) {
            delay(tick)
            val status = tunnel.status() ?: return EngineEvent.Ended(EndReason.STOPPED_OUTSIDE, "The tunnel was removed outside UniVPN.")
            if (status.state != ServiceState.RUNNING) {
                return if (status.error == 0) EngineEvent.Ended(EndReason.STOPPED_OUTSIDE, "The tunnel was turned off outside UniVPN.") else failure(status)
            }
            val now = tunnel.counters() ?: continue
            emit(EngineEvent.Traffic(now.received, now.sent, meter.responding(now.received, now.sent)))
            // Another network can bring IPv6 later.
            if (guard == null && plan.coversIpv4 && profile.network.blockIpv6 && !config.exclusive && ++round % IPV6_EVERY == 0) {
                val way = probe.waysOut().ipv6
                if (way != null && way != tunnel.name) return IPV6_LEAK
            }
        }
    }

    private suspend fun started(): ServiceStatus {
        repeat(START_TRIES) {
            val now = checkNotNull(tunnel.status())
            if (now.state == ServiceState.RUNNING || now.state == ServiceState.STOPPED) return now
            delay(PAUSE)
        }
        return checkNotNull(tunnel.status())
    }

    private suspend fun stopped() {
        if (tunnel.status()?.state in setOf(null, ServiceState.STOPPED)) return
        repeat(START_TRIES) {
            // While it starts or stops, it doesn't take orders.
            if (tunnel.status()?.state == ServiceState.RUNNING) tunnel.stop()
            if (tunnel.status()?.state in setOf(null, ServiceState.STOPPED)) return
            delay(PAUSE)
        }
        log.warn("WireGuard's service did not stop in time")
    }

    /** WireGuard itself never says whether the server is there. Only its answer to a handshake arrives before any other traffic. */
    private suspend fun answered(plan: WireGuardPlan): Boolean {
        val target = plan.knockTarget()
        repeat((answerTime / tick).toInt()) {
            target?.let(::knock)
            delay(tick)
            if ((tunnel.counters()?.received ?: 0) > 0) return true
            if (tunnel.status()?.state != ServiceState.RUNNING) return false
        }
        return false
    }

    private fun knock(target: InetAddress) = try {
        DatagramSocket().use { it.send(DatagramPacket(ByteArray(1), 1, target, DISCARD_PORT)) }
    } catch (e: IOException) {
        log.debug("Could not send into the tunnel yet: {}", e.message)
    }

    private suspend fun info(plan: WireGuardPlan, guard: Guard?): TunnelInfo? {
        var best: TunnelInfo? = null
        repeat(10) {
            adapters().firstOrNull { it.device.name == tunnel.name }?.let { adapter ->
                val ways = probe.waysOut()
                val found = TunnelInfo(tunnel.name, adapter.device.addresses, ways.ipv4 == tunnel.name, guard == null && ways.ipv6 != null && ways.ipv6 != tunnel.name, dns = adapter.dns)
                if (found.carriesInternet == plan.coversIpv4 && !found.ipv6Bypasses) return found
                best = found
            }
            delay(PAUSE)
        }
        return best
    }

    private fun failure(status: ServiceStatus): EngineEvent.Ended {
        log.warn("WireGuard's service stopped with error {}", status.error)
        return when (status.error) {
            LOAD_CONFIGURATION -> EngineEvent.Ended(EndReason.CONFIGURATION, "WireGuard didn't accept this profile. Check its keys and addresses.")
            CREATE_ADAPTER -> EngineEvent.Ended(EndReason.SYSTEM, "WireGuard couldn't create its network adapter. Restart the computer, or install WireGuard again.")
            DNS_LOOKUP -> EngineEvent.Ended(EndReason.UNREACHABLE, "The server's name can't be found. Check your internet connection and the server address.")
            else -> EngineEvent.Ended(EndReason.SYSTEM, "WireGuard stopped by itself (error ${status.error}). WireGuard's own log has the details.")
        }
    }

    override suspend fun cleanUp() = withContext(Dispatchers.IO) {
        try {
            tunnel.forgetConfig()
            if (tunnel.status()?.state !in setOf(null, ServiceState.STOPPED)) {
                log.warn("Ending a WireGuard tunnel of an earlier session")
                stopped()
            }
        } catch (e: WindowsException) {
            log.warn("Could not clean up after WireGuard, error {}", e.code)
        }
    }

    private companion object {
        const val DISCARD_PORT = 9
        const val IPV6_EVERY = 10
        const val START_TRIES = 200
        val PAUSE = 200.milliseconds

        // From services/errors.go of WireGuard for Windows
        const val LOAD_CONFIGURATION = 2
        const val CREATE_ADAPTER = 3
        const val DNS_LOOKUP = 4
        val UNREACHABLE = EngineEvent.Ended(EndReason.UNREACHABLE, "The server doesn't answer. It may be offline, your network may block it, or a key may be wrong.")
        val IPV6_LEAK = EngineEvent.Ended(
            EndReason.CONFIGURATION,
            "Your network has IPv6 that this VPN doesn't carry, and it couldn't be blocked. To connect anyway, set \"IPv6 that the VPN doesn't carry\" in the profile to \"${FieldKeys.IPV6_ALLOW}\".",
        )
    }
}
