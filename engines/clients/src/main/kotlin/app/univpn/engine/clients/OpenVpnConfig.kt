package app.univpn.engine.clients

import app.univpn.domain.FieldKeys
import app.univpn.domain.NetworkOptions
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.OpenVpnSyntax
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.VpnProfile
import app.univpn.domain.network
import app.univpn.engine.Guard

data class Challenge(val question: String, val visible: Boolean)

/**
 * What the official OpenVPN gets to read. The importer has already left out everything that could run programs.
 * [guard]: names can't be looked up any more. [windows]: OpenVPN knows some options only there.
 */
class OpenVpnConfig(private val profile: VpnProfile, private val guard: Guard? = null, private val windows: Boolean = true) {
    private val document = OpenVpnSyntax.parse(profile.config.orEmpty())
    private fun first(name: String) = document.directives.firstOrNull { it[0] == name }?.drop(1)
    private fun has(name: String) = first(name) != null

    /** The profile's keys that belong into the file, by the name of their section. */
    val keys: Map<String, SecretName> = KEYS.associateWith(SecretName::openVpn).filterValues { it in profile.secrets }
    val needsPassword = has("auth-user-pass")
    val needsPassphrase = profile.options[FieldKeys.OVPN_KEY_ENCRYPTED] == "true"
    val challenge = first("static-challenge")?.takeIf { needsPassword }?.let { Challenge(it.firstOrNull() ?: "Verification code", it.getOrNull(1) == "1") }

    /** What to ask the user for, unless it is saved. */
    val questions: List<PromptField> = buildList {
        if (needsPassword) add(PromptField(SecretName.PASSWORD, "Password"))
        if (needsPassphrase) add(PromptField(SecretName.KEY_PASSPHRASE, "Key passphrase"))
        challenge?.let { add(PromptField(OpenVpnSession.CHALLENGE, it.question, it.visible, oneTime = true)) }
    }

    /** How many servers to try before giving up. */
    val servers = (document.directives + document.connections.flatten()).count { it[0] == "remote" }.coerceAtLeast(1)

    /** The names or addresses of everything that OpenVPN contacts, including a proxy on the way. */
    val serverNames: List<String> = (document.directives + document.connections.flatten()).filter { it[0] in CONTACTS }.mapNotNull { it.getOrNull(1) }.map(::lookupName).distinct()

    /** With `remote-random-hostname`, as in files from AWS, only names with something in front of them need to exist. */
    private fun lookupName(host: String) = if (has(RANDOM_NAME) && !NetworkSyntax.isIp(host)) "univpn.$host" else host

    /** OpenVPN checks the certificate, and not the name in this line. */
    private fun pinned(directive: List<String>): List<String> =
        if (guard == null || directive[0] !in CONTACTS || directive.size < 2) directive
        else listOf(directive[0], guard.resolve(lookupName(directive[1]))) + directive.drop(2)

    /** Whether the internet goes through this VPN, when that is certain before the server has said anything. */
    val carriesInternet: Boolean? = when {
        !profile.network.allTraffic -> false
        // The file refuses the server's routes, and the user still chose all traffic.
        has("route-nopull") || reroutesInternet(document.directives) -> true
        else -> null
    }

    /** As in the official OpenVPN, the server decides unless the file or the profile does. [pushed] is what it sent. */
    fun carriesInternet(pushed: List<List<String>>): Boolean = carriesInternet ?: reroutesInternet(pushed)

    /** The settings depend on whether the internet goes through the VPN, so a wrong guess has to be corrected. */
    fun dependsOnInternet(ipv6: Boolean) = profile.network.allTraffic && (ipv6 && profile.network.blockIpv6 || windows && profile.network.dns.isNotEmpty())

    /** It can sign in a second time without asking the user for anything again. */
    val signsInAlone = challenge == null && (!needsPassword || SecretName.PASSWORD in profile.secrets)

    val problems = buildList {
        if (servers == 1 && document.directives.none { it[0] == "remote" } && document.connections.isEmpty()) add("The file does not say which server to connect to.")
        if (needsPassword && profile.username.isNullOrBlank()) add("Enter a username for this profile.")
        if ("cert" in document.blocks && "key" !in keys) add("The private key of this profile is missing. Import the file again.")
        if (!needsPassword && "cert" !in document.blocks && "pkcs12" !in keys) add("The file has neither a certificate nor a username to sign in with.")
        if (!windows && (first("dev-type") ?: first("dev"))?.firstOrNull().orEmpty().startsWith("tap")) add("This file is for a VPN that connects like a network cable (\"tap\"), which macOS doesn't support. Ask your administrator for one with \"dev tun\".")
        if (SecretName.openVpn("secret") in profile.secrets) add("This file uses a static key, which current OpenVPN versions no longer support.")
    }

    /**
     * Everything except the keys. [ipv6]: the computer has IPv6, so the VPN has to stop it instead of letting it go around.
     * [internet]: the internet is expected to go through this VPN. OpenVPN still does what the server says about IPv4.
     */
    fun text(ipv6: Boolean, internet: Boolean = carriesInternet ?: true): String = buildString {
        fun line(vararg words: String) = appendLine(OpenVpnSyntax.join(words.toList()))
        // Files keep options long after OpenVPN has dropped them, and it would refuse the whole file.
        line("ignore-unknown-option", *DROPPED)
        document.directives.filterNot { decided(it) }.forEach { line(*pinned(it).toTypedArray()) }
        cipher()
        if (needsPassword) line("auth-user-pass")
        line("auth-retry", "interact")
        // Otherwise it waits two minutes for a server that doesn't answer.
        if (!has("connect-timeout") && !has("server-poll-timeout")) line("connect-timeout", "20")
        line("verb", "3")
        network(profile.network, ipv6, internet).forEach { line(*it.toTypedArray()) }
        document.connections.forEach { block ->
            appendLine("<connection>")
            block.forEach { line(*pinned(it).toTypedArray()) }
            appendLine("</connection>")
        }
        document.blocks.forEach { (tag, text) -> section(tag, if (windows) text else bare(text)) }
    }

    /** The keys, by the name of their section. Notes around them are left out, as OpenVPN's service takes only a short text. */
    fun secretText(secrets: Map<String, String>): String = buildString {
        secrets.forEach { (tag, text) -> section(tag, bare(text)) }
    }

    /** Without the notes that some programs write around certificates and keys. */
    private fun bare(text: String) = PEM.findAll(text).joinToString("\n") { it.value }.ifEmpty { text }

    private fun StringBuilder.section(tag: String, text: String) {
        appendLine("<$tag>")
        appendLine(text.trim())
        appendLine("</$tag>")
    }

    /** Left out of the file, because the profile or this engine decides it. */
    private fun decided(directive: List<String>): Boolean = when (directive[0]) {
        "auth-user-pass", "auth-retry", "verb", "mute", "redirect-gateway", "redirect-private", "block-ipv6" -> true
        "dhcp-option" -> profile.network.dns.isNotEmpty() && directive.getOrNull(1)?.uppercase() in setOf("DNS", "DNS6")
        "dns" -> profile.network.dns.isNotEmpty()
        RANDOM_NAME -> guard != null
        else -> false
    }

    /**
     * Since version 2.6, OpenVPN doesn't offer the `cipher` of a file to the server, only `data-ciphers`. Files that have
     * no such list, for example from Sophos firewalls, would be refused, so their cipher is offered after the modern ones.
     */
    private fun StringBuilder.cipher() {
        val cipher = first("cipher")?.firstOrNull()?.uppercase()?.takeIf(SOUND_CIPHER::matches) ?: return
        if (has("data-ciphers") || has("ncp-ciphers")) return
        appendLine("data-ciphers AES-256-GCM:AES-128-GCM:$cipher")
        if (!has("data-ciphers-fallback")) appendLine("data-ciphers-fallback $cipher")
    }

    private fun network(options: NetworkOptions, ipv6: Boolean, internet: Boolean): List<List<String>> = buildList {
        fun ignore(pushed: String) = add(listOf("pull-filter", "ignore", pushed))
        if (options.allTraffic) {
            // "redirect-private" takes nothing by itself. It only makes sure that the computer's own default route stays in place
            // when the server asks for all traffic. Adding "redirect-gateway" here would also take the internet away where the server has none to offer.
            val redirect = if (carriesInternet == true) "redirect-gateway" else "redirect-private"
            if (options.blockIpv6 && ipv6 && internet) {
                // Takes all IPv6 into the VPN's adapter and refuses it there. From OpenVPN's manual.
                ignore("ifconfig-ipv6")
                ignore("route-ipv6")
                add(listOf("ifconfig-ipv6", "fd15:53b6:dead::2/64", "fd15:53b6:dead::1"))
                add(listOf(redirect, "def1", "ipv6"))
                add(listOf("block-ipv6"))
            } else add(listOf(redirect, "def1"))
        } else {
            listOf("redirect-gateway", "redirect-private", "block-outside-dns", "block-ipv6").forEach(::ignore)
        }
        options.exclude.forEach { add(route(it, "net_gateway")) }
        options.include.forEach { add(route(it, "vpn_gateway")) }
        if (options.dns.isNotEmpty()) {
            ignore("dhcp-option DNS")
            ignore("dns ")
            options.dns.forEach { add(listOf("dhcp-option", if (':' in it) "DNS6" else "DNS", it)) }
            // Windows asks the name servers of every network, unless it is told not to.
            if (options.allTraffic && internet && windows) add(listOf("block-outside-dns"))
        }
    }

    private fun route(network: String, gateway: String): List<String> {
        val address = network.substringBefore('/')
        if (':' in address) return listOf("route-ipv6", if ('/' in network) network else "$network/128") + if (gateway == "net_gateway") listOf("net_gateway_ipv6") else emptyList()
        val bits = network.substringAfter('/', "32").toInt()
        val mask = if (bits == 0) 0L else 0xffffffffL shl (32 - bits) and 0xffffffffL
        return listOf("route", address, listOf(24, 16, 8, 0).joinToString(".") { "${mask shr it and 0xff}" }, gateway)
    }

    internal companion object {
        /** Whether these options send the internet through the VPN, by asking for it or with routes for all addresses. */
        fun reroutesInternet(options: List<List<String>>): Boolean {
            if (options.any { it[0] == "redirect-gateway" && "!ipv4" !in it }) return true
            val routes = options.filter { it[0] == "route" && it.getOrNull(3) != "net_gateway" }.map { it.getOrNull(1) to it.getOrNull(2) }
            return ("0.0.0.0" to "0.0.0.0") in routes || ("0.0.0.0" to "128.0.0.0") in routes && ("128.0.0.0" to "128.0.0.0") in routes
        }

        /** What the server sent, if this is the line of OpenVPN's log that shows it. */
        fun pushed(message: String): List<List<String>>? =
            if (!message.startsWith(">LOG:") || REPLY !in message) null
            else message.substringAfter(REPLY).trimEnd('\'').split(',').map { it.trim().split(' ').filter(String::isNotEmpty) }.filter { it.isNotEmpty() }

        private const val REPLY = "'PUSH_REPLY,"
        private val KEYS = listOf("key", "pkcs12", "tls-auth", "tls-crypt", "tls-crypt-v2")
        private const val RANDOM_NAME = "remote-random-hostname"
        private val CONTACTS = setOf("remote", "http-proxy", "socks-proxy")
        private val PEM = Regex("-----BEGIN ([^-]+)-----.*?-----END \\1-----", RegexOption.DOT_MATCHES_ALL)
        private val SOUND_CIPHER = Regex("(AES|CAMELLIA|ARIA)-(128|192|256)-CBC")
        private val DROPPED = arrayOf(
            "ncp-disable", "key-method", "comp-noadapt", "tun-ipv6", "ifconfig-nowarn", "keysize", "link-mtu", "persist-remote-ip",
            "persist-local-ip", "disable-occ", "ns-cert-type", "udp-mtu", "persist-key", "tls-exit",
        )
    }
}
