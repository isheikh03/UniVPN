package app.univpn.desktop

import app.univpn.application.ConnectionCoordinator
import app.univpn.application.EngineRegistry
import app.univpn.application.ProfileService
import app.univpn.application.SettingsService
import app.univpn.application.SystemReportService
import app.univpn.application.importing.ConfigImportService
import app.univpn.application.ports.DatabaseMaintenance
import app.univpn.application.ports.GroupRepository
import app.univpn.application.ports.HistoryRepository
import app.univpn.application.ports.ProfileRepository
import app.univpn.application.ports.SecretVault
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
import app.univpn.engine.KillSwitch
import app.univpn.engine.networkmanager.OpenConnectEngine
import app.univpn.engine.networkmanager.OpenVpnEngine
import app.univpn.engine.networkmanager.PluginEngine
import app.univpn.engine.networkmanager.RouteGuard
import app.univpn.engine.networkmanager.WireGuardEngine
import app.univpn.engine.proxy.ProxyEngine
import app.univpn.engine.proxy.ShadowsocksEngine
import app.univpn.engine.proxy.SshEngine
import app.univpn.persistence.Database
import app.univpn.persistence.SqliteGroupRepository
import app.univpn.persistence.SqliteHistoryRepository
import app.univpn.persistence.SqliteProfileRepository
import app.univpn.persistence.SqliteSettingsRepository
import app.univpn.platform.AutostartManager
import app.univpn.platform.DesktopShell
import app.univpn.platform.NetworkMonitor
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemProxy
import app.univpn.platform.SystemThemeSource
import app.univpn.platform.linux.GnomeProxy
import app.univpn.platform.linux.LinuxPlatformProbe
import app.univpn.platform.linux.NetworkManagerMonitor
import app.univpn.platform.linux.PortalThemeSource
import app.univpn.platform.linux.SessionDesktop
import app.univpn.platform.linux.XdgAutostart
import app.univpn.security.SecretServiceVault
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import org.koin.core.Koin
import org.koin.core.module.Module
import org.koin.dsl.koinApplication
import org.koin.dsl.module

/** Adapters for the operating system. Another platform supplies its own version of this module. */
fun linuxModule(data: Path): Module = module {
    single<SecretVault> { SecretServiceVault() }
    single<PlatformProbe> { LinuxPlatformProbe() }
    single<SystemThemeSource> { PortalThemeSource() }
    single<NetworkMonitor> { NetworkManagerMonitor() }
    single<DesktopShell> { SessionDesktop() }
    single<SystemProxy> { GnomeProxy(data.resolve("system-proxy")) }
    single {
        EngineRegistry(
            listOf(
                WireGuardEngine(get()), OpenVpnEngine(get()), OpenConnectEngine(get(), data.resolve("trusted_servers")),
                SshEngine(get(), data.resolve("known_hosts")), ProxyEngine(get()), ShadowsocksEngine(get()),
            ) + PluginEngine.all(get()),
        )
    }
    single<KillSwitch> { RouteGuard() }
    single<AutostartManager> {
        // Set by the packaged launcher; absent when running from the build.
        // An AppImage runs from a temporary folder, so its own file is what must be started next time.
        XdgAutostart(XdgAutostart.configHome(), (System.getenv("APPIMAGE") ?: System.getProperty("jpackage.app-path"))?.let(Path::of))
    }
}

fun appModule(database: Database, scope: CoroutineScope): Module = module {
    single<DatabaseMaintenance> { database }
    single<ProfileRepository> { SqliteProfileRepository(database) }
    single<GroupRepository> { SqliteGroupRepository(database) }
    single<HistoryRepository> { SqliteHistoryRepository(database) }
    single<SettingsRepository> { SqliteSettingsRepository(database) }

    single { ConnectionCoordinator(get(), get(), get(), get(), get(), get(), scope, get()) }
    single { ProfileService(get(), get(), get()) }
    single { SettingsService(get(), get()) }
    single { SystemReportService(get(), get(), get()) }
    single { ConfigImportService() }

    single { Messages() }
    single { Navigator() }
    single { ShellViewModel(get(), get(), get(), scope) }
    single { NetworkViewModel(get(), get(), scope) }
    single { DashboardViewModel(get(), get(), get(), get(), get<NetworkViewModel>().status, scope) }
    single { ProfilesViewModel(get(), get(), get<ConnectionCoordinator>().state, get(), scope) }
    single { AddVpnViewModel(get(), get(), get(), get(), get(), scope) }
    single { GuideViewModel(get(), scope) }
    single { BackgroundModel(get(), get(), get(), get(), scope) }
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
    val addVpn: AddVpnViewModel = koin.get()
    val guide: GuideViewModel = koin.get()
    val history: HistoryViewModel = koin.get()
    val diagnostics: DiagnosticsViewModel = koin.get()
    val settings: SettingsViewModel = koin.get()
    val engines: EngineRegistry = koin.get()
    val connections: ConnectionCoordinator = koin.get()
    val background: BackgroundModel = koin.get()
    val shellAccess: DesktopShell = koin.get()

    companion object {
        fun create(vararg modules: Module) = AppModels(koinApplication { modules(*modules) }.koin)
    }
}
