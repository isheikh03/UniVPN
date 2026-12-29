package app.univpn.application.transfer

import app.univpn.domain.SecretValue
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** [message] is safe to show to the user. */
class ProfileFileException(override val message: String, val wrongPassword: Boolean = false) : Exception(message)

/** One profile as named values. Names that a later version adds are ignored by this one. */
internal typealias Entry = Map<String, ByteArray>

/**
 * The file that carries profiles to another computer. It starts with [MAGIC], the version and whether it is encrypted.
 *
 * With a password: the number of PBKDF2 rounds, salt and nonce, then the entries encrypted with AES-256-GCM. That also
 * notices every change, the part before included. Without a password: a checksum, which only notices accidents.
 */
internal object ProfileFile {
    private val MAGIC = "UniVPN profiles\n".toByteArray()
    private const val VERSION: Byte = 1
    private const val ROUNDS = 600_000
    private const val MAX_ROUNDS = 10_000_000
    private const val SALT = 16
    private const val NONCE = 12
    private const val CHECKSUM = 32
    private val START = MAGIC.size + 2

    fun isOne(bytes: ByteArray) = bytes.size >= START && MAGIC.indices.all { bytes[it] == MAGIC[it] }
    fun isEncrypted(bytes: ByteArray) = isOne(bytes) && bytes[START - 1] != 0.toByte()

    fun write(entries: List<Entry>, password: SecretValue?): ByteArray {
        val content = pack(entries)
        try {
            val start = MAGIC + VERSION + (if (password == null) 0 else 1).toByte()
            if (password == null) return start + sha256(content) + content
            val random = SecureRandom()
            val salt = ByteArray(SALT).also(random::nextBytes)
            val nonce = ByteArray(NONCE).also(random::nextBytes)
            val header = start + ByteBuffer.allocate(Int.SIZE_BYTES).putInt(ROUNDS).array() + salt + nonce
            return header + cipher(Cipher.ENCRYPT_MODE, password, salt, ROUNDS, nonce, header).doFinal(content)
        } finally {
            content.fill(0)
        }
    }

    fun read(bytes: ByteArray, password: SecretValue?): List<Entry> {
        if (!isOne(bytes)) throw ProfileFileException("This isn't a file with exported profiles. To use an .ovpn or .conf file, open Add VPN.")
        if (bytes[MAGIC.size] != VERSION) throw ProfileFileException("This file was made by a newer version of UniVPN. Update UniVPN to open it.")
        val input = ByteBuffer.wrap(bytes, START, bytes.size - START)
        if (!isEncrypted(bytes)) {
            val expected = input.take(CHECKSUM)
            val content = input.take(input.remaining())
            if (!MessageDigest.isEqual(expected, sha256(content))) damaged()
            return unpack(content)
        }
        val rounds = input.number()
        val salt = input.take(SALT)
        val nonce = input.take(NONCE)
        // A made-up number could keep the computer busy for hours.
        if (rounds !in 1..MAX_ROUNDS) damaged()
        val content = try {
            cipher(Cipher.DECRYPT_MODE, requireNotNull(password), salt, rounds, nonce, bytes.copyOf(input.position())).doFinal(input.take(input.remaining()))
        } catch (_: AEADBadTagException) {
            throw ProfileFileException("This password doesn't open the file. If you're sure it's right, the file is damaged.", wrongPassword = true)
        } catch (_: GeneralSecurityException) {
            damaged()
        }
        return try { unpack(content) } finally { content.fill(0) }
    }

    private fun cipher(mode: Int, password: SecretValue, salt: ByteArray, rounds: Int, nonce: ByteArray, header: ByteArray): Cipher {
        // Computers write letters such as ü in different ways. The password must be the same on all of them.
        val chars = password.use { Normalizer.normalize(CharBuffer.wrap(it), Normalizer.Form.NFC).toCharArray() }
        val spec = PBEKeySpec(chars, salt, rounds, 256).also { chars.fill('\u0000') }
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
        try {
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(header)
            }
        } finally {
            key.fill(0)
        }
    }

    /** Written into one array of the right size, because a growing one would leave copies of the secrets behind. */
    private fun pack(entries: List<Entry>): ByteArray {
        val named = entries.map { entry -> entry.map { (name, value) -> name.toByteArray() to value } }
        val size = Int.SIZE_BYTES + named.sumOf { entry -> Int.SIZE_BYTES + entry.sumOf { (name, value) -> 2 * Int.SIZE_BYTES + name.size + value.size } }
        val out = ByteBuffer.allocate(size).putInt(named.size)
        named.forEach { entry ->
            out.putInt(entry.size)
            entry.forEach { (name, value) -> out.putInt(name.size).put(name).putInt(value.size).put(value) }
        }
        return out.array()
    }

    private fun unpack(content: ByteArray): List<Entry> {
        val input = ByteBuffer.wrap(content)
        val entries = input.many { input.many { input.take(input.number()).toString(Charsets.UTF_8) to input.take(input.number()) }.toMap() }
        if (input.hasRemaining()) damaged()
        return entries
    }

    /** Everything listed takes at least four bytes, so a made-up count can't use up the memory. */
    private fun <T> ByteBuffer.many(item: () -> T): List<T> {
        val count = number()
        if (count !in 0..remaining() / Int.SIZE_BYTES) damaged()
        return List(count) { item() }
    }

    private fun ByteBuffer.number(): Int = if (remaining() < Int.SIZE_BYTES) damaged() else getInt()
    private fun ByteBuffer.take(size: Int): ByteArray = if (size !in 0..remaining()) damaged() else ByteArray(size).also(::get)
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun damaged(): Nothing = throw ProfileFileException("This file is damaged. Export the profiles again.")
}
