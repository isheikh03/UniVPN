package app.univpn.engine.windowsclients

import app.univpn.platform.windows.Elevation
import app.univpn.platform.windows.ElevatedProgram
import app.univpn.platform.windows.ServiceState
import app.univpn.platform.windows.ServiceStatus
import app.univpn.platform.windows.Services
import app.univpn.platform.windows.UserRegistry
import app.univpn.platform.windows.WindowsException
import app.univpn.platform.windows.WindowsRegistry
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/** The parts of UniVPN that need administrator rights again and again. [option] starts them, and [word] is their name for `univpn-service.exe`. */
enum class Helper(internal val option: String, internal val word: String, internal val title: String) {
    COMPANY_VPN("--run-company-vpn", "vpn", "UniVPN: company VPN"),
    KILL_SWITCH("--run-kill-switch", "block", "UniVPN: kill switch"),
}

/**
 * Remembers that an administrator has allowed [Helper] for this account. For each of them there is a service that only this
 * account can start, and nobody without administrator rights can change. It runs `univpn-service.exe`, which starts UniVPN's own
 * program file with that one option. [launcher] is this file.
 */
class HelperService internal constructor(private val launcher: Path, private val helper: Helper, private val account: String = WireGuardService.currentAccount()) {
    private val name = name(account, helper)

    /** Null until [setUp] was done, and after UniVPN was moved to another folder. */
    private fun status(): ServiceStatus? = program(launcher)?.let { Services.status(name, command(it, helper)) }

    /** False also when Windows doesn't say. Then it asks once more. */
    internal val isReady: Boolean get() = try { status() != null } catch (_: WindowsException) { false }

    /** Asks the user for administrator rights. False when they say no. */
    private fun setUp(): Boolean {
        val result = Elevation.run(launcher, listOf(OPTION, account)) ?: return false
        if (result != 0 || !isReady) throw WindowsException("Remembering the permission", result)
        return true
    }

    /** Null when the user doesn't allow it. When Windows can't remember the permission, it asks each time, as for every other program. */
    internal fun start(arguments: List<String>): ElevatedProgram? {
        try {
            if (program(launcher) != null) return if (isReady || setUp()) run(arguments) else null
        } catch (e: WindowsException) {
            log.warn("Windows asks each time now, because: {}", e.message)
        }
        return Elevation.start(launcher, listOf(helper.option) + arguments)
    }

    private fun run(arguments: List<String>): ElevatedProgram {
        // The one before may still be ending.
        val end = System.nanoTime() + PATIENCE
        while (status()?.state != ServiceState.STOPPED && System.nanoTime() < end) Thread.sleep(PAUSE)
        if (status()?.state != ServiceState.STOPPED) throw WindowsException("Waiting for the service to stop", TIMEOUT)
        Services.start(name, arguments)
        return Running()
    }

    private inner class Running : ElevatedProgram {
        override val pid: Long get() = status()?.pid ?: 0
        override val isAlive: Boolean get() = (status()?.state ?: ServiceState.STOPPED) != ServiceState.STOPPED
        override fun result(millis: Int): Int? {
            val end = System.nanoTime() + millis * 1_000_000L
            while (true) {
                val now = status()
                if (now == null || now.state == ServiceState.STOPPED) return now?.error ?: 0
                if (System.nanoTime() >= end) return null
                Thread.sleep(PAUSE)
            }
        }
        override fun close() = Unit
    }

    companion object {
        /** UniVPN started with this and administrator rights adds the services for one account and ends. */
        const val OPTION = "--remember-permission"
        private val log = LoggerFactory.getLogger(HelperService::class.java)
        private const val PATIENCE = 10_000_000_000L
        private const val PAUSE = 50L
        private const val TIMEOUT = 1460
        private const val WRONG_ARGUMENTS = 87

        /** All at once, so that Windows asks only one time. The result is 0, or the error number of Windows. Everything is checked again here, as this part has the rights. */
        fun run(arguments: List<String>, launcher: Path?, computer: UserRegistry = WindowsRegistry.COMPUTER): Int = try {
            val account = arguments.single()
            require(launcher != null && ElevatedPart.isInstalled(launcher, computer))
            val program = checkNotNull(program(launcher))
            Helper.entries.forEach { Services.create(name(account, it), it.title, command(program, it), account) }
            0
        } catch (e: WindowsException) {
            e.code
        } catch (_: RuntimeException) {
            WRONG_ARGUMENTS
        }

        internal fun name(account: String, helper: Helper) = "${WireGuardService.tunnel(account)}-${helper.word}"
        internal fun command(program: Path, helper: Helper) = "\"$program\" ${helper.word}"
        private fun program(launcher: Path): Path? = launcher.resolveSibling("service").resolve("univpn-service.exe").takeIf(Files::isRegularFile)
    }
}
