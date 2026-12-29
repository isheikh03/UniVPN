package app.univpn.application.ports

import app.univpn.domain.AppSettings
import app.univpn.domain.ConnectionEvent
import app.univpn.domain.GroupId
import app.univpn.domain.HistoryEntry
import app.univpn.domain.ProfileGroup
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import kotlinx.coroutines.flow.Flow
import java.nio.file.Path
import java.time.Instant

/** Thrown by persistence adapters. [message] is safe to show to the user. */
class StorageException(override val message: String, cause: Throwable? = null) : Exception(message, cause)

interface ProfileRepository {
    fun observeAll(): Flow<List<VpnProfile>>
    suspend fun find(id: ProfileId): VpnProfile?
    suspend fun all(): List<VpnProfile>

    /** Inserts or replaces. Making a profile the default clears the previous default in the same transaction. */
    suspend fun save(profile: VpnProfile)
    suspend fun delete(id: ProfileId)
}

interface GroupRepository {
    fun observeAll(): Flow<List<ProfileGroup>>
    suspend fun save(group: ProfileGroup)

    /** Profiles in the group are kept and become ungrouped. */
    suspend fun delete(id: GroupId)
}

interface HistoryRepository {
    fun observeRecent(limit: Int): Flow<List<HistoryEntry>>
    suspend fun save(entry: HistoryEntry)
    suspend fun addEvent(event: ConnectionEvent)
    suspend fun events(historyId: String): List<ConnectionEvent>

    /** Closes records that a crash or power loss left open. */
    suspend fun markInterrupted(detail: String): Int
    suspend fun deleteStartedBefore(cutoff: Instant): Int
    suspend fun clear()
}

interface SettingsRepository {
    fun observe(): Flow<AppSettings>
    suspend fun get(): AppSettings
    suspend fun save(settings: AppSettings)
}

sealed interface VaultStatus {
    data class Ready(val provider: String) : VaultStatus

    /** The vault works but the system will ask the user to unlock it. */
    data class Locked(val provider: String) : VaultStatus
    data class Unavailable(val reason: String, val guidance: String) : VaultStatus
}

/** Thrown by [SecretVault]. [message] is safe to show and never contains a secret. */
class VaultException(override val message: String, cause: Throwable? = null) : Exception(message, cause)

/** The operating system's credential store. There is deliberately no file or database fallback. */
interface SecretVault {
    suspend fun status(): VaultStatus
    suspend fun put(profile: ProfileId, name: SecretName, value: SecretValue, label: String)
    suspend fun get(profile: ProfileId, name: SecretName): SecretValue?
    suspend fun names(profile: ProfileId): Set<SecretName>
    suspend fun delete(profile: ProfileId, name: SecretName)
    suspend fun deleteAll(profile: ProfileId)
}

data class DatabaseInfo(val path: Path, val schemaVersion: String, val sizeBytes: Long)

interface DatabaseMaintenance {
    suspend fun info(): DatabaseInfo

    /** Returns the problems found; empty means healthy. */
    suspend fun checkIntegrity(): List<String>
    suspend fun backupTo(target: Path)

    /** Validates [source], keeps a safety copy of the current data and returns the path of that copy. */
    suspend fun restoreFrom(source: Path): Path
}
