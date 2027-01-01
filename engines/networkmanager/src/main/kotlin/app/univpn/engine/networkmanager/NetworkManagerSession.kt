package app.univpn.engine.networkmanager

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.TunnelInfo
import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import app.univpn.engine.networkmanager.dbus.ControlApi
import app.univpn.platform.linux.Addresses
import app.univpn.platform.linux.Buses
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.freedesktop.NetworkManager.ConnectionNotActive
import org.freedesktop.NetworkManager.ConnectionNotAvailable
import org.freedesktop.NetworkManager.PermissionDenied
import org.freedesktop.NetworkManager.SecretAgent
import org.freedesktop.NetworkManager.Settings
import org.freedesktop.NetworkManager.UnknownConnection
import org.freedesktop.NetworkManager.UnknownDevice
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.errors.ServiceUnknown
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.interfaces.DBus
import org.freedesktop.dbus.interfaces.DBusSigHandler
import org.freedesktop.dbus.interfaces.Properties
import org.freedesktop.dbus.matchrules.DBusMatchRuleBuilder
import org.freedesktop.dbus.messages.DBusSignal
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal typealias NmSettings = Map<String, Map<String, Variant<*>>>

internal sealed interface SecretAnswer {
    class Values(val secrets: Map<String, Variant<*>>) : SecretAnswer
    class Stop(val ended: EngineEvent.Ended) : SecretAnswer
}

/**
 * WireGuard interfaces are up at once, with or without a server. [knock] sends something through the
 * tunnel; the kernel counts received bytes only after the server has proven its key.
 */
internal class Handshake(val knock: () -> Unit)

internal class Limit(val time: Duration, val ended: EngineEvent.Ended)

/** One connection for NetworkManager to run. */
internal class ActivationRequest(
    val uuid: String,
    val settings: NmSettings,
    /** The settings section that holds secrets. */
    val secretSection: String,
    /** The interface name when it is known beforehand; otherwise it is found by its address. */
    val device: String?,
    val onConnected: () -> Unit = {},
    /** Needed when NetworkManager cannot tell whether the server answers. */
    val handshake: Handshake? = null,
    /** The bus name of a plugin that serves one connection at a time. Until it has quit, it would turn down the next one. */
    val soleService: String? = null,
    /** The plugin has an account of its own, which the bus may not know yet. See [Runner.refreshBus]. */
    val ownAccount: Boolean = false,
    /** Ends an attempt that hangs after everything that could go wrong at the server has gone right. */
    val limit: Limit? = null,
    /** Knows better than [EndReasons] what a failed attempt means, given NetworkManager's reason and whether the plugin blamed the sign-in. */
    val explain: suspend (reason: Int, signIn: Boolean) -> EngineEvent.Ended? = { _, _ -> null },
    /** [again] means NetworkManager refused the values it already has. */
    val secrets: suspend (hints: List<String>, again: Boolean) -> SecretAnswer,
)

/**
 * Runs one temporary NetworkManager connection. It exists only in memory and is bound to this D-Bus
 * client, so NetworkManager removes it by itself if UniVPN crashes.
 */
internal class NetworkManagerSession(
    private val connect: () -> DBusConnection = Buses::system,
    private val system: TunnelSystem = TunnelSystem(),
    private val tick: Duration = 1.seconds,
    private val handshakeTimeout: Duration = 25.seconds,
    /** The interface that reaches the server. Null leaves the choice to NetworkManager, which takes the main connection. */
    private val through: String? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private sealed interface Change {
        data class State(val path: String, val vpn: Boolean, val state: Int, val reason: Int) : Change
        data object ManagerGone : Change
        data class Stop(val ended: EngineEvent.Ended) : Change
    }

    fun run(request: ActivationRequest): Flow<EngineEvent> = channelFlow {
        send(
            try {
                connect().use { bus -> Runner(bus, request, this) { send(it) }.run() }
            } catch (e: DBusException) {
                log.info("No system bus: {}", e.message)
                NOT_RUNNING
            },
        )
    }.flowOn(Dispatchers.IO)

    /** Deletes connections of an earlier UniVPN that NetworkManager did not remove itself. */
    fun removeLeftovers(isOwn: (NmSettings) -> Boolean): Int = connect().use { bus ->
        bus.getRemoteObject(NM, SETTINGS, ControlApi.Settings::class.java).ListConnections().count { path ->
            try {
                val saved = bus.getRemoteObject(NM, path.path, ControlApi.Connection::class.java)
                isOwn(saved.GetSettings()).also { if (it) saved.Delete() }
            } catch (_: DBusExecutionException) {
                false // Another user's connection.
            }
        }
    }

    private inner class Runner(
        private val bus: DBusConnection,
        private val request: ActivationRequest,
        private val scope: CoroutineScope,
        private val emit: suspend (EngineEvent) -> Unit,
    ) {
        private val changes = Channel<Change>(Channel.UNLIMITED)
        private val daemon = bus.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus::class.java)
        private val manager = bus.getRemoteObject(NM, ROOT, ControlApi.Manager::class.java)
        private val agents = bus.getRemoteObject(NM, AGENTS, ControlApi.AgentManager::class.java)
        private var active: String? = null
        private var saved: String? = null
        private var devicesBefore = emptySet<String>()
        @Volatile private var connected = false

        /** NetworkManager reported the end itself, so there is nothing left to stop. */
        private var over = false

        /** Credentials were given, and since then used to contact the server. */
        @Volatile private var answered = false
        @Volatile private var tried = false

        /** The plugin itself said that the sign-in failed. NetworkManager often doesn't pass that on. */
        @Volatile private var signInFailed = false

        suspend fun run(): EngineEvent.Ended {
            if (!daemon.NameHasOwner(NM)) return NOT_RUNNING
            try {
                watch()
                if (request.ownAccount) refreshBus()
                bus.exportObject(AGENT, Agent())
                agents.RegisterWithCapabilities("app.univpn", UInt32(HINTS))
                activate()
                return follow()
            } catch (e: DBusExecutionException) {
                log.warn("NetworkManager refused the request: {} {}", e.javaClass.simpleName, e.message)
                return refused(e)
            } finally {
                withContext(NonCancellable) { release() }
            }
        }

        /** Subscribed before activating, so no early change is missed. */
        private fun watch() {
            val rule = DBusMatchRuleBuilder.create().withType("signal").withPathNamespace("$ROOT/ActiveConnection").build()
            bus.addGenericSigHandler(rule, DBusSigHandler<DBusSignal> { signal ->
                val vpn = signal.name == "VpnStateChanged"
                if (vpn || signal.name == "StateChanged") {
                    val (state, reason) = signal.parameters.map { (it as Number).toInt() }
                    if (vpn && state == VPN_CONNECT && answered) tried = true
                    changes.trySend(Change.State(signal.path, vpn, state, reason))
                }
            })
            val plugins = DBusMatchRuleBuilder.create().withType("signal").withInterface("$NM.VPN.Plugin").withMember("Failure").build()
            bus.addGenericSigHandler(plugins, DBusSigHandler<DBusSignal> { signal -> if ((signal.parameters.firstOrNull() as? Number)?.toInt() == 0) signInFailed = true })
            bus.addSigHandler(DBus.NameOwnerChanged::class.java, DBusSigHandler<DBus.NameOwnerChanged> {
                if (it.name == NM && it.newOwner.isNullOrEmpty()) changes.trySend(Change.ManagerGone)
            })
        }

        /**
         * Ubuntu's package creates the plugin's account only after the bus has read the rules for it. Until the bus reads them again,
         * at the latest after a restart, it drops what the plugin reports, and the connection is never finished. Everyone may ask for
         * this. It only reads again what the administrator installed.
         */
        private fun refreshBus() = quietly("refresh the bus") {
            bus.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", ControlApi.Bus::class.java).ReloadConfig()
        }

        private fun activate() {
            devicesBefore = system.names()
            val options = mapOf<String, Variant<*>>("persist" to Variant("volatile"), "bind-activation" to Variant("dbus-client"))
            val result = manager.AddAndActivateConnection2(request.settings, DBusPath("/"), DBusPath(base()), options)
            saved = result.connection.path
            active = result.active.path
        }

        private fun base(): String {
            if (through == null) return "/"
            fun paths(path: String, owner: String, name: String) = (property(path, owner, name) as? List<*>).orEmpty().filterIsInstance<String>()
            return paths(ROOT, NM, "ActiveConnections").first { connection ->
                paths(connection, "$NM.Connection.Active", "Devices").any { property(it, "$NM.Device", "Interface") == through }
            }
        }

        private suspend fun follow(): EngineEvent.Ended {
            var meter: Meter? = null
            var device: DeviceIdentity? = null
            var ticks = 0
            val started = TimeSource.Monotonic.markNow()
            while (true) {
                val limit = request.limit
                val change = if (meter == null && limit != null) withTimeoutOrNull(limit.time - started.elapsedNow()) { changes.receive() } ?: return limit.ended
                else if (meter == null) changes.receive() else withTimeoutOrNull(tick) { changes.receive() }
                when (change) {
                    null -> {
                        if (device?.let(system::isIntact) == false) return lost()
                        emit(checkNotNull(meter).read())
                        if (++ticks % 10 == 0 && !isActive()) return lost()
                    }
                    Change.ManagerGone -> return EngineEvent.Ended(if (connected) EndReason.LOST else EndReason.SYSTEM, "NetworkManager stopped.")
                    is Change.Stop -> return change.ended
                    is Change.State -> if (change.path == active) {
                        ended(change)?.let { over = true; return it }
                        // OpenVPN started over. A fresh session is clearer than a tunnel in an unknown state.
                        if (connected && change.vpn && change.state in VPN_PREPARE..VPN_IP_CONFIG) return lost()
                        if (!connected && isUp(change)) {
                            request.handshake?.let { if (!answers(it)) return NO_ANSWER }
                            connected = true
                            request.onConnected()
                            val tunnel = describe()
                            meter = Meter(system, tunnel.device, if (request.handshake == null) 0 else Meter.WIREGUARD_CHATTER, telling = tunnel.carriesInternet || request.handshake != null)
                            device = system.identify(tunnel.device)
                            emit(EngineEvent.Connected(tunnel))
                        } else if (!connected) progress(change)?.let { emit(it) }
                    }
                }
            }
        }

        private suspend fun answers(handshake: Handshake): Boolean {
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Waiting for the server to answer."))
            val device = checkNotNull(request.device)
            return withTimeoutOrNull(handshakeTimeout) {
                while ((system.counters(device)?.receivedBytes ?: 0) == 0L) {
                    withContext(Dispatchers.IO) { handshake.knock() }
                    delay(HANDSHAKE_POLL)
                }
            } != null
        }

        /** With a reason, "activated" is what NetworkManager reports for an attempt that is being stopped. */
        private fun isUp(change: Change.State) = if (change.vpn) change.state == VPN_ACTIVATED && change.reason == NO_REASON else !isPlugin && change.state == ACTIVATED
        private val isPlugin = "vpn" in request.settings

        private fun progress(change: Change.State): EngineEvent.Progress? = when {
            !change.vpn -> null
            change.state == 2 -> EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Checking credentials.")
            change.state == VPN_CONNECT -> EngineEvent.Progress(ConnectionPhase.CONNECTING, "Contacting the server.")
            change.state == VPN_IP_CONFIG -> EngineEvent.Progress(ConnectionPhase.CONNECTING, "The server accepted the connection. Setting up the network.")
            else -> null
        }

        private suspend fun ended(change: Change.State): EngineEvent.Ended? {
            val over = if (change.vpn) change.state in setOf(6, 7) else change.state == 4
            return when {
                !over -> null
                connected -> EndReasons.of(change.reason, true)
                else -> request.explain(change.reason, signInFailed) ?: EndReasons.of(change.reason, false)
            }
        }

        private fun lost() = EngineEvent.Ended(EndReason.LOST, EndReasons.LOST)

        private fun property(path: String, owner: String, name: String): Any? =
            Values.plain(bus.getRemoteObject(NM, path, Properties::class.java).Get<Any?>(owner, name))

        private fun isActive() = try {
            (property(checkNotNull(active), "$NM.Connection.Active", "State") as? Number)?.toInt() == ACTIVATED
        } catch (_: DBusExecutionException) {
            false
        }

        private fun describe(): TunnelInfo {
            val path = checkNotNull(active)
            fun list(version: Int, name: String): List<*> {
                val config = property(path, "$NM.Connection.Active", "Ip${version}Config") as? String
                if (config == null || config == "/") return emptyList<Any>()
                return (property(config, "$NM.IP${version}Config", name) as? List<*>).orEmpty()
            }
            fun addresses(version: Int, name: String) = list(version, name).mapNotNull { (it as? Map<*, *>)?.get("address") as? String }
            val reported = (addresses(4, "AddressData") + addresses(6, "AddressData")).filterNot { it.startsWith("fe80:") }
            // The IKEv2 plugin sets up its interface itself and doesn't tell NetworkManager the addresses. Others report IPv6 late.
            val device = request.device ?: system.deviceWith(reported) ?: (system.names() - devicesBefore).singleOrNull()
            val addresses = (reported + system.identify(device)?.addresses.orEmpty()).distinct().sortedBy { ':' in it }
            val way6 = system.wayOut(ipv6 = true)
            return TunnelInfo(
                device, addresses, device != null && system.wayOut(ipv6 = false) == device, way6 != null && way6 != device,
                // For IPv6, NetworkManager has only the addresses' bytes.
                dns = addresses(4, "NameserverData") + list(6, "Nameservers").mapNotNull(::readAddress),
                ownNetworks = list(4, "RouteData").any { it is Map<*, *> && isOwnNetwork(it) },
            )
        }

        /** Not the way to the internet, which can be written as two halves, and not a single computer, such as the server itself. */
        private fun isOwnNetwork(route: Map<*, *>) = route["next-hop"] != null && (route["prefix"] as? Number)?.toInt() in 2..31

        private fun readAddress(value: Any?): String? {
            val bytes = when (value) {
                is ByteArray -> value
                is List<*> -> value.map { (it as Number).toByte() }.toByteArray()
                else -> return null
            }
            return Addresses.text(bytes)
        }

        private fun refused(e: DBusExecutionException): EngineEvent.Ended = when (e) {
            is PermissionDenied, is Settings.PermissionDenied ->
                EngineEvent.Ended(EndReason.PERMISSION, "Your account isn't allowed to start VPN connections. Ask the administrator of this computer.")
            is ConnectionNotActive, is ConnectionNotAvailable, is UnknownConnection, is UnknownDevice ->
                EngineEvent.Ended(EndReason.UNREACHABLE, "You're not connected to a network. Connect to Wi-Fi or a wired network first.")
            is ServiceUnknown -> NOT_RUNNING
            else -> EngineEvent.Ended(EndReason.CONFIGURATION, "NetworkManager didn't accept this profile's settings. The logs have the details.")
        }

        /** Leaves nothing behind, whatever state the attempt was in. */
        private suspend fun release() {
            quietly("deactivate") {
                val path = active
                if (path != null && !over) {
                    manager.DeactivateConnection(DBusPath(path))
                    withTimeoutOrNull(STOP_TIMEOUT) {
                        while (true) {
                            val change = changes.receive()
                            if (change is Change.ManagerGone) break
                            if (change is Change.State && change.path == path && (if (change.vpn) change.state in setOf(6, 7) else change.state == 4)) break
                        }
                    } ?: log.warn("NetworkManager did not confirm the disconnection in time")
                }
            }
            // Normally gone already: NetworkManager deletes volatile connections itself.
            quietly("delete") { saved?.let { bus.getRemoteObject(NM, it, ControlApi.Connection::class.java).Delete() } }
            quietly("wait for the plugin") {
                request.soleService?.let { name -> withTimeoutOrNull(QUIT_TIMEOUT) { while (daemon.NameHasOwner(name)) delay(QUIT_POLL) } ?: log.info("The plugin is still running") }
            }
            quietly("unregister") { agents.Unregister() }
            quietly("unexport") { bus.unExportObject(AGENT) }
        }

        private inline fun quietly(what: String, action: () -> Unit) = try {
            action()
        } catch (e: DBusExecutionException) {
            log.debug("Could not {}: {}", what, e.message)
        }

        /** Answers only NetworkManager, and only about this session's connection. */
        private inner class Agent : ControlApi.SecretAgent {
            private val running = ConcurrentHashMap<String, Deferred<SecretAnswer>>()
            private val owner = daemon.GetNameOwner(NM)

            override fun getObjectPath() = AGENT

            override fun GetSecrets(connection: NmSettings, path: DBusPath, setting: String, hints: List<String>, flags: UInt32): NmSettings {
                val uuid = Values.plain(connection["connection"]?.get("uuid"))
                if (DBusConnection.getCallInfo()?.source != owner || uuid != request.uuid || setting != request.secretSection) {
                    throw SecretAgent.NoSecrets("Not a connection of this program")
                }
                // The plugin asks again and again after a refusal. Repeating the same password could lock the account.
                val again = answered && !connected && (tried || flags.toInt() and REQUEST_NEW != 0)
                val work = scope.async { request.secrets(hints, again) }
                running[setting] = work
                val answer = try {
                    runBlocking { work.await() }
                } catch (_: CancellationException) {
                    throw SecretAgent.UserCanceled("Cancelled")
                } finally {
                    running.remove(setting)
                }
                when (answer) {
                    is SecretAnswer.Values -> {
                        answered = true
                        tried = false
                        return mapOf(setting to answer.secrets)
                    }
                    is SecretAnswer.Stop -> {
                        // The end closes the bus. Let the answer below go out first.
                        scope.launch { delay(ANSWER_TIME); changes.trySend(Change.Stop(answer.ended)) }
                        throw SecretAgent.UserCanceled("Cancelled")
                    }
                }
            }

            override fun CancelGetSecrets(path: DBusPath, setting: String) {
                if (DBusConnection.getCallInfo()?.source == owner) running[setting]?.cancel()
            }

            // Secrets belong to the user's keyring and are managed by UniVPN, so there is nothing to store here.
            override fun SaveSecrets(connection: NmSettings, path: DBusPath) = Unit
            override fun DeleteSecrets(connection: NmSettings, path: DBusPath) = Unit
        }
    }

    private companion object {
        const val NM = "org.freedesktop.NetworkManager"
        const val ROOT = "/org/freedesktop/NetworkManager"
        const val SETTINGS = "$ROOT/Settings"
        const val AGENTS = "$ROOT/AgentManager"
        const val AGENT = "$ROOT/SecretAgent"
        val HANDSHAKE_POLL = 500.milliseconds
        val NO_ANSWER = EngineEvent.Ended(EndReason.UNREACHABLE, "The server didn't answer. It may be offline or blocked, or the keys may not match.")
        val NOT_RUNNING = EngineEvent.Ended(EndReason.SYSTEM, "NetworkManager is not running.")
        const val HINTS = 1L
        const val REQUEST_NEW = 0x2
        const val VPN_PREPARE = 1
        const val VPN_CONNECT = 3
        const val VPN_IP_CONFIG = 4
        const val VPN_ACTIVATED = 5
        const val NO_REASON = 1
        const val ACTIVATED = 2
        val ANSWER_TIME = 100.milliseconds
        val STOP_TIMEOUT = 10.seconds
        val QUIT_TIMEOUT = 5.seconds
        val QUIT_POLL = 50.milliseconds
    }
}

/** NetworkManager's reason codes in words. */
internal object EndReasons {
    const val LOST = "The connection to the VPN was lost."

    fun of(reason: Int, wasConnected: Boolean): EngineEvent.Ended = when (reason) {
        2, 11 -> EngineEvent.Ended(EndReason.STOPPED_OUTSIDE, "The connection was turned off in your system.")
        3, 12, 14 -> if (wasConnected) EngineEvent.Ended(EndReason.LOST, "The network connection was interrupted.")
        else EngineEvent.Ended(EndReason.UNREACHABLE, "The network connection was interrupted.")
        5 -> EngineEvent.Ended(EndReason.CONFIGURATION, "The server sent network settings that can't be used.")
        6 -> EngineEvent.Ended(EndReason.UNREACHABLE, "The secure connection couldn't be set up in time. The server may be offline or blocked, or its certificate may not match this profile.")
        7, 8 -> EngineEvent.Ended(EndReason.SYSTEM, "Your system couldn't start its VPN service.")
        // It accepted them before, so only the session is over. A new sign-in shows whether they are still right.
        9, 10 -> if (wasConnected) EngineEvent.Ended(EndReason.LOST, "The server ended the session.")
        else EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true)
        13 -> EngineEvent.Ended(EndReason.SYSTEM, "Your system couldn't create the tunnel device.")
        else -> if (wasConnected) EngineEvent.Ended(EndReason.LOST, LOST)
        else EngineEvent.Ended(EndReason.UNREACHABLE, "The connection could not be set up. The server may have refused it.")
    }
}
