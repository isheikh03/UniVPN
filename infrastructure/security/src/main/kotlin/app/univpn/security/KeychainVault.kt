package app.univpn.security

import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.VaultException
import app.univpn.application.ports.VaultStatus
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.platform.macos.KeychainItems
import app.univpn.platform.macos.LoginKeychain
import app.univpn.platform.macos.MacException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.CharBuffer

/** Stores credentials in the Keychain of macOS. Each is an item of its own, with the account `<profile>/<secret>`. */
class KeychainVault(private val items: KeychainItems = LoginKeychain()) : SecretVault {
    private val lock = Mutex()

    override suspend fun status(): VaultStatus = try {
        locked { items.accounts() }
        VaultStatus.Ready("macOS Keychain")
    } catch (_: VaultException) {
        VaultStatus.Unavailable("The Keychain doesn't answer.", "Open the app Keychain Access and check that it shows a keychain called \"login\". Then start UniVPN again.")
    }

    override suspend fun put(profile: ProfileId, name: SecretName, value: SecretValue, label: String) {
        val plain = value.use { chars ->
            val encoded = Charsets.UTF_8.encode(CharBuffer.wrap(chars))
            ByteArray(encoded.remaining()).also { encoded.get(it); encoded.array().fill(0) }
        }
        try {
            locked { items.write(account(profile, name), label, plain) }
        } finally {
            plain.fill(0)
        }
    }

    override suspend fun get(profile: ProfileId, name: SecretName): SecretValue? = locked {
        val plain = items.read(account(profile, name)) ?: return@locked null
        val chars = Charsets.UTF_8.decode(ByteBuffer.wrap(plain))
        plain.fill(0)
        CharArray(chars.remaining()).let { copy ->
            chars.get(copy)
            SecretValue.of(copy).also { copy.fill('\u0000'); chars.array().fill('\u0000') }
        }
    }

    override suspend fun names(profile: ProfileId): Set<SecretName> = locked { accounts(profile).map { SecretName(it.removePrefix(folder(profile))) }.toSet() }
    override suspend fun delete(profile: ProfileId, name: SecretName) = locked { items.delete(account(profile, name)) }
    override suspend fun deleteAll(profile: ProfileId) = locked { accounts(profile).forEach(items::delete) }

    private fun accounts(profile: ProfileId) = items.accounts().filter { it.startsWith(folder(profile)) }

    /** macOS may ask the user first, and then this waits for the answer. */
    private suspend fun <T> locked(block: () -> T): T = lock.withLock {
        withContext(Dispatchers.IO) {
            try {
                block()
            } catch (e: MacException) {
                throw VaultException(
                    when (e.code) {
                        CANCELLED, REFUSED -> "macOS didn't let UniVPN use the Keychain. Try again, and choose \"Always Allow\" when macOS asks."
                        LOCKED -> "The Keychain is locked. Unlock it in the app Keychain Access and try again."
                        else -> "The Keychain refused the request (error ${e.code})."
                    },
                    e,
                )
            }
        }
    }

    private companion object {
        /** errSecUserCanceled, errSecAuthFailed and errSecInteractionNotAllowed */
        const val CANCELLED = -128
        const val REFUSED = -25293
        const val LOCKED = -25308

        fun folder(profile: ProfileId) = "${profile.value}/"
        fun account(profile: ProfileId, name: SecretName) = folder(profile) + name.value
    }
}
