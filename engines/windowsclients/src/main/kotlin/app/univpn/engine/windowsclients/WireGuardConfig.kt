package app.univpn.engine.windowsclients

import app.univpn.domain.NetworkOptions
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.SecretName
import app.univpn.domain.ServerAddress
import app.univpn.domain.WireGuardPlan
import app.univpn.engine.Guard
import app.univpn.engine.clients.Block

/**
 * What the official WireGuard gets to read.
 *
 * For a server that carries everything, written as `/0`, WireGuard for Windows blocks all other traffic, also to the
 * local network. That is what WireGuard's own app does, and the only way in which no name lookup and no IPv6 goes
 * around the VPN. When the user wants exceptions, everything is written as two halves, and nothing is blocked.
 * With UniVPN's own kill switch ([guard]) that is the way too, because the kill switch blocks and leaves the local network open.
 */
internal class WireGuardConfig(private val plan: WireGuardPlan, private val options: NetworkOptions, private val ipv6Outside: Boolean, private val guard: Guard? = null) {
    /** WireGuard blocks everything outside the VPN. */
    val exclusive = plan.coversIpv4 && plan.peers.size == 1 && options.exclude.isEmpty() && options.blockIpv6 && guard == null

    fun text(privateKey: String, sharedKeys: Map<SecretName, String>): String = buildString {
        appendLine("[Interface]")
        appendLine("PrivateKey = $privateKey")
        appendLine("Address = ${plan.addresses.joinToString(", ")}")
        val dns = options.dns.ifEmpty { plan.dns }
        if (dns.isNotEmpty()) appendLine("DNS = ${(dns + plan.searchDomains).joinToString(", ")}")
        plan.mtu?.let { appendLine("MTU = $it") }
        plan.listenPort?.let { appendLine("ListenPort = $it") }
        plan.peers.forEachIndexed { index, peer ->
            appendLine().appendLine("[Peer]")
            appendLine("PublicKey = ${peer.publicKey}")
            peer.sharedKey?.let { appendLine("PresharedKey = ${sharedKeys.getValue(it)}") }
            val networks = allowed(peer.allowedIps, takesIpv6 = index == 0)
            if (networks.isNotEmpty()) appendLine("AllowedIPs = ${networks.joinToString(", ")}")
            peer.endpoint?.let { appendLine("Endpoint = ${if (guard == null) it else pinned(it, guard)}") }
            peer.keepalive?.let { appendLine("PersistentKeepalive = $it") }
        }
    }

    /** The name can't be looked up any more. */
    private fun pinned(endpoint: String, guard: Guard) =
        NetworkSyntax.parseEndpoint(endpoint)?.let { ServerAddress(guard.resolve(it.host), it.port).toString() } ?: endpoint

    private fun allowed(networks: List<String>, takesIpv6: Boolean): List<String> {
        if (exclusive) return (listOf("0.0.0.0/0") + (if (plan.coversIpv6) listOf("::/0") else emptyList()) + networks.filterNot { it in EVERYTHING }).distinct()
        // The server throws IPv6 away that it didn't ask for. Better there than around the VPN.
        val more = if (takesIpv6 && ipv6Outside && options.blockIpv6 && plan.coversIpv4 && !plan.coversIpv6) listOf("::/0") else emptyList()
        return (networks + more).flatMap { network ->
            val halves = if (network.endsWith("/0")) Block.of(network).halves() else listOf(Block.of(network))
            options.exclude.map(Block::of).fold(halves) { left, out -> left.flatMap { it.without(out) } }
        }.map(Block::toString).distinct()
    }

    private companion object {
        val EVERYTHING = setOf("0.0.0.0/0", "0.0.0.0/1", "128.0.0.0/1", "::/0", "::/1", "8000::/1")
    }
}
