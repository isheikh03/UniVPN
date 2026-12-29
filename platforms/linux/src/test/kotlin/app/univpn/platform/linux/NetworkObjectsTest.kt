package app.univpn.platform.linux

import app.univpn.platform.Connectivity
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.SystemVpnState
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val ROOT = "/org/freedesktop/NetworkManager"
private const val NM = "org.freedesktop.NetworkManager"

/** Builds the object tree the way NetworkManager lays it out. */
internal class FakeNetwork {
    val objects = linkedMapOf<String, ObjectProperties>()

    init {
        manager()
    }

    fun manager(connectivity: Int = 4, primary: String = "/") {
        objects[ROOT] = mapOf(NM to mapOf("Version" to "1.54.3", "Connectivity" to connectivity, "PrimaryConnection" to primary))
    }

    fun device(id: Int, name: String, type: Int, state: Int = 100, address: String? = null, active: String = "/", extra: ObjectProperties = emptyMap()) {
        if (address != null) ip(id, address)
        objects["$ROOT/Devices/$id"] = extra + mapOf(
            "$NM.Device" to mapOf(
                "Interface" to name, "IpInterface" to name, "DeviceType" to type, "State" to state, "ActiveConnection" to active,
                "Ip4Config" to if (address != null) "$ROOT/IP4Config/$id" else "/", "Ip6Config" to "/",
            ),
        )
    }

    fun ip(id: Int, address: String) {
        objects["$ROOT/IP4Config/$id"] = mapOf(
            "$NM.IP4Config" to mapOf(
                "AddressData" to listOf(mapOf("address" to address, "prefix" to 24)), "Gateway" to "192.0.2.1",
                "RouteData" to listOf(mapOf("dest" to "0.0.0.0", "prefix" to 0, "next-hop" to "192.0.2.1", "metric" to 600)),
            ),
        )
    }

    fun active(id: Int, uuid: String, type: String, vpn: Boolean = false, state: Int = 2, flags: Int = 0, device: Int? = null, ip: Int? = null) {
        objects["$ROOT/ActiveConnection/$id"] = mapOf(
            "$NM.Connection.Active" to mapOf(
                "Uuid" to uuid, "Id" to "name-$uuid", "Type" to type, "Vpn" to vpn, "State" to state, "StateFlags" to flags,
                "Devices" to listOfNotNull(device?.let { "$ROOT/Devices/$it" }), "Ip4Config" to (ip?.let { "$ROOT/IP4Config/$it" } ?: "/"), "Ip6Config" to "/",
            ),
        )
    }

    fun snapshot(vararg saved: SavedConnection) = NetworkObjects(objects, saved.toList()).snapshot()
}

class NetworkObjectsTest {
    private val office = SavedConnection("u-office", "Office", "vpn", "$NM.openvpn")

    private fun onlineWithWifi() = FakeNetwork().apply {
        manager(primary = "$ROOT/ActiveConnection/1")
        active(1, "u-wifi", "802-11-wireless", device = 1)
        device(1, "wlan0", 2, address = "192.0.2.10", active = "$ROOT/ActiveConnection/1")
    }

    @Test
    fun `describes an ordinary online computer`() {
        val network = onlineWithWifi().apply {
            device(2, "eth0", 1, state = 20)
            device(3, "lo", 32)
            objects["$ROOT/DnsManager"] = mapOf(
                "$NM.DnsManager" to mapOf("Configuration" to listOf(mapOf("interface" to "wlan0", "nameservers" to listOf("192.0.2.53"), "domains" to listOf("lan")))),
            )
        }
        val snapshot = network.snapshot(office)
        assertEquals(Connectivity.FULL, snapshot.connectivity)
        val primary = checkNotNull(snapshot.primaryDevice)
        assertEquals(listOf("wlan0", DeviceKind.WIFI, listOf("192.0.2.10/24"), listOf("192.0.2.1")), listOf(primary.name, primary.kind, primary.addresses, primary.gateways))
        assertEquals("0.0.0.0/0", primary.routes.single().destination)
        assertEquals(listOf("wlan0" to DeviceState.CONNECTED, "eth0" to DeviceState.UNAVAILABLE), snapshot.devices.map { it.name to it.state })
        assertEquals(listOf("192.0.2.53"), snapshot.dns.single().servers)
        assertEquals(listOf(Triple("Office", "OpenVPN", SystemVpnState.INACTIVE)), snapshot.vpns.map { Triple(it.name, it.type, it.state) })
        assertTrue(snapshot.foreignTunnels.isEmpty())
    }

    @Test
    fun `a plugin VPN is active and its tunnel is not called foreign`() {
        val network = onlineWithWifi().apply {
            ip(9, "10.8.0.2")
            active(2, "u-office", "vpn", vpn = true, device = 1, ip = 9)
            active(3, "u-tun", "tun", flags = 0x80, device = 4)
            device(4, "tun0", 16, address = "10.8.0.2", active = "$ROOT/ActiveConnection/3", extra = mapOf("$NM.Device.Tun" to mapOf("Mode" to "tun")))
        }
        val snapshot = network.snapshot(office)
        assertEquals(SystemVpnState.ACTIVE, snapshot.vpns.single().state)
        assertEquals(emptyList(), snapshot.foreignTunnels)
    }

    @Test
    fun `tunnels of other programs are reported, virtual machines are not`() {
        val network = onlineWithWifi().apply {
            active(3, "u-tun", "tun", flags = 0x80, device = 4)
            device(4, "tun0", 16, address = "10.9.0.2", active = "$ROOT/ActiveConnection/3")
            device(5, "vnet0", 16, address = "10.10.0.1", extra = mapOf("$NM.Device.Tun" to mapOf("Mode" to "tap")))
            device(6, "docker0", 13, address = "172.17.0.1")
            device(7, "tun1", 16, state = 30)
        }
        assertEquals(listOf("tun0"), network.snapshot().foreignTunnels)
    }

    @Test
    fun `WireGuard of the system is a system VPN, even when it cannot be read`() {
        val network = onlineWithWifi().apply {
            active(2, "u-wg", "wireguard", state = 1, device = 4)
            device(4, "wg0", 29, address = "10.7.0.2", active = "$ROOT/ActiveConnection/2")
        }
        val vpn = network.snapshot().vpns.single()
        assertEquals(listOf("name-u-wg", "WireGuard", SystemVpnState.CONNECTING), listOf(vpn.name, vpn.type, vpn.state))
        assertTrue(network.snapshot().foreignTunnels.isEmpty())
    }

    @Test
    fun `an offline or empty system gives an empty picture`() {
        val empty = NetworkObjects(emptyMap(), emptyList()).snapshot()
        assertEquals(Connectivity.UNKNOWN, empty.connectivity)
        assertNull(empty.primaryDevice)
        assertEquals(Connectivity.NONE, FakeNetwork().apply { manager(connectivity = 1) }.snapshot().connectivity)
    }

    @Test
    fun `plain removes D-Bus types at any depth`() {
        val nested = Variant(listOf(DBusPath("/a")), "ao")
        assertEquals(listOf("/a"), NetworkObjects.plain(nested))
        assertEquals("192.0.2.1", NetworkObjects.plain(listOf<Byte>(192.toByte(), 0, 2, 1)))
        assertEquals(mapOf("k" to UInt32(7)), NetworkObjects.plain(mapOf("k" to Variant(UInt32(7)))))
    }
}
