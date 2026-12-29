package app.univpn.desktop.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.Heading
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Notice
import app.univpn.desktop.design.NoticeKind
import app.univpn.desktop.design.Rule
import app.univpn.desktop.design.Tag
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniCard
import app.univpn.platform.CheckStatus
import app.univpn.platform.Connectivity
import app.univpn.platform.NetworkSnapshot
import app.univpn.platform.NetworkStatus
import app.univpn.platform.SystemCheck
import app.univpn.platform.SystemVpnState
import app.univpn.platform.WaysOut

/** What the user should know about the network before connecting. Shows nothing when all is well. */
@Composable
fun NetworkNotices(status: NetworkStatus?) {
    val network = (status as? NetworkStatus.Available)?.snapshot ?: return
    when (network.connectivity) {
        Connectivity.NONE -> Notice(NoticeKind.WARNING, "You're offline", detail = "Connect to Wi-Fi or a wired network first.")
        Connectivity.PORTAL -> Notice(NoticeKind.WARNING, "This network wants you to sign in", detail = "Open your web browser and complete the sign-in page first.")
        Connectivity.LIMITED -> Notice(NoticeKind.WARNING, "No internet access", detail = "You're connected to a network, but it doesn't reach the internet.")
        Connectivity.FULL, Connectivity.UNKNOWN -> Unit
    }
    network.vpns.filter { it.state != SystemVpnState.INACTIVE }.forEach {
        Notice(
            NoticeKind.INFO, "\"${it.name}\" is ${if (it.state == SystemVpnState.ACTIVE) "connected" else "connecting"} in your system settings",
            detail = "It was started outside UniVPN. You can turn it off in your system's network settings.",
        )
    }
    if (network.foreignTunnels.isNotEmpty()) Notice(
        NoticeKind.INFO, "Another program is running a VPN", detail = "It uses ${network.foreignTunnels.joinToString()}. Two VPNs at once can block each other.",
    )
}

@Composable
fun NetworkCard(status: NetworkStatus?) = UniCard {
    Heading("Network")
    when (status) {
        null -> Muted("Reading your network settings.")
        is NetworkStatus.Unavailable -> Notice(NoticeKind.ERROR, status.reason, detail = "Network details appear here as soon as it runs.")
        is NetworkStatus.Available -> Network(status.snapshot)
    }
}

/** The answer to "is my traffic really in the VPN?", asked of the kernel instead of concluded from settings. */
@Composable
fun WaysOutCard(ways: WaysOut, status: NetworkStatus?, blocked: Boolean) = UniCard {
    val devices = (status as? NetworkStatus.Available)?.snapshot?.devices.orEmpty()
    fun describe(device: String?) = when {
        device != null -> "${devices.firstOrNull { it.name == device }?.kind?.label ?: "Tunnel"} ($device)"
        blocked -> "Blocked by the kill switch"
        else -> "No way out"
    }
    Heading("Where your internet traffic goes")
    Fact("IPv4", describe(ways.ipv4))
    Fact("IPv6", describe(ways.ipv6))
    Fact("Kill switch", if (blocked) "On" else "Off")
}

@Composable
private fun Network(network: NetworkSnapshot) {
    var expanded by remember { mutableStateOf(false) }
    val primary = network.primaryDevice
    Fact("Internet", describe(network.connectivity))
    if (primary != null) {
        Fact("Connected through", "${primary.kind.label} (${primary.name})")
        if (primary.addresses.isNotEmpty()) Fact("Addresses", primary.addresses.joinToString("\n"))
        if (primary.gateways.isNotEmpty()) Fact("Router", primary.gateways.joinToString("\n"))
    }
    network.dns.filter { it.servers.isNotEmpty() }.forEach { dns ->
        Fact(if (dns.fromVpn) "DNS servers from a VPN" else "DNS servers", dns.servers.joinToString("\n") + (dns.device?.let { " ($it)" } ?: ""))
    }
    UniButton(if (expanded) "Hide devices and routes" else "Show devices and routes", { expanded = !expanded }, kind = ButtonKind.QUIET)
    if (expanded) {
        Rule()
        network.devices.forEach { Fact("${it.kind.label} (${it.name})", it.state.label) }
        val routes = network.devices.flatMap { d -> d.routes.map { d to it } }
        if (routes.isNotEmpty()) {
            Rule()
            routes.forEach { (device, route) -> Fact(route.destination, (route.gateway?.let { "through $it, " } ?: "direct, ") + device.name) }
        }
    }
}

fun describe(connectivity: Connectivity): String = when (connectivity) {
    Connectivity.FULL -> "Connected"
    Connectivity.LIMITED -> "Limited, no internet access"
    Connectivity.PORTAL -> "Waiting for sign-in"
    Connectivity.NONE -> "Offline"
    Connectivity.UNKNOWN -> "Not known"
}

@Composable
fun SystemVpnsCard(status: NetworkStatus?) {
    val vpns = (status as? NetworkStatus.Available)?.snapshot?.vpns.orEmpty()
    if (vpns.isEmpty()) return
    val c = Uni.colors
    UniCard {
        Heading("VPNs in your system settings")
        Muted("UniVPN found these but doesn't manage or change them.")
        vpns.forEach { vpn ->
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(vpn.name, style = Uni.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Muted(vpn.type)
                }
                when (vpn.state) {
                    SystemVpnState.ACTIVE -> Tag("Connected", c.ok, c.okSoft)
                    SystemVpnState.CONNECTING -> Tag("Connecting", c.onAccentSoft, c.accentSoft)
                    SystemVpnState.INACTIVE -> Tag("Not connected")
                }
            }
        }
    }
}

@Composable
fun VpnSupportCard(support: List<SystemCheck>) {
    if (support.isEmpty()) return
    val c = Uni.colors
    UniCard {
        Heading("VPN types your system supports")
        Muted("UniVPN uses these parts of your system to connect. It never uses PPTP, because it is not secure.")
        support.forEach { check ->
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(check.title, style = Uni.type.bodyStrong)
                    Muted(check.guidance ?: check.detail)
                }
                when {
                    check.status == CheckStatus.OK -> Tag("Ready", c.ok, c.okSoft)
                    check.status == CheckStatus.MISSING -> Tag("Problem", c.bad, c.badSoft)
                    check.guidance == null -> Tag("Insecure", c.bad, c.badSoft)
                    else -> Tag("Not installed")
                }
            }
        }
    }
}
