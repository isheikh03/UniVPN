package app.univpn.engine.macclients

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.FieldKeys
import app.univpn.domain.NetworkOptions
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.SecretName
import app.univpn.domain.ServerAddress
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
import app.univpn.engine.clients.Block
import app.univpn.engine.clients.SilenceMeter
import app.univpn.platform.PlatformProbe
import app.univpn.platform.macos.Link
import app.univpn.platform.macos.MacNetwork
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
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.HexFormat
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Connects WireGuard profiles with the official WireGuard for the command line, which comes with UniVPN. [program] is its file. */
class WireGuardForMac(
    private val helper: MacHelper, private val program: Path?, private val probe: PlatformProbe,
    private val links: () -> List<Link> = MacNetwork::links, private val tick: Duration = 1.seconds, private val answerTime: Duration = 25.seconds,
) : VpnEngine {
    private val log = LoggerFactory.getLogger(javaClass)
    override val id = "mac-wireguard"
    override val displayName = "WireGuard"
    override val protocols = setOf(VpnProtocol.WIREGUARD)
    override val capabilities = EngineCapabilities(setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS, EngineFeature.SPLIT_TUNNEL, EngineFeature.CUSTOM_DNS, EngineFeature.IPV6))

    override suspend fun checkAvailability(): EngineAvailability = withContext(Dispatchers.IO) {
        helper.missing ?: if (program != null && Files.isExecutable(program)) EngineAvailability.Available(null)
        else EngineAvailability.Missing("A part of UniVPN is missing", "Install UniVPN again.")
    }

    override fun validate(profile: VpnProfile): List<String> = WireGuardPlan(profile).problems
    override fun servers(profile: VpnProfile) = WireGuardPlan(profile).peers.mapNotNull { it.endpoint?.let(NetworkSyntax::parseEndpoint)?.host }

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        val plan = WireGuardPlan(profile)
        val wanted = listOf(SecretName.WIREGUARD_PRIVATE_KEY) + plan.peers.mapNotNull { it.sharedKey }
        val keys = wanted.mapNotNull { name -> credentials.stored(name)?.consume { String(it) }?.let { name to it } }.toMap()
        if (keys.size != wanted.size) {
            emit(EngineEvent.Ended(EndReason.CONFIGURATION, "A key of this profile is missing from the macOS Keychain. Edit the profile and enter it again."))
            return@flow
        }
        try {
            helper.prepare(this)?.let { emit(it); return@flow }
            val servers = servers(profile).associateWith { guard?.resolve(it) ?: lookUp(it) }
            session(profile, plan, WireGuardOrder(plan, profile.network, servers, ipv6Outside = probe.waysOut().ipv6 != null), keys)
        } catch (_: UnknownHostException) {
            emit(EngineEvent.Ended(EndReason.UNREACHABLE, "The server's name can't be found. Check your internet connection and the server address."))
        } catch (_: IllegalArgumentException) {
            emit(EngineEvent.Ended(EndReason.CONFIGURATION, "WireGuard can't use this profile. Check its keys and addresses."))
        } catch (e: IOException) {
            log.error("Could not run WireGuard: {}", e.message)
            emit(EngineEvent.Ended(EndReason.SYSTEM, "macOS couldn't set up WireGuard. The logs have the details."))
        }
    }.flowOn(Dispatchers.IO)

    /** IPv4 first, as every VPN supports it. */
    private fun lookUp(host: String): String = InetAddress.getAllByName(host).map { it.hostAddress.substringBefore('%') }.minBy { ':' in it }

    private suspend fun FlowCollector<EngineEvent>.session(profile: VpnProfile, plan: WireGuardPlan, order: WireGuardOrder, keys: Map<SecretName, String>) {
        try {
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Creating the tunnel."))
            val (device, left) = helper.ask("wireguard", order.lines(keys)).split(' ')
            helper.device = device
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Waiting for the server to answer."))
            if (!answered(plan)) return emit(UNREACHABLE)
            // Only now, as a tunnel that doesn't work would stop every lookup.
            val dns = profile.network.dns.ifEmpty { plan.dns }
            if (dns.isNotEmpty()) helper.ask("dns $device ${dns.joinToString(",")} ${(listOf(VpnHelper.EVERY_NAME) + plan.searchDomains.filter(NetworkSyntax::isHost)).joinToString(",")}")

            val info = info(device, dns, plan) ?: return emit(EngineEvent.Ended(EndReason.SYSTEM, "WireGuard reported a tunnel, but macOS doesn't show it."))
            if (plan.coversIpv4 && profile.network.blockIpv6 && info.ipv6Bypasses) return emit(IPV6_LEAK)
            if (left != "0") emit(EngineEvent.Note("Another VPN or network on this Mac already uses some of this VPN's networks, so they may not be reachable."))
            if (plan.coversIpv4 && !info.carriesInternet) emit(EngineEvent.Note("The VPN is connected, but macOS still sends internet traffic another way."))
            emit(EngineEvent.Connected(info))
            emit(watch(profile, plan, device))
        } finally {
            withContext(NonCancellable) { helper.stop() }
        }
    }

    /** Reports traffic until the tunnel ends. */
    private suspend fun FlowCollector<EngineEvent>.watch(profile: VpnProfile, plan: WireGuardPlan, device: String): EngineEvent.Ended {
        val meter = SilenceMeter()
        var round = 0
        while (true) {
            delay(tick)
            val (received, sent) = counters() ?: return EngineEvent.Ended(EndReason.STOPPED_OUTSIDE, "The tunnel was ended outside UniVPN.")
            emit(EngineEvent.Traffic(received, sent, meter.responding(received, sent)))
            // Another network can bring IPv6 later.
            if (plan.coversIpv4 && profile.network.blockIpv6 && ++round % IPV6_EVERY == 0) {
                val way = probe.waysOut().ipv6
                if (way != null && way != device) return IPV6_LEAK
            }
        }
    }

    /** Bytes received, bytes sent, and the time of the server's last answer. Null when the tunnel is gone. */
    private fun counters(): List<Long>? = try {
        helper.ask("counters").split(' ').map(String::toLong)
    } catch (e: HelperException) {
        log.warn("No answer from WireGuard: {}", e.message)
        null
    }

    /** WireGuard contacts the server only when something goes into the tunnel. An answer to its handshake proves that the server accepts the keys. */
    private suspend fun answered(plan: WireGuardPlan): Boolean {
        val target = plan.knockTarget()
        repeat((answerTime / tick).toInt()) {
            target?.let(::knock)
            delay(tick)
            if ((counters() ?: return false)[2] > 0) return true
        }
        return false
    }

    private fun knock(target: InetAddress) = try {
        DatagramSocket().use { it.send(DatagramPacket(ByteArray(1), 1, target, DISCARD_PORT)) }
    } catch (e: IOException) {
        log.debug("Could not send into the tunnel yet: {}", e.message)
    }

    /** Reads back from macOS what the tunnel really does. */
    private suspend fun info(device: String, dns: List<String>, plan: WireGuardPlan): TunnelInfo? {
        var best: TunnelInfo? = null
        repeat(10) {
            links().firstOrNull { it.name == device }?.let { link ->
                val ways = probe.waysOut()
                val found = TunnelInfo(device, link.addresses, ways.ipv4 == device, ways.ipv6 != null && ways.ipv6 != device, dns = dns)
                if (found.carriesInternet == plan.coversIpv4 && !found.ipv6Bypasses) return found
                best = found
            }
            delay(PAUSE)
        }
        return best
    }

    /** The helper ends its VPN together with UniVPN, and looks for leftovers itself when it starts. */
    override suspend fun cleanUp() = Unit

    private companion object {
        const val DISCARD_PORT = 9
        const val IPV6_EVERY = 10
        val PAUSE = 200.milliseconds
        val UNREACHABLE = EngineEvent.Ended(EndReason.UNREACHABLE, "The server doesn't answer. It may be offline, your network may block it, or a key may be wrong.")
        val IPV6_LEAK = EngineEvent.Ended(
            EndReason.CONFIGURATION,
            "Your network has IPv6 that this VPN doesn't carry, and it couldn't be blocked. To connect anyway, set \"IPv6 that the VPN doesn't carry\" in the profile to \"${FieldKeys.IPV6_ALLOW}\".",
        )
    }
}

/**
 * What the helper is asked to set up. [servers] has the address of each server's name.
 *
 * The networks for the tunnel leave out the servers themselves and what the user excluded. So the way to them stays the one that
 * the computer uses anyway, also after a change of the network, and nothing outside the VPN's own interface has to be changed.
 */
internal class WireGuardOrder(private val plan: WireGuardPlan, private val options: NetworkOptions, private val servers: Map<String, String>, ipv6Outside: Boolean) {
    /** IPv6 goes into the tunnel, where WireGuard throws it away because no server takes it. */
    private val stopsIpv6 = ipv6Outside && options.blockIpv6 && plan.coversIpv4 && !plan.coversIpv6

    /** Without an IPv6 address of the tunnel, programs would go on using the one of the network. */
    val addresses = plan.addresses + if ((stopsIpv6 || plan.coversIpv6) && plan.addresses.none { ':' in it }) listOf(OWN_IPV6) else emptyList()

    val networks: List<String> = run {
        val out = (options.exclude + servers.values).map(Block::of)
        (plan.peers.flatMap { it.allowedIps } + if (stopsIpv6) listOf(ALL_IPV6) else emptyList()).map(Block::of)
            // Two halves come before the way that everything else takes, without replacing it.
            .flatMap { if (it.bits == 0) it.halves() else listOf(it) }
            .flatMap { block -> out.fold(listOf(block)) { left, hole -> left.flatMap { it.without(hole) } } }.map(Block::toString).distinct()
    }

    /** https://www.wireguard.com/xplatform/#configuration-protocol. Throws [IllegalArgumentException] for keys and addresses that make no sense. */
    fun lines(keys: Map<SecretName, String>): List<String> = buildList {
        fun set(name: String, value: Any) { add("set $name=$value") }
        set("private_key", hex(keys.getValue(SecretName.WIREGUARD_PRIVATE_KEY)))
        plan.listenPort?.let { set("listen_port", it) }
        set("replace_peers", true)
        plan.peers.forEach { peer ->
            set("public_key", hex(peer.publicKey))
            peer.sharedKey?.let { set("preshared_key", hex(keys.getValue(it))) }
            peer.endpoint?.let { text -> NetworkSyntax.parseEndpoint(text)?.let { set("endpoint", ServerAddress(servers.getValue(it.host), it.port)) } }
            peer.keepalive?.let { set("persistent_keepalive_interval", it) }
            set("replace_allowed_ips", true)
            peer.allowedIps.forEach { set("allowed_ip", Block.of(it)) }
        }
        addresses.forEach { add("address ${if ('/' in it) it else "$it/${if (':' in it) 128 else 32}"}") }
        networks.forEach { add("network $it") }
        plan.mtu?.let { add("mtu $it") }
    }

    private fun hex(key: String): String = HexFormat.of().formatHex(Base64.getDecoder().decode(key.trim()).also { require(it.size == 32) { "key" } })

    private companion object {
        const val OWN_IPV6 = "fd15:53b6:dead::2/128"
        const val ALL_IPV6 = "::/0"
    }
}
