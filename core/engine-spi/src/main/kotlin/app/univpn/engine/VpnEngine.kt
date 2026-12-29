package app.univpn.engine

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.TunnelInfo
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Optional abilities. The UI offers a feature only when the engine for the selected profile declares it. */
enum class EngineFeature { RECONNECT, TRAFFIC_STATS, SPLIT_TUNNEL, APP_SPLIT_TUNNEL, KILL_SWITCH, CUSTOM_DNS, IPV6, MFA }

data class EngineCapabilities(val features: Set<EngineFeature>)

sealed interface EngineAvailability {
    data class Available(val version: String?) : EngineAvailability

    /** [guidance] tells the user how to install or enable what is missing. [installable]: installing its package is all it takes. */
    data class Missing(val reason: String, val guidance: String, val installable: Boolean = false) : EngineAvailability
}

/** Where an engine gets secrets. The caller owns and closes every returned value. */
interface CredentialSource {
    /** The server refused the last credentials, so stored ones must not be sent again without asking. */
    val rejected: Boolean

    /** From the keyring, without asking anyone. */
    suspend fun stored(name: SecretName): SecretValue?

    /** Shows [prompt] and waits. Null when the user cancels. */
    suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>?
}

/** Stored credentials where they exist and were not refused; the user is asked for the rest. Null when cancelled. */
suspend fun CredentialSource.collect(wanted: List<PromptField>, afterRefusal: String? = null): Map<SecretName, SecretValue>? {
    // After a refusal only the sign-in is asked again: a shared key is rarely the problem and never typed at sign-in.
    val refused = rejected
    val stored = wanted.filterNot { it.oneTime || (refused && it.name != SecretName.PRESHARED_KEY) }.mapNotNull { f -> stored(f.name)?.let { f.name to it } }.toMap()
    val missing = wanted.filter { it.name !in stored }
    if (missing.isEmpty()) return stored
    val typed = ask(CredentialPrompt(missing, afterRefusal.takeIf { refused }, rejected = refused))
    if (typed == null) stored.values.forEach(SecretValue::close)
    return typed?.let { stored + it }
}

enum class EndReason(val retryable: Boolean = false) {
    /** The server refused the credentials. */
    AUTHENTICATION,
    UNREACHABLE(retryable = true),

    /** An established tunnel stopped working. */
    LOST(retryable = true),
    CONFIGURATION, PERMISSION, SYSTEM,

    /** The user closed a prompt. */
    CANCELLED,

    /** Somebody turned the connection off outside UniVPN. */
    STOPPED_OUTSIDE,
}

sealed interface EngineEvent {
    data class Progress(val phase: ConnectionPhase, val message: String) : EngineEvent

    /** Worth recording in the history, for example an option that could not be applied. */
    data class Note(val message: String) : EngineEvent

    /** The system confirmed the tunnel. This is the only way to reach the connected state. */
    data class Connected(val tunnel: TunnelInfo) : EngineEvent

    /** Totals since this session connected. */
    data class Traffic(val receivedBytes: Long, val sentBytes: Long, val responding: Boolean) : EngineEvent

    /** Always the last event. [message] can be shown to the user. [canAskAgain]: other credentials may help. */
    data class Ended(val reason: EndReason, val message: String, val canAskAgain: Boolean = false) : EngineEvent
}

/** Contract for a VPN engine adapter. */
interface VpnEngine {
    val id: String
    val displayName: String
    val protocols: Set<VpnProtocol>
    val capabilities: EngineCapabilities

    suspend fun checkAvailability(): EngineAvailability

    /** The kind of VPN that [server] clearly offers, if this engine can tell. Asks the server, but never sends anything about the user. */
    suspend fun recognize(server: ServerAddress): VpnProtocol? = null

    /** Reasons why this profile cannot be connected, without using the network. Empty when it can. */
    fun validate(profile: VpnProfile): List<String>

    /**
     * One collection is one session. The flow ends after [EngineEvent.Ended]. Cancelling the collector
     * disconnects, and the cancellation completes only when the system has been cleaned up.
     * [guard] is set while the kill switch is on. The engine must then follow it.
     */
    fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard? = null): Flow<EngineEvent>

    /** The servers this profile may contact, for the kill switch to let through. */
    fun servers(profile: VpnProfile): List<String> = listOfNotNull(profile.server?.host)

    /** Removes anything a crashed session left behind. Called once at startup. */
    suspend fun cleanUp()
}

/**
 * How to get out while the kill switch blocks everything else.
 * [addresses] has the addresses of each server: names can't be looked up any more, so they were looked up before.
 */
class Guard(val addresses: Map<String, List<String>>, private val open: suspend (String) -> Unit = {}) {
    fun resolve(host: String): String = addresses[host]?.firstOrNull() ?: host

    /**
     * Lets the VPN's own network adapter [device] through. Done for every engine before it counts as connected. An engine does
     * it itself only when it needs the tunnel earlier. Throws [KillSwitchException] when it isn't possible.
     */
    suspend fun through(device: String) = open(device)
}

/** [message] can be shown to the user. */
class KillSwitchException(override val message: String) : Exception(message)

/** Blocks everything except VPN servers, the local network and what a VPN carries. Independent of any engine. */
interface KillSwitch {
    /** True while the block exists, also when an earlier UniVPN left it behind. */
    val blocking: StateFlow<Boolean>

    /** Looks up the [servers], blocks everything else and checks with the system that it works. */
    suspend fun enable(servers: List<String>, exclude: List<String>): Guard

    suspend fun disable()

    /** Looks for a block that an earlier UniVPN left behind. It stays until the user decides. */
    suspend fun find()
}
