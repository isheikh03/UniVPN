package app.univpn.platform.linux

import app.univpn.platform.Connectivity
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.DnsServers
import app.univpn.platform.IpRoute
import app.univpn.platform.NetworkDevice
import app.univpn.platform.NetworkSnapshot
import app.univpn.platform.SystemVpn
import app.univpn.platform.SystemVpnState
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.Variant

/** Properties of one D-Bus object, by interface name and then property name, with variants removed. */
internal typealias ObjectProperties = Map<String, Map<String, Any?>>

/** The few fields UniVPN reads from a saved connection. */
internal data class SavedConnection(
    val uuid: String, val name: String, val type: String, val vpnService: String?,
    /** Created by UniVPN for a running session, so it is not one of the system's own VPNs. */
    val own: Boolean = false,
)

/** Turns NetworkManager's objects into a [NetworkSnapshot]. Pure, so it is tested without a D-Bus. */
internal class NetworkObjects(private val objects: Map<String, ObjectProperties>, private val saved: List<SavedConnection>) {
    private val manager = objects["/org/freedesktop/NetworkManager"]?.get(NM).orEmpty()

    fun snapshot(): NetworkSnapshot {
        val devices = objects.entries.filter { "$NM.Device" in it.value }.sortedBy { it.key }.associate { it.key to it.value }
        val parsed = devices.mapValues { (_, o) -> device(o) }
        val primary = active(manager.path("PrimaryConnection"))?.paths("Devices")?.firstNotNullOfOrNull { parsed[it] }
        return NetworkSnapshot(
            connectivity = when (manager.int("Connectivity")) {
                1 -> Connectivity.NONE
                2 -> Connectivity.PORTAL
                3 -> Connectivity.LIMITED
                4 -> Connectivity.FULL
                else -> Connectivity.UNKNOWN
            },
            primaryDevice = primary,
            devices = devices.filterValues { it.device().int("DeviceType") !in HIDDEN_DEVICES }.keys.map(parsed::getValue),
            dns = dns(),
            vpns = vpns(),
            foreignTunnels = foreignTunnels(devices, parsed),
        )
    }

    private fun device(o: ObjectProperties): NetworkDevice {
        val d = o.device()
        val configs = listOfNotNull(config(d, 4), config(d, 6))
        return NetworkDevice(
            // The IP interface differs from the control interface on mobile broadband.
            name = d.text("IpInterface") ?: d.text("Interface") ?: "?",
            kind = when (d.int("DeviceType")) {
                1 -> DeviceKind.ETHERNET
                2 -> DeviceKind.WIFI
                5, 8, 23 -> DeviceKind.MOBILE
                16 -> if (o["$NM.Device.Tun"]?.text("Mode") == "tap") DeviceKind.VIRTUAL else DeviceKind.TUNNEL
                17, 29 -> DeviceKind.TUNNEL
                10, 11, 13, 15, 18, 19, 20, 21, 22 -> DeviceKind.VIRTUAL
                else -> DeviceKind.OTHER
            },
            state = when (d.int("State")) {
                10 -> DeviceState.UNMANAGED
                20 -> DeviceState.UNAVAILABLE
                in 40..90 -> DeviceState.CONNECTING
                100 -> DeviceState.CONNECTED
                120 -> DeviceState.FAILED
                else -> DeviceState.DISCONNECTED
            },
            addresses = configs.flatMap(::addresses),
            gateways = configs.mapNotNull { it.text("Gateway") },
            routes = configs.flatMap { it.maps("RouteData") }.mapNotNull { r ->
                r.text("dest")?.let { IpRoute("$it/${r.int("prefix")}", r.text("next-hop"), (r["metric"] as? Number)?.toLong()) }
            },
        )
    }

    private fun addresses(config: Map<String, Any?>) =
        config.maps("AddressData").mapNotNull { a -> a.text("address")?.let { "$it/${a.int("prefix")}" } }

    /** The DNS manager's own list says which servers are really used, not just what each device was offered. */
    private fun dns(): List<DnsServers> = objects.values.firstNotNullOfOrNull { it["$NM.DnsManager"] }?.maps("Configuration").orEmpty().map {
        DnsServers(it.text("interface"), it.strings("nameservers"), it.strings("domains"), it["vpn"] == true)
    }

    private fun vpns(): List<SystemVpn> {
        val running = objects.values.mapNotNull { it["$NM.Connection.Active"] }
            .filter { it.isVpn() && !it.isExternal() }.associateBy { it.text("Uuid") }
        val (own, others) = saved.filter { it.type == "vpn" || it.type == "wireguard" }.partition { it.own }
        val names = (others + own).map { it.uuid }.toSet()
        // A connection can be active without being readable in the settings, for example another user's.
        val unlisted = running.values.filter { it.text("Uuid") !in names }
            .map { SavedConnection(it.text("Uuid").orEmpty(), it.text("Id") ?: "VPN", it.text("Type").orEmpty(), null) }
        return (others + unlisted).map { SystemVpn(it.uuid, it.name, typeName(it), state(running[it.uuid])) }
            .sortedWith(compareByDescending<SystemVpn> { it.state }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    private fun state(active: Map<String, Any?>?) = when (active?.int("State")) {
        1 -> SystemVpnState.CONNECTING
        2 -> SystemVpnState.ACTIVE
        else -> SystemVpnState.INACTIVE
    }

    private fun typeName(c: SavedConnection): String = when {
        c.type == "wireguard" -> "WireGuard"
        c.vpnService == null -> "VPN"
        else -> VpnPlugins.titleOf(c.vpnService)
    }

    /** Plugin VPNs run on a tunnel device that NetworkManager sees as external, so match them by address. */
    private fun foreignTunnels(devices: Map<String, ObjectProperties>, parsed: Map<String, NetworkDevice>): List<String> {
        val vpnAddresses = objects.values.mapNotNull { it["$NM.Connection.Active"] }.filter { it["Vpn"] == true }
            .flatMap { listOfNotNull(config(it, 4), config(it, 6)) }.flatMap(::addresses).toSet()
        return devices.filter { (path, o) ->
            val d = parsed.getValue(path)
            val owner = active(o.device().path("ActiveConnection"))
            d.kind == DeviceKind.TUNNEL && d.addresses.any { !it.startsWith("fe80:") } &&
                (owner == null || owner.isExternal()) && d.addresses.none { it in vpnAddresses }
        }.map { parsed.getValue(it.key).name }
    }

    private fun active(path: String?) = objects[path]?.get("$NM.Connection.Active")
    private fun config(owner: Map<String, Any?>, version: Int) = objects[owner.path("Ip${version}Config")]?.get("$NM.IP${version}Config")
    private fun ObjectProperties.device() = getValue("$NM.Device")
    private fun Map<String, Any?>.isVpn() = this["Vpn"] == true || text("Type") == "wireguard"
    private fun Map<String, Any?>.isExternal() = int("StateFlags") and EXTERNAL != 0

    companion object {
        const val NM = "org.freedesktop.NetworkManager"
        private const val EXTERNAL = 0x80

        /** Loopback and Wi-Fi Direct, which mean nothing to users. */
        private val HIDDEN_DEVICES = setOf(30, 32)

        /** Removes variants, turns paths into text and byte lists into addresses, at any depth. */
        fun plain(value: Any?): Any? = when (value) {
            is Variant<*> -> plain(value.value)
            is DBusPath -> value.path
            is ByteArray -> Addresses.text(value)
            is Array<*> -> value.map(::plain)
            is List<*> -> if (value.isNotEmpty() && value.all { it is Byte }) Addresses.text(ByteArray(value.size) { value[it] as Byte }) else value.map(::plain)
            is Map<*, *> -> value.entries.associate { "${plain(it.key)}" to plain(it.value) }
            else -> value
        }

        private fun Map<String, Any?>.text(key: String) = (this[key] as? String)?.takeIf { it.isNotEmpty() }
        private fun Map<String, Any?>.path(key: String) = text(key)?.takeIf { it != "/" }
        private fun Map<String, Any?>.paths(key: String) = strings(key)
        private fun Map<String, Any?>.int(key: String) = (this[key] as? Number)?.toInt() ?: 0
        private fun Map<String, Any?>.strings(key: String) = (this[key] as? List<*>).orEmpty().filterIsInstance<String>()

        @Suppress("UNCHECKED_CAST") // Keys are made strings by plain().
        private fun Map<String, Any?>.maps(key: String) = (this[key] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>() as List<Map<String, Any?>>
    }
}
