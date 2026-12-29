package app.univpn.platform.linux

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.channels.DatagramChannel

object KernelRoutes {
    /** The interface through which the kernel would reach the internet, or null if there is no way. Sends nothing. */
    fun wayOut(ipv6: Boolean): String? = try {
        DatagramChannel.open().use { channel ->
            // For UDP, "connect" only looks up the route.
            channel.connect(InetSocketAddress(InetAddress.getByName(if (ipv6) "2606:4700:4700::1111" else "1.1.1.1"), 53))
            NetworkInterface.getByInetAddress((channel.localAddress as InetSocketAddress).address)?.name
        }
    } catch (_: IOException) {
        null
    }
}
