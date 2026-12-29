package app.univpn.security

import app.univpn.application.ports.VaultStatus
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess

/** Run by `./gradlew :infrastructure:security:keyringTest` inside a private D-Bus session. */
fun main() {
    check(System.getenv("UNIVPN_ISOLATED_KEYRING") == "1") { "Refusing to run against a real keyring" }
    val failed = runCatching { runBlocking { exercise(SecretServiceVault()) } }.exceptionOrNull()
    failed?.printStackTrace()
    println(if (failed == null) "Keyring self-test passed" else "Keyring self-test FAILED")
    exitProcess(if (failed == null) 0 else 1)
}

private suspend fun exercise(vault: SecretServiceVault) {
    check(vault.status() is VaultStatus.Ready) { "Vault not ready: ${vault.status()}" }
    val a = ProfileId.new()
    val b = ProfileId.new()
    val key = SecretName.WIREGUARD_PRIVATE_KEY
    suspend fun read(p: ProfileId, n: SecretName) = vault.get(p, n)?.use { String(it) }

    val samples = listOf("x", "pässwörd 🔑", "line one\nline two\n", "k".repeat(16), "long ".repeat(4_000))
    repeat(20) { round -> // Repeated handshakes catch padding mistakes that only affect some keys.
        val text = samples[round % samples.size]
        vault.put(a, SecretName.PASSWORD, SecretValue.of(text), "UniVPN test")
        check(read(a, SecretName.PASSWORD) == text) { "Round trip failed in round $round" }
    }
    vault.put(a, key, SecretValue.of("key"), "UniVPN test")
    vault.put(b, SecretName.PASSWORD, SecretValue.of("other"), "UniVPN test")
    check(vault.names(a) == setOf(SecretName.PASSWORD, key)) { "names: ${vault.names(a)}" }
    vault.delete(a, key)
    check(read(a, key) == null)
    vault.deleteAll(a)
    check(vault.names(a).isEmpty())
    check(read(b, SecretName.PASSWORD) == "other") { "Deleting one profile affected another" }
    vault.deleteAll(b)
}
