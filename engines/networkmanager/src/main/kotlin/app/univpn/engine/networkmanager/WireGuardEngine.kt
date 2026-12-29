package app.univpn.engine.networkmanager

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.FieldKeys
import app.univpn.domain.NetworkOptions
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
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

internal data class Peer(
    val publicKey: String, val endpoint: String?, val allowedIps: List<String>, val keepalive: Int?, val sharedKey: SecretName?,
)

/** A WireGuard profile, read from the fields the form or the importer filled in. */
internal class WireGuardPlan(profile: VpnProfile) {
    private val options = profile.options
    private fun list(key: String) = options[key]?.let(NetworkSyntax::splitList).orEmpty()

    val addresses = list(FieldKeys.WG_ADDRESS)
    private val dnsEntries = list(FieldKeys.WG_DNS)
    val dns = dnsEntries.filter { NetworkSyntax.isIp(it) }
    val searchDomains = dnsEntries - dns.toSet()
    val mtu = options[FieldKeys.WG_MTU]?.toIntOrNull()?.takeIf { it > 0 }
    val listenPort = options[FieldKeys.WG_LISTEN_PORT]?.toIntOrNull()
    val peers = (0 until (options[FieldKeys.WG_PEER_COUNT]?.toIntOrNull() ?: 1)).mapNotNull { i ->
        options[FieldKeys.wgPeer(i, "public-key")]?.let { key ->
            Peer(
                key, options[FieldKeys.wgPeer(i, "endpoint")], list(FieldKeys.wgPeer(i, "allowed-ips")),
                options[FieldKeys.wgPeer(i, "keepalive")]?.toIntOrNull()?.takeIf { it > 0 },
                SecretName.wireGuardPeerPsk(i).takeIf { it in profile.secrets },
            )
        }
    }
    private val ranges = peers.flatMap { it.allowedIps }

    /** Two halves are a common way of writing "everything". */
    val coversIpv4 = "0.0.0.0/0" in ranges || ranges.containsAll(listOf("0.0.0.0/1", "128.0.0.0/1"))
    val coversIpv6 = "::/0" in ranges || ranges.containsAll(listOf("::/1", "8000::/1"))

    val problems = buildList {
        if (SecretName.WIREGUARD_PRIVATE_KEY !in profile.secrets) add("Enter your private key for this profile.")
        if (addresses.isEmpty()) add("Enter your tunnel address for this profile.")
        if (peers.none { it.endpoint != null }) add("This profile has no server address.")
        if (profile.network.killSwitch && !coversIpv4) add("The kill switch needs a VPN that carries all traffic. Set the allowed IPs to 0.0.0.0/0, or turn the kill switch off.")
    }

    /** Somewhere inside the tunnel, used only to make WireGuard contact the server. */
    fun knockTarget(): InetAddress? {
        dns.firstOrNull { inside(it) }?.let { return InetAddress.getByName(it) }
        val own = addresses.firstOrNull { ':' !in it }?.substringBefore('/')
        val neighbor = own?.let { "${it.substringBeforeLast('.')}.${if (it.endsWith(".1")) 2 else 1}" }
        if (neighbor != null && inside(neighbor)) return InetAddress.getByName(neighbor)
        return ranges.firstOrNull { !it.endsWith("/0") }?.let { firstHost(it) }
            ?: if (coversIpv6) InetAddress.getByName("fd00::1") else null
    }

    private fun inside(address: String) = ranges.any { contains(it, InetAddress.getByName(address)) }

    private fun contains(range: String, address: InetAddress): Boolean {
        val network = InetAddress.getByName(range.substringBefore('/')).address
        val bits = range.substringAfter('/', "${network.size * 8}").toInt()
        val other = address.address
        return network.size == other.size && (0 until bits).all { i ->
            val mask = 0x80 ushr (i % 8)
            network[i / 8].toInt() and mask == other[i / 8].toInt() and mask
        }
    }

    private fun firstHost(range: String): InetAddress {
        val bytes = InetAddress.getByName(range.substringBefore('/')).address
        val single = range.substringAfter('/', "").let { it.isEmpty() || it.toInt() == bytes.size * 8 }
        if (!single) bytes[bytes.lastIndex] = (bytes.last().toInt() or 1).toByte()
        return InetAddress.getByAddress(bytes)
    }
}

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

    private fun peer(peer: Peer, guard: Guard?): Map<String, Variant<*>> = buildMap {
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
