package app.univpn.domain

enum class FieldKind(val isSecret: Boolean = false) {
    TEXT, HOST, PORT, NUMBER, ENDPOINT, CIDR_LIST, DNS_LIST, CERTIFICATE, CHOICE, WIREGUARD_PUBLIC_KEY,
    SECRET(isSecret = true), SECRET_MULTILINE(isSecret = true), WIREGUARD_KEY(isSecret = true),
}

/** [NETWORK] fields all have defaults, so the interface can keep them out of the way. */
enum class FieldSection { CONNECTION, NETWORK, CREDENTIALS }

data class FieldSpec(
    val key: String,
    val label: String,
    val kind: FieldKind,
    val section: FieldSection,
    val required: Boolean = false,
    val default: String? = null,
    val hint: String? = null,
    val choices: List<String> = emptyList(),
) {
    val secretName: SecretName? get() = if (kind.isSecret) SecretName(key) else null
}

object FieldKeys {
    const val HOST = "server.host"
    const val PORT = "server.port"
    const val USERNAME = "username"
    const val WG_ADDRESS = "wireguard.address"
    const val WG_DNS = "wireguard.dns"
    const val WG_MTU = "wireguard.mtu"
    const val WG_LISTEN_PORT = "wireguard.listen-port"
    const val WG_PEER_COUNT = "wireguard.peer-count"

    /** Facts recorded by the .ovpn importer that decide which credentials to ask for. */
    const val OVPN_USER_PASS = "openvpn.needs-user-pass"
    const val OVPN_KEY_ENCRYPTED = "openvpn.key-encrypted"
    const val OVPN_TRANSPORT = "openvpn.transport"

    /** Which traffic uses the tunnel: [ROUTE_ALL] or [ROUTE_VPN_ONLY]. */
    const val ROUTING = "routing"
    const val ROUTE_ALL = "All traffic"
    const val ROUTE_VPN_ONLY = "Only the VPN's own networks"

    const val NET_INCLUDE = "network.include"
    const val NET_EXCLUDE = "network.exclude"
    const val NET_DNS = "network.dns"
    const val NET_IPV6 = "network.ipv6"
    const val IPV6_BLOCK = "Block it"
    const val IPV6_ALLOW = "Let it use my normal connection"
    const val KILL_SWITCH = "network.kill-switch"
    const val KILL_OFF = "Use my normal connection"
    const val KILL_ON = "Block the internet"

    const val REMOTE_ID = "ikev2.remote-id"
    const val IPSEC_GROUP = "ipsec.group"
    const val ANYCONNECT_GROUP = "anyconnect.group"
    const val FORTINET_REALM = "fortinet.realm"

    const val LOCAL_PORT = "local-port"
    const val CA_CERTIFICATE = "ca-certificate"

    /** Which programs use a proxy: [PROXY_MANUAL] or [PROXY_SYSTEM]. */
    const val PROXY_USE = "proxy.use"
    const val PROXY_MANUAL = "Only programs I set up"
    const val PROXY_SYSTEM = "All programs that follow the system proxy"
    const val SHADOWSOCKS_CIPHER = "shadowsocks.cipher"
    const val SHADOWSOCKS_TEST = "shadowsocks.test-address"

    fun wgPeer(index: Int, field: String) = "wireguard.peer.$index.$field"

    /** Stored with a profile but never shown as an editable field. */
    val INTERNAL = setOf(WG_PEER_COUNT, OVPN_USER_PASS, OVPN_KEY_ENCRYPTED, OVPN_TRANSPORT)
}

/** Declares what each protocol needs, so the wizard, the editor and validation share one definition. */
object ProtocolForm {
    private const val ASK_LATER = "Leave empty to be asked when you connect."

    fun fields(protocol: VpnProtocol, options: Map<String, String> = emptyMap()): List<FieldSpec> = when (protocol) {
        VpnProtocol.OPENVPN -> buildList {
            add(routing())
            addAll(network(options))
            if (options[FieldKeys.OVPN_USER_PASS] == "true") {
                add(username(required = true))
                add(password())
            }
            if (options[FieldKeys.OVPN_KEY_ENCRYPTED] == "true") add(passphrase())
        }

        // Its peers' allowed IPs say what uses the tunnel, and it has a DNS field of its own.
        VpnProtocol.WIREGUARD -> wireGuard(options[FieldKeys.WG_PEER_COUNT]?.toIntOrNull()?.coerceIn(1, 64) ?: 1) + network(options, dns = false)

        VpnProtocol.IKEV2 -> listOf(
            host(),
            connection(FieldKeys.REMOTE_ID, "Remote ID", FieldKind.TEXT, hint = "Only if it differs from the server address."),
            caCertificate(), routing(),
        ) + network(options) + listOf(username(required = true), password())

        VpnProtocol.IPSEC -> listOf(
            host(),
            connection(FieldKeys.IPSEC_GROUP, "Group name", FieldKind.TEXT, required = true, hint = "Also called IPSec ID or key ID."),
            routing(),
        ) + network(options) + listOf(sharedKey(required = true), username(required = true), password())

        VpnProtocol.L2TP -> listOf(host(), routing()) + network(options) + listOf(username(required = true), password(), sharedKey(required = true))
        VpnProtocol.SSTP -> listOf(host(), port(443), caCertificate(), routing()) + network(options, killSwitch = false) + listOf(username(required = true), password())
        VpnProtocol.PPTP -> listOf(host(), username(required = true), password())

        VpnProtocol.ANYCONNECT -> listOf(
            host(), port(443),
            connection(FieldKeys.ANYCONNECT_GROUP, "Login group", FieldKind.TEXT, hint = "Only if your company gave you one."),
            caCertificate(), routing(),
        ) + network(options) + listOf(username(required = true), password())

        VpnProtocol.FORTINET -> listOf(
            host(), port(443),
            connection(FieldKeys.FORTINET_REALM, "Realm", FieldKind.TEXT, hint = "Only if your company gave you one."),
            caCertificate(), routing(),
        ) + network(options) + listOf(username(required = true), password())

        VpnProtocol.SSH -> listOf(
            host(), port(22), localPort(), proxyUse(), username(required = true), password(),
            credential(SecretName.PRIVATE_KEY, "Private key", FieldKind.SECRET_MULTILINE, hint = "Paste an OpenSSH or PuTTY key to use it instead of a password."),
            passphrase(),
        )

        VpnProtocol.SOCKS5 -> listOf(host(), port(1080), localPort(), proxyUse(), username(), password())
        VpnProtocol.HTTP_PROXY -> listOf(host(), port(8080), localPort(), proxyUse(), username(), password())
        VpnProtocol.HTTPS_PROXY -> listOf(host(), port(443), localPort(), proxyUse(), caCertificate(), username(), password())

        VpnProtocol.SHADOWSOCKS -> listOf(
            host(), port(8388),
            FieldSpec(
                FieldKeys.SHADOWSOCKS_CIPHER, "Encryption", FieldKind.CHOICE, FieldSection.CONNECTION, required = true,
                default = "chacha20-ietf-poly1305",
                choices = listOf(
                    "chacha20-ietf-poly1305", "aes-256-gcm", "aes-128-gcm",
                    "2022-blake3-aes-256-gcm", "2022-blake3-aes-128-gcm",
                ),
            ),
            localPort(), proxyUse(),
            connection(
                FieldKeys.SHADOWSOCKS_TEST, "Test address", FieldKind.ENDPOINT, required = true, default = "connectivity-check.ubuntu.com:80",
                hint = "A website contacted through the proxy to confirm that it works.",
            ),
            password(),
        )
    }

    private fun wireGuard(peers: Int) = buildList {
        add(connection(FieldKeys.WG_ADDRESS, "Your tunnel address", FieldKind.CIDR_LIST, required = true, hint = "For example 10.0.0.2/32"))
        add(connection(FieldKeys.WG_DNS, "DNS servers", FieldKind.DNS_LIST, hint = "Separate several with commas."))
        add(connection(FieldKeys.WG_MTU, "MTU", FieldKind.NUMBER, hint = "Leave empty unless you were given a value."))
        add(connection(FieldKeys.WG_LISTEN_PORT, "Listen port", FieldKind.PORT))
        for (i in 0 until peers) {
            val prefix = if (peers == 1) "Server" else "Peer ${i + 1}"
            add(connection(FieldKeys.wgPeer(i, "endpoint"), "$prefix address and port", FieldKind.ENDPOINT, required = i == 0, hint = "For example vpn.example.com:51820"))
            add(connection(FieldKeys.wgPeer(i, "public-key"), "$prefix public key", FieldKind.WIREGUARD_PUBLIC_KEY, required = true))
            add(connection(FieldKeys.wgPeer(i, "allowed-ips"), "$prefix allowed IPs", FieldKind.CIDR_LIST, required = true, default = "0.0.0.0/0, ::/0", hint = "0.0.0.0/0, ::/0 sends all traffic through the VPN."))
            add(connection(FieldKeys.wgPeer(i, "keepalive"), "$prefix keepalive seconds", FieldKind.NUMBER))
        }
        add(credential(SecretName.WIREGUARD_PRIVATE_KEY, "Your private key", FieldKind.WIREGUARD_KEY, required = true))
        for (i in 0 until peers) {
            add(credential(SecretName.wireGuardPeerPsk(i), if (peers == 1) "Preshared key" else "Peer ${i + 1} preshared key", FieldKind.WIREGUARD_KEY, hint = "Only if you were given one."))
        }
    }

    private fun routing() = FieldSpec(
        FieldKeys.ROUTING, "Send through the VPN", FieldKind.CHOICE, FieldSection.CONNECTION, default = FieldKeys.ROUTE_ALL,
        choices = listOf(FieldKeys.ROUTE_ALL, FieldKeys.ROUTE_VPN_ONLY),
    )

    private fun network(options: Map<String, String>, dns: Boolean = true, killSwitch: Boolean = true) = buildList {
        fun field(key: String, label: String, kind: FieldKind, hint: String? = null, choices: List<String> = emptyList()) =
            add(FieldSpec(key, label, kind, FieldSection.NETWORK, default = choices.firstOrNull(), hint = hint, choices = choices))
        val all = options[FieldKeys.ROUTING] != FieldKeys.ROUTE_VPN_ONLY
        if (all) {
            if (killSwitch) field(FieldKeys.KILL_SWITCH, "If the VPN drops", FieldKind.CHOICE, "A block lasts until the VPN is back or you end it. Devices on your own network stay reachable.", choices = listOf(FieldKeys.KILL_OFF, FieldKeys.KILL_ON))
            field(FieldKeys.NET_IPV6, "IPv6 that the VPN doesn't carry", FieldKind.CHOICE, choices = listOf(FieldKeys.IPV6_BLOCK, FieldKeys.IPV6_ALLOW))
            field(FieldKeys.NET_EXCLUDE, "Keep outside the VPN", FieldKind.CIDR_LIST, "Networks or addresses, separated by commas. For example 192.168.50.0/24")
        } else field(FieldKeys.NET_INCLUDE, "Also send through the VPN", FieldKind.CIDR_LIST, "Networks or addresses, separated by commas. For example 10.20.0.0/16")
        if (dns) field(FieldKeys.NET_DNS, "DNS servers", FieldKind.DNS_LIST, "Leave empty to use the ones the VPN provides.")
    }

    private fun connection(key: String, label: String, kind: FieldKind, required: Boolean = false, default: String? = null, hint: String? = null) =
        FieldSpec(key, label, kind, FieldSection.CONNECTION, required, default, hint)

    private fun credential(name: SecretName, label: String, kind: FieldKind, required: Boolean = false, hint: String? = null) =
        FieldSpec(name.value, label, kind, FieldSection.CREDENTIALS, required, hint = hint)

    private fun host() = connection(FieldKeys.HOST, "Server address", FieldKind.HOST, required = true, hint = "For example vpn.example.com")
    private fun port(default: Int) = connection(FieldKeys.PORT, "Port", FieldKind.PORT, required = true, default = "$default")
    private fun localPort() = connection(FieldKeys.LOCAL_PORT, "Local proxy port", FieldKind.PORT, required = true, default = "1080", hint = "Apps on this computer connect here.")
    private fun proxyUse() = connection(
        FieldKeys.PROXY_USE, "Use it for", FieldKind.CHOICE, default = FieldKeys.PROXY_MANUAL,
    ).copy(choices = listOf(FieldKeys.PROXY_MANUAL, FieldKeys.PROXY_SYSTEM))

    private fun caCertificate() = connection(FieldKeys.CA_CERTIFICATE, "CA certificate", FieldKind.CERTIFICATE, hint = "Paste PEM text if your company uses its own CA.")
    private fun username(required: Boolean = false) =
        FieldSpec(FieldKeys.USERNAME, "Username", FieldKind.TEXT, FieldSection.CREDENTIALS, required)

    private fun password() = credential(SecretName.PASSWORD, "Password", FieldKind.SECRET, hint = ASK_LATER)
    private fun passphrase() = credential(SecretName.KEY_PASSPHRASE, "Key passphrase", FieldKind.SECRET, hint = "Only if the private key has one.")
    private fun sharedKey(required: Boolean = false) =
        credential(SecretName.PRESHARED_KEY, "Shared key", FieldKind.SECRET, required, "Also called the pre-shared key or PSK.")
}
