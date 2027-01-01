package app.univpn.domain

import java.time.Instant

enum class ConnectionPhase(val label: String) {
    DISCONNECTED("Not connected"),
    VALIDATING("Checking"),
    AUTHENTICATING("Signing in"),
    CONNECTING("Connecting"),
    CONNECTED("Connected"),
    RECONNECTING("Reconnecting"),
    DISCONNECTING("Disconnecting"),
    FAILED("Connection failed"),
}

/** [responding] is false when data is being sent but nothing has come back for a while. */
data class TrafficStats(
    val receivedBytes: Long, val sentBytes: Long, val downBps: Long, val upBps: Long, val responding: Boolean = true,
)

/** What an established tunnel really does, as read back from the system. */
data class TunnelInfo(
    val device: String?,
    val addresses: List<String>,
    /** IPv4 traffic to the internet uses the tunnel. */
    val carriesInternet: Boolean,
    /** The computer also has IPv6 internet access that does not use the tunnel. */
    val ipv6Bypasses: Boolean,
    /** Set when this is a proxy that programs have to use, rather than a network interface. */
    val proxy: LocalProxyInfo? = null,
    /** The name servers this tunnel brought along. */
    val dns: List<String> = emptyList(),
    /** Checked with the system: without this tunnel, nothing would go out. */
    val killSwitch: Boolean = false,
    /** The server named networks of its own. If it also has no internet to offer, they are all that it is for. */
    val ownNetworks: Boolean = false,
)

/** Where programs on this computer reach the proxy. [systemWide] means the system's proxy setting points to it. */
data class LocalProxyInfo(val address: String, val systemWide: Boolean)

data class PromptField(val name: SecretName, val label: String, val visible: Boolean = false, val oneTime: Boolean = false)

/**
 * Asks the user for credentials during a connection attempt. Without [fields] it is a decision:
 * [question] is the title and [accept] the button that agrees.
 */
data class CredentialPrompt(
    val fields: List<PromptField>, val message: String? = null, val rejected: Boolean = false,
    val question: String? = null, val accept: String? = null,
)

/** Every state the UI can show. [Connected] may only be created from an engine's own confirmation. */
sealed interface ConnectionState {
    val phase: ConnectionPhase
    val profileId: ProfileId?

    /** A session exists, whether or not its tunnel is up. */
    val isActive: Boolean get() = phase != ConnectionPhase.DISCONNECTED && phase != ConnectionPhase.FAILED

    data object Disconnected : ConnectionState {
        override val phase = ConnectionPhase.DISCONNECTED
        override val profileId = null
    }

    data class InProgress(override val phase: ConnectionPhase, override val profileId: ProfileId) : ConnectionState {
        init {
            require(phase in TRANSIENT) { "$phase is not an in-progress phase" }
        }
    }

    /** Waiting for the user. The attempt continues with the answer. */
    data class NeedsInput(override val profileId: ProfileId, val prompt: CredentialPrompt) : ConnectionState {
        override val phase = ConnectionPhase.AUTHENTICATING
    }

    data class Connected(
        override val profileId: ProfileId,
        val since: Instant,
        val stats: TrafficStats?,
        val tunnel: TunnelInfo,
    ) : ConnectionState {
        override val phase = ConnectionPhase.CONNECTED
    }

    data class Failed(override val profileId: ProfileId, val reason: String) : ConnectionState {
        override val phase = ConnectionPhase.FAILED
    }

    companion object {
        val TRANSIENT = setOf(
            ConnectionPhase.VALIDATING, ConnectionPhase.AUTHENTICATING, ConnectionPhase.CONNECTING,
            ConnectionPhase.RECONNECTING, ConnectionPhase.DISCONNECTING,
        )
    }
}

enum class ConnectionOutcome(val id: String, val label: String) {
    IN_PROGRESS("in-progress", "In progress"),
    COMPLETED("completed", "Completed"),
    FAILED("failed", "Failed"),
    INTERRUPTED("interrupted", "Interrupted");

    companion object {
        fun fromId(id: String) = entries.first { it.id == id }
    }
}

/** Keeps the profile's name and server so the record still reads well after the profile is deleted. */
data class HistoryEntry(
    val id: String,
    val profileId: ProfileId?,
    val profileName: String,
    val protocol: VpnProtocol,
    val server: String?,
    val startedAt: Instant,
    val endedAt: Instant?,
    val outcome: ConnectionOutcome,
    val detail: String?,
    val receivedBytes: Long,
    val sentBytes: Long,
)

data class ConnectionEvent(val historyId: String, val at: Instant, val phase: ConnectionPhase, val message: String)
