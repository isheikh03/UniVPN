package app.univpn.application.updates

import app.univpn.platform.UpdateException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

data class ReleaseFile(val name: String, val size: Long, val sha256: String)

/** A published version. [news] says in a sentence or two what is new. */
data class Release(val version: String, val news: String, val files: List<ReleaseFile>) {
    /** Whether this is newer than [other]. An older version is never offered, even if it is signed. */
    fun isNewerThan(other: String): Boolean {
        val (own, its) = listOf(version, other).map { text -> text.split('.').map { it.toIntOrNull() ?: return false } }
        for (i in 0 until maxOf(own.size, its.size)) {
            val difference = own.getOrElse(i) { 0 }.compareTo(its.getOrElse(i) { 0 })
            if (difference != 0) return difference > 0
        }
        return false
    }

    companion object {
        /** The name of the file that describes the newest version. packaging/sign-update.py writes it. */
        const val NOTICE = "UPDATE"
        const val LONGEST_NOTICE = 20_000
        private const val LARGEST_FILE = 300_000_000L
        private val TITLE = Regex("UniVPN (\\d{1,4}(?:\\.\\d{1,4}){1,3})")
        private val FILE = Regex("([0-9a-f]{64}) (\\d{1,12}) ([A-Za-z0-9][A-Za-z0-9._-]{0,100})")

        /**
         * The public half of the key that signs every version. The other half never leaves the computer of the person who publishes
         * UniVPN. So nobody else can offer a version, not even with access to the place where the files are.
         */
        val PUBLISHER: PublicKey by lazy { key("MCowBQYDK2VwAyEAE6aB9nA95P0rlkFLBmKSmLJcT1tEjqYo49378ZyjGGw=") }

        fun key(text: String): PublicKey = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(text)))

        /** Reads [notice]: a signature in the first line, and after it the version, what is new, and the files. Nothing in it counts before the signature is checked. */
        fun read(notice: ByteArray, publisher: PublicKey): Release {
            val end = notice.indexOf('\n'.code.toByte())
            if (end < 0 || !signed(notice, end, publisher)) throw UpdateException("The information about the newest version isn't signed by UniVPN's publisher, so it was ignored.")
            val lines = String(notice, end + 1, notice.size - end - 1).trimEnd('\n').lines()
            val version = lines.firstOrNull()?.let(TITLE::matchEntire)?.groupValues?.get(1) ?: throw UNREADABLE
            val files = lines.drop(2).map { line ->
                val (hash, size, name) = (FILE.matchEntire(line) ?: throw UNREADABLE).destructured
                ReleaseFile(name, size.toLong().takeIf { it in 1..LARGEST_FILE } ?: throw UNREADABLE, hash)
            }
            return Release(version, lines.getOrElse(1) { "" }, files)
        }

        private fun signed(notice: ByteArray, end: Int, publisher: PublicKey): Boolean = try {
            val signature = Base64.getDecoder().decode(String(notice, 0, end))
            Signature.getInstance("Ed25519").run {
                initVerify(publisher)
                update(notice, end + 1, notice.size - end - 1)
                verify(signature)
            }
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }

        private val UNREADABLE get() = UpdateException("This UniVPN can't read the information about the newest version. Download it from the website.")
    }
}
