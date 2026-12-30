package app.univpn.engine.windowsclients

import app.univpn.engine.clients.Block
import app.univpn.platform.windows.AdapterPlan
import java.net.InetAddress

/**
 * What the part of UniVPN with administrator rights gets to know about a connection, and nothing more. It comes from a
 * program with fewer rights, so [problem] is checked again on the other side. Contains a secret, so it has no readable [toString].
 */
internal class OpenConnectRequest(
    val protocol: String, val gateway: String, val fingerprint: String, val resolve: String?, val cookie: String,
    val allTraffic: Boolean, val stopIpv6: Boolean, val include: List<String>, val exclude: List<String>, val dns: List<String>,
) {
    val problem: String? get() = when {
        protocol !in PROTOCOLS -> "protocol"
        !GATEWAY.matches(gateway) -> "gateway"
        !FINGERPRINT.matches(fingerprint) -> "fingerprint"
        resolve != null && !RESOLVE.matches(resolve) -> "resolve"
        cookie.isEmpty() || cookie.any { it < ' ' } -> "cookie"
        !(include + exclude).all(::isNetwork) -> "networks"
        !dns.all(::isAddress) -> "dns"
        else -> null
    }

    /** The cookie isn't among them. OpenConnect reads it from its input. */
    fun arguments(script: String): List<String> = listOfNotNull(
        "--protocol=$protocol", "--cookie-on-stdin", "--non-inter", "--servercert=$fingerprint", resolve?.let { "--resolve=$it" },
        "--interface=$ADAPTER", "--script=$script", "--reconnect-timeout=$RECONNECT_SECONDS", gateway,
    )

    fun lines(): List<String> = listOfNotNull(
        "protocol=$protocol", "gateway=$gateway", "fingerprint=$fingerprint", resolve?.let { "resolve=$it" }, "cookie=$cookie", "all=$allTraffic", "stop-ipv6=$stopIpv6",
        "include=${include.joinToString(" ")}", "exclude=${exclude.joinToString(" ")}", "dns=${dns.joinToString(" ")}", END,
    )

    /**
     * Whether the internet goes through the VPN. The server has the last word, as on Linux: when it names only networks of its
     * own, it takes nothing else, and everything that is sent there anyway is lost. With a netmask of 0 it takes everything.
     */
    fun carriesInternet(offer: Map<String, String>): Boolean =
        if (offer["INTERNAL_IP4_ADDRESS"] != null) all(offered(offer, "CISCO_SPLIT_INC"), offer["INTERNAL_IP4_NETMASKLEN"])
        else all(offered(offer, "CISCO_IPV6_SPLIT_INC"), offer["INTERNAL_IP6_NETMASK"]?.substringAfter('/'))

    private fun all(networks: List<String>, bits: String?) = allTraffic && (networks.isEmpty() || bits == "0" || networks.any { it.endsWith("/0") })

    /** What the adapter gets, from what the server offered and the user wants. Throws [IllegalArgumentException] for an offer that makes no sense. */
    fun plan(offer: Map<String, String>): AdapterPlan {
        val ipv4 = offer["INTERNAL_IP4_ADDRESS"]?.also { require(isAddress(it) && ':' !in it) { "address" } }
        val ipv6 = (offer["INTERNAL_IP6_ADDRESS"] ?: offer["INTERNAL_IP6_NETMASK"])?.substringBefore('/')?.also { require(isAddress(it) && ':' in it) { "address" } }
        require(ipv4 != null || ipv6 != null) { "no address" }
        val server = offer["VPNGATEWAY"].orEmpty()
        require(isAddress(server)) { "server" }
        val offeredDns = words(offer["INTERNAL_IP4_DNS"]).filter(::isAddress)

        val own4 = offered(offer, "CISCO_SPLIT_INC")
        val own6 = offered(offer, "CISCO_IPV6_SPLIT_INC")
        val mask6 = offer["INTERNAL_IP6_NETMASK"]?.takeIf { '/' in it }
        val some = (listOfNotNull(ipv4?.let { "$it/${offer["INTERNAL_IP4_NETMASKLEN"] ?: "32"}" }, mask6) + own4 + own6 + include + (if (dns.isEmpty()) offeredDns.map(::single) else emptyList()))
            .filter { isNetwork(it) && !it.endsWith("/0") && (if (':' in it) ipv6 else ipv4) != null }
        val usable = some + listOfNotNull(
            "0.0.0.0/0".takeIf { ipv4 != null && all(own4, offer["INTERNAL_IP4_NETMASKLEN"]) },
            // Without the internet in the tunnel there is no reason to stop IPv6.
            "::/0".takeIf { if (ipv6 != null) all(own6, mask6?.substringAfter('/')) else stopIpv6 && carriesInternet(offer) },
        )
        // The way to the server itself must not lead into the tunnel. Left out here, it needs no route on another adapter.
        val out = (exclude + single(server)).map(Block::of)
        val blocks = usable.map(Block::of).flatMap { if (it.bits == 0) it.halves() else listOf(it) }
            .flatMap { block -> out.fold(listOf(block)) { left, hole -> left.flatMap { it.without(hole) } } }
        return AdapterPlan(
            listOfNotNull(ipv4, ipv6), blocks.map(Block::toString).distinct().also { require(it.size <= MOST_NETWORKS) { "networks" } }, dns.ifEmpty { offeredDns },
            words(offer["CISCO_DEF_DOMAIN"]).firstOrNull { it.length <= 253 && DOMAIN.matches(it) }, offer["INTERNAL_IP4_MTU"]?.toIntOrNull()?.takeIf { it in 576..9_000 },
        )
    }

    private fun offered(offer: Map<String, String>, list: String) = (0 until MOST_NETWORKS).asSequence()
        .map { offer["${list}_${it}_ADDR"] to offer["${list}_${it}_MASKLEN"] }.takeWhile { (address, bits) -> address != null && bits != null }.map { (address, bits) -> "$address/$bits" }.toList()

    companion object {
        const val ADAPTER = "UniVPN"

        /** For this long OpenConnect itself tries to get back to the server, which needs no new sign-in. */
        const val RECONNECT_SECONDS = 180
        private const val END = "end"
        private const val MOST_LINES = 20
        private const val MOST_NETWORKS = 4_000
        private val PROTOCOLS = setOf("anyconnect", "fortinet")
        private val GATEWAY = Regex("https://[A-Za-z0-9.:\\[\\]_-]+(/[A-Za-z0-9._~%/?=&+-]*)?")
        private val FINGERPRINT = Regex("[a-z0-9-]+:[A-Za-z0-9+/=]+")
        private val RESOLVE = Regex("[A-Za-z0-9._-]+:[0-9A-Fa-f.:\\[\\]]+")
        private val DOMAIN = Regex("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*")

        /** Null when it isn't complete. */
        fun read(next: () -> String?): OpenConnectRequest? {
            val values = mutableMapOf<String, String>()
            repeat(MOST_LINES) {
                val line = next() ?: return null
                if (line == END) return of(values)
                values[line.substringBefore('=')] = line.substringAfter('=', "")
            }
            return null
        }

        private fun of(values: Map<String, String>): OpenConnectRequest = OpenConnectRequest(
            values["protocol"].orEmpty(), values["gateway"].orEmpty(), values["fingerprint"].orEmpty(), values["resolve"], values["cookie"].orEmpty(),
            values["all"] != "false", values["stop-ipv6"] == "true", words(values["include"]), words(values["exclude"]), words(values["dns"]),
        )

        private fun words(text: String?) = text.orEmpty().split(' ', ',', ';').filter(String::isNotEmpty)
        private fun single(address: String) = "$address/${if (':' in address) 128 else 32}"

        /** Only written with numbers, so nothing is ever looked up. */
        private fun isAddress(text: String): Boolean = '%' !in text && try { InetAddress.ofLiteral(text); true } catch (_: IllegalArgumentException) { false }
        private fun isNetwork(text: String): Boolean {
            val address = text.substringBefore('/')
            val most = if (':' in address) 128 else 32
            return isAddress(address) && ('/' !in text || text.substringAfter('/').toIntOrNull() in 0..most)
        }
    }
}
