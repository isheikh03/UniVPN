package app.univpn.desktop.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.univpn.application.Readiness
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.ColumnPlan
import app.univpn.desktop.design.Columns
import app.univpn.desktop.design.ConnectDial
import app.univpn.desktop.design.EmptyState
import app.univpn.desktop.design.Heading
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Notice
import app.univpn.desktop.design.NoticeKind
import app.univpn.desktop.design.Page
import app.univpn.desktop.design.PageWidth
import app.univpn.desktop.design.ProtocolTag
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniCard
import app.univpn.desktop.design.UniIcons
import app.univpn.desktop.model.DashboardState
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import app.univpn.domain.FieldKeys
import app.univpn.domain.HistoryEntry
import app.univpn.domain.ProfileId
import app.univpn.domain.ProtocolForm
import app.univpn.domain.TunnelInfo
import app.univpn.domain.VpnProfile
import app.univpn.domain.network
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant

@Composable
fun DashboardScreen(
    state: DashboardState,
    onToggle: () -> Unit,
    onSelect: (ProfileId) -> Unit,
    onSwitch: (ProfileId) -> Unit,
    onAdd: () -> Unit,
    onOpenProfile: (ProfileId) -> Unit,
    onOpenHistory: () -> Unit,
    onUnblock: () -> Unit,
    onCheck: () -> Unit,
    onCopy: (String) -> Unit,
    onKeepInternetOutside: () -> Unit,
) = Page("Dashboard", maxWidth = PageWidth.WIDE) {
    if (!state.loaded) return@Page
    if (state.selected == null) {
        UniCard {
            EmptyState(
                UniIcons.Profiles, "Add your first VPN",
                "Import the file your provider or company gave you, or enter the details yourself.",
            ) { UniButton("Add VPN", onAdd, icon = UniIcons.Add) }
        }
        return@Page
    }
    val several = state.profiles.size > 1
    BoxWithConstraints {
        val spacious = maxWidth >= SPACIOUS
        // A long list may grow with the window, but leaves room for the recent connections below it.
        val window = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
        val listHeight = if (spacious) (window - 640.dp).coerceIn(LIST_HEIGHT, 700.dp) else LIST_HEIGHT
        Columns(
            { Status(state, state.selected, if (spacious) 240.dp else 196.dp, onToggle, onOpenProfile, onUnblock, onCheck, onCopy, onKeepInternetOutside) },
            { if (several) ProfilePicker(state, listHeight, onSelect, onSwitch, onAdd) },
            { Recent(state.recent.take(if (spacious) DashboardState.RECENT else 5), onOpenHistory) },
        ) { width ->
            when {
                width >= 720.dp -> listOf(ColumnPlan(0.46f, listOf(0)), ColumnPlan(0.54f, listOf(1, 2)))
                else -> emptyList()
            }
        }
    }
}

/** From this width on, there is room for a bigger button and more recent connections. */
private val SPACIOUS = 1200.dp
private val LIST_HEIGHT = 400.dp

@Composable
private fun Status(state: DashboardState, profile: VpnProfile, dial: Dp, onToggle: () -> Unit, onOpenProfile: (ProfileId) -> Unit, onUnblock: () -> Unit, onCheck: () -> Unit, onCopy: (String) -> Unit, onKeepInternetOutside: () -> Unit) {
    val connection = state.connection
    val c = Uni.colors
    val active = connection.isActive
    Column(Modifier.fillMaxWidth().padding(top = 12.dp), Arrangement.spacedBy(14.dp), Alignment.CenterHorizontally) {
        ConnectDial(connection.phase, enabled = active || state.readiness == Readiness.Ready, onClick = onToggle, modifier = Modifier.size(dial))
        Row(Modifier.padding(top = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            if (connection.phase == ConnectionPhase.CONNECTED) Icon(UniIcons.Check, null, Modifier.size(26.dp), c.ok)
            Text(
                connection.phase.label, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = Uni.type.display,
                color = when (connection.phase) { ConnectionPhase.CONNECTED -> c.ok; ConnectionPhase.FAILED -> c.bad; else -> c.text },
            )
        }
        Text(
            when (connection) {
                is ConnectionState.Connected -> connected(connection.tunnel, profile.name)
                is ConnectionState.NeedsInput -> "Waiting for your answer."
                is ConnectionState.Failed -> connection.reason
                is ConnectionState.InProgress -> profile.name
                ConnectionState.Disconnected -> "UniVPN isn't protecting your traffic."
            },
            Modifier.widthIn(max = 320.dp), style = Uni.type.body, color = c.muted, textAlign = TextAlign.Center,
        )
    }
    // Without a name server behind the kill switch, the reason is known and shown below.
    val noWebsites = state.noWebsites && connection is ConnectionState.Connected && !(connection.tunnel.killSwitch && connection.tunnel.dns.isEmpty())
    if (noWebsites) NoWebsites(profile, connection.tunnel, onKeepInternetOutside)
    Selected(profile, onOpenProfile)
    if (connection is ConnectionState.Connected) {
        Traffic(connection)
        if (!noWebsites && connection.stats?.responding == false) Notice(
            NoticeKind.WARNING, "The server isn't answering",
            detail = "Nothing has come back for a while. The server may be down or your network may have changed. UniVPN keeps trying.",
        )
        if (connection.tunnel.carriesInternet && connection.tunnel.ipv6Bypasses) Notice(
            NoticeKind.WARNING, "IPv6 traffic isn't protected",
            detail = "This VPN only carries IPv4. Websites that use IPv6 can still see your normal address. To stop that, edit the profile and block IPv6 in its network options.",
        )
        if (profile.network.killSwitch && !connection.tunnel.killSwitch) Notice(
            NoticeKind.WARNING, "The kill switch is off", detail = "Something outside UniVPN turned it off. To turn it on again, disconnect and connect.",
        )
        if (connection.tunnel.killSwitch && connection.tunnel.dns.isEmpty()) Notice(
            NoticeKind.WARNING, "Websites may not open",
            detail = "This VPN gave no DNS server, and the kill switch blocks the usual ones. Enter one in the profile's network options.",
        )
    }
    if (state.blocked && connection !is ConnectionState.Connected) Notice(
        NoticeKind.WARNING, "The kill switch is blocking your internet",
        detail = if (active) "Until the VPN is connected, you only reach devices on your own network. Cancel to use your normal connection."
        else "The VPN is gone, and you only reach devices on your own network. Connect again, or go on without the VPN.",
        action = if (active) null else { { UniButton("Unblock internet", onUnblock, kind = ButtonKind.SECONDARY) } },
    )
    if (!active && !state.blocked) NetworkNotices(state.network)
    val blocked = state.readiness as? Readiness.Blocked
    if (blocked != null && !active) NotReady(blocked, onCheck, onCopy)
}

@Composable
private fun NoWebsites(profile: VpnProfile, tunnel: TunnelInfo, onKeepInternetOutside: () -> Unit) {
    val adjustable = tunnel.carriesInternet && ProtocolForm.fields(profile.protocol, profile.options).any { it.key == FieldKeys.ROUTING }
    Notice(
        NoticeKind.WARNING, "Websites don't open through this VPN".takeIf { tunnel.carriesInternet } ?: "Websites don't open",
        detail = when {
            adjustable -> "You're connected, but this VPN doesn't let you reach the internet. You can use it only for its own networks and your normal connection for everything else." +
                if (profile.network.killSwitch) " That also turns off the kill switch of this profile." else ""
            tunnel.carriesInternet -> "You're connected, but this VPN doesn't let you reach the internet. Ask its administrator, or change in the profile which networks it carries."
            tunnel.killSwitch -> "This VPN carries only its own networks, and the kill switch blocks everything else. To use the internet too, turn the kill switch off in the profile."
            else -> "This VPN carries only its own networks, so they should use your normal connection. If they open without the VPN, enter another DNS server in the profile's network options."
        },
        action = if (!adjustable) null else { { UniButton("Use my normal connection for websites", onKeepInternetOutside, kind = ButtonKind.SECONDARY) } },
    )
}

private fun connected(tunnel: TunnelInfo, name: String): String {
    val proxy = tunnel.proxy
    return when {
        proxy?.systemWide == true -> "Programs that follow your system's proxy setting go through $name. Others don't."
        proxy != null -> "Only programs that you set to use the proxy ${proxy.address} go through $name."
        tunnel.carriesInternet -> "Your internet traffic goes through $name."
        else -> "Only traffic for $name's own networks goes through the VPN."
    }
}

@Composable
private fun Traffic(connection: ConnectionState.Connected) = UniCard {
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(connection.since) {
        while (true) {
            now = Instant.now()
            delay(1_000)
        }
    }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
        Figure("Time", formatDuration(Duration.between(connection.since, now)), Modifier.weight(1f))
        connection.stats?.let {
            Figure("Download", formatRate(it.downBps), Modifier.weight(1f))
            Figure("Upload", formatRate(it.upBps), Modifier.weight(1f))
        }
    }
    connection.stats?.let { Fact("Transferred", "${formatBytes(it.receivedBytes)} received, ${formatBytes(it.sentBytes)} sent") }
    connection.tunnel.proxy?.let { Fact("Proxy for your programs", "${it.address} (SOCKS5 or HTTP)") }
    connection.tunnel.addresses.firstOrNull()?.let { Fact("Address in the VPN", it) }
    if (connection.tunnel.dns.isNotEmpty()) Fact("DNS servers", connection.tunnel.dns.joinToString("\n"))
    if (connection.tunnel.killSwitch) Fact("If the VPN drops", "Your internet is blocked")
}

@Composable
private fun Figure(label: String, value: String, modifier: Modifier) = Column(modifier) {
    Muted(label)
    Text(value, style = Uni.type.heading, maxLines = 1)
}

/** What the big button connects. */
@Composable
private fun Selected(profile: VpnProfile, onOpenProfile: (ProfileId) -> Unit) = UniCard(padding = 16.dp) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
            Text(profile.name, style = Uni.type.heading, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Muted(profile.server?.toString() ?: "No server address", maxLines = 1)
            ProtocolTag(profile.protocol)
        }
        UniButton("Details", { onOpenProfile(profile.id) }, kind = ButtonKind.SECONDARY)
    }
}

@Composable
private fun Recent(entries: List<HistoryEntry>, onOpenHistory: () -> Unit) = UniCard {
    Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Heading("Recent connections", Modifier.weight(1f))
        if (entries.isNotEmpty()) UniButton("See all", onOpenHistory, kind = ButtonKind.QUIET)
    }
    if (entries.isEmpty()) Muted("Your connections will be listed here.")
    else entries.forEach { HistoryRow(it) }
}
