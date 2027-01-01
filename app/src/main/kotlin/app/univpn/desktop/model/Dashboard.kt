package app.univpn.desktop.model

import app.univpn.application.ConnectionCoordinator
import app.univpn.application.Outcome
import app.univpn.application.ProfileService
import app.univpn.application.Readiness
import app.univpn.application.ports.HistoryRepository
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import app.univpn.domain.FieldKeys
import app.univpn.domain.HistoryEntry
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProfileGroup
import app.univpn.domain.ProfileId
import app.univpn.domain.ProtocolForm
import app.univpn.domain.VpnProfile
import app.univpn.domain.network
import app.univpn.platform.NetworkStatus
import app.univpn.platform.Websites
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

data class DashboardState(
    val loaded: Boolean = false,
    /** Favorites first, then by name. */
    val profiles: List<VpnProfile> = emptyList(),
    val groups: List<ProfileGroup> = emptyList(),
    val selected: VpnProfile? = null,
    val connection: ConnectionState = ConnectionState.Disconnected,
    val readiness: Readiness? = null,
    val recent: List<HistoryEntry> = emptyList(),
    /** Null until the first reading. */
    val network: NetworkStatus? = null,
    /** The kill switch is on: nothing gets out, except through the VPN once it is connected. */
    val blocked: Boolean = false,
    /** The VPN is connected, but no website can be reached. */
    val noWebsites: Boolean = false,
) {
    companion object {
        /** The most recent connections that a page can show. */
        const val RECENT = 10
    }
}

class DashboardViewModel(
    private val profiles: ProfileService,
    history: HistoryRepository,
    private val coordinator: ConnectionCoordinator,
    private val messages: Messages,
    network: StateFlow<NetworkStatus?>,
    private val websites: Websites,
    private val scope: CoroutineScope,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val choice = MutableStateFlow<ProfileId?>(null)
    private val recheck = MutableStateFlow(0)
    private var switching: Job? = null

    /** Websites have opened through these VPNs. If that ends, something is wrong, and UniVPN doesn't go around them by itself. */
    private val offeredInternet = ConcurrentHashMap.newKeySet<ProfileId>()

    /** The user typed something for this connection, such as a one-time code, and would have to do it again for a new one. */
    @Volatile private var asked = false

    init {
        scope.launch {
            coordinator.state.collect {
                if (it is ConnectionState.NeedsInput) asked = true
                else if (!it.isActive || it.phase == ConnectionPhase.VALIDATING) asked = false
            }
        }
    }

    private val base = combine(profiles.observeProfiles(), profiles.observeGroups(), choice, coordinator.state, history.observeRecent(DashboardState.RECENT)) { all, groups, chosen, connection, recent ->
        // While a tunnel exists its own profile is shown, whatever was picked for next time.
        val wanted = connection.profileId ?: chosen
        val selected = all.firstOrNull { it.id == wanted } ?: all.firstOrNull { it.isDefault } ?: all.firstOrNull()
        DashboardState(true, all, groups, selected, connection, null, recent)
    }.shareIn(scope, SharingStarted.Eagerly, replay = 1)

    /** Asks the system, so it runs only when the answer can have changed and not on every traffic update. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val readiness = combine(base.map { it.selected }.distinctUntilChanged(), recheck, network.map { it is NetworkStatus.Available }.distinctUntilChanged()) { selected, _, _ -> selected }
        .mapLatest { profile -> profile?.let { coordinator.readiness(it) } }.onStart { emit(null) }

    /** Looks after every new connection until websites open once. What breaks later is for the traffic to show. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val noWebsites = coordinator.state
        .map { (it as? ConnectionState.Connected)?.takeIf { c -> c.tunnel.proxy == null }?.tunnel }.distinctUntilChanged()
        .transformLatest { tunnel ->
            emit(false)
            var failures = 0
            while (tunnel != null && !websites.open()) {
                // Right after connecting, the first try can be too early.
                if (++failures == 2) {
                    if (isForOwnNetworks()) return@transformLatest useForOwnNetworks()
                    emit(true)
                }
                delay(if (failures < 2) 2.seconds else 15.seconds)
            }
            if (tunnel?.carriesInternet == true) coordinator.state.value.profileId?.let(offeredInternet::add)
            emit(false)
        }

    val state: StateFlow<DashboardState> = combine(base, readiness, network, coordinator.internetBlocked, noWebsites) { state, ready, status, blocked, noWebsites ->
        state.copy(readiness = ready, network = status, blocked = blocked, noWebsites = noWebsites && state.connection is ConnectionState.Connected)
    }.stateIn(scope, SharingStarted.Eagerly, DashboardState())

    fun select(id: ProfileId) {
        choice.value = id
    }

    /** Connects the selected profile, or stops whatever is running. */
    fun toggleConnection() {
        val current = state.value
        if (current.connection.isActive) return coordinator.disconnect()
        val profile = current.selected ?: return
        // Something may have been installed or removed since the last check.
        recheck.update { it + 1 }
        if (!coordinator.connect(profile.id)) messages.show("Another connection is still closing. Try again in a moment.")
    }

    /** Connects [id] right away, also while another VPN is running. The last choice wins. */
    fun switchTo(id: ProfileId) {
        val connection = state.value.connection
        if (connection.isActive && connection.profileId == id) return
        if (!connection.isActive) select(id)
        switching?.cancel()
        switching = scope.launch {
            val blocked = coordinator.switchTo(id) as? Readiness.Blocked
            if (blocked == null) select(id)
            // Without a connection, the reason is on the page already.
            else if (connection.isActive) messages.show("${blocked.title}. Your current connection was kept.")
        }
    }

    /**
     * Some systems send everything into a VPN, also when its server offers nothing but its own networks. This is so clear only if the
     * server named these networks, and not a single answer came back from anywhere else. In any other case the user decides.
     */
    private suspend fun isForOwnNetworks(): Boolean {
        val now = coordinator.state.value as? ConnectionState.Connected ?: return false
        val profile = base.first().profiles.firstOrNull { it.id == now.profileId } ?: return false
        return now.tunnel.carriesInternet && now.tunnel.ownNetworks && now.stats?.receivedBytes == 0L && !asked && now.profileId !in offeredInternet &&
            profile.network.let { it.allTraffic && !it.killSwitch } && ProtocolForm.fields(profile.protocol, profile.options).any { it.key == FieldKeys.ROUTING }
    }

    private fun useForOwnNetworks() {
        log.info("The server offers only its own networks, so the internet stays outside the VPN")
        keepInternetOutside { "$it carries only its own networks. Websites use your normal connection from now on." }
    }

    /** The profile sends only the VPN's own networks through it from now on, and connects again that way. */
    fun keepInternetOutside() = keepInternetOutside { null }

    private fun keepInternetOutside(news: (name: String) -> String?) {
        val id = coordinator.state.value.profileId ?: return
        switching?.cancel()
        switching = scope.launch {
            val profile = base.first().profiles.firstOrNull { it.id == id } ?: return@launch
            val values = profile.formValues() + (FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY)
            val blocked = coordinator.readiness(profile.copy(options = profile.options + (FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY))) as? Readiness.Blocked
            if (blocked != null) return@launch messages.show("The profile wasn't changed. ${blocked.detail}")
            when (val saved = profiles.update(profile.id, ProfileDraft(profile.name, profile.protocol, profile.groupId, values, emptyMap()))) {
                is Outcome.Ok -> {
                    coordinator.switchTo(profile.id)
                    news(profile.name)?.let(messages::show)
                }
                is Outcome.Failed -> messages.show(saved.error.message)
            }
        }
    }

    /** Looks again, after the user may have installed something. */
    fun check() = recheck.update { it + 1 }

    fun unblock() {
        scope.launch { coordinator.unblock() }
    }

    /** Leaves the wizard or the profile list with this profile connecting. */
    fun connect(id: ProfileId) {
        select(id)
        if (!coordinator.connect(id)) messages.show("Disconnect the current VPN first.")
    }
}
