package app.univpn.desktop.model

import app.univpn.domain.VpnProtocol

enum class GuideGroup(val title: String) {
    COMPANY("Company VPNs"),
    HOME("Home and VPN services"),
    TYPE("By VPN type"),
    HELP("Help"),
}

/** One way to set a VPN up. [example] uses the labels of the form for [protocol]; `GuideTest` checks both labels and values. */
data class GuideWay(
    val protocol: VpnProtocol,
    val steps: List<String>,
    val title: String? = null,
    val example: List<Pair<String, String>> = emptyList(),
    /** What a file of this kind looks like. */
    val sample: String? = null,
) {
    val fromFile: Boolean get() = sample != null || !protocol.supportsManualEntry
}

data class Guide(
    val id: String,
    val title: String,
    val summary: String,
    val group: GuideGroup,
    /** Other words people search for. */
    val keywords: String = "",
    /** What to have at hand, or to ask the administrator for. */
    val needs: List<String> = emptyList(),
    /** For guides that aren't about setting up a VPN. */
    val steps: List<String> = emptyList(),
    val ways: List<GuideWay> = emptyList(),
    val problems: List<Pair<String, String>> = emptyList(),
    /** What doesn't work or hasn't been tried. */
    val limits: List<String> = emptyList(),
) {
    fun matches(query: String): Boolean {
        val text = listOf(title, summary, keywords, ways.joinToString { it.protocol.displayName }).joinToString(" ").lowercase()
        return query.lowercase().split(' ').filter(String::isNotBlank).all { it in text }
    }
}

/** The commands that install what a VPN type needs. [fedora] is null if Fedora doesn't offer it. */
data class InstallCommands(val debian: String, val fedora: String?)

object Guides {
    /** First what someone was given, then the guide for it. */
    val START: List<Pair<String, String>> = listOf(
        "A file that ends in .ovpn" to "openvpn",
        "A file that ends in .conf" to "wireguard",
        "Instructions for FortiClient" to "forticlient",
        "A Sophos portal or Sophos Connect" to "sophos",
        "Instructions for Cisco AnyConnect or Secure Client" to "cisco",
        "Server, username, password and a shared key" to "l2tp",
        "The same, and also a group name" to "ipsec",
        "An account with a VPN service" to "service",
    )

    val BASICS: List<String> = listOf(
        "Find out which VPN type you have. The list below helps. If you're not sure, ask the person who gave you access.",
        "Open its guide and gather what it asks for, such as a file or the server address.",
        "Select the set-up button in the guide, or open Add VPN yourself. UniVPN checks every field before it saves.",
        "Select Save profile, then Connect now. UniVPN shows Connected only after the VPN has confirmed it.",
    )

    private const val PASSWORD = "(your password)"
    private const val SAVE = "Select Save profile, then Connect now."
    private const val SIGN_IN = "Enter your username. Enter your password too, or leave it empty to be asked each time. Select Continue."

    private fun manual(protocol: VpnProtocol): List<String> =
        listOf("Open Add VPN and choose ${protocol.displayName}.", "Fill in the fields as in the example, with your own values. Select Continue.") + signIn(protocol) + SAVE

    private fun signIn(protocol: VpnProtocol) = when (protocol) {
        VpnProtocol.IPSEC, VpnProtocol.L2TP -> "Enter your username and the shared key. Enter your password too, or leave it empty to be asked each time. Select Continue."
        VpnProtocol.SSH -> "Enter your username, and either your password or your private key. Select Continue."
        VpnProtocol.SOCKS5, VpnProtocol.HTTP_PROXY, VpnProtocol.HTTPS_PROXY -> "Enter the username and password if the proxy needs them. Select Continue."
        else -> SIGN_IN
    }

    private val importOvpn = listOf(
        "Open Add VPN and choose Import a file. Pick the .ovpn file.",
        "Check that the server is the one you expect. Give the VPN a name and select Continue.",
        SIGN_IN + " Files without a sign-in skip this.",
        SAVE,
    )

    private fun ovpn(server: String, vararg extra: String) = (
        listOf("client", "dev tun", "remote $server") + extra +
            listOf("auth-user-pass", "<ca>", "(the server's certificate)", "</ca>", "<cert>", "(your certificate)", "</cert>", "<key>", "(your private key)", "</key>")
        ).joinToString("\n")

    private val wireGuardFile = """
        [Interface]
        PrivateKey = (your private key)
        Address = 10.0.0.2/32
        DNS = 10.0.0.1

        [Peer]
        PublicKey = (the server's public key)
        AllowedIPs = 0.0.0.0/0, ::/0
        Endpoint = vpn.example.com:51820
    """.trimIndent()

    private val importWireGuard = listOf(
        "Open Add VPN and choose Import a file. Pick the .conf file.",
        "Give the VPN a name and select Continue.",
        "The keys were read from the file, so select Continue again.",
        SAVE,
    )

    private val l2tpExample = listOf(
        "Name" to "Office", "Server address" to "vpn.example.com", "Send through the VPN" to "All traffic",
        "Username" to "sam", "Password" to PASSWORD, "Shared key" to "(the pre-shared key of the server)",
    )

    private val wrongKey = "It fails, or your password is refused although it's right" to
        "The shared key or group name may be wrong. Some servers report both like a wrong password. Copy them again without spaces at the end."
    private val untrusted = "The server's certificate isn't trusted" to
        "Your company may use its own certificate authority. Ask for its CA certificate as a PEM file, open it in a text editor and paste all of it into \"CA certificate\". UniVPN never skips this check."
    private val names = "Connected, but company names don't open" to
        "Edit the profile, select Show options and enter the company's DNS server under \"DNS servers\", for example 10.20.0.53."
    private const val KEEP_OUTSIDE = "On the Dashboard, select \"Use my normal connection for websites\" when UniVPN offers it, or set \"Send through the VPN\" in the profile to \"Only the VPN's own networks\"."
    private val onlyCompany = "Only company traffic should use the VPN" to
        "Set \"Send through the VPN\" to \"Only the VPN's own networks\". If a network is missing, add it under \"Also send through the VPN\", for example 10.20.0.0/16."

    val ALL: List<Guide> = listOf(
        Guide(
            "sophos", "Sophos Firewall", "Remote access with an .ovpn file from the Sophos VPN portal.", GuideGroup.COMPANY,
            keywords = "sophos connect xg xgs utm sfos ssl vpn user portal openvpn",
            needs = listOf(
                "The address of your company's VPN portal, for example https://vpn.example.com",
                "Your Sophos username and password",
                "The code from your authenticator app, if your company uses one",
            ),
            ways = listOf(
                GuideWay(
                    VpnProtocol.OPENVPN, title = "SSL VPN",
                    steps = listOf(
                        "Open the VPN portal in your browser and sign in. On older firewalls it's called the user portal.",
                        "Open VPN, then VPN configuration. Under SSL VPN, download the configuration for Windows, macOS and Linux. You get an .ovpn file.",
                    ) + importOvpn,
                    sample = ovpn("vpn.example.com 8443", "proto tcp", "verify-x509-name \"(the firewall's certificate name)\"", "route remote_host 255.255.255.255 net_gateway", "cipher AES-256-CBC", "auth SHA256"),
                ),
                GuideWay(
                    VpnProtocol.L2TP, title = "L2TP, if your company uses it instead", steps = manual(VpnProtocol.L2TP), example = l2tpExample,
                ),
            ),
            problems = listOf(
                "Your company uses one-time codes" to
                    "Sophos normally expects the code directly after the password. With the password \"blue-house\" and the code 123456, enter blue-house123456. Leave the password empty in the profile, so that UniVPN asks each time.",
                "The portal offers no SSL VPN download" to "Your account isn't allowed to use SSL VPN yet. Ask your administrator to add you to the SSL VPN remote access policy.",
                "The server address in the file is an internal one, such as 192.168.1.1" to
                    "Ask your administrator to set the public address under \"Override hostname\" in the SSL VPN settings, then download the file again.",
                onlyCompany,
            ),
            limits = listOf(
                "Sophos Connect files (.scx and .pro) can't be imported. Use the .ovpn file.",
                "Tested with a file in Sophos's format and an ordinary OpenVPN server, not with a Sophos firewall.",
            ),
        ),
        Guide(
            "forticlient", "FortiClient (Fortinet FortiGate)", "Use the values from your FortiClient settings.", GuideGroup.COMPANY,
            keywords = "forticlient fortigate fortinet fortios ssl vpn ipsec",
            needs = listOf(
                "The VPN type in FortiClient: SSL-VPN or IPsec VPN",
                "The remote gateway and port, for example vpn.example.com and 10443",
                "The realm, if the address ends in one. In vpn.example.com:10443/staff it's staff",
                "Your username and password, and your token code if you use one",
            ),
            ways = listOf(
                GuideWay(
                    VpnProtocol.FORTINET, title = "SSL-VPN",
                    steps = listOf("In FortiClient, open Remote Access and the settings of your connection. Remote Gateway is the server address, and Customize port is the port.") +
                        manual(VpnProtocol.FORTINET) + "If you use a token, UniVPN asks for the code while it connects.",
                    example = listOf(
                        "Name" to "Office", "Server address" to "vpn.example.com", "Port" to "10443", "Realm" to "staff",
                        "Send through the VPN" to "All traffic", "Username" to "sam", "Password" to PASSWORD,
                    ),
                ),
                GuideWay(
                    VpnProtocol.IPSEC, title = "IPsec VPN with IKE version 1",
                    steps = listOf("In FortiClient's advanced settings, check that the IKE version is 1 and the mode is Aggressive. Local ID is the group name.") + manual(VpnProtocol.IPSEC),
                    example = listOf(
                        "Name" to "Office", "Server address" to "vpn.example.com", "Group name" to "remote-staff",
                        "Shared key" to "(the pre-shared key)", "Username" to "sam", "Password" to PASSWORD,
                    ),
                ),
            ),
            problems = listOf(
                "The server doesn't answer" to "Check the port. FortiGates often use 10443 or 443. Your administrator may also have replaced SSL-VPN: FortiOS 7.6.3 and newer no longer offer it for clients like UniVPN.",
                "UniVPN asks: Is this the right server?" to
                    "Many FortiGates only have the certificate they left the factory with, and nobody vouches for that. Ask your administrator for the certificate's SHA-256 fingerprint and compare. UniVPN remembers your answer and warns you if the certificate ever changes.",
                "The sign-in is refused, but works in FortiClient" to "Check the realm. If there is one, it must be filled in, without the slash.",
                onlyCompany,
            ),
            limits = listOf(
                "Tested with one real FortiGate, using a username and password. Realms and token codes were only tested with a simulated one.",
                "Your administrator decides which networks the VPN carries. If it's only the company's, the rest of your traffic stays on your normal connection.",
                "If FortiClient opens a web page to sign in (SSO or SAML), UniVPN can't sign in.",
                "IPsec with IKE version 2 and a pre-shared key isn't supported. Newer FortiGates often use it. IKE version 1 hasn't been tried with a FortiGate.",
                "Connections that need a client certificate or a check by FortiClient EMS aren't supported.",
            ),
        ),
        Guide(
            "cisco", "Cisco AnyConnect or Secure Client", "Connect to a Cisco gateway with your company account.", GuideGroup.COMPANY,
            keywords = "cisco anyconnect secure client asa firepower openconnect ocserv",
            needs = listOf(
                "The address you type into AnyConnect, for example vpn.example.com",
                "The group you choose there, if it shows a list",
                "Your username and password, and your code if you use one",
            ),
            ways = listOf(
                GuideWay(
                    VpnProtocol.ANYCONNECT, steps = manual(VpnProtocol.ANYCONNECT) + "If your company uses codes, UniVPN asks for the code while it connects.",
                    example = listOf(
                        "Name" to "Office", "Server address" to "vpn.example.com", "Port" to "443", "Login group" to "Employees",
                        "Send through the VPN" to "All traffic", "Username" to "sam", "Password" to PASSWORD,
                    ),
                ),
            ),
            problems = listOf(
                "The sign-in is refused" to "Check the login group. Write it exactly as in AnyConnect's list, including capital letters.",
                untrusted, onlyCompany, names,
            ),
            limits = listOf(
                "Tested with a compatible open-source server, not with a Cisco device.",
                "Sign-in on a web page (SSO or SAML), client certificates and Cisco's check of your computer (HostScan) aren't supported.",
            ),
        ),
        Guide(
            "aws", "AWS Client VPN", "Import the file of the endpoint, together with your certificate and key.", GuideGroup.COMPANY,
            keywords = "aws amazon client vpn endpoint cvpn openvpn certificate crt key easy-rsa pki",
            needs = listOf(
                "The client configuration (.ovpn) of the endpoint",
                "Your certificate (.crt) and private key (.key), if the endpoint uses certificates",
                "Your username and password, if it uses Active Directory",
            ),
            ways = listOf(
                GuideWay(
                    VpnProtocol.OPENVPN,
                    steps = listOf(
                        "Put the .ovpn, .crt and .key files in the same folder.",
                        "Open the .ovpn file in a text editor. If it has no lines that start with cert and key, add them as in the example, with the names of your files.",
                    ) + importOvpn,
                    sample = "client\ndev tun\nproto udp\nremote cvpn-endpoint-0123.prod.clientvpn.eu-west-1.amazonaws.com 443\nremote-random-hostname\nremote-cert-tls server\ncipher AES-256-GCM\n" +
                        "<ca>\n(the server's certificate)\n</ca>\ncert client1.crt\nkey client1.key",
                ),
            ),
            problems = listOf(
                "\"The file is missing\" appears" to "The .crt or .key file isn't in the folder of the .ovpn file, or its name is different. Paths in the file don't matter, only the names.",
                "The server doesn't answer" to "Your certificate may have expired or been revoked, or your network blocks UDP port 443. Try another network, then ask your administrator.",
                "Connected, but the internet doesn't work" to "The endpoint may only offer your company's AWS network. $KEEP_OUTSIDE If a company address then doesn't open, add its network under \"Also send through the VPN\", for example 10.20.0.0/16.",
            ),
            limits = listOf(
                "SSH keys (.pem and .ppk) are for signing in to servers. The VPN doesn't need them.",
                "Endpoints with sign-in on a web page (SAML) only work with Amazon's own client.",
                "Not tested with a real AWS endpoint.",
            ),
        ),
        Guide(
            "pfsense", "pfSense and OPNsense", "Export a file on the firewall, then import it.", GuideGroup.COMPANY,
            keywords = "pfsense opnsense netgate openvpn wireguard firewall",
            needs = listOf("An .ovpn file from your administrator, or access to the firewall's settings", "Your username and password, if the server asks for them"),
            ways = listOf(
                GuideWay(
                    VpnProtocol.OPENVPN, title = "OpenVPN",
                    steps = listOf(
                        "On pfSense, install the package openvpn-client-export, then open VPN, OpenVPN, Client Export. On OPNsense, open VPN, OpenVPN, Client Export.",
                        "Download the configuration as one file. On pfSense that's Inline Configurations, Most Clients. If you get a .zip, extract it and keep its files together.",
                    ) + importOvpn,
                    sample = ovpn("vpn.example.com 1194 udp4", "remote-cert-tls server", "data-ciphers AES-256-GCM:AES-128-GCM"),
                ),
                GuideWay(VpnProtocol.WIREGUARD, title = "WireGuard", steps = importWireGuard, sample = wireGuardFile),
            ),
            problems = listOf(
                "\"The file is missing\" appears" to "The .ovpn file refers to other files. Put them in the same folder and import it again.",
                "The server address is an internal one" to "In Client Export, set the host name to the firewall's public address, then export again.",
                names,
            ),
        ),
        Guide(
            "router", "MikroTik and office routers", "Many routers offer L2TP/IPsec. Some also offer WireGuard.", GuideGroup.COMPANY,
            keywords = "mikrotik routeros tp-link draytek ubiquiti unifi asus zyxel router l2tp wireguard",
            needs = listOf("The router's public address", "The shared key, called IPsec Secret on MikroTik", "Your VPN username and password on the router"),
            ways = listOf(
                GuideWay(VpnProtocol.L2TP, title = "L2TP/IPsec", steps = manual(VpnProtocol.L2TP), example = l2tpExample),
                GuideWay(VpnProtocol.WIREGUARD, title = "WireGuard, with a file from the router", steps = importWireGuard, sample = wireGuardFile),
            ),
            problems = listOf(
                wrongKey,
                "The router doesn't answer" to "For L2TP/IPsec, UDP ports 500 and 4500 must be open and reach the router. If another router is in front of it, forward them there.",
                onlyCompany,
            ),
            limits = listOf("PPTP, which some routers also offer, isn't supported because its encryption can be broken."),
        ),
        Guide(
            "windows", "Windows Server", "Connect to a VPN made for Windows computers.", GuideGroup.COMPANY,
            keywords = "windows server microsoft rras routing remote access sstp ikev2 l2tp always on",
            needs = listOf(
                "The VPN type. On a Windows computer it's in the VPN connection's properties under Security",
                "The server address, your username and your password",
                "The CA certificate, if your company made its own",
            ),
            ways = listOf(
                GuideWay(
                    VpnProtocol.SSTP, title = "SSTP", steps = manual(VpnProtocol.SSTP),
                    example = listOf("Name" to "Office", "Server address" to "vpn.example.com", "Port" to "443", "Username" to "sam", "Password" to PASSWORD),
                ),
                GuideWay(
                    VpnProtocol.IKEV2, title = "IKEv2", steps = manual(VpnProtocol.IKEV2),
                    example = listOf("Name" to "Office", "Server address" to "vpn.example.com", "Username" to "sam", "Password" to PASSWORD),
                ),
                GuideWay(VpnProtocol.L2TP, title = "L2TP with a pre-shared key", steps = manual(VpnProtocol.L2TP), example = l2tpExample),
            ),
            problems = listOf(
                "The username is refused" to "Try it with the company's domain, for example COMPANY\\sam or sam@example.com.",
                "The certificate is for another name" to "Enter the server's name as in the certificate, not its IP address.",
                untrusted,
            ),
            limits = listOf("Tested with compatible servers, not with Windows Server.", "Sign-in with a computer or user certificate isn't supported, so Always On VPN usually won't work."),
        ),
        Guide(
            "synology", "Synology NAS", "Connect to the VPN Server package on your NAS.", GuideGroup.HOME,
            keywords = "synology nas dsm vpn server openvpn l2tp qnap home",
            needs = listOf("Administrator access to the NAS", "Your home's public address or DDNS name", "Your NAS username and password"),
            ways = listOf(
                GuideWay(
                    VpnProtocol.OPENVPN, title = "OpenVPN",
                    steps = listOf(
                        "On the NAS, open VPN Server, OpenVPN. Turn it on and select Export configuration. Extract the .zip.",
                        "Open the .ovpn file in a text editor. Replace YOUR_SERVER_IP with your public address or DDNS name, and save it.",
                    ) + importOvpn,
                    sample = "client\ndev tun\nremote home.example.com 1194\nproto udp\nauth-user-pass\n<ca>\n(the server's certificate)\n</ca>",
                ),
                GuideWay(VpnProtocol.L2TP, title = "L2TP/IPSec", steps = manual(VpnProtocol.L2TP), example = l2tpExample),
            ),
            problems = listOf(
                "The NAS doesn't answer" to "Forward the ports on your home router to the NAS: UDP 1194 for OpenVPN, or UDP 500, 1701 and 4500 for L2TP/IPSec. Test from another network, such as your phone's hotspot.",
                wrongKey,
            ),
        ),
        Guide(
            "service", "VPN services", "Proton VPN, NordVPN, Mullvad, Surfshark and others that offer files.", GuideGroup.HOME,
            keywords = "proton nordvpn nord mullvad surfshark expressvpn ivpn pia private internet access commercial provider",
            needs = listOf("An account with the service", "A WireGuard or OpenVPN file from its website"),
            ways = listOf(
                GuideWay(
                    VpnProtocol.WIREGUARD, title = "WireGuard, the simplest if it's offered",
                    steps = listOf("Sign in on the service's website and look for manual setup, WireGuard configuration or downloads. Choose Linux and a server, and download the .conf file.") + importWireGuard,
                    sample = wireGuardFile,
                ),
                GuideWay(
                    VpnProtocol.OPENVPN, title = "OpenVPN",
                    steps = listOf("On the same page, choose OpenVPN, Linux and a server, and download the .ovpn file.") + importOvpn,
                    sample = "client\ndev tun\nproto udp\nremote server.example.com 1194\nremote-cert-tls server\nauth-user-pass\n<ca>\n(the server's certificate)\n</ca>",
                ),
            ),
            problems = listOf(
                "The username or password is refused" to "Many services use separate sign-in details for manual setup. Look for OpenVPN username or service credentials on the same page.",
                "You want nothing to leave without the VPN" to "In the profile, select Show options and set \"If the VPN drops\" to \"Block the internet\".",
            ),
            limits = listOf("Services that only work through their own app can't be used. Each file is for one server, so import one for every place you need."),
        ),
        Guide(
            "openvpn", "OpenVPN", "Import the .ovpn file you were given.", GuideGroup.TYPE,
            keywords = "openvpn ovpn access server connect",
            needs = listOf("The .ovpn file. If other files came with it, keep them in the same folder", "Your username and password, if the server asks for them"),
            ways = listOf(GuideWay(VpnProtocol.OPENVPN, steps = importOvpn, sample = ovpn("vpn.example.com 1194", "proto udp", "remote-cert-tls server"))),
            problems = listOf(
                "\"This file can't be imported\" appears" to "UniVPN names the line. Most often a certificate or key file is missing from the folder, or you were given the server's file instead of the client's.",
                "\"This file tries to run commands\" appears" to "UniVPN never runs commands from a file. Tick \"Import without these commands\". Most connections work without them.",
                "The password is refused although it's right" to
                    "Some servers answer the same way when the encryption of the file is outdated. Ask for a current .ovpn file.",
                "The server doesn't answer" to "Some networks block OpenVPN's usual port. Ask for a file that uses TCP port 443, and try another network.",
                onlyCompany,
            ),
            limits = listOf("OpenVPN can't be set up by hand. It needs certificates that only a file brings along."),
        ),
        Guide(
            "wireguard", "WireGuard", "Import a .conf file, or enter the keys yourself.", GuideGroup.TYPE,
            keywords = "wireguard wg conf keys peer",
            needs = listOf("The .conf file, or your private key, your tunnel address, and the server's public key and address"),
            ways = listOf(
                GuideWay(VpnProtocol.WIREGUARD, title = "With a file", steps = importWireGuard, sample = wireGuardFile),
                GuideWay(
                    VpnProtocol.WIREGUARD, title = "By hand",
                    steps = listOf(
                        "Open Add VPN and choose WireGuard.", "Fill in the fields as in the example, with your own values. Select Continue.",
                        "Enter your private key, and the preshared key if you were given one. Select Continue.", SAVE,
                    ),
                    example = listOf(
                        "Name" to "Home", "Your tunnel address" to "10.0.0.2/32", "DNS servers" to "10.0.0.1", "Server address and port" to "vpn.example.com:51820",
                        "Server public key" to "u5Zg3m0dWq9kQy2cV7hXrN1tJ8bLfP4sE6aRoTiKwHM=", "Server allowed IPs" to "0.0.0.0/0, ::/0", "Your private key" to "(your private key)",
                    ),
                ),
            ),
            problems = listOf(
                "The server doesn't answer" to "Check both keys and the port. The server must also know your public key, and WireGuard doesn't say when it doesn't.",
                "Only some traffic should use the VPN" to "Under \"Server allowed IPs\", enter only those networks, for example 10.0.0.0/24, 192.168.1.0/24.",
                "It stops working after a while without use" to "Set \"Server keepalive seconds\" to 25.",
            ),
        ),
        Guide(
            "ikev2", "IKEv2", "Sign in with a username and password.", GuideGroup.TYPE,
            keywords = "ikev2 ipsec eap mschapv2 strongswan",
            needs = listOf("The server address", "Your username and password", "The remote ID, if it differs from the address", "The CA certificate, if the server's isn't from a public authority"),
            ways = listOf(
                GuideWay(
                    VpnProtocol.IKEV2, steps = manual(VpnProtocol.IKEV2),
                    example = listOf("Name" to "Office", "Server address" to "vpn.example.com", "Send through the VPN" to "All traffic", "Username" to "sam", "Password" to PASSWORD),
                ),
            ),
            problems = listOf(
                "The sign-in is refused although the password is right" to "This plugin also reports an untrusted certificate this way. Check the CA certificate and the remote ID.",
                untrusted, onlyCompany,
            ),
            limits = listOf("IKEv2 with a pre-shared key or a client certificate isn't supported."),
        ),
        Guide(
            "ipsec", "IPsec with a group name", "The older Cisco style: group name, shared key, username and password.", GuideGroup.TYPE,
            keywords = "ipsec xauth ikev1 vpnc cisco group psk pcf easy vpn",
            needs = listOf("The server address", "The group name, also called IPSec ID or key ID", "The shared key, also called group password or PSK", "Your username and password"),
            ways = listOf(
                GuideWay(
                    VpnProtocol.IPSEC, steps = manual(VpnProtocol.IPSEC),
                    example = listOf(
                        "Name" to "Office", "Server address" to "vpn.example.com", "Group name" to "remote-staff", "Send through the VPN" to "All traffic",
                        "Shared key" to "(the pre-shared key)", "Username" to "sam", "Password" to PASSWORD,
                    ),
                ),
            ),
            problems = listOf(wrongKey, onlyCompany),
            limits = listOf("Only IKE version 1 in aggressive mode. Connections between two offices (site to site) aren't supported."),
        ),
        Guide(
            "l2tp", "L2TP/IPsec", "Server, shared key, username and password.", GuideGroup.TYPE,
            keywords = "l2tp ipsec psk pre-shared key",
            needs = listOf("The server address", "The shared key, also called pre-shared key or PSK", "Your username and password"),
            ways = listOf(GuideWay(VpnProtocol.L2TP, steps = manual(VpnProtocol.L2TP), example = l2tpExample)),
            problems = listOf(
                wrongKey, "The server doesn't answer" to "Some networks block L2TP/IPsec. It needs UDP ports 500 and 4500. Try another network, such as your phone's hotspot.", onlyCompany,
            ),
        ),
        Guide(
            "sstp", "SSTP", "Microsoft's VPN over HTTPS. It gets through most networks.", GuideGroup.TYPE,
            keywords = "sstp microsoft windows https 443",
            needs = listOf("The server address as a name, not a number", "Your username and password", "The CA certificate, if your company made its own"),
            ways = listOf(
                GuideWay(
                    VpnProtocol.SSTP, steps = manual(VpnProtocol.SSTP),
                    example = listOf(
                        "Name" to "Office", "Server address" to "vpn.example.com", "Port" to "443", "Send through the VPN" to "All traffic", "Username" to "sam", "Password" to PASSWORD,
                    ),
                ),
            ),
            problems = listOf("The certificate is for another name" to "Enter the server's name as in the certificate, not its IP address.", untrusted),
            limits = listOf("The kill switch isn't available for SSTP."),
        ),
        Guide(
            "ssh", "SSH tunnel", "Send programs through a server you can log in to.", GuideGroup.TYPE,
            keywords = "ssh tunnel socks key putty openssh vps",
            needs = listOf("The server address, and the port if it isn't 22", "Your username, and a password or private key"),
            ways = listOf(
                GuideWay(
                    VpnProtocol.SSH,
                    steps = manual(VpnProtocol.SSH) + listOf(
                        "At the first connection, compare the fingerprint with the one from the server's owner.",
                        "If you chose \"Only programs I set up\", set the SOCKS5 proxy in your browser or program to 127.0.0.1, port 1080.",
                    ),
                    example = listOf(
                        "Name" to "My server", "Server address" to "shell.example.com", "Port" to "22", "Local proxy port" to "1080", "Use it for" to "Only programs I set up",
                        "Username" to "sam", "Private key" to "(your private key, or leave it empty and use a password)",
                    ),
                ),
            ),
            problems = listOf("Websites still see your normal address" to "The program doesn't use the proxy yet. Set it up in the program, or choose \"All programs that follow the system proxy\"."),
            limits = listOf("This isn't a full VPN. Programs that ignore the proxy use your normal connection."),
        ),
        Guide(
            "proxy", "SOCKS5, HTTP and HTTPS proxies", "Use a proxy that needs a sign-in as if it had none.", GuideGroup.TYPE,
            keywords = "socks socks5 http https proxy squid",
            needs = listOf("The proxy's address, port and type", "Username and password, if it asks for them"),
            ways = listOf(
                GuideWay(
                    VpnProtocol.SOCKS5, steps = listOf("Open Add VPN and choose SOCKS5 proxy, HTTP proxy or HTTPS proxy.") + manual(VpnProtocol.SOCKS5).drop(1),
                    example = listOf(
                        "Name" to "Work proxy", "Server address" to "proxy.example.com", "Port" to "1080", "Local proxy port" to "1080",
                        "Use it for" to "All programs that follow the system proxy", "Username" to "sam", "Password" to PASSWORD,
                    ),
                ),
            ),
            limits = listOf("SOCKS5 and HTTP proxies don't encrypt by themselves. Programs that ignore the proxy use your normal connection."),
        ),
        Guide(
            "shadowsocks", "Shadowsocks", "An encrypted proxy.", GuideGroup.TYPE,
            keywords = "shadowsocks ss outline aead",
            needs = listOf("The server address and port", "The encryption type, also called method or cipher", "The password"),
            ways = listOf(
                GuideWay(
                    VpnProtocol.SHADOWSOCKS,
                    steps = listOf(
                        "Open Add VPN and choose Shadowsocks.", "Fill in the fields as in the example, with your own values. Select Continue.",
                        "Enter the password and select Continue.", SAVE,
                    ),
                    example = listOf(
                        "Name" to "My proxy", "Server address" to "ss.example.com", "Port" to "8388", "Encryption" to "chacha20-ietf-poly1305",
                        "Local proxy port" to "1080", "Use it for" to "All programs that follow the system proxy", "Password" to PASSWORD,
                    ),
                ),
            ),
            problems = listOf("It connects, but nothing loads, or the test fails" to "The encryption type or password is wrong. Both must match the server exactly."),
            limits = listOf("Links that start with ss:// can't be imported. Encryption types that start with 2022- need shadowsocks-rust."),
        ),
        Guide(
            "move", "Move profiles to another computer", "Export all or some of your profiles, and import them there.", GuideGroup.HELP,
            keywords = "export import transfer copy move new pc laptop backup share file univpn windows linux mac",
            needs = listOf("UniVPN on both computers. They may have different systems, such as Linux and Windows", "A way to carry a file, such as a USB stick"),
            steps = listOf(
                "On the old computer, open VPN Profiles and select Export.",
                "All profiles are selected. Clear those that should stay behind.",
                "Leave \"Include saved passwords and keys\" on, and choose a password for the file. Select Export and save the file.",
                "Take the file to the other computer. There, open VPN Profiles, select Import and choose it.",
                "Enter the password of the file, check the list and select Import.",
                "Delete the file when all your profiles work.",
            ),
            problems = listOf(
                "You forgot the password of the file" to "Nobody can open it then. Export the profiles again and choose a new password.",
                "A profile is marked \"Already here\"" to "The other computer has one with the same name, server and username. If you select it anyway, it's added as a second one. Nothing is ever replaced.",
                "An OpenVPN profile doesn't connect after a move without passwords and keys" to "Its private key stayed behind. Export it again with passwords and keys, or import its .ovpn file.",
                "You're asked about the server's fingerprint again" to "Each computer remembers for itself which servers you trust. Compare the fingerprint as you did the first time.",
            ),
            limits = listOf("The history and the settings of UniVPN don't move along.", "Some VPN types need an extra program. The profile's page says so if it's missing."),
        ),
        Guide(
            "failed", "When a connection fails", "What to check, in this order.", GuideGroup.HELP,
            keywords = "problem error help fail troubleshoot slow dns internet password code otp",
            problems = listOf(
                "The Connect button is off" to "A part of your system is missing. The page says which one, and this guide shows the command for each VPN type.",
                "The server doesn't answer" to "Check the address and port, and that the internet works without the VPN. Then try another network, such as your phone's hotspot. If it works there, the first network blocks the VPN.",
                "The password is refused" to "Show it with the eye in the password field and look for typing mistakes. Your account may also be locked or not allowed to use the VPN.",
                "You use one-time codes" to "Leave the password empty in the profile. UniVPN then asks each time. Some servers ask for the code separately, and others want it directly after the password.",
                untrusted,
                "Connected, but the internet doesn't work" to "Your server may only offer the company network. $KEEP_OUTSIDE",
                names,
                "The internet stays blocked after the VPN ended" to "That's the kill switch. Connect again, or select Unblock internet on the Dashboard.",
                "You need help from someone" to "Open Connection History and select the connection to see at which step it ended. In Diagnostics, Copy report makes a text without your addresses or names.",
            ),
        ),
        Guide(
            "unsupported", "What UniVPN can't connect to", "So you don't lose time trying.", GuideGroup.HELP,
            keywords = "globalprotect palo alto check point ivanti pulse sonicwall netextender zscaler pptp saml sso azure entra f5 big-ip not supported",
            problems = listOf(
                "Palo Alto GlobalProtect, Check Point, Ivanti (Pulse), SonicWall NetExtender, F5 and Zscaler" to
                    "These use their own protocols, which UniVPN doesn't support. Ask whether your company also offers OpenVPN, IKEv2 or L2TP/IPsec.",
                "Sign-in on a web page (SSO, SAML or Microsoft Entra)" to "UniVPN can't open the company's sign-in page. Ask for a VPN account with username and password.",
                "Client certificates and smart cards" to "They work for OpenVPN if the certificate is in the file, but not for the other types. Smart cards aren't supported.",
                "PPTP" to "Its encryption can be broken, so UniVPN doesn't connect it. Ask your administrator for L2TP/IPsec or something newer.",
            ),
        ),
    )

    fun find(id: String): Guide? = ALL.firstOrNull { it.id == id }

    /** The guide that explains [protocol] itself. */
    fun of(protocol: VpnProtocol): Guide = when (protocol) {
        VpnProtocol.ANYCONNECT -> "cisco"
        VpnProtocol.FORTINET -> "forticlient"
        VpnProtocol.SOCKS5, VpnProtocol.HTTP_PROXY, VpnProtocol.HTTPS_PROXY -> "proxy"
        VpnProtocol.PPTP -> "unsupported"
        else -> protocol.id
    }.let { id -> checkNotNull(find(id)) { "No guide for $protocol" } }

    /** Null when nothing needs to be installed. */
    fun install(protocol: VpnProtocol): InstallCommands? = when (protocol) {
        VpnProtocol.OPENVPN -> plugin("openvpn")
        VpnProtocol.IKEV2 -> plugin("strongswan", " libcharon-extra-plugins libcharon-extauth-plugins")
        VpnProtocol.IPSEC -> plugin("vpnc")
        VpnProtocol.L2TP -> plugin("l2tp")
        VpnProtocol.SSTP -> plugin("sstp")
        VpnProtocol.ANYCONNECT, VpnProtocol.FORTINET -> plugin("openconnect")
        VpnProtocol.SHADOWSOCKS -> InstallCommands("sudo apt install shadowsocks-libev", null)
        else -> null
    }

    private fun plugin(name: String, more: String = "") =
        InstallCommands("sudo apt install network-manager-$name$more", "sudo dnf install NetworkManager-$name")
}
