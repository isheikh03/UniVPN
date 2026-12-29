package app.univpn.desktop.model

import app.univpn.application.Outcome
import app.univpn.application.ProfileService
import app.univpn.application.SettingsService
import app.univpn.application.SystemReport
import app.univpn.application.SystemReportService
import app.univpn.application.ports.DatabaseInfo
import app.univpn.application.ports.DatabaseMaintenance
import app.univpn.application.ports.HistoryRepository
import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.StorageException
import app.univpn.application.ports.VaultStatus
import app.univpn.desktop.AppVersion
import app.univpn.desktop.Redactor
import app.univpn.domain.AppSettings
import app.univpn.domain.ConnectionEvent
import app.univpn.domain.HistoryEntry
import app.univpn.platform.AutostartManager
import app.univpn.platform.NetworkMonitor
import app.univpn.platform.PlatformProbe
import app.univpn.platform.WaysOut
import app.univpn.platform.NetworkStatus
import app.univpn.platform.SystemVpnState
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

class HistoryViewModel(private val history: HistoryRepository, private val messages: Messages, private val scope: CoroutineScope) {
    /** Null until loaded. */
    val entries: StateFlow<List<HistoryEntry>?> = history.observeRecent(500).stateIn(scope, SharingStarted.Eagerly, null)

    private val mutableOpen = MutableStateFlow<Pair<String, List<ConnectionEvent>>?>(null)

    /** The entry whose steps are shown. */
    val open: StateFlow<Pair<String, List<ConnectionEvent>>?> = mutableOpen.asStateFlow()

    fun toggle(entry: HistoryEntry) {
        if (mutableOpen.value?.first == entry.id) {
            mutableOpen.value = null
            return
        }
        scope.launch {
            try {
                mutableOpen.value = entry.id to history.events(entry.id)
            } catch (e: StorageException) {
                messages.show(e.message)
            }
        }
    }

    fun clear() {
        scope.launch {
            try {
                history.clear()
                messages.show("History cleared.")
            } catch (e: StorageException) {
                messages.show(e.message)
            }
        }
    }
}

/** One shared subscription to the network, so every page shows the same facts. */
class NetworkViewModel(monitor: NetworkMonitor, probe: PlatformProbe, scope: CoroutineScope) {
    val status: StateFlow<NetworkStatus?> = monitor.status().stateIn(scope, SharingStarted.Eagerly, null)

    /** Asked again after every change of the network. */
    val waysOut: StateFlow<WaysOut?> = status.map { probe.waysOut() }.stateIn(scope, SharingStarted.Eagerly, null)
}

data class DiagnosticsState(
    val running: Boolean = false,
    val report: SystemReport? = null,
    val database: DatabaseInfo? = null,
    val databaseProblems: List<String> = emptyList(),
    val failure: String? = null,
)

class DiagnosticsViewModel(
    private val reports: SystemReportService,
    private val database: DatabaseMaintenance,
    private val network: StateFlow<NetworkStatus?>,
    private val scope: CoroutineScope,
) {
    private val mutable = MutableStateFlow(DiagnosticsState())
    val state: StateFlow<DiagnosticsState> = mutable.asStateFlow()

    fun run() {
        if (mutable.value.running) return
        mutable.update { it.copy(running = true, failure = null) }
        scope.launch {
            try {
                val report = reports.collect()
                val info = database.info()
                mutable.value = DiagnosticsState(false, report, info, database.checkIntegrity())
            } catch (e: StorageException) {
                mutable.update { it.copy(running = false, failure = e.message) }
            }
        }
    }

    /** Text for a support request. Contains no names, addresses, servers, usernames or home folder paths. */
    fun shareableText(): String = buildString {
        val s = mutable.value
        appendLine("UniVPN ${AppVersion.name}")
        s.report?.let { report ->
            val p = report.platform
            appendLine(listOfNotNull(p.osName, p.osVersion, p.architecture, p.desktop).joinToString(" "))
            (report.checks + report.vpnSupport).forEach { appendLine("[${it.status}] ${it.title}: ${it.detail}") }
        }
        when (val n = network.value) {
            is NetworkStatus.Available -> with(n.snapshot) {
                appendLine("Internet: $connectivity, through ${primaryDevice?.kind ?: "nothing"}")
                appendLine("System VPNs: ${vpns.size}, active: ${vpns.count { it.state == SystemVpnState.ACTIVE }}, other tunnels: ${foreignTunnels.size}")
            }
            is NetworkStatus.Unavailable -> appendLine("Network: ${n.reason}")
            null -> Unit
        }
        s.database?.let { appendLine("Database: schema ${it.schemaVersion}, ${it.sizeBytes / 1024} KB, ${if (s.databaseProblems.isEmpty()) "healthy" else "damaged"}") }
    }.let(Redactor::redact)
}

data class SettingsState(
    val settings: AppSettings = AppSettings(),
    val vault: VaultStatus? = null,
    val autostart: Boolean = false,
    val autostartUnavailable: String? = null,
    val busy: Boolean = false,
)

class SettingsViewModel(
    private val service: SettingsService,
    private val profiles: ProfileService,
    private val vault: SecretVault,
    private val database: DatabaseMaintenance,
    private val autostart: AutostartManager,
    private val messages: Messages,
    private val scope: CoroutineScope,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mutable = MutableStateFlow(SettingsState(autostartUnavailable = autostart.unavailableReason))
    val state: StateFlow<SettingsState> = mutable.asStateFlow()

    init {
        scope.launch { service.observe().collect { s -> mutable.update { it.copy(settings = s) } } }
    }

    fun refresh() {
        scope.launch {
            val status = vault.status()
            val starts = autostart.isEnabled()
            mutable.update { it.copy(vault = status, autostart = starts) }
        }
    }

    fun change(transform: (AppSettings) -> AppSettings) {
        scope.launch {
            val result = service.update(transform)
            if (result is Outcome.Failed) messages.show(result.error)
        }
    }

    fun setAutostart(enabled: Boolean) {
        scope.launch {
            try {
                autostart.setEnabled(enabled)
            } catch (e: IOException) {
                log.warn("Could not change autostart", e)
                messages.show("UniVPN couldn't change the login setting. Check that your settings folder is writable.")
            }
            refresh()
        }
    }

    fun forgetCredentials() {
        scope.launch {
            when (val result = profiles.forgetAllCredentials()) {
                is Outcome.Ok -> messages.show(if (result.value == 0) "There were no saved credentials." else "Saved credentials removed.")
                is Outcome.Failed -> messages.show(result.error)
            }
        }
    }

    fun backup(target: Path) = storage {
        database.backupTo(target)
        "Backup saved. It doesn't contain passwords or keys."
    }

    fun restore(source: Path) = storage {
        database.restoreFrom(source)
        when (val result = profiles.reconcileCredentials()) {
            is Outcome.Ok -> if (result.value == 0) "Backup restored." else "Backup restored. Some profiles need their credentials entered again."
            is Outcome.Failed -> "Backup restored. Saved credentials couldn't be checked: ${result.error.message}"
        }
    }

    private fun storage(action: suspend () -> String) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true) }
        scope.launch {
            try {
                messages.show(action())
            } catch (e: StorageException) {
                log.warn("Backup or restore failed", e)
                messages.show(e.message)
            } finally {
                mutable.update { it.copy(busy = false) }
            }
        }
    }
}
