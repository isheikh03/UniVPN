package app.univpn.platform

import kotlinx.coroutines.flow.Flow

enum class Connectivity { UNKNOWN, NONE, PORTAL, LIMITED, FULL }

enum class DeviceKind(val label: String) {
    ETHERNET("Wired"), WIFI("Wi-Fi"), MOBILE("Mobile"), TUNNEL("Tunnel"), VIRTUAL("Virtual"), OTHER("Other"),
}

enum class DeviceState(val label: String) {
    UNMANAGED("Not managed"), UNAVAILABLE("Unavailable"), DISCONNECTED("Not connected"), CONNECTING("Connecting"),
    CONNECTED("Connected"), FAILED("Failed"),
}

data class IpRoute(val destination: String, val gateway: String?, val metric: Long?)

data class NetworkDevice(
    val name: String,
    val kind: DeviceKind,
    val state: DeviceState,
    val addresses: List<String> = emptyList(),
    val gateways: List<String> = emptyList(),
    val routes: List<IpRoute> = emptyList(),
)

data class DnsServers(val device: String?, val servers: List<String>, val domains: List<String>, val fromVpn: Boolean)

enum class SystemVpnState { INACTIVE, CONNECTING, ACTIVE }

/** A VPN set up in the system's own network settings. UniVPN shows these but does not own them. */
data class SystemVpn(val id: String, val name: String, val type: String, val state: SystemVpnState)

data class NetworkSnapshot(
    val connectivity: Connectivity,
    /** The device that carries internet traffic, or null when offline. */
    val primaryDevice: NetworkDevice?,
    val devices: List<NetworkDevice>,
    val dns: List<DnsServers>,
    val vpns: List<SystemVpn>,
    /** Names of running tunnels that belong to neither UniVPN nor the system's network settings. */
    val foreignTunnels: List<String>,
)

sealed interface NetworkStatus {
    data class Available(val snapshot: NetworkSnapshot) : NetworkStatus
    data class Unavailable(val reason: String) : NetworkStatus
}

/** Observes the network without changing it. */
interface NetworkMonitor {
    /** Emits the current status, then every change. Recovers by itself when the network service restarts. */
    fun status(): Flow<NetworkStatus>
}
