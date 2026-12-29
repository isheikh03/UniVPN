package app.univpn.engine.networkmanager

import app.univpn.domain.NetworkOptions
import app.univpn.engine.Guard
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant

/** Which half of the settings: NetworkManager keeps IPv4 and IPv6 apart. */
internal enum class Family(val number: Int, val bits: Int) {
    V4(2, 32), V6(10, 128);

    fun of(ranges: List<String>) = ranges.filter { (':' in it) == (this == V6) }
}

/**
 * The order in which the kernel looks for a way out. The system's own rules have 32766, WireGuard's in
 * NetworkManager lie just above 31000, and strongSwan's is 210.
 *
 *     100    exceptions: VPN servers and networks kept outside use the normal routes
 *     32501  the normal routes, except the default route: the local network
 *     32502  the VPN's routes, in a table of their own
 *     32503  nothing else gets out (only with the kill switch)
 */
internal object Rules {
    const val TABLE = 7118L
    private const val MAIN = 254L
    private const val EXCEPT = 100L
    private const val UNREACHABLE: Byte = 7

    private fun rule(family: Family, priority: Long, vararg more: Pair<String, Variant<*>>) =
        mapOf("family" to Variant(family.number), "priority" to Variant(UInt32(priority)), *more)

    fun except(family: Family, ranges: List<String>) = family.of(ranges).map {
        rule(
            family, EXCEPT, "to" to Variant(it.substringBefore('/')),
            "to-len" to Variant(it.substringAfter('/', "${family.bits}").toByte()), "table" to Variant(UInt32(MAIN)),
        )
    }

    fun tunnel(family: Family) = listOf(
        rule(family, 32501, "table" to Variant(UInt32(MAIN)), "suppress-prefixlength" to Variant(0)),
        rule(family, 32502, "table" to Variant(UInt32(TABLE))),
    )

    fun block(family: Family) = listOf(rule(family, 32503, "action" to Variant(UNREACHABLE)))
}

/** What the configuration itself says about the network, before the user's options. */
internal data class Suggested(
    val routes: List<PlannedRoute> = emptyList(),
    val dns: List<String> = emptyList(),
    val searchDomains: List<String> = emptyList(),
    val ignoreServerRoutes: Boolean = false,
)

/** Turns the network options of a profile into NetworkManager settings for a connection made by a plugin. */
internal class Routing(
    private val options: NetworkOptions, private val guard: Guard?,
    /** The plugin routes its traffic with rules of its own that come before ours. */
    private val ownRules: Boolean = false,
) {
    private val apart = options.allTraffic && !ownRules && (guard != null || options.exclude.isNotEmpty())

    fun section(family: Family, suggested: Suggested = Suggested()): Map<String, Variant<*>> = buildMap {
        put("method", Variant("auto"))
        if (!options.allTraffic) put("never-default", Variant(true))
        if (suggested.ignoreServerRoutes) put("ignore-auto-routes", Variant(true))
        if (apart) put("route-table", Variant(UInt32(Rules.TABLE)))
        val routes = suggested.routes.map(PlannedRoute::toSetting) + (if (ownRules) emptyList() else family.of(options.include).map(::route)) +
            if (family == Family.V6 && options.blockIpv6) listOf(NO_IPV6) else emptyList()
        if (routes.isNotEmpty()) put("route-data", Values.maps(routes))
        // With the kill switch on, its own connection has these rules, so that they outlive the VPN.
        if (guard == null) exceptions(family).let { rules -> if (rules.isNotEmpty() || apart) put("routing-rules", Values.maps(rules + if (apart) Rules.tunnel(family) else emptyList())) }

        if (options.dns.isNotEmpty()) put("ignore-auto-dns", Variant(true))
        val dns = family.of(options.dns.ifEmpty { suggested.dns })
        if (dns.isNotEmpty()) put("dns-data", Values.list(dns))
        // With all traffic in the tunnel, every name lookup belongs there too.
        if (options.allTraffic) put("dns-priority", Variant(ONLY_THIS_DNS))
        val domains = suggested.searchDomains + if (options.allTraffic) listOf("~") else emptyList()
        if (domains.isNotEmpty()) put("dns-search", Values.list(domains))
    }

    fun exceptions(family: Family) = if (options.allTraffic && guard == null) Rules.except(family, options.exclude) else emptyList()

    private fun route(range: String): Map<String, Variant<*>> {
        val bits = if (':' in range) Family.V6.bits else Family.V4.bits
        return PlannedRoute(range.substringBefore('/'), range.substringAfter('/', "$bits").toInt(), null).toSetting()
    }

    companion object {
        const val ONLY_THIS_DNS = -50

        /**
         * Better than the usual default route, which has at least 100, and worse than a VPN's, which has 50.
         * So it stops IPv6 only if the VPN doesn't carry it.
         */
        val NO_IPV6: Map<String, Variant<*>> = mapOf(
            "dest" to Variant("::"), "prefix" to Variant(UInt32(0)), "metric" to Variant(UInt32(75)), "type" to Variant("unreachable"),
        )
    }
}
