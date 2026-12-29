package app.univpn.domain

enum class ProtocolCategory(val title: String) {
    STANDARD("VPN protocols"),
    ENTERPRISE("Company VPNs"),
    TUNNEL("Tunnels and proxies"),
}

/** [id] is persisted. Never change an existing value. */
enum class VpnProtocol(
    val id: String,
    val displayName: String,
    val summary: String,
    val category: ProtocolCategory,
    val supportsManualEntry: Boolean = true,
    val isLegacyInsecure: Boolean = false,
) {
    WIREGUARD("wireguard", "WireGuard", "Fast and modern. Uses keys instead of passwords.", ProtocolCategory.STANDARD),
    OPENVPN(
        "openvpn", "OpenVPN", "Widely used. Set up from an .ovpn file.",
        ProtocolCategory.STANDARD, supportsManualEntry = false,
    ),
    IKEV2("ikev2", "IKEv2", "Handles switching networks well.", ProtocolCategory.STANDARD),
    IPSEC("ipsec", "IPsec", "Shared-key IPsec, common on routers.", ProtocolCategory.STANDARD),
    L2TP("l2tp", "L2TP/IPsec", "Older standard, still common on office routers.", ProtocolCategory.STANDARD),
    SSTP("sstp", "SSTP", "Microsoft VPN that runs over HTTPS.", ProtocolCategory.STANDARD),
    PPTP(
        "pptp", "PPTP", "Obsolete. Its encryption can be broken.",
        ProtocolCategory.STANDARD, isLegacyInsecure = true,
    ),
    ANYCONNECT(
        "anyconnect", "Cisco AnyConnect", "For Cisco Secure Client gateways.", ProtocolCategory.ENTERPRISE,
    ),
    FORTINET("fortinet", "Fortinet SSL VPN", "For FortiGate gateways.", ProtocolCategory.ENTERPRISE),
    SSH("ssh", "SSH tunnel", "Sends traffic through a server you can log in to.", ProtocolCategory.TUNNEL),
    SOCKS5("socks5", "SOCKS5 proxy", "General-purpose proxy. Not encrypted by itself.", ProtocolCategory.TUNNEL),
    HTTP_PROXY("http-proxy", "HTTP proxy", "Web proxy. Not encrypted by itself.", ProtocolCategory.TUNNEL),
    HTTPS_PROXY("https-proxy", "HTTPS proxy", "Web proxy reached over TLS.", ProtocolCategory.TUNNEL),
    SHADOWSOCKS("shadowsocks", "Shadowsocks", "Encrypted proxy.", ProtocolCategory.TUNNEL);

    companion object {
        fun fromId(id: String): VpnProtocol? = entries.firstOrNull { it.id == id }
    }
}
