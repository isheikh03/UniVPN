package app.univpn.security

import app.univpn.application.ports.VaultException
import app.univpn.application.ports.VaultStatus
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.platform.macos.KeychainItems
import app.univpn.platform.macos.MacException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class MemoryItems : KeychainItems {
    val all = mutableMapOf<String, ByteArray>()
    var error: Int? = null
    private fun <T> answer(value: () -> T): T = error?.let { throw MacException("Reading from the Keychain", it) } ?: value()
    override fun read(account: String) = answer { all[account]?.copyOf() }
    override fun write(account: String, label: String, secret: ByteArray) = answer { all[account] = secret.copyOf() }
    override fun delete(account: String) = answer { all.remove(account); Unit }
    override fun accounts() = answer { all.keys.toList() }
}

class KeychainVaultTest {
    private val items = MemoryItems()
    private val vault = KeychainVault(items)
    private suspend fun text(profile: ProfileId, name: SecretName) = vault.get(profile, name)?.use { String(it) }

    @Test
    fun `keeps the secrets of each profile apart`() = runTest {
        assertIs<VaultStatus.Ready>(vault.status())
        val a = ProfileId.new()
        val b = ProfileId.new()
        val key = SecretName.wireGuardPeerPsk(1)
        assertNull(vault.get(a, SecretName.PASSWORD))
        for (text in listOf("x", "", "pässwörd 🔑", "ü🔑".repeat(3_000), "short again")) {
            vault.put(a, SecretName.PASSWORD, SecretValue.of(text), "UniVPN test")
            assertEquals(text, text(a, SecretName.PASSWORD))
        }
        vault.put(a, key, SecretValue.of("key"), "UniVPN test")
        vault.put(b, SecretName.PASSWORD, SecretValue.of("other"), "UniVPN test")
        assertEquals(setOf(SecretName.PASSWORD, key), vault.names(a))
        vault.delete(a, key)
        assertEquals(setOf(SecretName.PASSWORD), vault.names(a))
        vault.deleteAll(a)
        assertTrue(vault.names(a).isEmpty())
        assertEquals("other", text(b, SecretName.PASSWORD))
    }

    @Test
    fun `explains why the Keychain refuses`() = runTest {
        for ((code, word) in mapOf(-128 to "Always Allow", -25293 to "Always Allow", -25308 to "locked", -1 to "-1")) {
            items.error = code
            assertTrue(word in assertFailsWith<VaultException> { vault.get(ProfileId.new(), SecretName.PASSWORD) }.message)
        }
        assertIs<VaultStatus.Unavailable>(vault.status())
    }
}
