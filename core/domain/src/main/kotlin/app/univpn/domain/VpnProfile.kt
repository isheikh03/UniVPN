package app.univpn.domain

import java.time.Instant
import java.util.UUID

@JvmInline
value class ProfileId(val value: String) {
    companion object {
        fun new() = ProfileId(UUID.randomUUID().toString())
    }
}

@JvmInline
value class GroupId(val value: String) {
    companion object {
        fun new() = GroupId(UUID.randomUUID().toString())
    }
}

data class ProfileGroup(val id: GroupId, val name: String)

data class ServerAddress(val host: String, val port: Int?) {
    override fun toString(): String = when {
        port == null -> host
        ':' in host -> "[$host]:$port"
        else -> "$host:$port"
    }
}

/**
 * A saved connection. Contains no secrets: [secrets] lists only the names of the values held in the
 * credential vault, and [config] is an imported file with its key material removed.
 */
data class VpnProfile(
    val id: ProfileId,
    val name: String,
    val protocol: VpnProtocol,
    val server: ServerAddress?,
    val username: String?,
    val groupId: GroupId?,
    val isFavorite: Boolean,
    val isDefault: Boolean,
    val options: Map<String, String>,
    val config: String?,
    val secrets: Set<SecretName>,
    val createdAt: Instant,
    val updatedAt: Instant,
    val lastConnectedAt: Instant?,
)
