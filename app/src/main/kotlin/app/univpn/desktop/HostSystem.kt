package app.univpn.desktop

import androidx.compose.runtime.staticCompositionLocalOf
import app.univpn.application.EngineRegistry
import app.univpn.application.ports.SecretVault
import app.univpn.engine.Guard
import app.univpn.engine.KillSwitch
import app.univpn.engine.KillSwitchException
import app.univpn.engine.networkmanager.OpenConnectEngine
import app.univpn.engine.networkmanager.OpenVpnEngine
import app.univpn.engine.networkmanager.PluginEngine
import app.univpn.engine.networkmanager.RouteGuard
import app.univpn.engine.networkmanager.WireGuardEngine
import app.univpn.engine.proxy.ProxyEngine
import app.univpn.engine.proxy.LinuxShadowsocks
import app.univpn.engine.proxy.ShadowsocksEngine
import app.univpn.engine.proxy.SshEngine
import app.univpn.engine.proxy.WindowsShadowsocks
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
import app.univpn.engine.remoteaccess.RemoteAccessEngine
import app.univpn.engine.windowsclients.OpenConnectForWindows
import app.univpn.engine.windowsclients.OpenConnectHelper
import app.univpn.engine.windowsclients.OpenVpnForWindows
import app.univpn.engine.windowsclients.OpenVpnService
import app.univpn.engine.windowsclients.WireGuardForWindows
import app.univpn.engine.windowsclients.WireGuardService
import app.univpn.platform.windows.Adapters
import app.univpn.platform.windows.ChildProcesses
import app.univpn.platform.windows.WindowsAutostart
import app.univpn.platform.windows.WindowsNetworkMonitor
import app.univpn.platform.windows.WindowsPlatformProbe
import app.univpn.platform.windows.WindowsProxy
import app.univpn.platform.windows.WindowsRemoteAccess
import app.univpn.platform.windows.WindowsThemeSource
import app.univpn.security.CredentialManagerVault
import app.univpn.security.SecretServiceVault
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.core.module.Module
import org.koin.dsl.module

/** Everything about UniVPN that differs between operating systems is chosen here, and nowhere else. */
interface HostSystem {
    val paths: AppPaths

    /** The adapters for the operating system. What they keep is stored in [paths]. */
    fun module(paths: AppPaths): Module

    /** Asks the copy that already runs to show its window. False when it doesn't answer. */
    fun openRunning(): Boolean

    /** Does a single step without a window, if UniVPN was started for one. Null for an ordinary start, or else the result of the program. */
    fun singleStep(arguments: List<String>): Int? = null

    /** Where passwords are kept, in words that users of this system know, to use after "in" or "from". */
    val vaultName: String

    /** For the About page: what works in this version. */
    val state: String

    companion object {
        /** Null on systems that UniVPN has no version for. */
        fun detect(name: String = System.getProperty("os.name")): HostSystem? = when {
            name.startsWith("Linux") -> LinuxHost
            name.startsWith("Windows") -> WindowsHost
            else -> null
        }

        /** Set by the packaged launcher; absent when running from the build. */
        internal fun launcher(): String? = System.getProperty("jpackage.app-path")
    }
}

/** Lets screens use the right words. */
val LocalHost = staticCompositionLocalOf<HostSystem> { LinuxHost }

object LinuxHost : HostSystem {
    override val paths get() = AppPaths.forLinux()
    override val vaultName = "your system keyring"
    override val state = "This is an early version. It runs on Linux and connects every VPN type it offers except PPTP, which is not secure."
    override fun openRunning() = SessionDesktop.openRunning()

    override fun module(paths: AppPaths): Module = module {
        val data = paths.data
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
                    SshEngine(get(), data.resolve("known_hosts")), ProxyEngine(get()), ShadowsocksEngine(get(), LinuxShadowsocks()),
                ) + PluginEngine.all(get()),
            )
        }
        single<KillSwitch> { RouteGuard() }
        // An AppImage runs from a temporary folder, so its own file is what must be started next time.
        single<AutostartManager> { XdgAutostart(XdgAutostart.configHome(), (System.getenv("APPIMAGE") ?: HostSystem.launcher())?.let(Path::of)) }
    }
}

/** Windows has a VPN client of its own for some types, and SSH and proxies need nothing from it. OpenVPN, WireGuard and Shadowsocks use their official programs, AnyConnect and Fortinet the OpenConnect that comes with UniVPN. */
object WindowsHost : HostSystem {
    override val paths get() = AppPaths.forWindows()
    override val vaultName = "Windows Credential Manager"
    override val state = "This is an early version for Windows. SSH tunnels and SOCKS5, HTTP and HTTPS proxies connect. IKEv2, L2TP, SSTP, OpenVPN, WireGuard and Shadowsocks are still being tested and can fail. AnyConnect and Fortinet are new and haven't been tested on Windows. IPsec with a group name can be saved, but not connected yet."
    override fun openRunning() = SecondStart.request(paths.data)
    override fun singleStep(arguments: List<String>) = when (arguments.firstOrNull()) {
        WireGuardService.OPTION -> WireGuardService.run(arguments.drop(1))
        OpenConnectHelper.OPTION -> OpenConnectHelper.run(arguments.drop(1), HostSystem.launcher()?.let(Path::of))
        WindowsProxy.OPTION -> WindowsProxy.run(arguments.drop(1), proxyJournal(paths.data))
        else -> null
    }

    override fun module(paths: AppPaths): Module = module {
        val data = paths.data
        single<SecretVault> { CredentialManagerVault() }
        single<PlatformProbe> { WindowsPlatformProbe() }
        single<SystemThemeSource> { WindowsThemeSource() }
        single<NetworkMonitor> { WindowsNetworkMonitor() }
        single<DesktopShell> { AwtShell(data) }
        single<SystemProxy> { WindowsProxy(proxyJournal(data), HostSystem.launcher()?.let(Path::of)) }
        single {
            EngineRegistry(
                RemoteAccessEngine.all(WindowsRemoteAccess(data.resolve("connections.pbk")), get(), Adapters::read) +
                    listOf(
                        WireGuardForWindows(WireGuardService(HostSystem.launcher()?.let(Path::of), data), get(), Adapters::read),
                        OpenVpnForWindows(OpenVpnService(), data, get(), Adapters::read),
                        OpenConnectForWindows(HostSystem.launcher()?.let(Path::of), data, data.resolve("trusted_servers"), get()),
                        SshEngine(get(), data.resolve("known_hosts")), ProxyEngine(get()),
                        ShadowsocksEngine(get(), WindowsShadowsocks(programs(data), data, adopt = ChildProcesses::adopt)),
                    ),
            )
        }
        single<KillSwitch> { NoKillSwitch }
        single<AutostartManager> { WindowsAutostart(HostSystem.launcher()?.let(Path::of)) }
    }
}

/** For programs that have no installer. It exists from the start, so that users find it when they are told to put something there. */
private fun programs(data: Path): Path = data.resolve("programs").also(Files::createDirectories)

private fun proxyJournal(data: Path): Path = data.resolve("system-proxy")

/** No engine for Windows offers the kill switch yet, so it is never shown there. If something asks anyway, it must not seem to work. */
internal object NoKillSwitch : KillSwitch {
    override val blocking: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
    override suspend fun enable(servers: List<String>, exclude: List<String>): Guard = throw KillSwitchException("The kill switch doesn't work on Windows yet. Turn it off in the profile to connect.")
    override suspend fun disable() = Unit
    override suspend fun find() = Unit
}
