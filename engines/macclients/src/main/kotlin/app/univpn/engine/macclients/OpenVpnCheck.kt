package app.univpn.engine.macclients

import app.univpn.domain.OpenVpnDirectives
import app.univpn.domain.OpenVpnSyntax

/**
 * Decides what an OpenVPN with administrator rights gets to read. The importer has already left out what could run programs or
 * read files, but the helper doesn't rely on that. The text is written anew, so OpenVPN can't understand it in another way than this check.
 */
internal object OpenVpnCheck {
    private val ALLOWED = OpenVpnDirectives.ALLOWED + "auth-user-pass"
    private val SECTIONS = OpenVpnDirectives.FILES.keys + "peer-fingerprint"
    private val DEVICE = Regex("(tun|utun)\\d*|null")
    private val VARIABLES = Regex("FRIENDLY_NAME|CLIENT_CERT|UV_[A-Za-z0-9_]+")

    /** Throws [IllegalArgumentException] with the name of what isn't allowed. */
    fun clean(text: String): String = buildString {
        val document = OpenVpnSyntax.parse(text)
        document.directives.forEach { appendLine(checked(it)) }
        document.connections.forEach { block ->
            appendLine("<connection>")
            block.forEach { appendLine(checked(it)) }
            appendLine("</connection>")
        }
        document.blocks.forEach { (tag, content) ->
            // Certificates and keys never have this character. After one, OpenVPN could see the end of the section where this check doesn't.
            require(tag in SECTIONS && '<' !in content) { "the section \"$tag\"" }
            appendLine("<$tag>").appendLine(content.trim()).appendLine("</$tag>")
        }
    }

    private fun checked(directive: List<String>): String {
        val name = directive[0]
        val values = directive.drop(1)
        val fine = name in ALLOWED && when (name) {
            // Everything else that these can name would be a file.
            "auth-user-pass" -> values.isEmpty()
            "http-proxy" -> values.size <= 2 || values.size == 3 && values[2] in setOf("auto", "auto-nct")
            "socks-proxy" -> values.size <= 2
            "dev" -> values.size == 1 && DEVICE.matches(values[0])
            "dev-type" -> values == listOf("tun")
            "mode" -> values == listOf("p2p")
            "setenv" -> VARIABLES.matches(values.firstOrNull().orEmpty())
            else -> true
        }
        require(fine) { "\"${name.take(40)}\"" }
        return OpenVpnSyntax.join(directive)
    }
}
