package app.univpn.security

import java.math.BigInteger
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KDF
import javax.crypto.SecretKey
import javax.crypto.spec.HKDFParameterSpec
import javax.crypto.spec.IvParameterSpec

/**
 * The `dh-ietf1024-sha256-aes128-cbc-pkcs7` transport defined by the Secret Service specification.
 * It keeps secrets unreadable to anything recording D-Bus traffic. The group and cipher are fixed by
 * that specification; key derivation and encryption use the JDK's own implementations.
 */
internal class SessionCipher(random: SecureRandom = SecureRandom()) {
    private val random = random
    private val privateKey = BigInteger(PRIME.bitLength() - 1, random).max(BigInteger.TWO)
    private lateinit var key: SecretKey

    val publicKey: ByteArray = BigInteger.TWO.modPow(privateKey, PRIME).unsigned()

    fun agree(peerPublicKey: ByteArray) {
        val peer = BigInteger(1, peerPublicKey)
        require(peer > BigInteger.ONE && peer < PRIME - BigInteger.ONE) { "Invalid public key from the keyring" }
        val shared = peer.modPow(privateKey, PRIME).unsigned().let { ByteArray(GROUP_BYTES - it.size) + it }
        val parameters = HKDFParameterSpec.ofExtract().addIKM(shared).thenExpand(ByteArray(0), 16)
        key = KDF.getInstance("HKDF-SHA256").deriveKey("AES", parameters)
        shared.fill(0)
    }

    fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray> {
        val iv = ByteArray(16).also(random::nextBytes)
        return iv to cipher(Cipher.ENCRYPT_MODE, iv).doFinal(plain)
    }

    fun decrypt(iv: ByteArray, encrypted: ByteArray): ByteArray = cipher(Cipher.DECRYPT_MODE, iv).doFinal(encrypted)

    private fun cipher(mode: Int, iv: ByteArray) =
        Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(mode, key, IvParameterSpec(iv)) }

    private fun BigInteger.unsigned(): ByteArray = toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }

    private companion object {
        const val GROUP_BYTES = 128

        /** RFC 2409, Second Oakley Group. */
        val PRIME = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DD" +
                "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE65381FFFFFFFFFFFFFFFF",
            16,
        )
    }
}
