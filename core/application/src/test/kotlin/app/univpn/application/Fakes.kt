package app.univpn.application

import app.univpn.application.ports.GroupRepository
import app.univpn.application.ports.HistoryRepository
import app.univpn.application.ports.ProfileRepository
import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.SettingsRepository
import app.univpn.application.ports.StorageException
import app.univpn.application.ports.VaultException
import app.univpn.application.ports.VaultStatus
import app.univpn.domain.AppSettings
import app.univpn.domain.ConnectionEvent
import app.univpn.domain.GroupId
import app.univpn.domain.HistoryEntry
import app.univpn.domain.ProfileGroup
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineCapabilities
import app.univpn.engine.EngineEvent
import app.univpn.engine.EngineFeature
import app.univpn.engine.Guard
import app.univpn.engine.KillSwitch
import app.univpn.engine.KillSwitchException
import app.univpn.engine.VpnEngine
import java.time.Instant
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

class FakeProfiles : ProfileRepository {
    val data = MutableStateFlow(emptyMap<ProfileId, VpnProfile>())
    var failSaves = false
    override fun observeAll() = data.map { it.values.toList() }
    override suspend fun find(id: ProfileId) = data.value[id]
    override suspend fun all() = data.value.values.toList()
    override suspend fun save(profile: VpnProfile) {
        if (failSaves) throw StorageException("disk full")
        data.update { all ->
            val others = if (profile.isDefault) all.mapValues { it.value.copy(isDefault = false) } else all
            others + (profile.id to profile)
        }
    }
    override suspend fun delete(id: ProfileId) = data.update { it - id }
}

class FakeGroups : GroupRepository {
    val data = MutableStateFlow(emptyList<ProfileGroup>())
    override fun observeAll() = data
    override suspend fun save(group: ProfileGroup) = data.update { list -> list.filterNot { it.id == group.id } + group }
    override suspend fun delete(id: GroupId) = data.update { list -> list.filterNot { it.id == id } }
}

class FakeVault : SecretVault {
    val data = mutableMapOf<Pair<ProfileId, SecretName>, String>()
    var failing = false

    /** So many secrets still fit. */
    var failAfter = Int.MAX_VALUE
    private fun guard() { if (failing) throw VaultException("The keyring is locked.") }
    override suspend fun status() = VaultStatus.Ready("Test")
    override suspend fun put(profile: ProfileId, name: SecretName, value: SecretValue, label: String) {
        guard()
        if (failAfter-- <= 0) throw VaultException("The keyring is locked.")
        data[profile to name] = value.use { String(it) }
    }
    override suspend fun get(profile: ProfileId, name: SecretName): SecretValue? { guard(); return data[profile to name]?.let(SecretValue::of) }
    override suspend fun names(profile: ProfileId) = data.keys.filter { it.first == profile }.map { it.second }.toSet()
    override suspend fun delete(profile: ProfileId, name: SecretName) { guard(); data.remove(profile to name) }
    override suspend fun deleteAll(profile: ProfileId) { guard(); data.keys.removeAll { it.first == profile } }
}

class FakeHistory : HistoryRepository {
    val entries = MutableStateFlow(emptyMap<String, HistoryEntry>())
    val steps = mutableListOf<ConnectionEvent>()
    var failing = false
    override fun observeRecent(limit: Int) = entries.map { it.values.toList() }
    override suspend fun save(entry: HistoryEntry) {
        if (failing) throw StorageException("disk full")
        entries.update { it + (entry.id to entry) }
    }
    override suspend fun addEvent(event: ConnectionEvent) { if (failing) throw StorageException("disk full"); steps += event }
    override suspend fun events(historyId: String) = steps.filter { it.historyId == historyId }
    override suspend fun markInterrupted(detail: String) = 0
    override suspend fun deleteStartedBefore(cutoff: Instant) = 0
    override suspend fun clear() { entries.value = emptyMap() }
}

class FakeSettings : SettingsRepository {
    val data = MutableStateFlow(AppSettings())
    override fun observe() = data
    override suspend fun get() = data.value
    override suspend fun save(settings: AppSettings) { data.value = settings }
}

/** Runs one scripted session per connection attempt. */
class FakeEngine(vararg scripts: suspend FlowCollector<EngineEvent>.(CredentialSource) -> Unit) : VpnEngine {
    private val remaining = scripts.toMutableList()
    var started = 0
    var cleaned = 0
    var problems = emptyList<String>()
    var features = setOf(EngineFeature.TRAFFIC_STATS)
    var guards = emptyList<Guard?>()
    var availability: EngineAvailability = EngineAvailability.Available(null)
    override val id = "fake"
    override val displayName = "Fake"
    override val protocols = setOf(VpnProtocol.SSTP, VpnProtocol.IKEV2)
    override val capabilities get() = EngineCapabilities(features)
    override suspend fun checkAvailability() = availability
    override fun validate(profile: VpnProfile) = problems
    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        started++
        guards += guard
        try {
            remaining.removeFirst()(credentials)
        } finally {
            withContext(NonCancellable) {
                delay(100)
                cleaned++
            }
        }
    }
    override suspend fun cleanUp() = Unit
}

class FakeKillSwitch : KillSwitch {
    override val blocking = MutableStateFlow(false)
    var problem: String? = null
    var servers = emptyList<String>()
    val opened = mutableListOf<String>()
    var closed: String? = null
    override suspend fun enable(servers: List<String>, exclude: List<String>): Guard {
        problem?.let { throw KillSwitchException(it) }
        this.servers = servers
        blocking.value = true
        return Guard(servers.associateWith { listOf("192.0.2.10") }) { device -> closed?.let { throw KillSwitchException(it) }; opened += device }
    }
    override suspend fun disable() { blocking.value = false }
    override suspend fun find() = Unit
}
