package app.univpn.engine.macclients

import app.univpn.domain.NetworkSyntax
import app.univpn.platform.OwnerOnly
import app.univpn.platform.macos.Administrator
import app.univpn.platform.macos.MacException
import app.univpn.platform.macos.TunnelPlan
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path

/** What the helper can do on a Mac. Only one VPN runs at a time. */
internal interface Tunnels {
    /** Returns the name of the network interface, and the networks that already go another way. */
    fun wireGuard(settings: List<String>, plan: TunnelPlan): Pair<String, List<String>>

    /** Bytes received, bytes sent, and the time of the server's last answer, or 0. */
    fun counters(): Triple<Long, Long, Long>

    /** [say] gets everything that OpenVPN writes on its control line, and in the end null. */
    fun openVpn(config: String, say: (String?) -> Unit)

    /** A line for OpenVPN's control line. */
    fun control(command: ByteArray)
    fun dns(device: String, servers: List<String>, domains: List<String>)

    /** Ends the VPN and takes back everything that belongs to it. */
    fun stop()
}

/**
 * The part of UniVPN with administrator rights. It is a second copy of the program without a window, does nothing but this short
 * list of orders, and ends together with the UniVPN that started it. The orders come from a program with fewer rights, so
 * everything in them is checked here: no order can name a program, a file or a command.
 */
class VpnHelper internal constructor(private val input: InputStream, private val output: OutputStream, private val tunnels: Tunnels) {
    internal fun serve() {
        try {
            while (true) {
                val order = line() ?: break
                if (order.startsWith(CONTROL)) {
                    // It can hold a password, so it never becomes a text here.
                    tunnels.control(order.copyOfRange(CONTROL.size, order.size))
                    order.fill(0)
                } else answer(String(order))
            }
        } catch (_: IOException) {
            // UniVPN is gone.
        } finally {
            tunnels.stop()
        }
    }

    private fun answer(order: String) {
        val answer = try {
            "ok ${work(order.split(' '))}".trimEnd()
        } catch (e: MacException) {
            "failed ${e.what} (error ${e.code})"
        } catch (e: IOException) {
            "failed ${e.message?.lineSequence()?.first()}"
        } catch (e: IllegalArgumentException) {
            "failed Not allowed: ${e.message?.lineSequence()?.first()}"
        }
        say(answer)
    }

    private fun work(order: List<String>): String = when (order[0]) {
        "wireguard" -> {
            val lines = more(order)
            fun all(name: String) = lines.filter { it.startsWith("$name ") }.map { it.substringAfter(' ') }
            val settings = all("set").onEach { line -> require(SETTINGS.any { it.matches(line) }) { line.substringBefore('=').take(40) } }
            val plan = TunnelPlan(
                all("address").onEach { require(isNetwork(it)) { "address" } }, all("network").onEach { require(isNetwork(it)) { "network" } },
                all("mtu").firstOrNull()?.let { requireNotNull(it.toIntOrNull()?.takeIf { size -> size in 576..65_535 }) { "mtu" } },
            )
            val (device, left) = tunnels.wireGuard(settings, plan)
            "$device ${left.size}"
        }
        "counters" -> tunnels.counters().toList().joinToString(" ")
        "openvpn" -> {
            tunnels.openVpn(OpenVpnCheck.clean(more(order).joinToString("\n"))) { say(if (it == null) GONE else SAID + it) }
            ""
        }
        "dns" -> {
            require(order.size == 4 && DEVICE.matches(order[1])) { "device" }
            val servers = order[2].split(',').onEach { require(isAddress(it)) { "name server" } }
            val domains = order[3].split(',').onEach { require(it == EVERY_NAME || DOMAIN.matches(it)) { "domain" } }
            tunnels.dns(order[1], servers, domains.map { if (it == EVERY_NAME) "" else it })
            ""
        }
        "stop" -> { tunnels.stop(); "" }
        else -> throw IllegalArgumentException("order")
    }

    /** The lines that belong to an order, which says how many there are. */
    private fun more(order: List<String>): List<String> {
        val size = order.getOrNull(1)?.toIntOrNull()
        require(size in 1..MOST_LINES) { "size" }
        return List(checkNotNull(size)) { line()?.let { String(it) } ?: throw IOException("incomplete") }
    }

    /** Null at the end. */
    private fun line(): ByteArray? {
        val line = Wiped()
        while (true) {
            val next = input.read()
            if (next < 0) return null
            if (next == '\n'.code) return line.toByteArray().also { line.wipe() }
            if (line.size() == LONGEST_LINE) throw IOException("too long")
            line.write(next)
        }
    }

    private fun say(text: String) = synchronized(output) {
        try {
            output.write((text.replace('\n', ' ') + "\n").toByteArray())
            output.flush()
        } catch (_: IOException) {
            // UniVPN is gone, which the end of the input says too.
        }
    }

    private class Wiped : ByteArrayOutputStream(256) {
        fun wipe() = buf.fill(0)
    }

    companion object {
        const val OPTION = "--vpn-helper"

        /** In front of what OpenVPN says. */
        internal const val SAID = "> "

        /** OpenVPN has ended. */
        internal const val GONE = "gone"
        internal const val EVERY_NAME = "*"
        private const val FAILED = 1
        private const val MOST_LINES = 20_000
        private const val LONGEST_LINE = 100_000
        private val CONTROL = "control ".toByteArray()
        private val DEVICE = Regex("utun\\d{1,4}")
        private val DOMAIN = Regex("(?=.{1,253}$)[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*")

        /** What WireGuard may be told. https://www.wireguard.com/xplatform/#configuration-protocol */
        private val SETTINGS = listOf(
            "(private_key|public_key|preshared_key)=[0-9a-f]{64}", "(listen_port|persistent_keepalive_interval)=\\d{1,5}", "(replace_peers|replace_allowed_ips)=true",
            "endpoint=[0-9A-Fa-f.:\\[\\]]{1,60}", "allowed_ip=[0-9A-Fa-f.:]{1,45}/\\d{1,3}",
        ).map(::Regex)

        private fun ByteArray.startsWith(start: ByteArray) = size >= start.size && start.indices.all { this[it] == start[it] }

        /** Only written with numbers, so nothing is ever looked up. */
        private fun isAddress(text: String) = '%' !in text && NetworkSyntax.isIp(text)
        private fun isNetwork(text: String): Boolean {
            val address = text.substringBefore('/')
            return isAddress(address) && text.substringAfter('/', "").toIntOrNull() in 0..InetAddress.ofLiteral(address).address.size * 8
        }

        /** [launcher] is UniVPN's own program file. The result is the one of the program. */
        fun run(launcher: Path?): Int {
            val folder = try {
                // Every user of the Mac can have a UniVPN of their own. Only the administrator may change anything in this place.
                Path.of("/var/run/app.univpn-${Administrator.become()}").also {
                    Files.createDirectories(it)
                    OwnerOnly.folder(it)
                }
            } catch (_: MacException) {
                return FAILED
            } catch (_: IOException) {
                return FAILED
            }
            // Nothing else may write into the answers.
            val answers = FileOutputStream(FileDescriptor.out)
            System.setOut(System.err)
            VpnHelper(System.`in`.buffered(), answers, MacTunnels(folder, launcher?.resolveSibling(MacTunnels.WIREGUARD))).serve()
            return 0
        }
    }
}
