package app.univpn.application.transfer

import app.univpn.application.AppError
import app.univpn.application.NewProfile
import app.univpn.application.Outcome
import app.univpn.application.ProfileService
import app.univpn.application.importing.CompanionFiles
import app.univpn.application.importing.ImportResult
import app.univpn.application.importing.OpenVpnImporter
import app.univpn.application.ports.GroupRepository
import app.univpn.application.ports.ProfileRepository
import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.StorageException
import app.univpn.application.ports.VaultException
import app.univpn.domain.FieldKeys
import app.univpn.domain.FieldKind
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.OpenVpnDirectives
import app.univpn.domain.ProfileDraft
import app.univpn.domain.ProfileId
import app.univpn.domain.ProfileValidator
import app.univpn.domain.ProtocolForm
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.platform.OwnerOnly
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/** What an .ovpn file says about each secret in it. */
private val KEY_FILES = OpenVpnDirectives.FILES.filterValues { it }.keys.associateBy(SecretName::openVpn)

/** A profile in an opened file. [entry] is null if it can't be imported, and [problem] then says why. */
class IncomingProfile(
    val name: String,
    val protocol: VpnProtocol?,
    val server: ServerAddress?,
    internal val entry: NewProfile?,
    val problem: String? = null,
    /** A profile with the same name, type, server and username exists. */
    val alreadyHere: Boolean = false,
    val nameTaken: Boolean = false,
    /** Passwords and keys that the profile had on the other computer but that aren't in the file. */
    val missing: Set<SecretName> = emptySet(),
) : AutoCloseable {
    val canImport: Boolean get() = entry != null
    val hasSecrets: Boolean get() = entry?.draft?.secrets.orEmpty().isNotEmpty()

    /** Without its keys it can't connect, and nobody can type them in. */
    val needsItsFile: Boolean get() = missing.any { it in KEY_FILES }
    override fun close() { entry?.draft?.secrets?.values?.forEach(SecretValue::close) }
}

sealed interface OpenedFile {
    data object NeedsPassword : OpenedFile
    data class Failed(val message: String, val wrongPassword: Boolean) : OpenedFile

    /** Close the profiles when they're no longer needed: they hold secrets. */
    class Ready(val profiles: List<IncomingProfile>) : OpenedFile
}

/** Moves profiles between computers with a file. Other than a backup it can hold passwords and keys, and it only adds. */
class ProfileTransferService(
    private val profiles: ProfileRepository,
    private val groups: GroupRepository,
    private val vault: SecretVault,
    private val service: ProfileService,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val openVpn = OpenVpnImporter()

    /** Without a [password], the file has no passwords and keys, because anyone could read them. Returns the file's place. */
    suspend fun export(ids: Set<ProfileId>, target: Path, password: SecretValue?): Outcome<Path> = withContext(Dispatchers.IO) {
        val entries = mutableListOf<Entry>()
        try {
            val names = groups.observeAll().first().associate { it.id to it.name }
            profiles.all().filter { it.id in ids }.forEach { entries += entry(it, names[it.groupId], password != null) }
            val file = withEnding(target)
            save(ProfileFile.write(entries, password), file)
            log.atInfo().addKeyValue("count", entries.size).addKeyValue("encrypted", password != null).log("Profiles exported")
            Outcome.Ok(file)
        } catch (e: VaultException) {
            log.warn("Vault error while exporting", e)
            Outcome.Failed(AppError.Vault(e.message))
        } catch (e: StorageException) {
            log.error("Storage error while exporting", e)
            Outcome.Failed(AppError.Storage(e.message))
        } catch (e: IOException) {
            log.warn("Could not write the exported profiles: {}", e.javaClass.simpleName)
            Outcome.Failed(AppError.Storage("The file couldn't be saved there. Check that there is enough space and that you may write to that folder."))
        } finally {
            entries.forEach { entry -> entry.filterKeys { it.startsWith(SECRET) }.values.forEach { it.fill(0) } }
        }
    }

    suspend fun open(source: Path, password: SecretValue? = null): OpenedFile = withContext(Dispatchers.IO) {
        try {
            val bytes = Files.newInputStream(source).use { it.readNBytes(MAX_BYTES + 1) }
            if (bytes.size > MAX_BYTES) throw ProfileFileException("This file is too large to be a file with exported profiles.")
            if (password == null && ProfileFile.isEncrypted(bytes)) return@withContext OpenedFile.NeedsPassword
            val entries = ProfileFile.read(bytes, password)
            val existing = profiles.all()
            OpenedFile.Ready(entries.map { incoming(it, existing) })
        } catch (e: ProfileFileException) {
            OpenedFile.Failed(e.message, e.wrongPassword)
        } catch (e: StorageException) {
            log.error("Storage error while opening exported profiles", e)
            OpenedFile.Failed(e.message, false)
        } catch (_: IOException) {
            OpenedFile.Failed("The file couldn't be read. Check that it exists and that you may open it.", false)
        }
    }

    /** Adds all of [chosen], or none if one fails. Existing profiles stay as they are. */
    suspend fun import(chosen: List<IncomingProfile>, withSecrets: Boolean = true): Outcome<List<VpnProfile>> =
        service.addAll(chosen.mapNotNull { it.entry }.map { if (withSecrets) it else it.copy(draft = it.draft.copy(secrets = emptyMap())) })

    private suspend fun entry(profile: VpnProfile, group: String?, withSecrets: Boolean): Entry {
        val entry = linkedMapOf<String, ByteArray>()
        fun text(name: String, value: String?) { if (value != null) entry[name] = value.toByteArray() }
        text(NAME, profile.name)
        text(PROTOCOL, profile.protocol.id)
        text(GROUP, group)
        text(CONFIG, profile.config)
        if (profile.isFavorite) text(FAVORITE, "true")
        if (profile.isDefault) text(DEFAULT, "true")
        profile.options.forEach { (key, value) -> text(VALUE + key, value) }
        text(VALUE + FieldKeys.HOST, profile.server?.host)
        text(VALUE + FieldKeys.PORT, profile.server?.port?.toString())
        text(VALUE + FieldKeys.USERNAME, profile.username)
        val missing = profile.secrets.filter { name ->
            val value = if (withSecrets) vault.get(profile.id, name) else null
            value?.consume { entry[SECRET + name.value] = encode(it) } == null
        }
        if (missing.isNotEmpty()) text(MISSING, missing.joinToString(",") { it.value })
        return entry
    }

    private fun encode(chars: CharArray): ByteArray {
        val buffer = Charsets.UTF_8.encode(CharBuffer.wrap(chars))
        return ByteArray(buffer.remaining()).also { buffer.get(it); buffer.array().fill(0) }
    }

    private fun decode(bytes: ByteArray): SecretValue {
        val buffer = Charsets.UTF_8.decode(ByteBuffer.wrap(bytes))
        val chars = CharArray(buffer.remaining()).also { buffer.get(it); buffer.array().fill('\u0000') }
        bytes.fill(0)
        return SecretValue.of(chars).also { chars.fill('\u0000') }
    }

    /**
     * Whoever knows the password can write such a file, so its content is trusted no more than a form or an .ovpn file:
     * it goes through the same checks, and anything unknown is left out.
     */
    private fun incoming(entry: Entry, existing: List<VpnProfile>): IncomingProfile {
        fun text(name: String) = entry[name]?.toString(Charsets.UTF_8)
        val name = text(NAME).orEmpty().trim()
        val shown = name.filterNot(Char::isISOControl).take(80).ifEmpty { "Profile without a name" }
        val protocol = VpnProtocol.fromId(text(PROTOCOL).orEmpty())
            ?: return IncomingProfile(shown, null, null, null, "This version of UniVPN doesn't know its VPN type. Update UniVPN.")
        val values = entry.filterKeys { it.startsWith(VALUE) }.entries.associate { (key, value) -> key.removePrefix(VALUE) to value.toString(Charsets.UTF_8) }
        val secrets = entry.filterKeys { it.startsWith(SECRET) }.entries.mapNotNull { (key, value) -> secretName(key.removePrefix(SECRET))?.let { it to decode(value) } }.toMap()
        val missing = text(MISSING).orEmpty().split(',').mapNotNull(::secretName).toSet() - secrets.keys
        var draft = ProfileDraft(name, protocol, values = values, secrets = secrets)
        var problem: String? = null
        if (protocol == VpnProtocol.OPENVPN) when (val checked = checkOpenVpn(draft, text(CONFIG).orEmpty(), missing)) {
            is Checked.Good -> draft = checked.draft
            is Checked.Bad -> problem = checked.problem
        }
        val fields = ProtocolForm.fields(protocol, draft.values)
        val known = fields.mapNotNull { it.secretName }.toSet() + if (protocol == VpnProtocol.OPENVPN) KEY_FILES.keys else emptySet()
        draft = draft.copy(secrets = draft.secrets.filterKeys { it in known })
        val singleLine = fields.filter { it.kind == FieldKind.SECRET }.mapNotNull { it.secretName }
        problem = problem
            ?: ProfileValidator.validate(draft, known).firstOrNull()?.let { error -> listOfNotNull(fields.firstOrNull { it.key == error.field }?.label, error.message).joinToString(": ") }
            ?: "A password contains a line break.".takeIf { singleLine.any { draft.secrets[it]?.use { text -> text.any { c -> c in "\r\n\u0000" } } == true } }
        val server = if (protocol == VpnProtocol.WIREGUARD) draft.values[FieldKeys.wgPeer(0, "endpoint")]?.let(NetworkSyntax::parseEndpoint)
        else draft.values[FieldKeys.HOST]?.takeIf(NetworkSyntax::isHost)?.let { ServerAddress(it, draft.values[FieldKeys.PORT]?.toIntOrNull()) }
        if (problem != null) {
            (secrets + draft.secrets).values.forEach(SecretValue::close)
            return IncomingProfile(shown, protocol, server, null, problem)
        }
        val group = text(GROUP)?.trim()?.takeIf { ProfileValidator.validateName(it) == null }
        val namesakes = existing.filter { it.name == name }
        return IncomingProfile(
            shown, protocol, server, NewProfile(draft, group, text(FAVORITE) == "true", text(DEFAULT) == "true"),
            alreadyHere = namesakes.any { it.protocol == protocol && it.server == server && it.username.orEmpty() == draft.values[FieldKeys.USERNAME].orEmpty() },
            nameTaken = namesakes.isNotEmpty(), missing = missing intersect known,
        )
    }

    private sealed interface Checked {
        class Good(val draft: ProfileDraft) : Checked
        class Bad(val problem: String) : Checked
    }

    /** Puts the .ovpn file together again and imports it, so that exactly the same rules apply. */
    private fun checkOpenVpn(draft: ProfileDraft, config: String, missing: Set<SecretName>): Checked {
        val text = buildString {
            appendLine(config)
            KEY_FILES.forEach { (name, tag) ->
                val secret = draft.secrets[name]
                if (secret == null && name !in missing) return@forEach
                appendLine("<$tag>")
                if (secret != null) appendLine(secret.use { String(it) })
                // The importer has to know that there is a key, and whether it asks for a passphrase.
                else appendLine("-----BEGIN ${if (draft.values[FieldKeys.OVPN_KEY_ENCRYPTED] == "true") "ENCRYPTED " else ""}PRIVATE KEY-----")
                appendLine("</$tag>")
            }
        }
        return when (val result = openVpn.parse("exported.ovpn", text, CompanionFiles.NONE)) {
            is ImportResult.Failure -> Checked.Bad(result.problems.first().message)
            is ImportResult.Success -> {
                val imported = result.imported
                val (left, found) = imported.secrets.entries.partition { it.key in missing }
                left.forEach { it.value.close() }
                if (imported.blocked.isNotEmpty()) {
                    found.forEach { it.value.close() }
                    return Checked.Bad("It tries to run commands on your computer. UniVPN never does that.")
                }
                KEY_FILES.keys.forEach { draft.secrets[it]?.close() }
                Checked.Good(
                    draft.copy(
                        config = imported.config,
                        // Facts come from the file itself, and the user's choices from the profile.
                        values = imported.values + draft.values.filterKeys { it !in OVPN_FACTS },
                        secrets = draft.secrets.filterKeys { it !in KEY_FILES } + found.associate { it.key to it.value },
                    ),
                )
            }
        }
    }

    private fun secretName(text: String): SecretName? = try { SecretName(text) } catch (_: IllegalArgumentException) { null }

    /** People leave out the ending. The dialog then hasn't asked about a file that already has the full name, so that one stays. */
    private fun withEnding(target: Path): Path {
        val name = target.fileName.toString()
        if (name.endsWith(ENDING, ignoreCase = true)) return target
        return generateSequence(1) { it + 1 }.map { target.resolveSibling(name + (if (it == 1) "" else "-$it") + ENDING) }.first { !Files.exists(it) }
    }

    /** Only this user may read the file. It appears under its name when it is complete, also on a stick that is pulled out right after. */
    private fun save(content: ByteArray, target: Path) {
        val partial = target.resolveSibling(".${UUID.randomUUID()}.part")
        try {
            FileChannel.open(partial, setOf(CREATE_NEW, WRITE), *OwnerOnly.newFile).use { out ->
                val buffer = ByteBuffer.wrap(content)
                while (buffer.hasRemaining()) out.write(buffer)
                out.force(true)
            }
            try {
                Files.move(partial, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(partial, target, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(partial)
        }
    }

    companion object {
        const val ENDING = ".univpn"
        const val MIN_PASSWORD = 10
        private const val MAX_BYTES = 64 * 1024 * 1024
        private const val NAME = "name"
        private const val PROTOCOL = "protocol"
        private const val GROUP = "group"
        private const val CONFIG = "config"
        private const val FAVORITE = "favorite"
        private const val DEFAULT = "default"
        private const val MISSING = "missing"
        private const val VALUE = "value."
        private const val SECRET = "secret."
        private val OVPN_FACTS = setOf(FieldKeys.HOST, FieldKeys.PORT, FieldKeys.OVPN_USER_PASS, FieldKeys.OVPN_KEY_ENCRYPTED, FieldKeys.OVPN_TRANSPORT)

        /** Whether [profile] can't be repaired by hand if its keys stay behind: only its .ovpn file has them. */
        fun needsItsFile(profile: VpnProfile) = profile.secrets.any { it in KEY_FILES }
    }
}
