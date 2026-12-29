package app.univpn.platform.macos

import app.univpn.platform.AutostartManager
import app.univpn.platform.CheckStatus
import app.univpn.platform.PlatformInfo
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemCheck
import app.univpn.platform.SystemProxy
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
import java.net.NetworkInterface
import java.nio.channels.DatagramChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Reads facts about macOS only and changes nothing. */
class MacPlatformProbe(private val version: String? = System.getProperty("os.version")) : PlatformProbe {
    override fun platformInfo() = PlatformInfo("macOS", version, System.getProperty("os.arch").let { if (it == "aarch64") "Apple silicon" else "Intel" }, desktop = null)

    override suspend fun checks(): List<SystemCheck> {
        val main = version?.substringBefore('.')?.toIntOrNull()
        return listOf(
            if (main == null || main >= OLDEST) SystemCheck("macos", "macOS version", CheckStatus.OK, "This version of macOS is supported.")
            else SystemCheck("macos", "macOS version", CheckStatus.ATTENTION, "This version of macOS is too old.", "UniVPN needs macOS $OLDEST or newer."),
        )
    }

    /** UniVPN doesn't use the VPN parts of macOS, so it says nothing about them. */
    override suspend fun vpnSupport(): List<SystemCheck> = emptyList()

    override suspend fun waysOut() = withContext(Dispatchers.IO) { WaysOut(wayOut("1.1.1.1"), wayOut("2606:4700:4700::1111")) }

    /** For UDP, "connect" only looks up the route and sends nothing. */
    private fun wayOut(target: String): String? = try {
        DatagramChannel.open().use {
            it.connect(InetSocketAddress(InetAddress.getByName(target), 53))
            NetworkInterface.getByInetAddress((it.localAddress as InetSocketAddress).address)?.name
        }
    } catch (_: IOException) {
        null
    }

    private companion object {
        /** The WireGuard that comes with UniVPN needs at least this one. The same is in packaging/macos/Info.plist. */
        const val OLDEST = 12
    }
}

/** Follows "Appearance" in the System Settings. While that is "Auto", macOS notes here what it shows at the moment. */
class MacThemeSource internal constructor(private val style: () -> String?, private val pause: Duration) : SystemThemeSource {
    constructor() : this(::current, 3.seconds)

    override fun prefersDark(): Flow<Boolean?> = flow {
        while (true) {
            emit(style() == "Dark")
            delay(pause)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    private companion object {
        val SETTING = AppleFunction(AppleLibrary.CORE_FOUNDATION, "CFPreferencesCopyAppValue", POINTER, POINTER, POINTER)

        /** Nothing is noted for the light appearance. */
        fun current(): String? = AppleValues().use { apple ->
            apple.read(apple.own(SETTING.pointer(apple.of("AppleInterfaceStyle"), AppleLibrary.CORE_FOUNDATION.constant("kCFPreferencesAnyApplication")))) as? String
        }
    }
}

/** Starts UniVPN at sign-in through a file in the user's own folder for that, which macOS reads at the next sign-in. */
class MacAutostart(private val launcher: Path?, private val agents: Path = Path.of(System.getProperty("user.home"), "Library", "LaunchAgents")) : AutostartManager {
    private val entry = agents.resolve("$LABEL.plist")

    override val unavailableReason: String? = when {
        launcher == null -> "Available when UniVPN is installed from its package."
        // From a disk image, or from a hidden copy that macOS makes of programs that were never moved after their download.
        launcher.startsWith("/Volumes") || launcher.any { "$it" == "AppTranslocation" } -> "Move UniVPN to your Applications folder first, and start it from there."
        else -> null
    }

    override suspend fun isEnabled(): Boolean = withContext(Dispatchers.IO) { Files.isRegularFile(entry) }

    override suspend fun setEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        if (!enabled) {
            Files.deleteIfExists(entry)
            return@withContext
        }
        val program = checkNotNull(launcher) { "Autostart needs an installed launcher" }.toString().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        Files.createDirectories(agents)
        Files.writeString(
            entry,
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
                <key>Label</key>
                <string>$LABEL</string>
                <key>ProgramArguments</key>
                <array>
                    <string>$program</string>
                    <string>${AutostartManager.BACKGROUND}</string>
                </array>
                <key>RunAtLoad</key>
                <true/>
                <key>ProcessType</key>
                <string>Interactive</string>
            </dict>
            </plist>
            """.trimIndent() + "\n",
        )
        Unit
    }

    private companion object {
        /** Also the name of the program in packaging/macos. */
        const val LABEL = "app.univpn.UniVPN"
    }
}

/** macOS lets only administrators change its proxy setting. That needs a helper, which UniVPN doesn't have there yet. */
object MacProxy : SystemProxy {
    override val unavailableReason = "UniVPN can't change the proxy setting of macOS yet. Set up your programs by hand, or enter the address in System Settings under Network, your connection, Details, Proxies."
    override suspend fun use(port: Int): AutoCloseable = throw IOException(unavailableReason)
    override suspend fun recover() = Unit
}
