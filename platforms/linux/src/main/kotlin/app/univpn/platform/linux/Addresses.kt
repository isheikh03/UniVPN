package app.univpn.platform.linux

import java.net.InetAddress

object Addresses {
    private val ZEROS = Regex("(?:^|:)0(?::0)+(?::|$)")

    /** The usual short form, such as fd00::1. Java writes fd00:0:0:0:0:0:0:1. */
    fun text(address: InetAddress): String {
        val long = address.hostAddress.substringBefore('%')
        val run = (if (':' in long) ZEROS.findAll(long).maxByOrNull { it.value.length } else null) ?: return long
        return long.replaceRange(run.range, "::")
    }

    /** Null for anything but the bytes of an IPv4 or IPv6 address. */
    fun text(bytes: ByteArray): String? = if (bytes.size == 4 || bytes.size == 16) text(InetAddress.getByAddress(bytes)) else null
}
