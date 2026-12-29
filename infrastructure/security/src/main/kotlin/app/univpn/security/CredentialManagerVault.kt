package app.univpn.security

import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.VaultException
import app.univpn.application.ports.VaultStatus
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.platform.windows.CredentialEntries
import app.univpn.platform.windows.WindowsCredentials
import app.univpn.platform.windows.WindowsException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.CharBuffer

/**
 * Stores credentials in the Windows Credential Manager. An entry there holds at most 2560 bytes, but private keys are
 * often longer. They are cut into parts: `UniVPN/<profile>/<secret>/0`, `/1` and so on. Part 0 notes how many there are.
 */
class CredentialManagerVault(private val entries: CredentialEntries = WindowsCredentials()) : SecretVault {
    private val lock = Mutex()

    override suspend fun status(): VaultStatus = try {
        locked { entries.names(ROOT) }
        VaultStatus.Ready("Windows Credential Manager")
    } catch (_: VaultException) {
        VaultStatus.Unavailable(
            "The Windows Credential Manager doesn't answer.", "Start the Windows service \"Credential Manager\", or ask the administrator of this computer to allow it.",
        )
    }

    override suspend fun put(profile: ProfileId, name: SecretName, value: SecretValue, label: String) {
        val plain = value.use { chars ->
            val encoded = Charsets.UTF_8.encode(CharBuffer.wrap(chars))
            ByteArray(encoded.remaining()).also { encoded.get(it); encoded.array().fill(0) }
        }
        try {
            locked {
                remove(folder(profile, name))
                val parts = maxOf(1, (plain.size + CredentialEntries.LIMIT - 1) / CredentialEntries.LIMIT)
                // Part 0 comes last. Without it the others count as nothing, so half a key is never used.
                for (i in parts - 1 downTo 0) {
                    val part = plain.copyOfRange(i * CredentialEntries.LIMIT, minOf(plain.size, (i + 1) * CredentialEntries.LIMIT))
                    try {
                        entries.write("${folder(profile, name)}$i", label, "$parts", part)
                    } finally {
                        part.fill(0)
                    }
                }
            }
        } finally {
            plain.fill(0)
        }
    }

    override suspend fun get(profile: ProfileId, name: SecretName): SecretValue? = locked {
        val first = entries.read("${folder(profile, name)}0") ?: return@locked null
        val parts = mutableListOf(first.secret)
        try {
            val count = first.note?.toIntOrNull() ?: throw VaultException(DAMAGED)
            for (i in 1..<count) parts += entries.read("${folder(profile, name)}$i")?.secret ?: throw VaultException(DAMAGED)
            val joined = ByteBuffer.allocate(parts.sumOf { it.size })
            parts.forEach(joined::put)
            val plain = joined.array()
            val chars = Charsets.UTF_8.decode(ByteBuffer.wrap(plain))
            plain.fill(0)
            CharArray(chars.remaining()).let { copy ->
                chars.get(copy)
                SecretValue.of(copy).also { copy.fill('\u0000'); chars.array().fill('\u0000') }
            }
        } finally {
            parts.forEach { it.fill(0) }
        }
    }

    override suspend fun names(profile: ProfileId): Set<SecretName> = locked {
        entries.names(folder(profile)).filter { it.endsWith("/0") }.map { SecretName(it.removePrefix(folder(profile)).removeSuffix("/0")) }.toSet()
    }

    override suspend fun delete(profile: ProfileId, name: SecretName) = locked { remove(folder(profile, name)) }
    override suspend fun deleteAll(profile: ProfileId) = locked { remove(folder(profile)) }

    /** Part 0 goes first, for the same reason that it is written last. */
    private fun remove(folder: String) = entries.names(folder).sortedBy { !it.endsWith("/0") }.forEach(entries::delete)

    private suspend fun <T> locked(block: () -> T): T = lock.withLock {
        withContext(Dispatchers.IO) {
            try {
                block()
            } catch (e: WindowsException) {
                throw VaultException("The Windows Credential Manager refused the request (error ${e.code}).", e)
            }
        }
    }

    private companion object {
        const val ROOT = "UniVPN/"
        const val DAMAGED = "A saved password or key is damaged. Edit the profile and enter it again."
        fun folder(profile: ProfileId) = "$ROOT${profile.value}/"
        fun folder(profile: ProfileId, name: SecretName) = "${folder(profile)}${name.value}/"
    }
}
