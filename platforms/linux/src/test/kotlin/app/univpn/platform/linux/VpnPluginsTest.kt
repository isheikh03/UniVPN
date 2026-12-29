package app.univpn.platform.linux

import app.univpn.platform.CheckStatus
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VpnPluginsTest {
    @TempDir
    lateinit var dir: Path

    private fun plugin(service: String, program: Path) {
        val folder = Files.createDirectories(dir.resolve("VPN"))
        Files.writeString(folder.resolve("nm-$service.name"), "[VPN Connection]\nname=$service\nservice=org.freedesktop.NetworkManager.$service\nprogram=$program\n\n[GNOME]\nservice=wrong\n")
    }

    private fun check(debian: Boolean = true) =
        VpnPlugins(listOf(dir.resolve("VPN"), dir.resolve("absent")), dir.resolve("modules"), dir.resolve("sys"), debian, dir.resolve("ipsec")).check().associateBy { it.id }

    @Test
    fun `reports installed, damaged and absent plugins`() {
        val program = Files.createFile(dir.resolve("service")).also { it.toFile().setExecutable(true) }
        plugin("openvpn", program)
        plugin("l2tp", dir.resolve("deleted"))
        plugin("pptp", program)
        val checks = check()
        assertEquals(CheckStatus.OK, checks["vpn.openvpn"]?.status)
        assertEquals(CheckStatus.MISSING, checks["vpn.l2tp"]?.status)
        assertEquals("To use it, install the package network-manager-sstp.", checks["vpn.sstp"]?.guidance)
        assertEquals(CheckStatus.ATTENTION, checks["vpn.pptp"]?.status)
        assertTrue("network-manager" !in check(debian = false)["vpn.sstp"]?.guidance.orEmpty())
    }

    @Test
    fun `IKEv2 also needs strongSwan's sign-in parts, which Debian packages separately`() {
        plugin("strongswan", Files.createFile(dir.resolve("service")).also { it.toFile().setExecutable(true) })
        assertEquals(CheckStatus.OK, check()["vpn.strongswan"]?.status, "Another distribution")
        Files.createDirectories(dir.resolve("ipsec"))
        assertTrue("libcharon-extra-plugins" in check()["vpn.strongswan"]?.guidance.orEmpty())
        listOf("eap-identity", "eap-mschapv2").forEach { Files.createFile(dir.resolve("ipsec/libstrongswan-$it.so")) }
        assertEquals(CheckStatus.OK, check()["vpn.strongswan"]?.status)
    }

    @Test
    fun `never suggests installing PPTP`() = assertNull(check()["vpn.pptp"])

    @Test
    fun `finds WireGuard whether loaded, available or built in`() {
        assertEquals(CheckStatus.MISSING, check()["vpn.wireguard"]?.status)
        Files.createDirectories(dir.resolve("modules"))
        Files.writeString(dir.resolve("modules/modules.dep"), "kernel/other.ko: kernel/drivers/net/wireguard/wireguard.ko\n")
        assertEquals(CheckStatus.MISSING, check()["vpn.wireguard"]?.status, "Being a dependency of something is not enough")
        Files.writeString(dir.resolve("modules/modules.dep"), "kernel/drivers/net/wireguard/wireguard.ko.zst: kernel/lib/x.ko\n")
        assertEquals(CheckStatus.OK, check()["vpn.wireguard"]?.status)
    }
}
