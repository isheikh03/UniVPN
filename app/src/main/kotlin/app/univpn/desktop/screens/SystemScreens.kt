package app.univpn.desktop.screens

import app.univpn.desktop.model.UpdateViewModel
import app.univpn.desktop.model.UpdateState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.univpn.application.SystemReport
import app.univpn.application.ports.DatabaseInfo
import app.univpn.application.ports.VaultStatus
import app.univpn.desktop.LocalHost
import app.univpn.desktop.AppVersion
import app.univpn.desktop.design.ButtonKind
import app.univpn.desktop.design.Dot
import app.univpn.desktop.design.EmptyState
import app.univpn.desktop.design.Heading
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Notice
import app.univpn.desktop.design.NoticeKind
import app.univpn.desktop.design.Page
import app.univpn.desktop.design.Rule
import app.univpn.desktop.design.Segmented
import app.univpn.desktop.design.SettingRow
import app.univpn.desktop.design.SwitchRow
import app.univpn.desktop.design.Tag
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniButton
import app.univpn.desktop.design.UniCard
import app.univpn.desktop.design.UniDialog
import app.univpn.desktop.design.UniIcons
import app.univpn.desktop.model.DiagnosticsState
import app.univpn.desktop.model.DiagnosticsViewModel
import app.univpn.desktop.model.SettingsState
import app.univpn.desktop.model.SettingsViewModel
import app.univpn.domain.AppSettings
import app.univpn.domain.ConnectionEvent
import app.univpn.domain.ConnectionOutcome
import app.univpn.domain.HistoryEntry
import app.univpn.domain.LogDetail
import app.univpn.domain.ThemeMode
import app.univpn.engine.EngineFeature
import app.univpn.platform.CheckStatus
import app.univpn.platform.NetworkStatus
import app.univpn.platform.SystemCheck
import app.univpn.platform.WaysOut
import java.time.Duration

@Composable
fun HistoryScreen(
    entries: List<HistoryEntry>?, open: Pair<String, List<ConnectionEvent>>?, onToggle: (HistoryEntry) -> Unit, onClear: () -> Unit,
) {
    var confirming by remember { mutableStateOf(false) }
    Page("Connection History", actions = {
        if (!entries.isNullOrEmpty()) UniButton("Clear history", { confirming = true }, kind = ButtonKind.SECONDARY)
    }) {
        if (entries != null) UniCard {
            if (entries.isEmpty()) EmptyState(UniIcons.History, "No connections yet", "Each connection you make will be listed here with its time and result.")
            else entries.forEachIndexed { i, entry ->
                if (i > 0) Rule()
                val shown = open?.takeIf { it.first == entry.id }?.second
                Column(
                    Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = if (shown == null) "Show steps" else "Hide steps") { onToggle(entry) },
                ) {
                    HistoryRow(entry)
                    if (shown != null) Column(Modifier.padding(start = 24.dp, top = 6.dp, bottom = 6.dp), Arrangement.spacedBy(4.dp)) {
                        Fact("Received and sent", "${formatBytes(entry.receivedBytes)} and ${formatBytes(entry.sentBytes)}")
                        shown.forEach { Fact(formatTime(it.at), it.message) }
                    }
                }
            }
        }
    }
    if (confirming) UniDialog("Clear connection history?", "Clear history", { confirming = false; onClear() }, { confirming = false }, danger = true) {
        Text("All past connections will be removed from this computer. Your profiles are not affected.")
    }
}

@Composable
fun HistoryRow(entry: HistoryEntry) {
    val c = Uni.colors
    val color = when (entry.outcome) {
        ConnectionOutcome.COMPLETED, ConnectionOutcome.IN_PROGRESS -> c.ok
        ConnectionOutcome.FAILED -> c.bad
        ConnectionOutcome.INTERRUPTED -> c.warn
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Dot(color)
        Column(Modifier.weight(1f)) {
            Text(entry.profileName, style = Uni.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Muted(formatTime(entry.startedAt) + (entry.detail?.let { ". $it" } ?: ""), maxLines = 2)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(entry.outcome.label, style = Uni.type.small, color = color)
            entry.endedAt?.let { Muted(formatDuration(Duration.between(entry.startedAt, it))) }
        }
    }
}

@Composable
fun CheckRow(check: SystemCheck) {
    val c = Uni.colors
    val (icon, tint, word) = when (check.status) {
        CheckStatus.OK -> Triple(UniIcons.Check, c.ok, "OK")
        CheckStatus.ATTENTION -> Triple(UniIcons.About, c.warn, "Note")
        CheckStatus.MISSING -> Triple(UniIcons.Warning, c.bad, "Missing")
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), Arrangement.spacedBy(14.dp)) {
        Icon(icon, word, Modifier.size(20.dp), tint)
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Text(check.title, style = Uni.type.bodyStrong)
            Text(check.detail, style = Uni.type.small)
            check.guidance?.let { Muted(it) }
        }
    }
}

@Composable
fun DiagnosticsScreen(state: DiagnosticsState, network: NetworkStatus?, ways: WaysOut?, blocked: Boolean, model: DiagnosticsViewModel, onCopy: (String) -> Unit, onOpenLogs: () -> Unit) {
    LaunchedEffect(Unit) { if (state.report == null) model.run() }
    Page("Diagnostics", actions = {
        UniButton("Copy report", { onCopy(model.shareableText()) }, kind = ButtonKind.SECONDARY, icon = UniIcons.Copy, enabled = state.report != null)
        UniButton("Check again", model::run, icon = UniIcons.Refresh, enabled = !state.running)
    }) {
        if (state.running) LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = "Checking your system" })
        state.failure?.let { Notice(NoticeKind.ERROR, "The check could not finish", detail = it) }
        state.report?.let { SystemCards(it) }
        ways?.let { WaysOutCard(it, network, blocked) }
        NetworkCard(network)
        SystemVpnsCard(network)
        state.report?.let { VpnSupportCard(it.vpnSupport) }
        state.database?.let { DataCard(it, state.databaseProblems.isEmpty(), onOpenLogs) }
    }
}

@Composable
private fun SystemCards(report: SystemReport) {
    UniCard {
        Heading("System")
        val p = report.platform
        Fact("Operating system", listOfNotNull(p.osName, p.osVersion).joinToString(" "))
        Fact("Processor type", p.architecture)
        p.desktop?.let { Fact("Desktop", it) }
    }
    UniCard {
        Heading("Requirements")
        report.checks.forEach { CheckRow(it) }
    }
}

@Composable
private fun DataCard(info: DatabaseInfo, healthy: Boolean, onOpenLogs: () -> Unit) = UniCard {
    Heading("Your data")
    if (healthy) CheckRow(SystemCheck("db", "Database", CheckStatus.OK, "Healthy, ${formatBytes(info.sizeBytes)}."))
    else CheckRow(SystemCheck("db", "Database", CheckStatus.MISSING, "Damage was found.", "Go to Settings and restore your latest backup."))
    Fact("Location", info.path.toString())
    UniButton("Open logs folder", onOpenLogs, kind = ButtonKind.SECONDARY, icon = UniIcons.Folder)
}

private enum class SettingsDialog { FORGET, RESTORE }

@Composable
fun SettingsScreen(
    state: SettingsState,
    model: SettingsViewModel,
    supports: (EngineFeature) -> Boolean,
    showsTray: Boolean,
    onQuit: () -> Unit,
    onBackup: () -> Unit,
    onRestore: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    LaunchedEffect(Unit) { model.refresh() }
    var dialog by remember { mutableStateOf<SettingsDialog?>(null) }
    val s = state.settings
    Page("Settings") {
        Section("General") {
            SwitchRow("Start UniVPN when I sign in", state.autostart, model::setAutostart, state.autostartUnavailable, enabled = state.autostartUnavailable == null)
            SwitchRow(
                "Keep running when I close the window", s.background, { on -> model.change { it.copy(background = on) } },
                if (showsTray) "UniVPN stays in ${LocalHost.current.trayName}, and your VPN stays connected."
                else "Your VPN stays connected. This desktop shows no tray icons, so start UniVPN again to open its window.",
            )
            SwitchRow("Show notifications", s.notifications, { on -> model.change { it.copy(notifications = on) } }, "When a VPN connects, drops or needs you, and UniVPN isn't in front.")
            SwitchRow("Look for updates", s.checkUpdates, { on -> model.change { it.copy(checkUpdates = on) } }, "Once a day. UniVPN tells you about a new version, and installs it only when you want.")
            SwitchRow("Ask before deleting a profile", s.confirmDelete, { on -> model.change { it.copy(confirmDelete = on) } })
            Rule()
            SettingRow("Quit UniVPN", "Disconnects first. You can also press ${LocalHost.current.quitKeys}.") { UniButton("Quit", onQuit, kind = ButtonKind.SECONDARY) }
        }
        Section("Appearance") {
            SettingRow("Theme") { Segmented(ThemeMode.entries, s.theme, { it.label }, { mode -> model.change { it.copy(theme = mode) } }) }
            SwitchRow("Reduce motion", s.reduceMotion, { on -> model.change { it.copy(reduceMotion = on) } }, "Turns off animations.")
        }
        Section("Connection") {
            if (supports(EngineFeature.RECONNECT)) SwitchRow(
                "Reconnect after a drop", s.reconnect, { on -> model.change { it.copy(reconnect = on) } },
                "Tries again for a few minutes, and waits while you're offline.",
            )
            SwitchRow("Connect when UniVPN starts", s.connectAtStart, { on -> model.change { it.copy(connectAtStart = on) } }, "Uses your default profile. Choose it in VPN Profiles.")
            if (supports(EngineFeature.KILL_SWITCH)) SettingRow(
                "Kill switch, DNS, IPv6 and split tunneling", "Each VPN has its own. In VPN Profiles, choose Edit, then Network options.",
            ) {}
            Planned("Split tunneling by app", !supports(EngineFeature.APP_SPLIT_TUNNEL))
        }
        Section("Security") {
            SwitchRow(
                "Offer insecure protocols", s.showLegacyProtocols, { on -> model.change { it.copy(showLegacyProtocols = on) } },
                "Adds PPTP to the list. Its encryption can be broken.",
            )
            Rule()
            SettingRow(
                "Saved credentials",
                when (val v = state.vault) {
                    is VaultStatus.Ready -> "Kept in ${LocalHost.current.vaultName}."
                    is VaultStatus.Locked -> "Kept in ${LocalHost.current.vaultName}, which is locked right now."
                    is VaultStatus.Unavailable -> "${v.reason} ${v.guidance}"
                    null -> null
                },
            ) { UniButton("Remove all", { dialog = SettingsDialog.FORGET }, kind = ButtonKind.SECONDARY, enabled = state.vault !is VaultStatus.Unavailable) }
        }
        Section("Your data") {
            SettingRow("Back up", "Saves profiles, groups, history and settings to one file. Passwords and keys are not included. To move profiles to another computer, use Export in VPN Profiles.") {
                UniButton("Back up", onBackup, kind = ButtonKind.SECONDARY, enabled = !state.busy)
            }
            SettingRow("Restore", "Replaces everything in UniVPN with a backup. A copy of the current data is kept.") {
                UniButton("Restore", { dialog = SettingsDialog.RESTORE }, kind = ButtonKind.SECONDARY, enabled = !state.busy)
            }
            SettingRow("Keep history for") {
                Segmented(AppSettings.RETENTION_CHOICES, s.historyRetentionDays, { if (it == 365) "1 year" else "$it days" }, { d -> model.change { it.copy(historyRetentionDays = d) } })
            }
        }
        Section("Logs") {
            SettingRow("Detail", "Logs stay on this computer. Passwords and keys are masked.") {
                Segmented(LogDetail.entries, s.logDetail, { it.label }, { d -> model.change { it.copy(logDetail = d) } })
            }
            UniButton("Open logs folder", onOpenLogs, kind = ButtonKind.SECONDARY, icon = UniIcons.Folder)
        }
    }
    when (dialog) {
        SettingsDialog.FORGET -> UniDialog("Remove all saved credentials?", "Remove all", { dialog = null; model.forgetCredentials() }, { dialog = null }, danger = true) {
            Text("Every password and key saved by UniVPN will be deleted from ${LocalHost.current.vaultName}. Profiles that were imported with a private key will need to be imported again.")
        }
        SettingsDialog.RESTORE -> UniDialog("Restore a backup?", "Choose backup", { dialog = null; onRestore() }, { dialog = null }) {
            Text("Your current profiles, history and settings will be replaced. UniVPN keeps a copy of them in its backups folder.")
        }
        null -> Unit
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Heading(title)
    UniCard { content() }
}

/** A feature this build cannot perform. It is named so users know, but offers no control that does nothing. */
@Composable
private fun Planned(title: String, unavailable: Boolean) {
    if (unavailable) SettingRow(title, enabled = false) { Tag("Not available yet") }
}

private val LICENSES = listOf(
    "Kotlin, kotlinx.coroutines, Compose Multiplatform" to "Apache License 2.0",
    "Koin" to "Apache License 2.0",
    "Flyway" to "Apache License 2.0",
    "SQLite JDBC" to "Apache License 2.0",
    "SQLite" to "Public domain",
    "dbus-java" to "MIT License",
    "sshj" to "Apache License 2.0",
    "Bouncy Castle" to "Bouncy Castle Licence (MIT)",
    "SLF4J" to "MIT License",
    "Logback" to "EPL 2.0 or LGPL 2.1",
    "Inter typeface" to "SIL Open Font License 1.1",
    "Java runtime (OpenJDK)" to "GPL 2.0 with Classpath Exception",
)

private const val DEVELOPER = "Ibrahim Sheikh"
private const val PORTFOLIO = "https://isheikh03.github.io"
private const val DOWNLOADS = "https://github.com/isheikh03/UniVPN#download"
private const val VERSIONS = "https://github.com/isheikh03/UniVPN/blob/main/docs/VERSIONS.md"

@Composable
fun AboutScreen(update: UpdateState, updates: UpdateViewModel, onOpenLink: (String) -> Unit) = Page("About UniVPN") {
    AboutCards(update, updates, onOpenLink)
    Licenses()
}

@Composable
private fun AboutCards(update: UpdateState, updates: UpdateViewModel, onOpenLink: (String) -> Unit) {
    UniCard {
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(UniIcons.Logo, null, Modifier.size(52.dp), Uni.colors.accent)
            Column {
                Text("UniVPN", style = Uni.type.display)
                Muted("Version ${AppVersion.name}")
            }
        }
        Text(LocalHost.current.state)
    }
    Updates(update, updates, onOpenLink)
    UniCard {
        Heading("Developer")
        Fact("Name", DEVELOPER)
        Fact("Portfolio", PORTFOLIO)
        UniButton("Open portfolio", { onOpenLink(PORTFOLIO) }, kind = ButtonKind.SECONDARY)
    }
    UniCard {
        Heading("Privacy")
        Text("UniVPN sends nothing about you anywhere. Profiles stay in a private folder on this computer, and passwords and keys stay in ${LocalHost.current.vaultName}. To look for updates, UniVPN reads a public file on GitHub, which sees your network address as every website does. You can turn that off in Settings.")
    }
}

@Composable
private fun Updates(state: UpdateState, model: UpdateViewModel, onOpenLink: (String) -> Unit) = UniCard {
    Heading("Updates")
    if (state is UpdateState.Found) {
        Text("UniVPN ${state.release.version} is available", style = Uni.type.bodyStrong)
        if (state.release.news.isNotBlank()) Muted(state.release.news)
    }
    when (state) {
        UpdateState.Unknown -> Muted("You have version ${AppVersion.name}.")
        UpdateState.Checking -> Muted("Looking for a new version.")
        UpdateState.Newest -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(UniIcons.Check, null, Modifier.size(18.dp), Uni.colors.ok)
            Text("You have the newest version.")
        }
        is UpdateState.NoAnswer -> Notice(NoticeKind.WARNING, "UniVPN couldn't look for updates", detail = state.reason)
        is UpdateState.Available -> {
            state.failure?.let { Notice(NoticeKind.ERROR, "The update didn't work", detail = it) }
            Muted(
                if (state.byHand) "This copy of UniVPN can't replace itself. Download the new version and install it like the first one."
                else "UniVPN downloads and installs it, then closes and opens again. A VPN that is connected is disconnected.",
            )
        }
        is UpdateState.Downloading -> {
            LinearProgressIndicator({ state.share }, Modifier.fillMaxWidth(), Uni.colors.accent, Uni.colors.accentSoft)
            Muted("Downloading, ${(state.share * 100).toInt()} %")
        }
        is UpdateState.Installing -> Muted("Installing. Your system may ask for an administrator's permission. UniVPN then closes and opens again.")
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        when (state) {
            is UpdateState.Available -> {
                if (!state.byHand) UniButton(if (state.failure == null) "Update now" else "Try again", model::update)
                if (state.byHand || state.failure != null) UniButton("Open download page", { onOpenLink(DOWNLOADS) }, kind = if (state.byHand) ButtonKind.PRIMARY else ButtonKind.SECONDARY)
                UniButton("What's new", { onOpenLink(VERSIONS) }, kind = ButtonKind.SECONDARY)
            }
            is UpdateState.Downloading -> UniButton("Cancel", model::cancel, kind = ButtonKind.SECONDARY)
            is UpdateState.Installing -> Unit
            else -> UniButton("Check for updates", model::check, kind = ButtonKind.SECONDARY, enabled = state != UpdateState.Checking)
        }
    }
}

@Composable
private fun Licenses() = UniCard {
    Heading("Open source software")
    LICENSES.forEach { (name, license) -> Fact(name, license) }
}
