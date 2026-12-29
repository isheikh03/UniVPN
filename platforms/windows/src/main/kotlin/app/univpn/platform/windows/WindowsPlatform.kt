package app.univpn.platform.windows

import app.univpn.platform.AutostartManager
import app.univpn.platform.CheckStatus
import app.univpn.platform.PlatformInfo
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemCheck
import app.univpn.platform.SystemThemeSource
import app.univpn.platform.WaysOut
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Reads facts about Windows only and changes nothing. */
class WindowsPlatformProbe internal constructor(private val computer: UserRegistry, private val adapters: () -> List<Adapter>) : PlatformProbe {
    constructor() : this(WindowsRegistry.COMPUTER, Adapters::read)

    private val build: Int? get() = computer.text(VERSION, "CurrentBuildNumber")?.toIntOrNull()

    override fun platformInfo() = PlatformInfo(
        System.getProperty("os.name"),
        listOfNotNull(computer.text(VERSION, "DisplayVersion"), build?.let { "(build $it)" }).joinToString(" ").ifEmpty { null },
        System.getProperty("os.arch").let { if (it == "amd64") "x86-64" else it }, desktop = null,
    )

    override suspend fun checks(): List<SystemCheck> = withContext(Dispatchers.IO) {
        val build = build
        listOf(
            if (build == null || build >= OLDEST) SystemCheck("windows", "Windows version", CheckStatus.OK, "This version of Windows is supported.")
            else SystemCheck("windows", "Windows version", CheckStatus.ATTENTION, "This version of Windows is too old.", "UniVPN needs Windows 10 version 1809 or newer."),
        )
    }

    /** UniVPN can't use Windows' own VPN parts yet, so it says nothing about them. */
    override suspend fun vpnSupport(): List<SystemCheck> = emptyList()

    override suspend fun waysOut() = withContext(Dispatchers.IO) { WaysOut(wayOut("1.1.1.1"), wayOut("2606:4700:4700::1111")) }

    /** For UDP, "connect" only looks up the route and sends nothing. */
    private fun wayOut(target: String): String? = try {
        val local = DatagramChannel.open().use {
            it.connect(InetSocketAddress(InetAddress.getByName(target), 53))
            (it.localAddress as InetSocketAddress).address.hostAddress.substringBefore('%')
        }
        adapters().firstOrNull { a -> a.device.addresses.any { it.substringBeforeLast('/') == local } }?.device?.name
    } catch (_: IOException) {
        null
    }

    private companion object {
        const val VERSION = "SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion"
        const val OLDEST = 17_763
    }
}

/** Follows "Choose your app mode" in the Windows settings. */
class WindowsThemeSource(private val user: UserRegistry = WindowsRegistry.USER, private val pause: Duration = 3.seconds) : SystemThemeSource {
    override fun prefersDark(): Flow<Boolean?> = flow {
        while (true) {
            emit(user.number("Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "AppsUseLightTheme")?.let { it == 0 })
            delay(pause)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)
}

/** Starts UniVPN at sign-in through the user's own list of startup programs. */
class WindowsAutostart(private val launcher: Path?, private val user: UserRegistry = WindowsRegistry.USER) : AutostartManager {
    override val unavailableReason: String? = if (launcher == null) "Available when UniVPN is installed from its package." else null

    /** Task Manager doesn't remove an entry that the user turns off. It notes that elsewhere, with an odd first byte. */
    override suspend fun isEnabled(): Boolean = withContext(Dispatchers.IO) {
        user.text(RUN, NAME) != null && (user.bytes(APPROVED, NAME)?.firstOrNull() ?: 0) % 2 == 0
    }

    override suspend fun setEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext user.remove(RUN, NAME)
        user.setText(RUN, NAME, "\"${checkNotNull(launcher) { "Autostart needs an installed launcher" }}\" ${AutostartManager.BACKGROUND}")
        user.remove(APPROVED, NAME)
    }

    private companion object {
        const val NAME = "UniVPN"
        const val RUN = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
        const val APPROVED = "Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\StartupApproved\\Run"
    }
}
