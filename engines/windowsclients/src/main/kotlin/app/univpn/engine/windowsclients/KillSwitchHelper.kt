package app.univpn.engine.windowsclients

import app.univpn.domain.NetworkSyntax
import app.univpn.engine.clients.Block
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.windows.Adapter
import app.univpn.platform.windows.Adapters
import app.univpn.platform.windows.BlockMarker
import app.univpn.platform.windows.Openings
import app.univpn.platform.windows.TrafficBlock
import app.univpn.platform.windows.UserRegistry
import app.univpn.platform.windows.WindowsException
import app.univpn.platform.windows.WindowsRegistry
import java.io.IOException
import java.net.Socket
import java.nio.file.Path

/** What the kill switch changes in Windows. */
internal interface Filters {
    fun apply(openings: Openings)
    fun isComplete(): Boolean
    fun remove()

    /** Tells everyone whether the internet is blocked. */
    fun announce(blocking: Boolean)
}

internal class WindowsFilters(private val block: TrafficBlock = TrafficBlock()) : Filters {
    override fun apply(openings: Openings) = block.apply(openings)
    override fun isComplete() = block.isComplete()
    override fun remove() = block.remove()
    override fun announce(blocking: Boolean) = if (blocking) BlockMarker.set() else BlockMarker.remove()
}

/** The networks that this computer is part of, as [Openings] needs them. */
internal data class Neighbours(val local: List<String>, val inner: List<String>) {
    companion object {
        /**
         * A network could claim that half of the internet is local, to get at what the kill switch blocks. So only addresses
         * that are meant for local networks count, and networks that are too small for this trick.
         */
        fun of(adapters: List<Adapter>): Neighbours {
            val own = adapters.map { it.device }.filter { it.state == DeviceState.CONNECTED && it.kind in KINDS }
            fun networks(gateway: Boolean?) = own.filter { gateway == null || it.gateways.isNotEmpty() == gateway }.flatMap { it.addresses }
                .map(Block::of).filter { network -> PRIVATE.any { it.contains(network) } || network.size - network.bits <= if (network.size == 32) SMALL_V4 else SMALL_V6 }
                .map(Block::toString).distinct().sorted()
            return Neighbours(networks(null), networks(gateway = false))
        }

        private val KINDS = setOf(DeviceKind.ETHERNET, DeviceKind.WIFI, DeviceKind.VIRTUAL)
        private val PRIVATE = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "100.64.0.0/10", "fc00::/7", "fe80::/10").map(Block::of)
        private const val SMALL_V4 = 8
        private const val SMALL_V6 = 64
    }
}

/**
 * The part of the kill switch that needs administrator rights. It takes these orders from the UniVPN that started it, one line
 * each, and answers every one with `done` or `failed <why>`:
 *
 *     block <servers> <networks>   blocks everything else; both are lists with commas, or `-`
 *     through <adapter>            lets the VPN's adapter through, by the number Windows gave it
 *     open                         ends the block
 *
 * While it runs, it follows changes of the local network. When UniVPN ends, it ends too, and a block stays.
 */
class KillSwitchHelper internal constructor(private val filters: Filters, private val adapters: () -> List<Adapter>, private val mayPass: (Long) -> Boolean) {
    private var openings: Openings? = null

    internal fun serve(line: Socket) {
        val watch = Thread.ofVirtual().start {
            try {
                while (true) {
                    Thread.sleep(PAUSE)
                    follow()
                }
            } catch (_: InterruptedException) {
                // There is nothing more to follow.
            }
        }
        try {
            val output = line.getOutputStream().writer()
            line.getInputStream().bufferedReader().forEachLine { order ->
                output.write(answer(order) + "\n")
                output.flush()
            }
        } finally {
            watch.interrupt()
            watch.join()
        }
    }

    @Synchronized
    internal fun answer(order: String): String = try {
        val words = order.split(' ')
        when (words[0]) {
            "block" -> {
                val (servers, exclude) = words.drop(1).also { require(it.size == 2) }.map(::list)
                require(servers.isNotEmpty() && servers.all(NetworkSyntax::isIp) && exclude.all(NetworkSyntax::isCidr))
                val near = Neighbours.of(adapters())
                block(Openings(servers, exclude.map { Block.of(it).toString() }, near.local, near.inner))
            }
            "through" -> {
                val now = checkNotNull(openings)
                val adapter = words.drop(1).single().toLong()
                require(mayPass(adapter))
                if (now.tunnel != adapter) change(now.copy(tunnel = adapter))
            }
            "open" -> open()
            else -> throw IllegalArgumentException()
        }
        "done"
    } catch (e: WindowsException) {
        "failed ${e.what}, error ${e.code}"
    } catch (_: IllegalStateException) {
        "failed There is no block"
    } catch (_: RuntimeException) {
        "failed The order isn't valid"
    }

    private fun list(words: String) = if (words == "-") emptyList() else words.split(',')

    private fun block(wanted: Openings) {
        // First the marker: if this is stopped in between, a sign without a block is better than a block without a sign.
        filters.announce(true)
        try {
            change(wanted)
        } catch (e: WindowsException) {
            open()
            throw e
        }
    }

    private fun change(wanted: Openings) {
        filters.apply(wanted)
        openings = wanted
    }

    private fun open() {
        filters.remove()
        openings = null
        filters.announce(false)
    }

    /** Another Wi-Fi network has other neighbours. And if an administrator removed the filters, UniVPN must not go on claiming that they work. */
    @Synchronized
    internal fun follow() {
        val now = openings ?: return
        try {
            if (!filters.isComplete()) return open()
            val near = Neighbours.of(adapters())
            if (near.local != now.local || near.inner != now.inner) change(now.copy(local = near.local, inner = near.inner))
        } catch (_: WindowsException) {
            // The block is as it was. The next round tries again.
        }
    }

    companion object {
        /** After it come the port where UniVPN waits, and its process number. */
        val OPTION = Helper.KILL_SWITCH.option
        private const val WRONG_ARGUMENTS = 87
        private const val PAUSE = 2_000L

        fun run(arguments: List<String>, launcher: Path?, computer: UserRegistry = WindowsRegistry.COMPUTER): Int =
            if (!ElevatedPart.isInstalled(launcher, computer)) WRONG_ARGUMENTS
            else ElevatedPart.serve(arguments, launcher) { KillSwitchHelper(WindowsFilters(), Adapters::read, ::mayPass).serve(it) }

        /** Never a real network card, or whatever else has the way to the internet. That would open what is meant to be closed. */
        private fun mayPass(adapter: Long): Boolean {
            val device = Adapters.read().firstOrNull { Adapters.number(it.device.name) == adapter }?.device ?: return false
            return device.kind == DeviceKind.TUNNEL || device.gateways.isEmpty() && Adapters.isHardware(adapter) == false
        }
    }
}
