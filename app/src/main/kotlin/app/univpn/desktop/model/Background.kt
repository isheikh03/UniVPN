package app.univpn.desktop.model

import app.univpn.application.ConnectionCoordinator
import app.univpn.application.SettingsService
import app.univpn.desktop.AppIcons
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import app.univpn.domain.VpnProfile
import app.univpn.platform.DesktopNotice
import app.univpn.platform.DesktopShell
import app.univpn.platform.TrayContent
import app.univpn.platform.TrayEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

/** [raised] grows each time the window should come to the front. */
data class WindowState(val visible: Boolean = true, val raised: Int = 0, val asking: Boolean = false, val closing: Boolean = false, val finished: Boolean = false)

/** Decides what closing the window means, and keeps the tray icon and notifications up to date. */
class BackgroundModel(
    private val coordinator: ConnectionCoordinator,
    private val dashboard: DashboardViewModel,
    private val settings: SettingsService,
    private val desktop: DesktopShell,
    private val scope: CoroutineScope,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mutable = MutableStateFlow(WindowState())
    val window: StateFlow<WindowState> = mutable.asStateFlow()
    val showsTray: StateFlow<Boolean> = desktop.showsTray

    /** Notifications would only repeat what a focused window already shows. */
    @Volatile var focused = false
    private var explained = false

    init {
        scope.launch { desktop.openRequests.collect { open() } }
        scope.launch {
            combine(dashboard.state.map { it.copy(readiness = null, recent = emptyList(), network = null) }, desktop.showsTray) { state, _ -> state }
                .map { state -> state.copy(connection = ConnectionState.Disconnected, profiles = state.profiles.take(MENU_PROFILES)) to state.connection.phase }.distinctUntilChanged()
                .collect { (state, phase) -> desktop.updateTray(tray(phase, state.selected, state.profiles, state.blocked)) }
        }
        scope.launch {
            dashboard.state.map { state -> state.selected?.name?.takeIf { state.noWebsites } }.distinctUntilChanged().collect { name ->
                if (name != null && settings.current().notifications) tell(DesktopNotice("Websites don't open", "$name is connected, but no website can be reached. Open UniVPN to see what you can do.", AppIcons.large, important = true))
            }
        }
        scope.launch {
            var before: ConnectionState = ConnectionState.Disconnected
            var wasConnected = false
            coordinator.state.collect { now ->
                if (now.phase != before.phase || (now is ConnectionState.NeedsInput) != (before is ConnectionState.NeedsInput)) announce(before, now, wasConnected)
                else if (now.silent != before.silent) if (now.silent) announce(before, now, true) else desktop.withdrawNotice()
                wasConnected = now is ConnectionState.Connected || (wasConnected && now.isActive)
                before = now
            }
        }
    }

    /** For the start at sign-in. The window appears after all if running in the background is not allowed. */
    fun startHidden() {
        mutable.update { it.copy(visible = false) }
        scope.launch { if (!settings.current().let { it.background && it.onboardingCompleted }) open() }
    }

    fun open() = mutable.update { it.copy(visible = true, raised = it.raised + 1) }

    fun closeRequested() {
        if (window.value.closing) return
        scope.launch {
            when {
                settings.current().background -> hide()
                coordinator.state.value.isActive || coordinator.internetBlocked.value -> mutable.update { it.copy(asking = true) }
                else -> quit()
            }
        }
    }

    private fun hide() {
        mutable.update { it.copy(visible = false, asking = false) }
        if (!explained && !desktop.showsTray.value) {
            explained = true
            desktop.notify(DesktopNotice("UniVPN keeps running", "Start UniVPN again to open its window.", AppIcons.large))
        }
    }

    fun cancelClosing() = mutable.update { it.copy(asking = false) }

    /** The answer "keep it running" also applies to the next time. */
    fun keepRunning() {
        scope.launch {
            settings.update { it.copy(background = true) }
            hide()
        }
    }

    /** Shows a notification, unless the user is looking at UniVPN. */
    fun tell(notice: DesktopNotice) {
        if (!(focused && window.value.visible)) desktop.notify(notice)
    }

    fun quit() = quit({}, {})

    /** Disconnects, cleans up, does [last] and ends UniVPN. If [last] fails, UniVPN stays open and [failed] gets the reason. */
    fun quit(last: () -> Unit, failed: (IOException) -> Unit) {
        if (window.value.closing) return
        mutable.update { it.copy(asking = false, closing = true) }
        scope.launch {
            withTimeoutOrNull(QUIT_LIMIT) { coordinator.shutdown() } ?: log.warn("Closing before the VPN was fully stopped")
            try {
                withContext(Dispatchers.IO) { last() }
                mutable.update { it.copy(finished = true) }
            } catch (e: IOException) {
                log.error("The last step failed", e)
                failed(e)
                mutable.update { it.copy(closing = false) }
            }
        }
    }

    private fun tray(phase: ConnectionPhase, selected: VpnProfile?, profiles: List<VpnProfile>, blocked: Boolean): TrayContent {
        val idle = phase == ConnectionPhase.DISCONNECTED || phase == ConnectionPhase.FAILED
        val summary = if (idle && blocked) "Internet blocked by the kill switch" else if (selected == null || idle) phase.label else "${phase.label}: ${selected.name}"
        return TrayContent(
            summary, AppIcons.tray(phase),
            buildList {
                add(TrayEntry(summary))
                add(TrayEntry.SEPARATOR)
                if (idle && blocked) add(TrayEntry("Unblock internet") { dashboard.unblock() })
                if (!idle) add(TrayEntry(if (phase == ConnectionPhase.CONNECTED) "Disconnect" else "Cancel") { scope.launchUnit { coordinator.disconnect() } })
                else profiles.forEach { p -> add(TrayEntry("Connect ${p.name}") { scope.launchUnit { dashboard.connect(p.id) } }) }
                if (!idle || profiles.isNotEmpty()) add(TrayEntry.SEPARATOR)
                add(TrayEntry("Open UniVPN") { open() })
                add(TrayEntry("Quit UniVPN") { scope.launchUnit { quit() } })
            },
        )
    }

    private fun CoroutineScope.launchUnit(action: () -> Unit) { launch { action() } }

    private suspend fun announce(before: ConnectionState, now: ConnectionState, wasConnected: Boolean) {
        if (before is ConnectionState.NeedsInput) desktop.withdrawNotice()
        val name = dashboard.state.value.profiles.firstOrNull { it.id == (now.profileId ?: before.profileId) }?.name ?: "your VPN"
        val notice = noticeFor(name, now, wasConnected, coordinator.internetBlocked.value) ?: return
        if (window.value.closing || !settings.current().notifications || (focused && window.value.visible)) return
        desktop.notify(notice)
    }

    companion object {
        private val ConnectionState.silent get() = this is ConnectionState.Connected && stats?.responding == false
        private const val MENU_PROFILES = 6
        private val QUIT_LIMIT = 15.seconds
        private const val NORMAL = "Your traffic uses your normal connection."
        private const val BLOCKED = "The kill switch blocks your internet until you connect again or unblock it in UniVPN."

        fun noticeFor(name: String, now: ConnectionState, wasConnected: Boolean, blocked: Boolean = false): DesktopNotice? {
            val icon = AppIcons.large
            if (now.silent) return DesktopNotice("$name isn't answering", "Nothing has come back from the server for a while. UniVPN keeps trying.", icon, important = true)
            return when (now) {
                is ConnectionState.Connected -> DesktopNotice(if (wasConnected) "$name is connected again" else "Connected to $name", if (now.tunnel.proxy == null) "The VPN is active." else "The proxy is ready.", icon)
                is ConnectionState.NeedsInput -> DesktopNotice("$name is waiting for you", now.prompt.question ?: "Open UniVPN to sign in.", icon, important = true)
                is ConnectionState.Failed ->
                    DesktopNotice(if (wasConnected) "$name was disconnected" else "Couldn't connect to $name", if (wasConnected) "${now.reason} ${if (blocked) BLOCKED else NORMAL}" else now.reason, icon, important = true)
                is ConnectionState.InProgress ->
                    if (now.phase == ConnectionPhase.RECONNECTING && wasConnected) DesktopNotice("$name dropped", "UniVPN is reconnecting. " + if (blocked) "Until then, the kill switch blocks your internet." else "Until then, your traffic uses your normal connection.", icon, important = true) else null
                ConnectionState.Disconnected -> if (wasConnected) DesktopNotice("Disconnected from $name", NORMAL, icon) else null
            }
        }
    }
}
