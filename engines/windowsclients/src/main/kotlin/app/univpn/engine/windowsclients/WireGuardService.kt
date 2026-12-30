package app.univpn.engine.windowsclients

import app.univpn.engine.EngineAvailability
import app.univpn.platform.windows.AdapterCounters
import app.univpn.platform.windows.Adapters
import app.univpn.platform.windows.Elevation
import app.univpn.platform.windows.ProtectedData
import app.univpn.platform.windows.ServiceStatus
import app.univpn.platform.windows.Services
import app.univpn.platform.windows.UserRegistry
import app.univpn.platform.windows.WindowsException
import app.univpn.platform.windows.WindowsRegistry
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** The one WireGuard tunnel of this account. */
interface WireGuardTunnel {
    /** Of the network adapter too. */
    val name: String
    fun availability(): EngineAvailability

    /** Null until [setUp] was done. */
    fun status(): ServiceStatus?

    /** Asks the user for administrator rights. False when they say no. */
    fun setUp(): Boolean
    fun start(config: String)

    /** The keys are needed only while it starts. */
    fun forgetConfig()
    fun stop()
    fun counters(): AdapterCounters?
}

/**
 * Uses the service that WireGuard for Windows has for each tunnel.
 * https://github.com/WireGuard/wireguard-windows/blob/master/docs/enterprise.md
 *
 * Adding that service needs an administrator, so UniVPN starts itself once with these rights, does only this and ends.
 * Afterwards the account can start and stop its tunnel. [launcher] is UniVPN's own program file. [folder] is private to the user.
 */
class WireGuardService(private val launcher: Path?, private val folder: Path, private val account: String = currentAccount(), private val computer: UserRegistry = WindowsRegistry.COMPUTER) : WireGuardTunnel {
    private val log = LoggerFactory.getLogger(javaClass)
    override val name = tunnel(account)
    private val service = SERVICE + name
    private val file = folder.resolve(name + SUFFIX).toAbsolutePath()

    override fun availability(): EngineAvailability =
        if (program(launcher, computer) != null) EngineAvailability.Available(null)
        else EngineAvailability.Missing("WireGuard isn't installed", "Download WireGuard for Windows from wireguard.com/install and install it. Then come back here.")

    override fun status(): ServiceStatus? = program(launcher, computer)?.let { Services.status(service, command(it, file)) }

    override fun setUp(): Boolean {
        // Without its own program file, UniVPN runs from the build, and whoever does that can give it the rights.
        val result = if (launcher == null) run(listOf(account, "$file"), null, computer) else Elevation.run(launcher, listOf(OPTION, account, "$file")) ?: return false
        if (result != 0 || status() == null) throw WindowsException("Setting up WireGuard", result)
        return true
    }

    override fun start(config: String) {
        val bytes = config.toByteArray()
        try {
            Files.write(file, ProtectedData.encrypt(bytes, name))
        } finally {
            bytes.fill(0)
        }
        Services.start(service)
    }

    override fun forgetConfig() {
        try {
            Files.deleteIfExists(file)
        } catch (e: IOException) {
            log.warn("Could not delete the encrypted settings of the tunnel: {}", e.javaClass.simpleName)
        }
    }

    override fun stop() = Services.stop(service)
    override fun counters(): AdapterCounters? = Adapters.counters(name)

    companion object {
        /** UniVPN started with this and administrator rights adds the service and ends. */
        const val OPTION = "--set-up-wireguard"
        private const val SERVICE = "WireGuardTunnel$"
        private const val SUFFIX = ".conf.dpapi"

        /** The result is 0, or the error number of Windows. Everything is checked again here, as this part has the rights. */
        fun run(arguments: List<String>, launcher: Path?, computer: UserRegistry = WindowsRegistry.COMPUTER): Int = try {
            val (account, config) = arguments
            val file = Path.of(config)
            require(arguments.size == 2 && file.isAbsolute && '"' !in config && file.fileName.toString() == tunnel(account) + SUFFIX)
            val program = checkNotNull(program(launcher, computer))
            Services.create(SERVICE + tunnel(account), "WireGuard Tunnel: ${tunnel(account)}", command(program, file), account, ownIdentity = true)
            0
        } catch (e: WindowsException) {
            e.code
        } catch (_: RuntimeException) {
            WRONG_ARGUMENTS
        }

        private const val WRONG_ARGUMENTS = 87

        private fun command(program: Path, file: Path) = "\"$program\" /tunnelservice \"$file\""

        /**
         * An installed WireGuard, or else the one that comes with UniVPN. Only from the folder that takes an administrator to change.
         * The registry says where it is, as anyone can set variables.
         */
        internal fun program(launcher: Path?, computer: UserRegistry): Path? = installed(computer) ?: launcher?.takeIf { ElevatedPart.isInstalled(it, computer) }?.resolveSibling(FOLDER)?.resolve(PROGRAM)?.takeIf(Files::isRegularFile)

        private const val FOLDER = "wireguard"
        private const val PROGRAM = "wireguard.exe"

        private fun installed(computer: UserRegistry): Path? = try {
            computer.text("SOFTWARE\\Microsoft\\Windows\\CurrentVersion", "ProgramFilesDir")?.let { Path.of(it, "WireGuard", PROGRAM) }?.takeIf(Files::isRegularFile)
        } catch (_: InvalidPathException) {
            null
        }

        /** Every account of a computer has a tunnel of its own. */
        internal fun tunnel(account: String) = "UniVPN-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(account.toByteArray()), 0, 4)

        internal fun currentAccount(): String = com.sun.security.auth.module.NTSystem().userSID
    }
}
