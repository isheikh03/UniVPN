package app.univpn.platform.linux

import app.univpn.platform.CheckStatus
import app.univpn.platform.SystemCheck
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readLines

/** Finds NetworkManager's VPN plugins from the description files they install. */
class VpnPlugins(
    private val folders: List<Path> = listOf(Path.of("/usr/lib/NetworkManager/VPN"), Path.of("/etc/NetworkManager/VPN")),
    private val modules: Path = Path.of("/lib/modules", System.getProperty("os.version")),
    private val loadedModules: Path = Path.of("/sys/module"),
    private val debianFamily: Boolean = false,
    private val strongSwanParts: Path = Path.of("/usr/lib/ipsec/plugins"),
) {
    private data class Installed(val service: String, val program: Path?)

    fun check(): List<SystemCheck> {
        val installed = folders.flatMap(::describe)
        return listOf(wireGuard()) + KNOWN.mapNotNull { plugin(it, installed) }
    }

    private fun plugin(kind: Kind, installed: List<Installed>): SystemCheck? {
        val found = installed.filter { it.service.removePrefix(PREFIX) in kind.services }
        val id = "vpn.${kind.services.first()}"
        val working = found.any { it.program == null || Files.isExecutable(it.program) }
        return when {
            working && kind.insecure -> SystemCheck(id, kind.title, CheckStatus.ATTENTION, "Installed, but ${kind.title} is not secure.")
            working && "strongswan" in kind.services && !canUsePasswords() -> SystemCheck(
                id, kind.title, CheckStatus.ATTENTION, "Installed, but the part for signing in with a password is missing.",
                if (debianFamily) "To use it, install the packages libcharon-extra-plugins and libcharon-extauth-plugins." else "Install strongSwan's EAP plugins from your distribution.",
            )
            working -> SystemCheck(id, kind.title, CheckStatus.OK, "Installed.")
            // Never suggest installing something insecure.
            kind.insecure -> null
            found.isNotEmpty() -> SystemCheck(id, kind.title, CheckStatus.MISSING, "The plugin is damaged: its program is missing.", install(kind, "Reinstall"))
            else -> SystemCheck(id, kind.title, CheckStatus.ATTENTION, "Not installed.", install(kind, "To use it, install"))
        }
    }

    /** Debian packages strongSwan's sign-in methods separately, and the plugin doesn't ask for them. Elsewhere they come along. */
    private fun canUsePasswords() = !Files.isDirectory(strongSwanParts) ||
        listOf("eap-identity", "eap-mschapv2").all { Files.exists(strongSwanParts.resolve("libstrongswan-$it.so")) }

    private fun install(kind: Kind, verb: String) =
        if (debianFamily) "$verb the package ${kind.debianPackage}." else "$verb NetworkManager's ${kind.title} plugin from your distribution."

    private fun wireGuard(): SystemCheck {
        val available = Files.isDirectory(loadedModules.resolve("wireguard")) || listOf("modules.dep", "modules.builtin").any { list ->
            val file = modules.resolve(list)
            Files.isReadable(file) && file.readLines().any { "/wireguard.ko" in it.substringBefore(':') }
        }
        return if (available) SystemCheck("vpn.wireguard", "WireGuard", CheckStatus.OK, "Built into your system.")
        else SystemCheck("vpn.wireguard", "WireGuard", CheckStatus.MISSING, "Your kernel doesn't include it.", "Update your system. Linux 5.6 and newer include WireGuard.")
    }

    private fun describe(folder: Path): List<Installed> = try {
        if (!Files.isDirectory(folder)) emptyList()
        else Files.list(folder).use { files -> files.filter { it.extension == "name" }.sorted().toList() }.mapNotNull(::describeFile)
    } catch (_: IOException) {
        emptyList()
    }

    private fun describeFile(file: Path): Installed? {
        val fields = file.readLines().map(String::trim).dropWhile { it != "[VPN Connection]" }.drop(1).takeWhile { !it.startsWith("[") }
            .filter { '=' in it }.associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        return fields["service"]?.let { service -> Installed(service, fields["program"]?.takeIf { it.startsWith("/") }?.let(Path::of)) }
    }

    private class Kind(val title: String, val debianPackage: String, vararg services: String, val insecure: Boolean = false) {
        val services = services.toList()
    }

    companion object {
        private const val PREFIX = "org.freedesktop.NetworkManager."
        private val KNOWN = listOf(
            Kind("OpenVPN", "network-manager-openvpn", "openvpn"),
            Kind("IKEv2", "network-manager-strongswan", "strongswan"),
            Kind("IPsec", "network-manager-vpnc", "vpnc"),
            Kind("L2TP/IPsec", "network-manager-l2tp", "l2tp"),
            Kind("SSTP", "network-manager-sstp", "sstp"),
            Kind("Cisco AnyConnect and Fortinet", "network-manager-openconnect", "openconnect"),
            Kind("PPTP", "network-manager-pptp", "pptp", insecure = true),
        )

        fun titleOf(service: String): String {
            val short = service.removePrefix(PREFIX)
            return KNOWN.firstOrNull { short in it.services }?.title ?: short
        }
    }
}
