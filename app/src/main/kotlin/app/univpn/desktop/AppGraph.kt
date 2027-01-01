package app.univpn.desktop

import app.univpn.application.ConnectionCoordinator
import app.univpn.application.EngineRegistry
import app.univpn.application.ProfileService
import app.univpn.application.SettingsService
import app.univpn.application.SystemReportService
import app.univpn.application.importing.ConfigImportService
import app.univpn.application.transfer.ProfileTransferService
import app.univpn.application.updates.Release
import app.univpn.application.updates.UpdateService
import app.univpn.application.ports.DatabaseMaintenance
import app.univpn.application.ports.GroupRepository
import app.univpn.application.ports.HistoryRepository
import app.univpn.application.ports.ProfileRepository
import app.univpn.application.ports.SettingsRepository
import app.univpn.desktop.model.AddVpnViewModel
import app.univpn.desktop.model.BackgroundModel
import app.univpn.desktop.model.DashboardViewModel
import app.univpn.desktop.model.DiagnosticsViewModel
import app.univpn.desktop.model.GuideViewModel
import app.univpn.desktop.model.HistoryViewModel
import app.univpn.desktop.model.Messages
import app.univpn.desktop.model.Navigator
import app.univpn.desktop.model.NetworkViewModel
import app.univpn.desktop.model.ProfilesViewModel
import app.univpn.desktop.model.SettingsViewModel
import app.univpn.desktop.model.ShellViewModel
import app.univpn.desktop.model.TransferViewModel
import app.univpn.desktop.model.UpdateTiming
import app.univpn.desktop.model.UpdateViewModel
import app.univpn.persistence.Database
import app.univpn.persistence.SqliteGroupRepository
import app.univpn.persistence.SqliteHistoryRepository
import app.univpn.persistence.SqliteProfileRepository
import app.univpn.persistence.SqliteSettingsRepository
import app.univpn.platform.DesktopShell
import kotlinx.coroutines.CoroutineScope
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.nio.file.Path

/** [updates] is the folder for new versions of UniVPN while they are installed. */
fun appModule(database: Database, scope: CoroutineScope, updates: Path): Module = module {
    single<DatabaseMaintenance> { database }
    single<ProfileRepository> { SqliteProfileRepository(database) }
    single<GroupRepository> { SqliteGroupRepository(database) }
    single<HistoryRepository> { SqliteHistoryRepository(database) }
    single<SettingsRepository> { SqliteSettingsRepository(database) }

    single { ConnectionCoordinator(get(), get(), get(), get(), get(), get(), scope, get()) }
    single { ProfileService(get(), get(), get()) }
    single { ProfileTransferService(get(), get(), get(), get()) }
    single { SettingsService(get(), get()) }
    single { SystemReportService(get(), get(), get()) }
    single { ConfigImportService() }

    single { Messages() }
    single { Navigator() }
    single { ShellViewModel(get(), get(), get(), scope) }
    single { NetworkViewModel(get(), get(), scope) }
    single { DashboardViewModel(get(), get(), get(), get(), get<NetworkViewModel>().status, get(), scope) }
    single { ProfilesViewModel(get(), get(), get<ConnectionCoordinator>().state, get(), scope) }
    single { TransferViewModel(get(), get(), get(), scope) }
    single { AddVpnViewModel(get(), get(), get(), get(), get(), scope) }
    single { GuideViewModel(get(), scope) }
    single { BackgroundModel(get(), get(), get(), get(), scope) }
    single { UpdateViewModel(UpdateService(AppVersion.name, get(), get(), updates, getOrNull() ?: Release.PUBLISHER), get(), get(), scope, getOrNull() ?: UpdateTiming()) }
    single { HistoryViewModel(get(), get(), scope) }
    single { DiagnosticsViewModel(get(), get(), get<NetworkViewModel>().status, scope) }
    single { SettingsViewModel(get(), get(), get(), get(), get(), get(), scope) }
}

/** View models live as long as the window, so every screen keeps its state while the user moves around. */
class AppModels(koin: Koin) {
    val shell: ShellViewModel = koin.get()
    val navigator: Navigator = koin.get()
    val messages: Messages = koin.get()
    val network: NetworkViewModel = koin.get()
    val dashboard: DashboardViewModel = koin.get()
    val profiles: ProfilesViewModel = koin.get()
    val transfer: TransferViewModel = koin.get()
    val addVpn: AddVpnViewModel = koin.get()
    val guide: GuideViewModel = koin.get()
    val history: HistoryViewModel = koin.get()
    val diagnostics: DiagnosticsViewModel = koin.get()
    val settings: SettingsViewModel = koin.get()
    val engines: EngineRegistry = koin.get()
    val connections: ConnectionCoordinator = koin.get()
    val background: BackgroundModel = koin.get()
    val update: UpdateViewModel = koin.get()
    val shellAccess: DesktopShell = koin.get()

    companion object {
        fun create(vararg modules: Module) = AppModels(koinApplication { modules(*modules) }.koin)
    }
}
