package app.univpn.domain

import java.net.InetAddress
import java.util.Base64

/** Syntax checks only. Nothing here performs a DNS lookup or touches the network. */
object NetworkSyntax {
    private val LABEL = Regex("[A-Za-z0-9_]([A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?")

    fun isIpv4(text: String): Boolean {
        val parts = text.split('.')
        return parts.size == 4 && parts.all { p ->
            p.length in 1..3 && p.all { it in '0'..'9' } && p.toInt() <= 255 && (p.length == 1 || p[0] != '0')
        }
    }

    // A colon rules out host names, so ofLiteral cannot be asked to accept anything but an address.
    fun isIpv6(text: String): Boolean =
        ':' in text && '%' !in text && '[' !in text && runCatching { InetAddress.ofLiteral(text) }.isSuccess

    fun isIp(text: String) = isIpv4(text) || isIpv6(text)

    fun isHost(text: String): Boolean {
        if (isIp(text)) return true
        val name = text.removeSuffix(".")
        if (name.isEmpty() || name.length > 253) return false
        val labels = name.split('.')
        // An all-numeric last label means a mistyped IPv4 address, not a host name.
        return labels.all(LABEL::matches) && !labels.last().all { it in '0'..'9' }
    }

    fun parsePort(text: String): Int? = text.takeIf { t -> t.all { it in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..65535 }

    fun isCidr(text: String): Boolean {
        val address = text.substringBefore('/')
        val max = when {
            isIpv4(address) -> 32
            isIpv6(address) -> 128
            else -> return false
        }
        if ('/' !in text) return true
        val prefix = text.substringAfter('/')
        return prefix.length in 1..3 && prefix.all { it in '0'..'9' } && prefix.toInt() <= max
    }

    /** Parses `host:port` and `[ipv6]:port`. */
    fun parseEndpoint(text: String): ServerAddress? {
        val host: String
        val port: String
        if (text.startsWith("[")) {
            if ("]:" !in text) return null
            host = text.substring(1, text.indexOf("]:"))
            port = text.substringAfter("]:")
            if (!isIpv6(host)) return null
        } else {
            host = text.substringBeforeLast(':', "")
            port = text.substringAfterLast(':')
            if (':' in host || !isHost(host)) return null
        }
        return parsePort(port)?.let { ServerAddress(host, it) }
    }

    fun isWireGuardKey(text: String): Boolean =
        text.length == 44 && runCatching { Base64.getDecoder().decode(text).size == 32 }.getOrDefault(false)

    fun splitList(text: String): List<String> = text.split(',', '\n').map(String::trim).filter(String::isNotEmpty)
}
