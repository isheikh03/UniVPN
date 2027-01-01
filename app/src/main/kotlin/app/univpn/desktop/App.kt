package app.univpn.desktop

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.univpn.application.transfer.ProfileTransferService
import app.univpn.desktop.design.Dot
import app.univpn.desktop.design.Muted
import app.univpn.desktop.design.Uni
import app.univpn.desktop.design.UniIcons
import app.univpn.desktop.design.UniTheme
import app.univpn.desktop.model.Destination
import app.univpn.desktop.model.Guides
import app.univpn.desktop.model.UpdateState
import app.univpn.desktop.screens.AboutScreen
import app.univpn.desktop.screens.AddVpnScreen
import app.univpn.desktop.screens.CredentialDialog
import app.univpn.desktop.screens.DashboardScreen
import app.univpn.desktop.screens.DiagnosticsScreen
import app.univpn.desktop.screens.GuideScreen
import app.univpn.desktop.screens.HistoryScreen
import app.univpn.desktop.screens.OnboardingScreen
import app.univpn.desktop.screens.ProfilesScreen
import app.univpn.desktop.screens.SettingsScreen
import app.univpn.desktop.screens.TransferDialogs
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import java.nio.file.Path
import java.time.LocalDate

@Composable
fun App(models: AppModels, desktop: DesktopActions, logs: Path) {
    val shell by models.shell.state.collectAsState()
    val current = shell ?: return
    UniTheme(current.dark, current.settings.reduceMotion) {
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(models) { models.messages.flow.collect { snackbar.showSnackbar(it) } }
        Box(Modifier.fillMaxSize().background(Uni.colors.background)) {
            if (!current.settings.onboardingCompleted) {
                val diagnostics by models.diagnostics.state.collectAsState()
                OnboardingScreen(diagnostics, models.diagnostics, models.shell::completeOnboarding)
            } else Row {
                val destination by models.navigator.current.collectAsState()
                val dashboard by models.dashboard.state.collectAsState()
                val update by models.update.state.collectAsState()
                Sidebar(destination, dashboard.connection, (update as? UpdateState.Found)?.release?.version, models.navigator::open)
                Crossfade(destination, Modifier.weight(1f), if (current.settings.reduceMotion) snap() else tween(140)) {
                    Content(it, models, desktop, logs)
                }
            }
            val connection by models.connections.state.collectAsState()
            (connection as? ConnectionState.NeedsInput)?.let { waiting ->
                val profiles by models.profiles.state.collectAsState()
                val name = profiles.all.firstOrNull { it.id == waiting.profileId }?.name ?: "your VPN"
                CredentialDialog(name, waiting.prompt, models.connections::answer, models.connections::disconnect)
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(16.dp))
        }
    }
}

@Composable
private fun Content(destination: Destination, models: AppModels, desktop: DesktopActions, logs: Path) {
    val open = models.navigator::open
    fun openLogs() {
        if (!desktop.openFolder(logs)) models.messages.show("Your logs are in $logs")
    }
    fun copyCommand(command: String) {
        desktop.copy(command)
        models.messages.show("Command copied. Paste it into a terminal.")
    }
    when (destination) {
        Destination.DASHBOARD -> {
            val state by models.dashboard.state.collectAsState()
            DashboardScreen(
                state, models.dashboard::toggleConnection, models.dashboard::select, models.dashboard::switchTo,
                onAdd = { open(Destination.ADD) },
                onOpenProfile = { models.profiles.reveal(it); open(Destination.PROFILES) },
                onOpenHistory = { open(Destination.HISTORY) }, onUnblock = models.dashboard::unblock,
                onCheck = models.dashboard::check, onCopy = ::copyCommand, onKeepInternetOutside = models.dashboard::keepInternetOutside,
            )
        }
        Destination.PROFILES -> {
            val state by models.profiles.state.collectAsState()
            val transfer by models.transfer.state.collectAsState()
            ProfilesScreen(state, models.profiles, onImport = { desktop.pickProfiles()?.let(models.transfer::open) }, onExport = models.transfer::startExport) { open(Destination.ADD) }
            transfer?.let {
                TransferDialogs(it, models.transfer) { desktop.chooseProfilesTarget("univpn-profiles-${LocalDate.now()}${ProfileTransferService.ENDING}")?.let(models.transfer::export) }
            }
        }
        Destination.ADD -> {
            val state by models.addVpn.state.collectAsState()
            val groups by models.addVpn.groups.collectAsState()
            val legacy by models.addVpn.showLegacy.collectAsState()
            AddVpnScreen(
                state, groups, legacy, models.addVpn,
                onPickFile = { desktop.pickConfiguration()?.let(models.addVpn::import) },
                onConnect = { models.addVpn.reset(); models.dashboard.connect(it); open(Destination.DASHBOARD) },
                onOpenProfile = { models.profiles.reveal(it); open(Destination.PROFILES) },
                onHelp = { protocol -> models.guide.open(protocol?.let(Guides::of)?.id); open(Destination.GUIDE) },
                onCopy = ::copyCommand,
            )
        }
        Destination.HISTORY -> {
            val entries by models.history.entries.collectAsState()
            val steps by models.history.open.collectAsState()
            HistoryScreen(entries, steps, models.history::toggle, models.history::clear)
        }
        Destination.DIAGNOSTICS -> {
            val state by models.diagnostics.state.collectAsState()
            val network by models.network.status.collectAsState()
            val ways by models.network.waysOut.collectAsState()
            val blocked by models.connections.internetBlocked.collectAsState()
            DiagnosticsScreen(
                state, network, ways, blocked, models.diagnostics,
                onCopy = { desktop.copy(it); models.messages.show("Report copied. It doesn't include your profiles.") }, onOpenLogs = ::openLogs,
            )
        }
        Destination.SETTINGS -> {
            val state by models.settings.state.collectAsState()
            val tray by models.background.showsTray.collectAsState()
            SettingsScreen(
                state, models.settings, models.engines::supports, tray, onQuit = models.background::quit,
                onBackup = { desktop.chooseBackupTarget("univpn-backup-${LocalDate.now()}.db")?.let(models.settings::backup) },
                onRestore = { desktop.pickBackup()?.let(models.settings::restore) }, onOpenLogs = ::openLogs,
            )
        }
        Destination.GUIDE -> {
            val state by models.guide.state.collectAsState()
            GuideScreen(
                state, models.guide,
                onSetUp = { way ->
                    open(Destination.ADD)
                    if (way.fromFile) {
                        models.addVpn.chooseFile()
                        desktop.pickConfiguration()?.let(models.addVpn::import)
                    } else models.addVpn.chooseProtocol(way.protocol)
                },
                onCopy = ::copyCommand,
            )
        }
        Destination.ABOUT -> AboutScreen(
            models.update.state.collectAsState().value, models.update,
            onOpenLink = {
                if (!desktop.openLink(it)) {
                    desktop.copy(it)
                    models.messages.show("No browser could be opened. The link was copied instead.")
                }
            },
        )
    }
}

@Composable
private fun Sidebar(current: Destination, connection: ConnectionState, newVersion: String?, onOpen: (Destination) -> Unit) {
    val c = Uni.colors
    Column(Modifier.width(232.dp).fillMaxHeight().background(c.sidebar).padding(horizontal = 14.dp, vertical = 22.dp)) {
        Row(Modifier.padding(start = 10.dp, bottom = 24.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Icon(UniIcons.Logo, null, Modifier.size(28.dp), c.accent)
            Text("UniVPN", style = Uni.type.title)
        }
        Column(Modifier.selectableGroup(), Arrangement.spacedBy(3.dp)) {
            Destination.entries.forEach { item ->
                val active = item == current
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(if (active) c.accentSoft else Color.Transparent)
                        .selectable(active, role = Role.Tab) { onOpen(item) }.padding(horizontal = 10.dp, vertical = 9.dp),
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                ) {
                    val ink = if (active) c.onAccentSoft else c.muted
                    Icon(item.icon, null, Modifier.size(20.dp), ink)
                    Text(item.title, style = Uni.type.bodyStrong, color = if (active) ink else c.text, maxLines = 1)
                }
            }
        }
        Spacer(Modifier.weight(1f))
        if (newVersion != null) Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(c.accentSoft).clickable(role = Role.Button) { onOpen(Destination.ABOUT) }.padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            Text("Update available", style = Uni.type.bodyStrong, color = c.onAccentSoft)
            Text("Version $newVersion", style = Uni.type.small, color = c.onAccentSoft)
        }
        Row(Modifier.padding(10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Dot(
                when (connection.phase) {
                    ConnectionPhase.CONNECTED -> c.ok
                    ConnectionPhase.FAILED -> c.bad
                    ConnectionPhase.DISCONNECTED -> c.muted
                    else -> c.accent
                },
            )
            Muted(connection.phase.label)
        }
    }
}

/** Ctrl+1 to Ctrl+8 open the sidebar items and Ctrl+N starts Add VPN. Ctrl+Q quits. A Mac uses Command instead, and Command+W closes the window. */
fun handleShortcut(event: KeyEvent, open: (Destination) -> Unit, quit: () -> Unit = {}, close: () -> Unit = {}, mac: Boolean = false): Boolean {
    if (event.type != KeyEventType.KeyDown || !(if (mac) event.isMetaPressed else event.isCtrlPressed)) return false
    if (event.key == Key.Q || mac && event.key == Key.W) {
        if (event.key == Key.Q) quit() else close()
        return true
    }
    val target = if (event.key == Key.N) Destination.ADD else {
        val keys = listOf(Key.One, Key.Two, Key.Three, Key.Four, Key.Five, Key.Six, Key.Seven, Key.Eight)
        Destination.entries.getOrNull(keys.indexOf(event.key)) ?: return false
    }
    open(target)
    return true
}
