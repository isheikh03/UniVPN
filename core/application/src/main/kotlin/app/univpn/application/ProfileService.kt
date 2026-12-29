package app.univpn.application

import app.univpn.application.ports.GroupRepository
import app.univpn.application.ports.ProfileRepository
import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.StorageException
import app.univpn.application.ports.VaultException
import app.univpn.domain.FieldError
import app.univpn.domain.FieldKeys
import app.univpn.domain.GroupId
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProfileGroup
import app.univpn.domain.ProfileId
import app.univpn.domain.ProfileValidator
import app.univpn.domain.ProtocolForm
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant

/** A profile from another computer. [group] is a name, because every computer has its own ids. */
data class NewProfile(val draft: ProfileDraft, val group: String? = null, val isFavorite: Boolean = false, val isDefault: Boolean = false)

/**
 * Creates and changes profiles, keeping the database and the credential vault consistent.
 * Secrets are written to the vault first; if the database write then fails, the new secrets are removed.
 */
class ProfileService(
    private val profiles: ProfileRepository,
    private val groups: GroupRepository,
    private val vault: SecretVault,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val writes = Mutex()

    fun observeProfiles(): Flow<List<VpnProfile>> = profiles.observeAll()
    fun observeGroups(): Flow<List<ProfileGroup>> = groups.observeAll()

    suspend fun create(draft: ProfileDraft): Outcome<VpnProfile> = write("create profile") {
        val errors = ProfileValidator.validate(draft)
        if (errors.isNotEmpty()) return@write Outcome.Failed(AppError.Invalid(errors))
        val profile = fresh(draft, isDefault = profiles.all().isEmpty())
        store(profile, draft.provided())
        log.atInfo().addKeyValue("protocol", profile.protocol.id).log("Profile created")
        Outcome.Ok(profile)
    }

    /**
     * Adds all of [entries], or none if one fails. Nothing that exists is changed: a name that is taken gets a number.
     * Unlike in [create], passwords and keys may be missing, because the file may come without them.
     */
    suspend fun addAll(entries: List<NewProfile>): Outcome<List<VpnProfile>> = write("add profiles") {
        val errors = entries.flatMap { (draft) ->
            ProfileValidator.validate(draft, ProtocolForm.fields(draft.protocol, draft.values).mapNotNull { it.secretName }.toSet())
        }
        if (errors.isNotEmpty()) return@write Outcome.Failed(AppError.Invalid(errors))
        val existing = profiles.all()
        val names = existing.map { it.name }.toMutableSet()
        val first = if (existing.isEmpty()) entries.firstOrNull { it.isDefault } ?: entries.firstOrNull() else null
        val known = groups.observeAll().first().toMutableList()
        val newGroups = mutableListOf<ProfileGroup>()
        val added = mutableListOf<VpnProfile>()
        try {
            entries.forEach { entry ->
                val group = entry.group?.trim()?.let { name ->
                    known.firstOrNull { it.name.equals(name, ignoreCase = true) }
                        ?: ProfileGroup(GroupId.new(), name).also { groups.save(it); known += it; newGroups += it }
                }
                val name = entry.draft.name.trim().let { wanted -> if (wanted in names) numbered(wanted, names) { "$it" } else wanted }
                names += name
                val profile = fresh(entry.draft.copy(name = name, groupId = group?.id), entry === first, entry.isFavorite)
                store(profile, entry.draft.provided())
                added += profile
            }
        } catch (e: Throwable) {
            undo(added, newGroups)
            throw e
        }
        log.atInfo().addKeyValue("count", added.size).log("Profiles added")
        Outcome.Ok(added)
    }

    private suspend fun undo(added: List<VpnProfile>, newGroups: List<ProfileGroup>) = withContext(NonCancellable) {
        added.forEach { discard(it.id, it.secrets) }
        try {
            added.forEach { profiles.delete(it.id) }
            newGroups.forEach { groups.delete(it.id) }
        } catch (e: StorageException) {
            log.error("Could not remove profiles after a failed import", e)
        }
    }

    private fun fresh(draft: ProfileDraft, isDefault: Boolean, isFavorite: Boolean = false): VpnProfile {
        val now = clock.instant()
        return build(
            draft,
            VpnProfile(
                id = ProfileId.new(), name = "", protocol = draft.protocol, server = null, username = null,
                groupId = null, isFavorite = isFavorite, isDefault = isDefault, options = emptyMap(),
                config = draft.config, secrets = emptySet(), createdAt = now, updatedAt = now, lastConnectedAt = null,
            ),
        )
    }

    /** The first free name with [label] in parentheses. */
    private fun numbered(name: String, taken: Set<String>, label: (Int) -> String): String =
        generateSequence(2) { it + 1 }.map { "${name.take(MAX_COPY_BASE)} (${label(it)})" }.first { it !in taken }

    /** Empty secrets in [draft] keep the stored value; names in [forget] are removed from the vault. */
    suspend fun update(id: ProfileId, draft: ProfileDraft, forget: Set<SecretName> = emptySet()): Outcome<VpnProfile> =
        write("update profile") {
            val current = profiles.find(id) ?: return@write missing()
            val full = draft.copy(
                protocol = current.protocol,
                config = current.config,
                values = current.options.filterKeys { it in FieldKeys.INTERNAL } + draft.values,
            )
            val errors = ProfileValidator.validate(full, current.secrets - forget)
            if (errors.isNotEmpty()) return@write Outcome.Failed(AppError.Invalid(errors))
            val provided = full.provided()
            val updated = build(full, current).let {
                it.copy(secrets = current.secrets - forget + provided.keys, updatedAt = clock.instant())
            }
            try {
                provided.forEach { (name, value) -> vault.put(id, name, value, label(updated)) }
                profiles.save(updated)
            } catch (e: Throwable) {
                discard(id, provided.keys - current.secrets)
                throw e
            }
            (forget - provided.keys).forEach { vault.delete(id, it) }
            Outcome.Ok(updated)
        }

    suspend fun duplicate(id: ProfileId): Outcome<VpnProfile> = write("duplicate profile") {
        val source = profiles.find(id) ?: return@write missing()
        val now = clock.instant()
        val names = profiles.all().map { it.name }.toSet()
        val name = "${source.name.take(MAX_COPY_BASE)} (copy)".takeIf { it !in names } ?: numbered(source.name, names) { "copy $it" }
        val secrets = source.secrets.mapNotNull { n -> vault.get(id, n)?.let { n to it } }.toMap()
        val copy = source.copy(
            id = ProfileId.new(), name = name, isDefault = false, isFavorite = false,
            createdAt = now, updatedAt = now, lastConnectedAt = null,
        )
        try {
            store(copy, secrets)
        } finally {
            secrets.values.forEach(SecretValue::close)
        }
        Outcome.Ok(copy.copy(secrets = secrets.keys))
    }

    /** Removes saved credentials before the profile, so a failure can never leave secrets nobody can find. */
    suspend fun delete(id: ProfileId): Outcome<Unit> = write("delete profile") {
        val current = profiles.find(id) ?: return@write missing()
        if (current.secrets.isNotEmpty()) vault.deleteAll(id)
        profiles.delete(id)
        log.info("Profile deleted")
        Outcome.Ok(Unit)
    }

    suspend fun find(id: ProfileId): VpnProfile? = try {
        profiles.find(id)
    } catch (e: StorageException) {
        log.error("Could not read a profile", e)
        null
    }

    /** Records a successful connection and stores the credentials the user chose to keep. */
    suspend fun connected(id: ProfileId, at: Instant, keep: Map<SecretName, SecretValue>): Outcome<Unit> = write("record connection") {
        val current = profiles.find(id) ?: return@write missing()
        // The time is saved first: it must not depend on the keyring.
        profiles.save(current.copy(lastConnectedAt = at))
        if (keep.isNotEmpty()) {
            keep.forEach { (name, value) -> vault.put(id, name, value, label(current)) }
            profiles.save(current.copy(lastConnectedAt = at, secrets = current.secrets + keep.keys))
        }
        Outcome.Ok(Unit)
    }

    suspend fun setFavorite(id: ProfileId, favorite: Boolean) = change(id) { it.copy(isFavorite = favorite) }
    suspend fun setDefault(id: ProfileId) = change(id) { it.copy(isDefault = true) }

    suspend fun saveGroup(id: GroupId?, name: String): Outcome<ProfileGroup> = write("save group") {
        ProfileValidator.validateName(name)?.let {
            return@write Outcome.Failed(AppError.Invalid(listOf(FieldError(ProfileValidator.NAME_FIELD, it))))
        }
        val group = ProfileGroup(id ?: GroupId.new(), name.trim())
        groups.save(group)
        Outcome.Ok(group)
    }

    suspend fun deleteGroup(id: GroupId): Outcome<Unit> = write("delete group") {
        groups.delete(id)
        Outcome.Ok(Unit)
    }

    /** Deletes every saved credential. Profiles stay and will ask for credentials again. */
    suspend fun forgetAllCredentials(): Outcome<Int> = write("remove credentials") {
        val affected = profiles.all().filter { it.secrets.isNotEmpty() }
        affected.forEach {
            vault.deleteAll(it.id)
            profiles.save(it.copy(secrets = emptySet(), updatedAt = clock.instant()))
        }
        Outcome.Ok(affected.size)
    }

    /** After a restore the backup may mention credentials this computer does not have. Correct the records. */
    suspend fun reconcileCredentials(): Outcome<Int> = write("check credentials") {
        var changed = 0
        profiles.all().filter { it.secrets.isNotEmpty() }.forEach { profile ->
            val present = profile.secrets intersect vault.names(profile.id)
            if (present != profile.secrets) {
                profiles.save(profile.copy(secrets = present))
                changed++
            }
        }
        Outcome.Ok(changed)
    }

    private suspend fun change(id: ProfileId, transform: (VpnProfile) -> VpnProfile): Outcome<VpnProfile> =
        write("change profile") {
            val current = profiles.find(id) ?: return@write missing()
            val changed = transform(current).copy(updatedAt = clock.instant())
            profiles.save(changed)
            Outcome.Ok(changed)
        }

    private suspend fun store(profile: VpnProfile, secrets: Map<SecretName, SecretValue>) {
        try {
            secrets.forEach { (name, value) -> vault.put(profile.id, name, value, label(profile)) }
            profiles.save(profile.copy(secrets = secrets.keys))
        } catch (e: Throwable) {
            discard(profile.id, secrets.keys)
            throw e
        }
    }

    /** Removes credentials that no saved profile refers to, even when the caller was cancelled. */
    private suspend fun discard(id: ProfileId, names: Set<SecretName>) = withContext(NonCancellable) {
        names.forEach { name ->
            try {
                vault.delete(id, name)
            } catch (_: VaultException) {
                log.warn("Could not remove credentials after a failed save")
            }
        }
    }

    private fun build(draft: ProfileDraft, base: VpnProfile): VpnProfile {
        val values = draft.values.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }
        val columns = setOf(FieldKeys.HOST, FieldKeys.PORT, FieldKeys.USERNAME)
        val known = ProtocolForm.fields(draft.protocol, values).filterNot { it.kind.isSecret }.map { it.key } + FieldKeys.INTERNAL
        val server = when (draft.protocol) {
            VpnProtocol.WIREGUARD -> values[FieldKeys.wgPeer(0, "endpoint")]?.let(NetworkSyntax::parseEndpoint)
            else -> values[FieldKeys.HOST]?.let { ServerAddress(it, values[FieldKeys.PORT]?.toIntOrNull()) } ?: base.server
        }
        return base.copy(
            name = draft.name.trim(),
            groupId = draft.groupId,
            server = server,
            username = values[FieldKeys.USERNAME],
            // Facts recorded at import time survive edits that do not mention them.
            options = base.options.filterKeys { it in FieldKeys.INTERNAL } + values.filterKeys { it in known && it !in columns },
            secrets = draft.provided().keys.ifEmpty { base.secrets },
        )
    }

    private fun ProfileDraft.provided() = secrets.filterValues { !it.isBlank }
    private fun label(profile: VpnProfile) = "UniVPN: ${profile.name}"
    private fun missing() = Outcome.Failed(AppError.NotFound("This profile no longer exists."))

    private suspend fun <T> write(action: String, block: suspend () -> Outcome<T>): Outcome<T> = writes.withLock {
        try {
            block()
        } catch (e: VaultException) {
            log.warn("Vault error during: {}", action, e)
            Outcome.Failed(AppError.Vault(e.message))
        } catch (e: StorageException) {
            log.error("Storage error during: {}", action, e)
            Outcome.Failed(AppError.Storage(e.message))
        }
    }

    private companion object {
        const val MAX_COPY_BASE = 68
    }
}
