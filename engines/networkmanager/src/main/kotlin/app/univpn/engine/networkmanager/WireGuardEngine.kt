package app.univpn.engine.networkmanager

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.NetworkOptions
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.domain.WireGuardPeer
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
import app.univpn.platform.PlatformProbe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.UUID

/** Connects WireGuard profiles through NetworkManager, using the implementation inside the Linux kernel. */
class WireGuardEngine internal constructor(
    private val probe: PlatformProbe, private val session: NetworkManagerSession, private val system: TunnelSystem,
) : VpnEngine {
    constructor(probe: PlatformProbe) : this(probe, NetworkManagerSession(), TunnelSystem())

    private val log = LoggerFactory.getLogger(javaClass)
    override val id = "networkmanager-wireguard"
    override val displayName = "WireGuard"
    override val protocols = setOf(VpnProtocol.WIREGUARD)
    override val capabilities = EngineCapabilities(setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS, EngineFeature.KILL_SWITCH) + NETWORK_FEATURES)

    override suspend fun checkAvailability(): EngineAvailability = probe.availability("vpn.wireguard", "WireGuard")
    override fun validate(profile: VpnProfile): List<String> = WireGuardPlan(profile).problems
    override fun servers(profile: VpnProfile) = WireGuardPlan(profile).peers.mapNotNull { it.endpoint?.let(NetworkSyntax::parseEndpoint)?.host }

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        val plan = WireGuardPlan(profile)
        val wanted = listOf(SecretName.WIREGUARD_PRIVATE_KEY) + plan.peers.mapNotNull { it.sharedKey }
        val keys = wanted.mapNotNull { name -> credentials.stored(name)?.let { name to it } }.toMap()
        try {
            if (keys.size != wanted.size) {
                emit(EngineEvent.Ended(EndReason.CONFIGURATION, "A key of this profile is missing from your keyring. Edit the profile and enter it again."))
                return@flow
            }
            val device = system.freeName("univpn")
            val uuid = UUID.randomUUID().toString()
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Creating the tunnel."))
            val handshake = Handshake { plan.knockTarget()?.let(::knock) }
            emitAll(
                session.run(
                    ActivationRequest(uuid, settings(profile, plan, uuid, device, guard), "wireguard", device, handshake = handshake) { _, again ->
                        if (again) SecretAnswer.Stop(EngineEvent.Ended(EndReason.CONFIGURATION, "Your system didn't accept the keys of this profile."))
                        else SecretAnswer.Values(secrets(plan, keys))
                    },
                ),
            )
        } finally {
            keys.values.forEach(SecretValue::close)
        }
    }

    override suspend fun cleanUp() = removeLeftoverConnections(session, log)

    private fun knock(target: InetAddress) = try {
        DatagramSocket().use { it.send(DatagramPacket(ByteArray(1), 1, target, DISCARD_PORT)) }
    } catch (e: IOException) {
        log.debug("Could not send into the tunnel yet: {}", e.message)
    }

    private fun secrets(plan: WireGuardPlan, keys: Map<SecretName, SecretValue>): Map<String, Variant<*>> {
        fun text(name: SecretName) = keys.getValue(name).use { String(it) }
        val shared = plan.peers.mapNotNull { peer ->
            peer.sharedKey?.let { mapOf<String, Variant<*>>("public-key" to Variant(peer.publicKey), "preshared-key" to Variant(text(it))) }
        }
        return buildMap {
            put("private-key", Variant(text(SecretName.WIREGUARD_PRIVATE_KEY)))
            if (shared.isNotEmpty()) put("peers", Values.maps(shared))
        }
    }

    private fun settings(profile: VpnProfile, plan: WireGuardPlan, uuid: String, device: String, guard: Guard?): NmSettings = mapOf(
        "connection" to connectionSection(profile, uuid, "wireguard") + ("interface-name" to Variant(device)),
        "wireguard" to buildMap {
            put("private-key-flags", number(AGENT_OWNED))
            plan.mtu?.let { put("mtu", number(it)) }
            plan.listenPort?.let { put("listen-port", number(it)) }
            put("peers", Values.maps(plan.peers.map { peer(it, guard) }))
        },
        "ipv4" to ip(plan, Family.V4, plan.coversIpv4, profile.network, guard),
        "ipv6" to ip(plan, Family.V6, plan.coversIpv6, profile.network, guard),
        "user" to ownMark(profile),
    )

    private fun peer(peer: WireGuardPeer, guard: Guard?): Map<String, Variant<*>> = buildMap {
        put("public-key", Variant(peer.publicKey))
        put("allowed-ips", Values.list(peer.allowedIps))
        peer.endpoint?.let { put("endpoint", Variant(if (guard == null) it else pinned(it, guard))) }
        peer.keepalive?.let { put("persistent-keepalive", number(it)) }
        if (peer.sharedKey != null) put("preshared-key-flags", number(AGENT_OWNED))
    }

    private fun pinned(endpoint: String, guard: Guard) =
        NetworkSyntax.parseEndpoint(endpoint)?.let { ServerAddress(guard.resolve(it.host), it.port).toString() } ?: endpoint

    /** With all traffic in the tunnel, NetworkManager routes WireGuard with rules of its own that come before ours. */
    private fun ip(plan: WireGuardPlan, family: Family, everything: Boolean, options: NetworkOptions, guard: Guard?): Map<String, Variant<*>> {
        val addresses = family.of(plan.addresses)
        val dns = family.of(plan.dns)
        val rules = if (everything) Routing(options, guard, ownRules = true).exceptions(family) else emptyList()
        val blocked = family == Family.V6 && options.blockIpv6 && plan.coversIpv4 && !(everything && addresses.isNotEmpty())
        val outside = buildMap<String, Variant<*>> {
            if (rules.isNotEmpty()) put("routing-rules", Values.maps(rules))
            if (blocked) put("route-data", Values.maps(listOf(Routing.NO_IPV6)))
        }
        if (addresses.isEmpty()) return outside + ("method" to Variant(if (blocked) "link-local" else "disabled"))
        return outside + buildMap {
            put("method", Variant("manual"))
            put("may-fail", Variant(false)) // Otherwise it would count as connected with only one of IPv4 and IPv6 ready.
            put(
                "address-data",
                Values.maps(
                    addresses.map {
                        val single = if (':' in it) 128 else 32
                        mapOf("address" to Variant(it.substringBefore('/')), "prefix" to number(it.substringAfter('/', "$single").toInt()))
                    },
                ),
            )
            if (dns.isNotEmpty()) {
                put("dns-data", Values.list(dns))
                // With all traffic in the tunnel, every name lookup belongs there too.
                if (everything) put("dns-priority", Variant(Routing.ONLY_THIS_DNS))
                put("dns-search", Values.list(plan.searchDomains + if (everything) listOf("~") else emptyList()))
            }
        }
    }

    private fun number(value: Int) = Variant(UInt32(value.toLong()))

    private companion object {
        const val AGENT_OWNED = 1
        const val DISCARD_PORT = 9
    }
}
