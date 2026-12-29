package app.univpn.domain

import java.net.InetAddress

/** One server of a WireGuard profile. */
data class WireGuardPeer(
    val publicKey: String, val endpoint: String?, val allowedIps: List<String>, val keepalive: Int?, val sharedKey: SecretName?,
)

/** A WireGuard profile, read from the fields the form or the importer filled in. */
class WireGuardPlan(profile: VpnProfile) {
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
            WireGuardPeer(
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
