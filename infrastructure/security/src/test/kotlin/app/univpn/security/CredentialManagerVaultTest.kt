package app.univpn.security

import app.univpn.application.ports.VaultException
import app.univpn.application.ports.VaultStatus
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.platform.windows.CredentialEntries
import app.univpn.platform.windows.WindowsCredentials
import app.univpn.platform.windows.WindowsException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class MemoryEntries : CredentialEntries {
    val all = sortedMapOf<String, CredentialEntries.Entry>()
    var writesLeft = Int.MAX_VALUE
    override fun read(name: String) = all[name]?.let { CredentialEntries.Entry(it.note, it.secret.copyOf()) }
    override fun write(name: String, user: String, note: String, secret: ByteArray) {
        require(secret.size <= CredentialEntries.LIMIT)
        if (writesLeft-- <= 0) throw WindowsException("Saving a credential", 8)
        all[name] = CredentialEntries.Entry(note, secret.copyOf())
    }
    override fun delete(name: String) { all.remove(name) }
    override fun names(prefix: String) = all.keys.filter { it.startsWith(prefix) }
}

class CredentialManagerVaultTest {
    private suspend fun CredentialManagerVault.text(profile: ProfileId, name: SecretName) = get(profile, name)?.use { String(it) }

    private suspend fun exercise(vault: CredentialManagerVault) {
        assertIs<VaultStatus.Ready>(vault.status())
        val a = ProfileId.new()
        val b = ProfileId.new()
        val key = SecretName.wireGuardPeerPsk(1)
        try {
            assertNull(vault.get(a, SecretName.PASSWORD))
            // Around the limit of one entry, a long private key, and letters that take several bytes.
            for (text in listOf("x", "", "pässwörd 🔑", "k".repeat(2_559), "k".repeat(2_560), "k".repeat(2_561), "ü🔑".repeat(3_000), "short again")) {
                vault.put(a, SecretName.PASSWORD, SecretValue.of(text), "UniVPN test")
                assertEquals(text, vault.text(a, SecretName.PASSWORD), "${text.length} characters")
            }
            vault.put(a, key, SecretValue.of("key"), "UniVPN test")
            vault.put(b, SecretName.PASSWORD, SecretValue.of("other"), "UniVPN test")
            assertEquals(setOf(SecretName.PASSWORD, key), vault.names(a))
            vault.delete(a, key)
            assertNull(vault.get(a, key))
            assertEquals(setOf(SecretName.PASSWORD), vault.names(a))
            vault.deleteAll(a)
            assertTrue(vault.names(a).isEmpty())
            assertEquals("other", vault.text(b, SecretName.PASSWORD), "Another profile isn't affected")
        } finally {
            vault.deleteAll(a)
            vault.deleteAll(b)
        }
    }

    @Test
    fun `keeps secrets of any length`() = runTest {
        val entries = MemoryEntries()
        exercise(CredentialManagerVault(entries))
        assertTrue(entries.all.isEmpty(), "Nothing is left behind: ${entries.all.keys}")
    }

    /** With names of its own, which it removes again. */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `works with the real Credential Manager`() = runTest { exercise(CredentialManagerVault(WindowsCredentials())) }

    @Test
    fun `half a key is never used`() = runTest {
        val entries = MemoryEntries()
        val vault = CredentialManagerVault(entries)
        val profile = ProfileId.new()
        entries.writesLeft = 2
        assertFailsWith<VaultException> { vault.put(profile, SecretName.PRIVATE_KEY, SecretValue.of("k".repeat(9_000)), "test") }
        assertNull(vault.get(profile, SecretName.PRIVATE_KEY))
        assertTrue(vault.names(profile).isEmpty())

        entries.writesLeft = 9
        vault.put(profile, SecretName.PRIVATE_KEY, SecretValue.of("k".repeat(9_000)), "test")
        entries.all.remove(entries.all.keys.single { it.endsWith("/2") })
        val failure = assertFailsWith<VaultException> { vault.get(profile, SecretName.PRIVATE_KEY) }
        assertTrue("damaged" in failure.message)
    }
}
