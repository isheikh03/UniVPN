package app.univpn.application.importing

import app.univpn.domain.FieldKeys
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.OpenVpnDirectives
import app.univpn.domain.OpenVpnSyntax
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProtocol
import java.io.ByteArrayInputStream
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Clock
import java.util.Base64

/**
 * Parses client .ovpn files against an allow-list. The saved text contains only recognized, harmless
 * directives; private keys and other secret blocks are returned separately for the credential vault.
 */
class OpenVpnImporter(private val clock: Clock = Clock.systemUTC()) : ConfigImporter {
    override fun accepts(fileName: String, text: String): Boolean {
        val words = text.lineSequence().map { it.trim().substringBefore(' ').lowercase() }.toSet()
        return fileName.endsWith(".ovpn", ignoreCase = true) || ("remote" in words && ("client" in words || "dev" in words))
    }

    override fun parse(fileName: String, text: String, files: CompanionFiles): ImportResult =
        Parser(fileName, text.lines(), files, clock).run()

    private class Parser(
        private val fileName: String,
        private val lines: List<String>,
        private val files: CompanionFiles,
        private val clock: Clock,
    ) {
        private val problems = mutableListOf<ImportProblem>()
        private val notices = linkedSetOf<String>()
        private val blocked = mutableListOf<BlockedLine>()
        private val secrets = linkedMapOf<SecretName, SecretValue>()
        private val output = mutableListOf<String>()
        private val values = linkedMapOf<String, String>()
        private val seen = mutableSetOf<String>()
        private var remote: List<String>? = null
        private var transport = "udp"
        private var defaultPort = "1194"
        private var index = 0

        fun run(): ImportResult {
            while (index < lines.size) {
                val number = index + 1
                val raw = lines[index++].trim()
                val block = OpenVpnSyntax.blockTag(raw)
                if (block != null) inlineBlock(block, number)
                else tokens(raw, number)?.let { if (it.isNotEmpty()) directive(it, number, output) }
            }
            finish()
            if (problems.isNotEmpty()) {
                secrets.values.forEach(SecretValue::close)
                return ImportResult.Failure(problems)
            }
            return ImportResult.Success(
                ImportedConfig(
                    VpnProtocol.OPENVPN, suggestName(fileName), values, secrets,
                    output.joinToString("\n", postfix = "\n"), notices.toList(), blocked,
                ),
            )
        }

        private fun directive(tokens: List<String>, line: Int, sink: MutableList<String>) {
            val name = tokens[0].removePrefix("--").lowercase()
            val args = tokens.drop(1)
            if (name == "setenv" && args.firstOrNull() == "opt") {
                // "setenv opt X" means "X, if this version knows it", so X gets the same scrutiny.
                if (args.size > 1) directive(args.drop(1), line, sink)
                return
            }
            seen += name
            when {
                name in OpenVpnDirectives.BLOCKED -> blocked += BlockedLine(line, name)
                name in OpenVpnDirectives.SERVER_ONLY || (name == "mode" && args.firstOrNull() == "server") ->
                    problem(line, "This looks like a server configuration (\"$name\"). Ask for the client file.")
                name == "script-security" && (args.firstOrNull()?.toIntOrNull() ?: 0) >= 2 -> blocked += BlockedLine(line, name)
                name in OpenVpnDirectives.MANAGED -> notices += "\"$name\" is handled by UniVPN and was left out."
                name in OpenVpnDirectives.FILES -> fileDirective(name, args, line, sink)
                name == "auth-user-pass" -> {
                    values[FieldKeys.OVPN_USER_PASS] = "true"
                    sink += "auth-user-pass"
                    if (args.isNotEmpty()) notices += "The file points to a saved password. Enter it in the next step instead."
                }
                name == "setenv" -> {
                    val variable = args.firstOrNull().orEmpty()
                    if (variable == "FRIENDLY_NAME" || variable == "CLIENT_CERT" || variable.startsWith("UV_")) sink += render(tokens)
                    else notices += "\"setenv ${variable.take(40)}\" was left out."
                }
                name == "http-proxy" && args.size > 2 && args[2] !in setOf("auto", "auto-nct") -> {
                    sink += render(listOf(name) + args.take(2))
                    notices += "The proxy's saved password was left out."
                }
                name == "socks-proxy" && args.size > 2 -> {
                    sink += render(listOf(name) + args.take(2))
                    notices += "The proxy's saved password was left out."
                }
                name in OpenVpnDirectives.ALLOWED -> {
                    remember(name, args, line)
                    sink += render(listOf(name) + args)
                }
                else -> notices += "\"${name.take(40)}\" is not recognized and was left out."
            }
        }

        private fun remember(name: String, args: List<String>, line: Int) {
            when (name) {
                "remote" -> {
                    val host = args.firstOrNull()
                    val port = args.getOrNull(1)
                    if (host == null || !NetworkSyntax.isHost(host)) problem(line, "The server address is missing or not valid.")
                    else if (port != null && NetworkSyntax.parsePort(port) == null) problem(line, "The server port is not valid.")
                    else if (remote == null) remote = args
                }
                "proto" -> args.firstOrNull()?.let { transport = it.lowercase() }
                "port", "rport" -> args.firstOrNull()?.takeIf { NetworkSyntax.parsePort(it) != null }?.let { defaultPort = it }
                "comp-lzo", "compress" -> notices += "This file turns on compression, which can leak information. Ask your provider for an updated file."
                "cipher", "data-ciphers" -> if (args.any { a -> WEAK_CIPHERS.any { a.uppercase().contains(it) } }) {
                    notices += "This file allows outdated encryption (${args.joinToString().take(60)})."
                }
                "tls-cert-profile" -> if (args.firstOrNull() == "insecure") notices += "This file accepts weak certificates."
            }
        }

        private fun fileDirective(name: String, args: List<String>, line: Int, sink: MutableList<String>) {
            val path = args.firstOrNull() ?: return problem(line, "\"$name\" does not name a file.")
            if (name == "tls-auth" || name == "secret") args.getOrNull(1)?.let { sink += render(listOf("key-direction", it)) }
            if (path == "[inline]") return
            // Paths are often left over from another computer. Only the folder of the .ovpn file is ever read, whatever the path says.
            val target = path.substringAfterLast('/').substringAfterLast('\\')
            if (!CompanionFiles.isPlainName(target)) return problem(line, "\"$name\" does not name a file.")
            val bytes = files.read(target)
                ?: return problem(line, "The file \"${target.take(80)}\" is missing. Put it in the same folder as the .ovpn file.")
            if (target != path) notices += "\"${target.take(80)}\" was read from the folder of the .ovpn file."
            val content = if (name == "pkcs12") Base64.getMimeEncoder().encodeToString(bytes) else bytes.toString(Charsets.UTF_8)
            material(name, content.trim(), line, sink)
        }

        private fun inlineBlock(tag: String, line: Int) {
            val body = mutableListOf<String>()
            while (index < lines.size && !lines[index].trim().equals("</$tag>", ignoreCase = true)) body += lines[index++]
            if (index == lines.size) return problem(line, "The <$tag> section is never closed.")
            index++
            seen += tag
            when (tag) {
                "connection" -> {
                    val inner = mutableListOf<String>()
                    body.forEachIndexed { i, text ->
                        tokens(text.trim(), line + i + 1)?.let { if (it.isNotEmpty()) directive(it, line + i + 1, inner) }
                    }
                    output += "<connection>"
                    output += inner
                    output += "</connection>"
                }
                "auth-user-pass" -> {
                    values[FieldKeys.OVPN_USER_PASS] = "true"
                    output += "auth-user-pass"
                    body.getOrNull(0)?.trim()?.takeIf(String::isNotEmpty)?.let { values[FieldKeys.USERNAME] = it }
                    body.getOrNull(1)?.trim()?.takeIf(String::isNotEmpty)?.let { secrets[SecretName.PASSWORD] = SecretValue.of(it) }
                }
                "peer-fingerprint" -> {
                    output += "<peer-fingerprint>"
                    output += body.map(String::trim).filter { FINGERPRINT.matches(it) }
                    output += "</peer-fingerprint>"
                }
                in OpenVpnDirectives.FILES -> material(tag, body.joinToString("\n").trim(), line, output)
                else -> notices += "The <${tag.take(40)}> section is not recognized and was left out."
            }
        }

        private fun material(name: String, content: String, line: Int, sink: MutableList<String>) {
            if (content.isEmpty()) return problem(line, "\"$name\" is empty.")
            if (OpenVpnDirectives.FILES.getValue(name)) {
                if (name == "key") {
                    if ("PRIVATE KEY-----" !in content) return problem(line, "\"key\" does not contain a private key.")
                    if ("ENCRYPTED" in content) values[FieldKeys.OVPN_KEY_ENCRYPTED] = "true"
                }
                if (name == "pkcs12") values[FieldKeys.OVPN_KEY_ENCRYPTED] = "true"
                secrets[SecretName.openVpn(name)] = SecretValue.of(content)
                return
            }
            // A certificate block must not smuggle a private key into the database.
            if ("PRIVATE KEY-----" in content) return problem(line, "\"$name\" contains a private key. It should only contain certificates.")
            if (name in setOf("ca", "cert", "extra-certs") && !checkCertificates(name, content, line)) return
            sink += "<$name>"
            sink += PEM.findAll(content).flatMap { it.value.lines() }.map(String::trim).toList()
            sink += "</$name>"
        }

        private fun checkCertificates(name: String, content: String, line: Int): Boolean {
            val pem = PEM.findAll(content).joinToString("\n") { it.value.lines().joinToString("\n", transform = String::trim) }
            val certificates = try {
                CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem.toByteArray()))
            } catch (_: CertificateException) {
                emptyList()
            }
            if (certificates.isEmpty()) {
                problem(line, "\"$name\" does not contain a valid certificate.")
                return false
            }
            val now = clock.instant()
            val expired = certificates.filterIsInstance<X509Certificate>().filter { it.notAfter.toInstant() < now }
            if (expired.isNotEmpty()) {
                val whose = if (name == "cert") "Your certificate" else "The server's certificate authority"
                notices += "$whose expired on ${expired.first().notAfter.toInstant().toString().take(10)}. Connecting will probably fail."
            }
            return true
        }

        private fun finish() {
            // Such a file asks not to take the server's routes, so it is not meant for all traffic.
            if ("route-nopull" in seen && "redirect-gateway" !in seen) values[FieldKeys.ROUTING] = FieldKeys.ROUTE_VPN_ONLY
            val first = remote
            if (first == null) {
                if (problems.none { "server address" in it.message }) problem(null, "The file does not say which server to connect to.")
            } else {
                values[FieldKeys.HOST] = first[0]
                values[FieldKeys.PORT] = first.getOrNull(1) ?: defaultPort
                values[FieldKeys.OVPN_TRANSPORT] = if ((first.getOrNull(2) ?: transport).startsWith("tcp")) "tcp" else "udp"
            }
            if (seen.none { it in setOf("ca", "pkcs12", "peer-fingerprint", "secret") }) {
                problem(null, "The file has no certificate to check the server with, so the connection could not be trusted.")
            }
            if ("cert" in seen && "key" !in seen) problem(null, "The file has a certificate but no private key.")
            if (seen.none { it in setOf("remote-cert-tls", "verify-x509-name", "ns-cert-type", "remote-cert-eku", "peer-fingerprint", "secret") }) {
                notices += "The file doesn't check that the other side is really a server. Ask your provider to add \"remote-cert-tls server\"."
            }
        }

        private fun problem(line: Int?, message: String) {
            problems += ImportProblem(line, message)
        }

        private fun tokens(text: String, line: Int): List<String>? =
            OpenVpnSyntax.split(text) ?: run { problem(line, "A quotation mark is not closed."); null }

        private fun render(tokens: List<String>) = OpenVpnSyntax.join(tokens)
    }

    private companion object {
        val PEM = Regex("-----BEGIN ([A-Z0-9 ]+)-----.*?-----END \\1-----", RegexOption.DOT_MATCHES_ALL)
        val FINGERPRINT = Regex("([0-9A-Fa-f]{2}:){31}[0-9A-Fa-f]{2}")
        val WEAK_CIPHERS = listOf("BF-", "DES", "RC2", "CAST5", "NONE")
    }
}
