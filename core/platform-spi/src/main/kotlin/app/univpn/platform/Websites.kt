package app.univpn.platform

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Finds out whether websites open, because a VPN can be connected and still have no internet to offer. */
fun interface Websites {
    suspend fun open(): Boolean
}

/**
 * Looks up the names of servers that operating systems use for the same question, and opens a connection to them. One of them is
 * enough. Nothing is sent, and the connection is closed at once.
 */
class PublicWebsites internal constructor(private val hosts: List<String>, private val ports: List<Int>, private val patience: Duration) : Websites {
    constructor() : this(listOf("www.msftconnecttest.com", "captive.apple.com", "connectivity-check.ubuntu.com"), listOf(80, 443), 8.seconds)

    /** A name lookup can't be stopped. So these threads may outlive the answer, which doesn't wait for them. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun open(): Boolean {
        val answers = Channel<Boolean>(Channel.UNLIMITED)
        for (host in hosts) for (port in ports) scope.launch { answers.trySend(reaches(host, port)) }
        return withTimeoutOrNull(patience) {
            repeat(hosts.size * ports.size) { if (answers.receive()) return@withTimeoutOrNull true }
            false
        } ?: false
    }

    private fun reaches(host: String, port: Int): Boolean = try {
        val addresses = InetAddress.getAllByName(host)
        val address = addresses.firstOrNull { it is Inet4Address } ?: addresses.first()
        Socket().use { it.connect(InetSocketAddress(address, port), patience.inWholeMilliseconds.toInt()) }
        true
    } catch (_: IOException) {
        false
    }
}
