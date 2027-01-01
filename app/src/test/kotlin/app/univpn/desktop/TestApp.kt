package app.univpn.desktop

import app.univpn.application.EngineRegistry
import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.VaultStatus
import app.univpn.application.updates.Release
import app.univpn.domain.AppSettings
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.desktop.model.UpdateTiming
import app.univpn.domain.SecretValue
import app.univpn.engine.Guard
import app.univpn.engine.KillSwitch
import app.univpn.persistence.Database
import app.univpn.persistence.SqliteSettingsRepository
import app.univpn.platform.AutostartManager
import app.univpn.platform.CheckStatus
import app.univpn.platform.Connectivity
import app.univpn.platform.DesktopNotice
import app.univpn.platform.DesktopShell
import app.univpn.platform.TrayContent
import app.univpn.platform.DeviceKind
import app.univpn.platform.DeviceState
import app.univpn.platform.DnsServers
import app.univpn.platform.IpRoute
import app.univpn.platform.NetworkDevice
import app.univpn.platform.NetworkMonitor
import app.univpn.platform.NetworkSnapshot
import app.univpn.platform.NetworkStatus
import app.univpn.platform.PlatformInfo
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemCheck
import app.univpn.platform.SystemThemeSource
import app.univpn.platform.SystemVpn
import app.univpn.platform.SystemVpnState
import app.univpn.platform.UpdateException
import app.univpn.platform.UpdateInstaller
import app.univpn.platform.UpdateSource
import app.univpn.platform.WaysOut
import app.univpn.platform.Websites
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.koin.dsl.module
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

class MemoryVault : SecretVault {
    val data = ConcurrentHashMap<Pair<ProfileId, SecretName>, String>()
    @Volatile var state: VaultStatus = VaultStatus.Ready("System keyring")
    override suspend fun status() = state
    override suspend fun put(profile: ProfileId, name: SecretName, value: SecretValue, label: String) {
        data[profile to name] = value.use { String(it) }
    }
    override suspend fun get(profile: ProfileId, name: SecretName) = data[profile to name]?.let(SecretValue::of)
    override suspend fun names(profile: ProfileId) = data.keys.filter { it.first == profile }.map { it.second }.toSet()
    override suspend fun delete(profile: ProfileId, name: SecretName) { data.remove(profile to name) }
    override suspend fun deleteAll(profile: ProfileId) { data.keys.removeIf { it.first == profile } }
}

class FakeShell : DesktopShell {
    override val showsTray = MutableStateFlow(false)
    override val openRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    @Volatile var tray: TrayContent? = null
    val notices = CopyOnWriteArrayList<DesktopNotice>()
    val withdrawn = AtomicInteger()
    override fun updateTray(content: TrayContent) { tray = content }
    override fun notify(notice: DesktopNotice) { notices += notice }
    override fun withdrawNotice() { withdrawn.incrementAndGet() }
    override fun close() = Unit
}

class FakeKillSwitch : KillSwitch {
    override val blocking = MutableStateFlow(false)
    override suspend fun enable(servers: List<String>, exclude: List<String>): Guard {
        blocking.value = true
        return Guard(servers.associateWith { listOf("192.0.2.10") })
    }
    override suspend fun disable() { blocking.value = false }
    override suspend fun find() = Unit
}

class FakeDesktop : DesktopActions {
    var configuration: Path? = null
    var copied: String? = null
    var profiles: Path? = null
    var opened: String? = null
    var hasBrowser = true
    override fun pickConfiguration() = configuration
    override fun pickBackup(): Path? = null
    override fun chooseBackupTarget(suggestedName: String): Path? = null
    override fun pickProfiles() = profiles
    override fun chooseProfilesTarget(suggestedName: String) = profiles
    override fun copy(text: String) { copied = text }
    override fun openFolder(folder: Path) = true
    override fun openLink(address: String): Boolean { if (hasBrowser) opened = address; return hasBrowser }
}

fun sampleNetwork(connectivity: Connectivity = Connectivity.FULL, vpn: SystemVpnState = SystemVpnState.INACTIVE): NetworkSnapshot {
    val wifi = NetworkDevice(
        "wlan0", DeviceKind.WIFI, DeviceState.CONNECTED, listOf("192.0.2.10/24"), listOf("192.0.2.1"), listOf(IpRoute("0.0.0.0/0", "192.0.2.1", 600)),
    )
    return NetworkSnapshot(
        connectivity, wifi, listOf(wifi, NetworkDevice("eth0", DeviceKind.ETHERNET, DeviceState.UNAVAILABLE)),
        listOf(DnsServers("wlan0", listOf("192.0.2.53"), emptyList(), false)),
        listOf(SystemVpn("u1", "Head office", "OpenVPN", vpn)), emptyList(),
    )
}

/** A website with a version that is signed with its own key, and a system that can install it. */
class FakeUpdates(news: String = "A faster start, and a new page with your connections.") : UpdateSource, UpdateInstaller {
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val publisher: PublicKey = keys.public
    private val content = ByteArray(1_000_000) { it.toByte() }
    private val notice: ByteArray
    @Volatile var online = true
    @Volatile var refusal: String? = null
    @Volatile var lastStep: () -> Unit = {}
    /** The download stops in the middle until this is open. */
    val gate = CountDownLatch(1)
    val installed = CopyOnWriteArrayList<Path>()
    override var ending: String? = ".test"

    init {
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))
        val text = "UniVPN 99.1.0\n$news\n$hash ${content.size} univpn-99.1.0.test\n".toByteArray()
        val signature = Signature.getInstance("Ed25519").run { initSign(keys.private); update(text); sign() }
        notice = Base64.getEncoder().encode(signature) + '\n'.code.toByte() + text
    }

    override fun open(name: String): InputStream = when {
        !online -> throw IOException("no network")
        name == Release.NOTICE -> notice.inputStream()
        else -> object : ByteArrayInputStream(content) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= content.size / 2) gate.await()
                return super.read(b, off, len)
            }
        }
    }

    override suspend fun install(file: Path): UpdateInstaller.FinalStep {
        refusal?.let { throw UpdateException(it) }
        check(Files.readAllBytes(file).contentEquals(content))
        installed.add(file)
        return UpdateInstaller.FinalStep { lastStep() }
    }
}

/** The real application with a temporary database. Only the operating system is replaced. */
class TestApp(
    val dir: Path, settings: AppSettings = AppSettings(onboardingCompleted = true), engines: EngineRegistry = EngineRegistry(emptyList()),
    realKillSwitch: KillSwitch? = null, updates: FakeUpdates? = null, lookAfter: Duration = 1.hours,
) : AutoCloseable {
    val vault = MemoryVault()
    val desktop = FakeDesktop()
    val shell = FakeShell()
    val killSwitch = FakeKillSwitch()
    @Volatile var websitesOpen = true
    @Volatile var websites: () -> Boolean = { websitesOpen }
    val network = MutableStateFlow<NetworkStatus>(NetworkStatus.Available(sampleNetwork()))
    val database = Database.open(dir.resolve("univpn.db"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val models: AppModels

    init {
        runBlocking { SqliteSettingsRepository(database).save(settings) }
        models = AppModels.create(appModule(database, scope, dir.resolve("updates")), module {
            single { updates?.publisher ?: Release.PUBLISHER }
            single<UpdateSource> { updates ?: UpdateSource { throw IOException("Tests stay offline") } }
            single<UpdateInstaller> { updates ?: FakeUpdates() }
            single { UpdateTiming(first = lookAfter) }
            single<SecretVault> { vault }
            single { engines }
            single<DesktopShell> { shell }
            single { Websites { websites() } }
            single { realKillSwitch ?: killSwitch }
            single<PlatformProbe> {
                object : PlatformProbe {
                    override fun platformInfo() = PlatformInfo("Ubuntu", "26.04", "x86-64", "GNOME")
                    override suspend fun waysOut() = WaysOut("wlan0", null)
                    override suspend fun checks() = listOf(
                        SystemCheck("network-manager", "NetworkManager", CheckStatus.OK, "Version 1.54.3 is running."),
                        SystemCheck("tun", "Tunnel device", CheckStatus.OK, "Your system can create VPN tunnels."),
                    )
                    override suspend fun vpnSupport() = listOf(
                        SystemCheck("vpn.wireguard", "WireGuard", CheckStatus.OK, "Built into your system."),
                        SystemCheck("vpn.openvpn", "OpenVPN", CheckStatus.OK, "Installed."),
                        SystemCheck("vpn.sstp", "SSTP", CheckStatus.ATTENTION, "Not installed.", "To use it, install the package network-manager-sstp."),
                        SystemCheck("vpn.pptp", "PPTP", CheckStatus.ATTENTION, "Installed, but PPTP is not secure."),
                    )
                }
            }
            single<NetworkMonitor> { object : NetworkMonitor { override fun status() = network } }
            single<SystemThemeSource> { object : SystemThemeSource { override fun prefersDark() = flowOf<Boolean?>(null) } }
            single<AutostartManager> {
                object : AutostartManager {
                    override val unavailableReason = "Available when UniVPN is installed from its package."
                    override suspend fun isEnabled() = false
                    override suspend fun setEnabled(enabled: Boolean) = Unit
                }
            }
        })
    }

    override fun close() {
        scope.cancel()
        database.close()
    }
}
