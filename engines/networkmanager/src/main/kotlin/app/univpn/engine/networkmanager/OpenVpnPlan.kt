package app.univpn.engine.networkmanager

import app.univpn.domain.FieldKeys
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.OpenVpnSyntax
import app.univpn.domain.SecretName

/** A route in NetworkManager's form. */
internal data class PlannedRoute(val address: String, val prefix: Int, val metric: Long?)

/** The static challenge of an .ovpn file: a question whose answer is sent together with the password. */
internal data class Challenge(val question: String, val visible: Boolean)

/** What an .ovpn configuration means for NetworkManager's OpenVPN plugin. */
internal data class OpenVpnPlan(
    /** The plugin's own settings. */
    val data: Map<String, String>,
    /** Public material that must be a file, by setting name. */
    val files: Map<String, String>,
    /** Secret material that must be a file, by setting name. */
    val secretFiles: Map<String, SecretName>,
    val needsPassword: Boolean,
    val needsPassphrase: Boolean,
    val challenge: Challenge?,
    val ignoreServerRoutes: Boolean,
    val routes4: List<PlannedRoute>,
    val routes6: List<PlannedRoute>,
    val dns: List<String>,
    val searchDomains: List<String>,
    /** Options without an equivalent that do not weaken the connection's checks. */
    val ignored: List<String>,
    /** Reasons not to connect. An option that verifies the server is never dropped silently. */
    val problems: List<String>,
    /** The names or addresses to look the servers up with, in order. */
    val servers: List<String>,
) {
    /** The same plan with server names replaced by addresses. OpenVPN checks the certificate, not the name in this setting. */
    fun pinned(address: (String) -> String) = copy(
        data = data + ("remote" to data["remote"].orEmpty().split(", ").joinToString(", ") { entry ->
            val (transport, port, host) = entry.reversed().split(':', limit = 3).map(String::reversed)
            address(lookupName(host.removeSurrounding("[", "]"), "remote-random-hostname" in data)).let { "${if (':' in it) "[$it]" else it}:$port:$transport" }
        }),
    )
}

/** With `remote-random-hostname`, as in files from AWS, only names with something in front of them need to exist. */
private fun lookupName(host: String, randomPrefix: Boolean) = if (randomPrefix && !NetworkSyntax.isIp(host)) "univpn.$host" else host

internal object OpenVpnPlanner {
    fun plan(config: String, username: String?, options: Map<String, String>, secrets: Set<SecretName>): OpenVpnPlan =
        Builder(OpenVpnSyntax.parse(config), username, options, secrets).build()

    /** Decided by the plugin or NetworkManager, or without effect on a desktop client. */
    private val HARMLESS = setOf(
        "client", "tls-client", "pull", "mode", "nobind", "persist-key", "persist-tun", "persist-remote-ip", "persist-local-ip",
        "resolv-retry", "verb", "mute", "mute-replay-warnings", "auth-nocache", "auth-retry", "auth-user-pass", "topology",
        "ifconfig-nowarn", "comp-noadapt", "route-delay", "route-metric", "connect-retry", "connect-retry-max", "key-method",
        "ignore-unknown-option", "ping-timer-rem", "tls-exit", "fast-io", "disable-dco", "redirect-private", "explicit-exit-notify",
        "sndbuf", "rcvbuf", "txqueuelen", "tls-timeout", "hand-window", "tran-window", "setenv", "bind", "socket-flags", "remote",
        "proto", "port", "rport", "dev", "dev-type", "key-direction", "http-proxy-timeout", "http-proxy-option", "static-challenge",
    )

    private val FLAGS = setOf("remote-random", "remote-random-hostname", "float", "push-peer-info", "tun-ipv6", "ncp-disable")
    private val DIRECT = mapOf(
        "cipher" to "cipher", "data-ciphers" to "data-ciphers", "ncp-ciphers" to "data-ciphers", "data-ciphers-fallback" to "data-ciphers-fallback",
        "auth" to "auth", "tls-cipher" to "tls-cipher", "tls-version-max" to "tls-version-max", "tun-mtu" to "tunnel-mtu",
        "fragment" to "fragment-size", "mtu-disc" to "mtu-disc", "reneg-sec" to "reneg-seconds", "ping" to "ping",
        "ping-restart" to "ping-restart", "ping-exit" to "ping-exit", "connect-timeout" to "connect-timeout",
        "server-poll-timeout" to "connect-timeout", "allow-compression" to "allow-compression",
    )
    private val FILE_KEYS = mapOf("ca" to "ca", "cert" to "cert", "extra-certs" to "extra-certs", "crl-verify" to "crl-verify-file")
    private val SECRET_KEYS = mapOf("key" to "key", "tls-auth" to "ta", "tls-crypt" to "tls-crypt", "tls-crypt-v2" to "tls-crypt-v2")
    private val PROTOCOLS = setOf("udp", "udp4", "udp6", "tcp", "tcp4", "tcp6", "tcp-client", "tcp4-client", "tcp6-client")
    private const val UNVERIFIABLE = "This profile uses \"%s\" to check the server, which NetworkManager's OpenVPN plugin doesn't support. " +
        "Connecting without that check wouldn't be safe."

    private class Builder(
        private val document: OpenVpnSyntax.Document,
        private val username: String?,
        private val options: Map<String, String>,
        private val secrets: Set<SecretName>,
    ) {
        private val data = linkedMapOf<String, String>()
        private val ignored = linkedSetOf<String>()
        private val problems = linkedSetOf<String>()
        private val routes4 = mutableListOf<PlannedRoute>()
        private val routes6 = mutableListOf<PlannedRoute>()
        private val dns = mutableListOf<String>()
        private val domains = mutableListOf<String>()
        private var servers = emptyList<String>()
        private fun has(name: String) = document.directives.any { it[0] == name }
        private fun first(name: String) = document.directives.firstOrNull { it[0] == name }?.drop(1)

        fun build(): OpenVpnPlan {
            document.directives.forEach { directive(it[0], it.drop(1)) }
            ciphers()
            remotes()
            device()
            val files = document.blocks.entries.mapNotNull { (tag, text) -> FILE_KEYS[tag]?.let { it to text } }.toMap()
            document.blocks.keys.filter { it !in FILE_KEYS }.forEach(::block)
            val secretFiles = secretFiles(files)
            first("key-direction")?.firstOrNull()?.let { if ("ta" in secretFiles) data["ta-dir"] = it }

            val needsPassword = has("auth-user-pass")
            val certificate = "cert" in files || "cert" in secretFiles
            val hasKey = "key" in secretFiles
            if (needsPassword) if (username == null) problems += "Enter a username for this profile." else data["username"] = username
            if (certificate && !hasKey) problems += "The private key of this profile is missing. Import the file again."
            data["connection-type"] = when {
                needsPassword && certificate -> "password-tls"
                needsPassword -> "password"
                else -> "tls"
            }
            if (!needsPassword && !certificate) problems += "The file has neither a certificate nor a username to sign in with."
            if ("ca" !in files && "ca" !in secretFiles) problems += "The file has no certificate to check the server with."
            val needsPassphrase = options[FieldKeys.OVPN_KEY_ENCRYPTED] == "true"
            if (needsPassword) data["password-flags"] = AGENT_OWNED
            if (hasKey) data["cert-pass-flags"] = if (needsPassphrase) AGENT_OWNED else NOT_REQUIRED
            return OpenVpnPlan(
                data, files, secretFiles, needsPassword, needsPassphrase,
                first("static-challenge")?.takeIf { needsPassword }?.let { Challenge(it.firstOrNull() ?: "Verification code", it.getOrNull(1) == "1") },
                ignoreServerRoutes = has("route-nopull"), routes4, routes6, dns, domains, ignored.toList(), problems.toList(), servers,
            )
        }

        private fun directive(name: String, args: List<String>) {
            val value = args.firstOrNull()
            when (name) {
                in DIRECT -> if (value != null) data[DIRECT.getValue(name)] = value
                in FLAGS -> data[name] = "yes"
                "keepalive" -> if (args.size == 2) {
                    data["ping"] = args[0]
                    data["ping-restart"] = args[1]
                }
                "tls-version-min" -> if (value != null) {
                    data[name] = value
                    if (args.getOrNull(1) == "or-highest") data["tls-version-min-or-highest"] = "yes"
                }
                "mssfix" -> data[name] = value?.takeIf { it.toIntOrNull() != null } ?: "yes"
                "comp-lzo" -> data[name] = when (value) { null -> "adaptive"; "no" -> "no-by-default"; else -> value }
                "compress" -> when (value) {
                    null, "stub" -> data[name] = "yes"
                    "lzo", "lz4", "lz4-v2" -> data[name] = value
                    else -> ignored += "$name $value"
                }
                "remote-cert-tls", "ns-cert-type" -> if (value == "server") data[name] = value else problems += UNVERIFIABLE.format("$name $value")
                "remote-cert-eku" -> if (value in setOf("TLS Web Server Authentication", "1.3.6.1.5.5.7.3.1")) data["remote-cert-tls"] = "server"
                else problems += UNVERIFIABLE.format(name)
                "remote-cert-ku" -> problems += UNVERIFIABLE.format(name)
                "verify-x509-name" -> if (value != null) data[name] = "${args.getOrNull(1) ?: "subject"}:$value"
                "tls-cert-profile" -> if (value == "suiteb") problems += UNVERIFIABLE.format("$name $value") else if (value == "preferred") ignored += "$name $value"
                "http-proxy" -> proxy("http", args)
                "socks-proxy" -> proxy("socks", args)
                "http-proxy-retry", "socks-proxy-retry" -> data["proxy-retry"] = "yes"
                "route" -> route(args)
                "route-ipv6" -> value?.split('/')?.let { (it + "128").take(2) }?.let { (address, prefix) -> routes6 += PlannedRoute(address, prefix.toIntOrNull() ?: 128, null) }
                "redirect-gateway", "route-nopull" -> Unit // See allTraffic and ignoreServerRoutes.
                "dhcp-option" -> when (value?.uppercase()) {
                    "DNS", "DNS6" -> args.getOrNull(1)?.let { dns += it }
                    "DOMAIN", "DOMAIN-SEARCH", "ADAPTER_DOMAIN_SUFFIX" -> args.getOrNull(1)?.let { domains += it }
                    else -> ignored += "$name ${value.orEmpty()}"
                }
                else -> if (name !in HARMLESS) ignored += name
            }
        }

        private fun proxy(type: String, args: List<String>) {
            if (args.size > 2) problems += "This profile connects through a proxy that needs its own sign-in, which isn't supported."
            data["proxy-type"] = type
            args.getOrNull(0)?.let { data["proxy-server"] = it }
            data["proxy-port"] = args.getOrNull(1) ?: if (type == "http") "8080" else "1080"
        }

        private fun route(args: List<String>) {
            val address = args.firstOrNull() ?: return
            val gateway = args.getOrNull(2)
            val prefix = prefix(args.getOrNull(1))
            if (prefix == null || !IPV4.matches(address) || gateway !in setOf(null, "default", "vpn_gateway")) {
                ignored += "route ${args.joinToString(" ")}"
                return
            }
            routes4 += PlannedRoute(address, prefix, args.getOrNull(3)?.toLongOrNull())
        }

        private fun prefix(mask: String?): Int? {
            if (mask == null || mask == "default") return 32
            if (!IPV4.matches(mask)) return null
            val bits = mask.split('.').fold(0L) { all, part -> all shl 8 or part.toLong() }
            val ones = java.lang.Long.bitCount(bits)
            return ones.takeIf { bits == (0xffffffffL shl (32 - ones) and 0xffffffffL) }
        }

        private fun remotes() {
            val inherited = first("proto")?.firstOrNull()?.lowercase()
            val port = (first("port") ?: first("rport"))?.firstOrNull() ?: "1194"
            fun entry(args: List<String>, proto: String?, defaultPort: String): String? {
                val host = args.getOrNull(0) ?: return null
                val transport = (args.getOrNull(2)?.lowercase() ?: proto ?: "udp").removeSuffix("-client").let { if (it in PROTOCOLS) it else "udp" }
                return "${if (':' in host) "[$host]" else host}:${args.getOrNull(1) ?: defaultPort}:$transport"
            }
            val outer = document.directives.filter { it[0] == "remote" }.mapNotNull { entry(it.drop(1), inherited, port) }
            val inner = document.connections.flatMap { block ->
                fun own(name: String) = block.firstOrNull { it[0] == name }?.getOrNull(1)
                block.filter { it[0] !in setOf("remote", "proto", "port", "rport", "nobind", "resolv-retry") }.forEach { ignored += "${it[0]} in <connection>" }
                block.filter { it[0] == "remote" }.mapNotNull { entry(it.drop(1), own("proto")?.lowercase() ?: inherited, own("port") ?: own("rport") ?: port) }
            }
            val all = (outer + inner).distinct()
            if (all.isEmpty()) problems += "The file does not say which server to connect to."
            data["remote"] = all.joinToString(", ")
            servers = all.map { it.substringBeforeLast(':').substringBeforeLast(':').removeSurrounding("[", "]") }
                .map { lookupName(it, "remote-random-hostname" in data) }.distinct()
            if (all.firstOrNull()?.substringAfterLast(':')?.startsWith("tcp") == true) data["proto-tcp"] = "yes"
        }

        /**
         * Since version 2.6, OpenVPN doesn't offer the `cipher` of a file to the server, only `data-ciphers`. Files that have
         * no such list, for example from Sophos firewalls, would be refused, so their cipher is offered after the modern ones.
         */
        private fun ciphers() {
            val cipher = data["cipher"]?.uppercase()?.takeIf(SOUND_CIPHER::matches) ?: return
            if ("data-ciphers" in data) return
            data["data-ciphers"] = "AES-256-GCM:AES-128-GCM:$cipher"
            data.putIfAbsent("data-ciphers-fallback", cipher)
        }

        private fun device() {
            val type = first("dev-type")?.firstOrNull() ?: first("dev")?.firstOrNull().orEmpty()
            if (type.startsWith("tap")) data["tap-dev"] = "yes"
        }

        private fun block(tag: String) {
            when (tag) {
                "peer-fingerprint" -> problems += UNVERIFIABLE.format(tag)
                "dh" -> Unit
                else -> ignored += tag
            }
        }

        private fun secretFiles(files: Map<String, String>): Map<String, SecretName> = buildMap {
            if (SecretName.openVpn("secret") in secrets) problems += "This file uses a static key, which current OpenVPN versions no longer support."
            SECRET_KEYS.forEach { (directive, key) -> SecretName.openVpn(directive).takeIf { it in secrets }?.let { put(key, it) } }
            SecretName.openVpn("pkcs12").takeIf { it in secrets }?.let { bundle ->
                // The plugin recognizes a bundle by finding the same file in all three settings.
                if ("ca" !in files) put("ca", bundle)
                put("cert", bundle)
                put("key", bundle)
            }
        }
    }

    /** Not among them: Blowfish, DES and others that are outdated, and the modern ones that are always offered. */
    private val SOUND_CIPHER = Regex("(AES|CAMELLIA|ARIA)-(128|192|256)-CBC")
    private val IPV4 = Regex("(\\d{1,3}\\.){3}\\d{1,3}")
    private const val AGENT_OWNED = "1"
    private const val NOT_REQUIRED = "4"
}
