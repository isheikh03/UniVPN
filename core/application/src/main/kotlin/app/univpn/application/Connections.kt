package app.univpn.application

import app.univpn.application.ports.HistoryRepository
import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.StorageException
import app.univpn.application.ports.VaultException
import app.univpn.domain.ConnectionEvent
import app.univpn.domain.ConnectionOutcome
import app.univpn.domain.ConnectionPhase
import app.univpn.domain.ConnectionState
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.HistoryEntry
import app.univpn.domain.ProfileId
import app.univpn.domain.ProfileValidator
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.TrafficStats
import app.univpn.domain.TunnelInfo
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.domain.network
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineEvent
import app.univpn.engine.EngineFeature
import app.univpn.engine.Guard
import app.univpn.engine.KillSwitch
import app.univpn.engine.KillSwitchException
import app.univpn.engine.VpnEngine
import app.univpn.platform.Connectivity
import app.univpn.platform.NetworkMonitor
import app.univpn.platform.NetworkStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The engines compiled into this build. Adding one needs no change to this layer. */
class EngineRegistry(val engines: List<VpnEngine>) {
    init {
        require(engines.map { it.id }.toSet().size == engines.size) { "Engine ids must be unique" }
    }

    fun engineFor(protocol: VpnProtocol): VpnEngine? = engines.firstOrNull { protocol in it.protocols }
    fun supports(feature: EngineFeature): Boolean = engines.any { feature in it.capabilities.features }
}

sealed interface Readiness {
    data object Ready : Readiness
    /** [install] is set when installing the packages for that type is all it takes. */
    data class Blocked(val title: String, val detail: String, val install: VpnProtocol? = null) : Readiness
}

data class CoordinatorTiming(
    /** Time allowed for one attempt. It does not run while the user is being asked something. */
    val attempt: Duration = 60.seconds,
    val retryDelays: List<Duration> = listOf(2, 5, 10, 20, 30, 30, 30, 30, 30, 30).map { it.seconds },
    /** How long to wait for the network to return before giving up. */
    val offline: Duration = 30.minutes,
)

/**
 * Owns the connection state and runs at most one session. Only an engine's [EngineEvent.Connected]
 * can produce [ConnectionState.Connected].
 */
class ConnectionCoordinator(
    private val registry: EngineRegistry,
    private val profiles: ProfileService,
    private val settings: SettingsService,
    private val vault: SecretVault,
    private val history: HistoryRepository,
    private val network: NetworkMonitor,
    private val scope: CoroutineScope,
    private val killSwitch: KillSwitch,
    private val timing: CoordinatorTiming = CoordinatorTiming(),
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mutableState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = mutableState.asStateFlow()

    /** The kill switch blocks the internet. Without a session, only [unblock] or a new connection ends that. */
    val internetBlocked: StateFlow<Boolean> = killSwitch.blocking

    private val lock = Any()
    private var session: Session? = null

    /** False when no engine on this system can connect the type, whatever the user installs. */
    fun hasEngine(protocol: VpnProtocol): Boolean = registry.engineFor(protocol) != null

    suspend fun readiness(protocol: VpnProtocol): Readiness {
        val engine = registry.engineFor(protocol) ?: return Readiness.Blocked(
            title = "${protocol.displayName} can't connect yet",
            detail = "This version of UniVPN can save these profiles but has no engine to connect them.",
        )
        return when (val availability = engine.checkAvailability()) {
            is EngineAvailability.Available -> Readiness.Ready
            is EngineAvailability.Missing -> Readiness.Blocked(availability.reason, availability.guidance, protocol.takeIf { availability.installable })
        }
    }

    /** Another type that fits [server] better than [protocol]. Only for types that a web server's port can be mistaken for. */
    suspend fun betterType(protocol: VpnProtocol, server: ServerAddress): VpnProtocol? =
        if (protocol !in LOOK_ALIKE) null else registry.engines.firstNotNullOfOrNull { it.recognize(server) }?.takeIf { it != protocol }

    /** Protocol readiness plus problems in the profile itself. */
    suspend fun readiness(profile: VpnProfile): Readiness {
        val general = readiness(profile.protocol)
        if (general is Readiness.Blocked) return general
        val problems = if (ProfileValidator.isIntact(profile)) registry.engineFor(profile.protocol)?.validate(profile).orEmpty()
        else listOf("Its settings contain characters that don't belong there. Edit the profile and enter them again.")
        return if (problems.isEmpty()) Readiness.Ready else Readiness.Blocked("This profile can't be connected", problems.joinToString("\n"))
    }

    /** Run once at startup, before the first connection. */
    suspend fun recover() {
        killSwitch.find()
        registry.engines.forEach { it.cleanUp() }
        try {
            history.markInterrupted("UniVPN closed unexpectedly.")
        } catch (e: StorageException) {
            log.warn("Could not close old history records", e)
        }
    }

    /** Connects the default profile if the user wants that. At login the network may need a moment. */
    suspend fun connectAtStart() {
        if (!settings.current().connectAtStart) return
        val profile = profiles.observeProfiles().first().firstOrNull { it.isDefault } ?: return
        // Only the user may open a block that is still there from last time.
        if (killSwitch.blocking.value && !profile.network.killSwitch) return
        val online = withTimeoutOrNull(START_NETWORK) { network.status().first { it is NetworkStatus.Available && it.snapshot.connectivity != Connectivity.NONE } }
        if (online == null) log.info("No network, so the default profile was not connected") else if (!connect(profile.id)) log.info("Another connection is already running")
    }

    /** Returns false when a session already exists. */
    fun connect(id: ProfileId): Boolean = synchronized(lock) {
        if (session?.done == false) return false
        val next = Session(id)
        session = next
        mutableState.value = ConnectionState.InProgress(ConnectionPhase.VALIDATING, id)
        next.job.start()
        true
    }

    /**
     * Ends the running connection, if there is one, and connects [id] once everything is cleaned up. A profile that can't
     * connect on this computer doesn't end a working connection: then nothing changes and the reason is returned.
     */
    suspend fun switchTo(id: ProfileId): Readiness {
        val profile = profiles.find(id) ?: return Readiness.Blocked("This profile no longer exists", "Choose another one.")
        val ready = readiness(profile)
        if (ready is Readiness.Blocked) return ready
        val current = synchronized(lock) { session }?.takeUnless { it.done }
        if (current != null) {
            disconnect()
            current.job.join()
        }
        if (!connect(id)) log.info("Another connection was started meanwhile")
        return ready
    }

    fun disconnect() {
        val current = synchronized(lock) { session } ?: return
        val id = state.value.profileId
        if (current.done) {
            // Clears a failure message.
            if (state.value is ConnectionState.Failed) mutableState.value = ConnectionState.Disconnected
            return
        }
        current.stopping = true
        if (id != null) mutableState.value = ConnectionState.InProgress(ConnectionPhase.DISCONNECTING, id)
        current.job.cancel()
    }

    /** The user prefers an open connection over a blocked one. */
    suspend fun unblock() {
        if (synchronized(lock) { session?.done != false }) killSwitch.disable()
    }

    /** Disconnects and waits until the system is clean. */
    suspend fun shutdown() {
        val current = synchronized(lock) { session }
        if (current != null) {
            disconnect()
            current.job.cancelAndJoin()
        }
        if (killSwitch.blocking.value) killSwitch.disable()
    }

    /** Answers the prompt in [ConnectionState.NeedsInput]. Takes ownership of [values]. */
    fun answer(values: Map<SecretName, SecretValue>, remember: Boolean) {
        val current = synchronized(lock) { session }
        if (current?.answer(values, remember) != true) values.values.forEach(SecretValue::close)
    }

    private inner class Session(private val id: ProfileId) : CredentialSource {
        @Volatile var stopping = false

        /** Everything is cleaned up, so another session may start. */
        @Volatile var done = false
        @Volatile override var rejected = false
            private set
        private val pending = MutableStateFlow<CompletableDeferred<Map<SecretName, SecretValue>>?>(null)
        private val remembered = mutableMapOf<SecretName, SecretValue>()
        /** Typed in this session. Reused when reconnecting, never written anywhere. */
        private val typed = mutableMapOf<SecretName, SecretValue>()
        private var record: HistoryEntry? = null
        private var since: Instant? = null
        private var tunnel: TunnelInfo? = null
        private var bytesBefore = 0L to 0L
        private var bytesNow = 0L to 0L
        private var sample: Triple<Long, Long, Long>? = null
        private var guard: Guard? = null
        private var measurements = 0

        val job: Job = scope.launch(start = CoroutineStart.LAZY) {
            var ended: EngineEvent.Ended? = null
            try {
                ended = run()
            } finally {
                withContext(NonCancellable) { close(ended) }
            }
        }

        private fun publish(next: ConnectionState) {
            // A late engine event must not overwrite "Disconnecting".
            if (!stopping) mutableState.value = next
        }

        private suspend fun run(): EngineEvent.Ended {
            val profile = profiles.find(id) ?: return configuration("This profile no longer exists.")
            open(profile)
            val blocked = readiness(profile) as? Readiness.Blocked
            if (blocked != null) return configuration("${blocked.title}. ${blocked.detail}")
            val engine = checkNotNull(registry.engineFor(profile.protocol))
            // Also ends a block that an earlier connection left behind: connecting is the user's decision to go on.
            if (killSwitch.blocking.value && !profile.network.killSwitch) killSwitch.disable()
            if (profile.network.killSwitch && EngineFeature.KILL_SWITCH in engine.capabilities.features) {
                guard = try {
                    killSwitch.enable(engine.servers(profile), profile.network.exclude)
                } catch (e: KillSwitchException) {
                    return EngineEvent.Ended(EndReason.SYSTEM, e.message)
                }
                event(ConnectionPhase.CONNECTING, "The kill switch is on.")
            }
            var failures = 0
            var refusals = 0
            while (true) {
                val before = since
                val ended = attempt(engine, profile)
                bytesBefore = bytesBefore.first + bytesNow.first to bytesBefore.second + bytesNow.second
                bytesNow = 0L to 0L
                rejected = ended.reason == EndReason.AUTHENTICATION
                if (rejected && ended.canAskAgain && ++refusals < SIGN_IN_TRIES) {
                    event(ConnectionPhase.AUTHENTICATING, ended.message)
                    continue
                }
                // Reconnect only what has worked, and never repeat refused credentials: that can lock accounts.
                if (since == null || !ended.reason.retryable || !settings.current().reconnect) return ended
                if (since != before) {
                    failures = 0
                    refusals = 0
                }
                val wait = timing.retryDelays.getOrNull(failures++) ?: return ended
                publish(ConnectionState.InProgress(ConnectionPhase.RECONNECTING, id))
                event(ConnectionPhase.RECONNECTING, ended.message)
                delay(wait)
                if (withTimeoutOrNull(timing.offline) { network.status().first(::isUsable) } == null) return ended
            }
        }

        private fun isUsable(status: NetworkStatus) =
            status !is NetworkStatus.Available || status.snapshot.connectivity != Connectivity.NONE

        private suspend fun attempt(engine: VpnEngine, profile: VpnProfile): EngineEvent.Ended = coroutineScope {
            val reconnecting = since != null
            var ended: EngineEvent.Ended? = null
            var connected = false
            val work = launch {
                try {
                    engine.connect(profile, this@Session, guard).collect { event ->
                        if (event is EngineEvent.Connected) connected = true
                        if (event is EngineEvent.Ended) ended = event else handle(event, profile, reconnecting)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VaultException) {
                    ended = EngineEvent.Ended(EndReason.SYSTEM, e.message)
                } catch (e: KillSwitchException) {
                    ended = EngineEvent.Ended(EndReason.SYSTEM, e.message)
                } catch (e: Throwable) {
                    // Also errors such as a missing class: without this, they would look like a normal disconnect.
                    log.error("The engine failed", e)
                    ended = EngineEvent.Ended(EndReason.SYSTEM, "Something went wrong inside UniVPN. The logs have the details.")
                }
            }
            val watchdog = launch {
                var left = timing.attempt
                while (left.isPositive() && !connected) {
                    delay(TICK)
                    if (pending.value == null) left -= TICK
                }
                if (!connected) {
                    log.info("The attempt timed out")
                    work.cancel()
                }
            }
            work.join()
            watchdog.cancel()
            ended ?: EngineEvent.Ended(EndReason.UNREACHABLE, "The secure connection couldn't be set up in time. The server may be offline or blocked, or its certificate may not match this profile.")
        }

        private suspend fun handle(event: EngineEvent, profile: VpnProfile, reconnecting: Boolean) {
            when (event) {
                is EngineEvent.Progress -> {
                    // Events are delivered a little later than they happen and must not hide a question.
                    synchronized(pending) {
                        if (pending.value == null) publish(ConnectionState.InProgress(if (reconnecting) ConnectionPhase.RECONNECTING else event.phase, id))
                    }
                    event(event.phase, event.message)
                }
                is EngineEvent.Note -> event(ConnectionPhase.CONNECTING, event.message)
                is EngineEvent.Connected -> {
                    event.tunnel.device?.let { guard?.through(it) }
                    val now = clock.instant()
                    since = now
                    val current = event.tunnel.copy(killSwitch = guard != null)
                    tunnel = current
                    sample = null
                    publish(ConnectionState.Connected(id, now, null, current))
                    event(ConnectionPhase.CONNECTED, "Connected.")
                    keep(profile)
                }
                is EngineEvent.Traffic -> traffic(event)
                is EngineEvent.Ended -> Unit
            }
        }

        private suspend fun traffic(event: EngineEvent.Traffic) {
            if (tunnel?.killSwitch == true && ++measurements % 10 == 0) {
                killSwitch.find()
                if (!killSwitch.blocking.value) {
                    tunnel = tunnel?.copy(killSwitch = false)
                    event(ConnectionPhase.CONNECTED, "The kill switch was turned off outside UniVPN.")
                }
            }
            val now = clock.millis()
            val last = sample
            val elapsed = if (last == null) 0 else now - last.first
            fun rate(total: Long, before: Long) = if (elapsed <= 0) 0 else (total - before).coerceAtLeast(0) * 1000 / elapsed
            val stats = TrafficStats(
                bytesBefore.first + event.receivedBytes, bytesBefore.second + event.sentBytes,
                rate(event.receivedBytes, last?.second ?: 0), rate(event.sentBytes, last?.third ?: 0), event.responding,
            )
            bytesNow = event.receivedBytes to event.sentBytes
            sample = Triple(now, event.receivedBytes, event.sentBytes)
            publish(ConnectionState.Connected(id, since ?: return, stats, tunnel ?: return))
        }

        // Credentials

        override suspend fun stored(name: SecretName): SecretValue? = typed[name]?.copy() ?: vault.get(id, name)

        override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? {
            val answer = CompletableDeferred<Map<SecretName, SecretValue>>()
            val before = synchronized(pending) {
                pending.value = answer
                state.value.also { publish(ConnectionState.NeedsInput(id, prompt)) }
            }
            val values = try {
                withTimeoutOrNull(PROMPT_TIMEOUT) { answer.await() }
            } finally {
                pending.value = null
            } ?: return null
            publish(if (before is ConnectionState.InProgress) before else ConnectionState.InProgress(ConnectionPhase.AUTHENTICATING, id))
            prompt.fields.filterNot { it.oneTime }.forEach { f -> values[f.name]?.let { typed.put(f.name, it.copy())?.close() } }
            val keepable = prompt.fields.filterNot { it.oneTime }.map { it.name }
            remembered.keys.filter { it !in keepable }.forEach { remembered.remove(it)?.close() }
            return values
        }

        fun answer(values: Map<SecretName, SecretValue>, remember: Boolean): Boolean {
            val waiting = pending.value ?: return false
            remembered.values.forEach(SecretValue::close)
            remembered.clear()
            if (remember) values.forEach { (name, value) -> remembered[name] = value.copy() }
            return waiting.complete(values)
        }

        /** Saves what the user asked to keep, now that the server has accepted it. */
        private suspend fun keep(profile: VpnProfile) {
            val result = profiles.connected(profile.id, clock.instant(), remembered.toMap())
            if (result is Outcome.Failed) event(ConnectionPhase.CONNECTED, "The password wasn't saved: ${result.error.message}")
            remembered.values.forEach(SecretValue::close)
            remembered.clear()
        }

        // History

        private suspend fun open(profile: VpnProfile) {
            val entry = HistoryEntry(
                UUID.randomUUID().toString(), profile.id, profile.name, profile.protocol, profile.server?.toString(),
                clock.instant(), null, ConnectionOutcome.IN_PROGRESS, null, 0, 0,
            )
            record = entry
            storage { history.save(entry) }
        }

        private suspend fun event(phase: ConnectionPhase, message: String) {
            log.atInfo().addKeyValue("phase", phase).log("Connection event")
            val entry = record ?: return
            storage { history.addEvent(ConnectionEvent(entry.id, clock.instant(), phase, message)) }
        }

        private suspend fun close(ended: EngineEvent.Ended?) {
            (typed.values + remembered.values).forEach(SecretValue::close)
            val stopped = ended == null || ended.reason in STOPS
            val outcome = when {
                stopped && since == null -> ConnectionOutcome.INTERRUPTED
                stopped -> ConnectionOutcome.COMPLETED
                since != null -> ConnectionOutcome.INTERRUPTED
                else -> ConnectionOutcome.FAILED
            }
            val detail = when {
                ended != null && ended.reason != EndReason.CANCELLED -> ended.message
                since == null -> "Cancelled before it connected."
                else -> null
            }
            if (ended != null) event(if (stopped) ConnectionPhase.DISCONNECTED else ConnectionPhase.FAILED, ended.message)
            record?.let {
                storage {
                    history.save(
                        it.copy(
                            endedAt = clock.instant(), outcome = outcome, detail = detail,
                            receivedBytes = bytesBefore.first + bytesNow.first, sentBytes = bytesBefore.second + bytesNow.second,
                        ),
                    )
                }
            }
            // It stays only if a working VPN was lost. Whoever disconnects, or never got through, wants the normal connection.
            val lost = since != null && ended != null && ended.reason != EndReason.CANCELLED
            if (guard != null && !lost) killSwitch.disable()
            log.atInfo().addKeyValue("outcome", outcome).addKeyValue("reason", ended?.reason).log("Session ended")
            stopping = true
            done = true
            mutableState.value = if (stopped) ConnectionState.Disconnected else ConnectionState.Failed(id, ended.message)
        }

        /** A full disk must not take a working tunnel down. */
        private suspend fun storage(action: suspend () -> Unit) = try {
            action()
        } catch (e: StorageException) {
            log.warn("Could not write the connection history", e)
        }

        private fun configuration(message: String) = EngineEvent.Ended(EndReason.CONFIGURATION, message)
    }

    private companion object {
        val STOPS = setOf(EndReason.CANCELLED, EndReason.STOPPED_OUTSIDE)
        const val SIGN_IN_TRIES = 3
        val TICK = 500.milliseconds
        val PROMPT_TIMEOUT = 5.minutes
        val START_NETWORK = 1.minutes
        val LOOK_ALIKE = setOf(VpnProtocol.SSTP, VpnProtocol.ANYCONNECT)
    }
}
