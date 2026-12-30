package app.univpn.engine.windowsclients

import app.univpn.domain.NetworkSyntax
import app.univpn.engine.Guard
import app.univpn.engine.KillSwitch
import app.univpn.engine.KillSwitchException
import app.univpn.platform.windows.Adapters
import app.univpn.platform.windows.BlockMarker
import app.univpn.platform.windows.UserRegistry
import app.univpn.platform.windows.WayOut
import app.univpn.platform.windows.WindowsException
import app.univpn.platform.windows.WindowsRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Gives orders to [KillSwitchHelper]. */
internal interface FilterControl {
    /** The answer to [order]. */
    fun send(order: String): String
}

/**
 * A kill switch made of Windows' own network filters. They don't depend on UniVPN's process, so they stay when the VPN drops
 * and even when UniVPN crashes. Changing them takes administrator rights, so a second copy of UniVPN does that. Windows asks
 * the user once, when it is first needed. The copy stays ready until UniVPN ends.
 *
 * It lets through: the VPN's servers, the local network, networks the user excluded, and the VPN itself.
 */
class KillSwitchForWindows internal constructor(
    /** Null when the user doesn't allow it. */
    private val start: () -> FilterControl?,
    private val marked: () -> Boolean,
    private val wayOut: () -> Boolean,
    private val adapter: (String) -> Long?,
    private val patience: Duration = 5.seconds,
) : KillSwitch {
    /** [launcher] is UniVPN's own program file. */
    constructor(launcher: Path?) : this({ ElevatedFilters.start(launcher) }, { BlockMarker.isSet }, WayOut::isOpen, Adapters::number)

    private val log = LoggerFactory.getLogger(javaClass)
    private val mutable = MutableStateFlow(false)
    override val blocking: StateFlow<Boolean> = mutable.asStateFlow()
    private val order = Mutex()
    private var control: FilterControl? = null

    override suspend fun enable(servers: List<String>, exclude: List<String>): Guard = withContext(Dispatchers.IO) {
        find()
        if (blocking.value) disable() // An older block would stop the lookup, and might let other servers through.
        if (blocking.value) throw KillSwitchException("The internet is still blocked from an earlier connection. Connect again and select Yes when Windows asks.")
        val addresses = servers.distinct().associateWith { lookUp(it) }
        try {
            send("block ${addresses.values.flatten().distinct().joinToString(",")} ${exclude.joinToString(",").ifEmpty { "-" }}")
            find()
            withTimeoutOrNull(patience) { while (wayOut()) delay(POLL) } ?: run {
                log.warn("Traffic still finds a way out")
                throw KillSwitchException("The kill switch doesn't work on this computer, because something else lets traffic out. UniVPN did not connect.")
            }
            if (!blocking.value) throw KillSwitchException("The kill switch was turned off outside UniVPN, so UniVPN did not connect.")
            Guard(addresses, ::through)
        } catch (e: KillSwitchException) {
            find()
            if (blocking.value) disable()
            throw e
        } catch (e: CancellationException) {
            withContext(NonCancellable) { find(); if (blocking.value) disable() }
            throw e
        }
    }

    private suspend fun through(device: String): Unit = withContext(Dispatchers.IO) {
        send("through ${adapter(device) ?: throw KillSwitchException("Windows doesn't show the VPN's network adapter, so the kill switch can't let it through.")}")
    }

    override suspend fun disable() = withContext(Dispatchers.IO) {
        try {
            send("open")
        } catch (e: KillSwitchException) {
            log.warn("Could not remove the kill switch: {}", e.message)
        }
        find()
    }

    override suspend fun find() = withContext(Dispatchers.IO) {
        try {
            mutable.value = marked()
        } catch (e: WindowsException) {
            log.warn("Could not look for the kill switch: {}, error {}", e.what, e.code)
        }
    }

    /** Starts the other copy if it isn't there, or not any more. */
    private suspend fun send(text: String) = order.withLock {
        val ready = control
        val answer = try {
            ready?.send(text)
        } catch (e: IOException) {
            log.warn("The part with administrator rights is gone: {}", e.message)
            control = null
            null
        } ?: begin().send(text)
        if (answer != "done") {
            log.error("The kill switch refused an order: {}", answer)
            throw KillSwitchException("Windows didn't accept the kill switch (${answer.removePrefix("failed ")}).")
        }
    }

    private fun begin(): FilterControl = try {
        start()?.also { control = it } ?: throw KillSwitchException("The kill switch needs an administrator's permission once. Try again and select Yes when Windows asks.")
    } catch (e: WindowsException) {
        log.error("Could not start the kill switch: {}, error {}", e.what, e.code)
        throw KillSwitchException("Windows couldn't start the kill switch (error ${e.code}). Restart the computer and try again.")
    } catch (e: IOException) {
        log.error("Could not start the kill switch", e)
        throw KillSwitchException("The kill switch couldn't be started. The logs have the details.")
    }

    /** Tries for a moment: right after an older block was removed, Windows may still remember that a name couldn't be found. */
    private suspend fun lookUp(host: String): List<String> {
        if (NetworkSyntax.isIp(host)) return listOf(host)
        return withTimeoutOrNull(patience) {
            while (true) {
                try {
                    // IPv4 first: every VPN type supports it.
                    return@withTimeoutOrNull InetAddress.getAllByName(host).map { it.hostAddress.substringBefore('%') }.sortedBy { ':' in it }
                } catch (_: UnknownHostException) {
                    delay(LOOKUP_PAUSE)
                }
            }
            @Suppress("UNREACHABLE_CODE") emptyList()
        } ?: throw KillSwitchException("The address of $host couldn't be found. Check your internet connection and the server address.")
    }

    private companion object {
        val POLL = 100.milliseconds
        val LOOKUP_PAUSE = 300.milliseconds
    }
}

/** Talks to [KillSwitchHelper] in a second copy of UniVPN. That copy ends when this one does. */
private class ElevatedFilters(private val part: ElevatedPart) : FilterControl {
    private val answers = part.line.apply { soTimeout = ANSWER_MILLIS }.getInputStream().bufferedReader()

    override fun send(order: String): String {
        part.send(listOf(order))
        return try {
            answers.readLine() ?: throw IOException("It ended without an answer")
        } catch (e: IOException) {
            // A late answer would be taken for the one to the next order.
            part.line.close()
            throw e
        }
    }

    companion object {
        private const val ANSWER_MILLIS = 30_000

        fun start(launcher: Path?, computer: UserRegistry = WindowsRegistry.COMPUTER): FilterControl? {
            if (launcher == null || !ElevatedPart.isInstalled(launcher, computer)) {
                throw KillSwitchException("The kill switch works only when UniVPN is installed with its installer, in the folder that Windows has for programs. Turn it off in the profile to connect.")
            }
            return ElevatedPart.start(launcher, Helper.KILL_SWITCH)?.let(::ElevatedFilters)
        }
    }
}
