package app.univpn.platform.windows

import app.univpn.platform.Connectivity
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.DnsServers
import app.univpn.platform.NetworkMonitor
import app.univpn.platform.NetworkSnapshot
import app.univpn.platform.NetworkStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Looks at the network adapters every few seconds, which costs next to nothing. */
class WindowsNetworkMonitor internal constructor(
    private val adapters: () -> List<Adapter>, private val connectivity: () -> Connectivity, private val pause: Duration,
) : NetworkMonitor {
    constructor() : this(Adapters::read, Adapters::connectivity, 3.seconds)

    private val log = LoggerFactory.getLogger(javaClass)

    override fun status(): Flow<NetworkStatus> = flow {
        while (true) {
            emit(
                try {
                    NetworkStatus.Available(snapshot(adapters(), connectivity()))
                } catch (e: WindowsException) {
                    log.warn("{}", e.message)
                    NetworkStatus.Unavailable("Windows doesn't answer questions about the network")
                },
            )
            delay(pause)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    internal companion object {
        fun snapshot(adapters: List<Adapter>, connectivity: Connectivity): NetworkSnapshot {
            val up = adapters.filter { it.device.state == DeviceState.CONNECTED }
            // Windows prefers the lowest metric. Its own check decides whether that reaches the internet.
            val primary = up.filter { it.device.gateways.isNotEmpty() }.minByOrNull { it.metric }
            return NetworkSnapshot(
                if (up.none { it.device.addresses.isNotEmpty() }) Connectivity.NONE else connectivity,
                primary?.device, adapters.map { it.device },
                up.filter { it.dns.isNotEmpty() }.map { DnsServers(it.device.name, it.dns, listOfNotNull(it.domain), it.device.kind == DeviceKind.TUNNEL) },
                vpns = emptyList(),
                // UniVPN has no tunnels of its own on Windows yet.
                foreignTunnels = up.filter { it.device.kind == DeviceKind.TUNNEL && it.device.addresses.isNotEmpty() }.map { it.device.name },
            )
        }
    }
}
