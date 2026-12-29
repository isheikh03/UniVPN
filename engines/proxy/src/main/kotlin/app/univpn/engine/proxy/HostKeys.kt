package app.univpn.engine.proxy

import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.transport.verification.OpenSSHKnownHosts
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64

/**
 * The SSH servers this user already trusts: UniVPN's own list, and OpenSSH's, which is only read.
 * Both have the same format.
 */
internal class HostKeys(private val own: Path, private val others: List<Path>) {
    enum class Verdict { KNOWN, UNKNOWN, CHANGED, REVOKED }

    /** Withdrawn keys are kept apart: a line for all hosts would otherwise make every server look known. */
    private class Entries(file: Path) {
        private val lines = (if (Files.isReadable(file)) Files.readAllLines(file) else emptyList()).partition { it.trimStart().startsWith("@revoked") }
        val revoked = parse(lines.first)
        val trusted = parse(lines.second)
        private fun parse(lines: List<String>) = OpenSSHKnownHosts(StringReader(lines.joinToString("\n")))
    }

    private val lists = (listOf(own) + others).map { it to Entries(it) }

    fun algorithms(host: String, port: Int): List<String> = lists.flatMap { it.second.trusted.findExistingAlgorithms(host, port) }.distinct()

    fun judge(host: String, port: Int, key: PublicKey): Verdict = when {
        lists.any { it.second.revoked.isRevoked(host, port, key) } -> Verdict.REVOKED
        lists.any { it.second.trusted.verify(host, port, key) } -> Verdict.KNOWN
        // Also when only another type of key is known: an impostor could simply offer a new type.
        algorithms(host, port).isNotEmpty() -> Verdict.CHANGED
        else -> Verdict.UNKNOWN
    }

    /** The files that know [host], for messages. */
    fun sources(host: String, port: Int): List<Path> = lists.filter { it.second.trusted.findExistingAlgorithms(host, port).isNotEmpty() }.map { it.first }

    fun remember(host: String, port: Int, key: PublicKey) {
        val name = if (port == 22) host else "[$host]:$port"
        val line = "$name ${KeyType.fromKey(key)} ${Base64.getEncoder().encodeToString(encoded(key))}\n"
        val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        Files.newByteChannel(own, setOf(CREATE, WRITE, APPEND), mode).use { it.write(java.nio.ByteBuffer.wrap(line.toByteArray())) }
    }

    companion object {
        private fun encoded(key: PublicKey): ByteArray = Buffer.PlainBuffer().putPublicKey(key).compactData

        /** Written like `ssh` does, so the two can be compared. */
        fun fingerprint(key: PublicKey): String =
            "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(encoded(key)))
    }
}
