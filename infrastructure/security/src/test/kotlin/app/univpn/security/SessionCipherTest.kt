package app.univpn.security

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SessionCipherTest {
    @Test
    fun `two sides agree on a key`() = repeat(20) {
        val a = SessionCipher()
        val b = SessionCipher()
        a.agree(b.publicKey)
        b.agree(a.publicKey)
        val plain = "secret-$it".toByteArray()
        val (iv, encrypted) = a.encrypt(plain)
        assertFalse(encrypted.decodeToString().contains("secret"))
        assertContentEquals(plain, b.decrypt(iv, encrypted))
    }

    @Test
    fun `rejects degenerate public keys`() {
        listOf(byteArrayOf(0), byteArrayOf(1)).forEach { assertFailsWith<IllegalArgumentException> { SessionCipher().agree(it) } }
    }
}
