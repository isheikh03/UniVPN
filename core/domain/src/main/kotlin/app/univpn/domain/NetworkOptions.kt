package app.univpn.domain

/** What a profile says about traffic outside its tunnel. Missing values mean the default. */
data class NetworkOptions(
    val allTraffic: Boolean,
    /** Extra networks for the VPN. Only used when it does not carry everything. */
    val include: List<String>,
    /** Networks that never use the VPN. Only used when it carries everything else. */
    val exclude: List<String>,
    /** Replaces the servers the VPN suggests, unless empty. */
    val dns: List<String>,
    /** Stops IPv6 instead of letting it go around a VPN that carries only IPv4. */
    val blockIpv6: Boolean,
    /** If the VPN drops, nothing goes out until it is back or the user decides otherwise. */
    val killSwitch: Boolean,
) {
    companion object {
        fun of(options: Map<String, String>): NetworkOptions {
            fun list(key: String) = options[key]?.let(NetworkSyntax::splitList).orEmpty()
            val all = options[FieldKeys.ROUTING] != FieldKeys.ROUTE_VPN_ONLY
            return NetworkOptions(
                all, if (all) emptyList() else list(FieldKeys.NET_INCLUDE), if (all) list(FieldKeys.NET_EXCLUDE) else emptyList(),
                list(FieldKeys.NET_DNS), all && options[FieldKeys.NET_IPV6] != FieldKeys.IPV6_ALLOW,
                all && options[FieldKeys.KILL_SWITCH] == FieldKeys.KILL_ON,
            )
        }
    }
}

val VpnProfile.network: NetworkOptions get() = NetworkOptions.of(options)
