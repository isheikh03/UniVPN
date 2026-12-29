package app.univpn.platform.linux

import app.univpn.platform.CheckStatus
import app.univpn.platform.PlatformInfo
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemCheck
import app.univpn.platform.WaysOut
import app.univpn.platform.linux.NetworkObjects.Companion.NM
import app.univpn.platform.linux.dbus.NetworkManagerApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.exceptions.DBusExecutionException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readLines

/** Reads system facts only and changes nothing. */
class LinuxPlatformProbe(
    private val osRelease: Path = Path.of("/etc/os-release"),
    private val tunDevice: Path = Path.of("/dev/net/tun"),
    private val environment: Map<String, String> = System.getenv(),
    private val plugins: (debianFamily: Boolean) -> VpnPlugins = { VpnPlugins(debianFamily = it) },
    private val connect: () -> DBusConnection = Buses::system,
) : PlatformProbe {
    private fun release() = parseOsRelease(if (Files.isReadable(osRelease)) osRelease.readLines() else emptyList())

    override fun platformInfo(): PlatformInfo {
        val fields = release()
        return PlatformInfo(
            osName = fields["NAME"] ?: "Linux",
            osVersion = fields["VERSION_ID"],
            architecture = System.getProperty("os.arch").let { if (it == "amd64") "x86-64" else it },
            desktop = environment["XDG_CURRENT_DESKTOP"]?.substringAfterLast(':'),
        )
    }

    override suspend fun checks(): List<SystemCheck> = withContext(Dispatchers.IO) { networkManager() + tun() }

    override suspend fun vpnSupport(): List<SystemCheck> = withContext(Dispatchers.IO) {
        val fields = release()
        val family = "${fields["ID"].orEmpty()} ${fields["ID_LIKE"].orEmpty()}".split(' ')
        plugins("debian" in family).check()
    }

    override suspend fun waysOut() = withContext(Dispatchers.IO) { WaysOut(KernelRoutes.wayOut(ipv6 = false), KernelRoutes.wayOut(ipv6 = true)) }

    private fun networkManager(): List<SystemCheck> = try {
        connect().use { bus ->
            if (!NetworkManagerMonitor.isRunning(bus)) return listOf(NOT_RUNNING)
            val objects = NetworkManagerMonitor.readObjects(bus)
            val version = objects["/org/freedesktop/NetworkManager"]?.get(NM)?.get("Version")
            val allowed = bus.getRemoteObject(NM, "/org/freedesktop/NetworkManager", NetworkManagerApi.Manager::class.java)
                .GetPermissions()["$NM.network-control"]
            val dns = objects.values.firstNotNullOfOrNull { it["$NM.DnsManager"] }?.get("Mode") as? String
            listOf(
                SystemCheck("network-manager", "NetworkManager", CheckStatus.OK, "Version $version is running."),
                permission(allowed),
                dns(dns),
            )
        }
    } catch (_: DBusException) {
        listOf(NOT_RUNNING)
    } catch (_: DBusExecutionException) {
        listOf(NOT_RUNNING)
    }

    private fun permission(answer: String?): SystemCheck {
        val title = "Permission to manage connections"
        return when (answer) {
            "yes" -> SystemCheck("permission", title, CheckStatus.OK, "Your account can start and stop connections.")
            "auth" -> SystemCheck("permission", title, CheckStatus.ATTENTION, "Your system will ask for a password.")
            else -> SystemCheck(
                "permission", title, CheckStatus.MISSING, "Your account can't start connections.",
                "Ask the administrator of this computer to allow it.",
            )
        }
    }

    private fun dns(mode: String?) = when (mode) {
        "systemd-resolved" -> SystemCheck("dns", "Name lookup (DNS)", CheckStatus.OK, "Handled by systemd-resolved, which keeps VPN and normal lookups apart.")
        "dnsmasq" -> SystemCheck("dns", "Name lookup (DNS)", CheckStatus.OK, "Handled by dnsmasq.")
        "default" -> SystemCheck("dns", "Name lookup (DNS)", CheckStatus.OK, "Handled by NetworkManager.")
        else -> SystemCheck(
            "dns", "Name lookup (DNS)", CheckStatus.ATTENTION, "Not managed by NetworkManager.",
            "Private addresses inside a VPN may not be found.",
        )
    }

    private fun tun() = if (Files.exists(tunDevice)) {
        SystemCheck("tun", "Tunnel device", CheckStatus.OK, "Your system can create VPN tunnels.")
    } else {
        SystemCheck(
            "tun", "Tunnel device", CheckStatus.MISSING, "$tunDevice was not found.",
            "Load the kernel module with \"sudo modprobe tun\". In a container, ask for access to $tunDevice.",
        )
    }

    companion object {
        private val NOT_RUNNING = SystemCheck(
            "network-manager", "NetworkManager", CheckStatus.MISSING, "The service is not running.",
            "UniVPN uses NetworkManager for most VPN types. Install the network-manager package and start its service.",
        )

        fun parseOsRelease(lines: List<String>): Map<String, String> = lines
            .filter { '=' in it && !it.startsWith("#") }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim().trim('"', '\'') }
    }
}
