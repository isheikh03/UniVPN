package app.univpn.application.updates

import app.univpn.platform.UpdateException
import app.univpn.platform.UpdateInstaller
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.util.Base64
import java.util.HexFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateServiceTest {
    @TempDir
    lateinit var dir: Path
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val content = ByteArray(200_000) { (it * 7).toByte() }
    private val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))
    private val files = mutableMapOf("univpn_2.0.0_amd64.deb" to content)
    private val folder get() = dir.resolve("updates")

    private fun text(version: String = "2.0.0", file: String = "$hash ${content.size} univpn_2.0.0_amd64.deb") = "UniVPN $version\nNew things.\n$file\n"
    private fun sign(text: String, key: PrivateKey = keys.private): ByteArray =
        Base64.getEncoder().encode(Signature.getInstance("Ed25519").run { initSign(key); update(text.toByteArray()); sign() }) + "\n$text".toByteArray()

    private fun service(notice: ByteArray, current: String = "1.9.9", ending: String? = "_amd64.deb") = UpdateService(
        current, { name -> (if (name == Release.NOTICE) notice else files[name])?.inputStream() ?: throw IOException("404") },
        object : UpdateInstaller {
            override val ending = ending
            override suspend fun install(file: Path) = UpdateInstaller.FinalStep { }
        },
        folder, keys.public,
    )

    @Test
    fun `a signed newer version is found and downloaded`() = runBlocking<Unit> {
        val service = service(sign(text()))
        val release = service.newest()!!
        assertEquals("2.0.0" to "New things.", release.version to release.news)
        val parts = mutableListOf<Float>()
        assertContentEquals(content, Files.readAllBytes(service.download(release, parts::add)))
        assertEquals(1f, parts.last())
        assertEquals(parts.sorted(), parts)
        service.newest()
        assertFalse(Files.exists(folder), "An old download is deleted")
    }

    @Test
    fun `only a higher number is newer`() = runBlocking<Unit> {
        for ((offered, current) in listOf("2.0.0" to "2.0.0", "1.9.9" to "2.0.0", "1.9.9" to "1.10.0", "0.16" to "0.16.0")) assertNull(service(sign(text(offered)), current).newest(), "$offered over $current")
        for ((offered, current) in listOf("0.16.0" to "0.15.5", "1.10.0" to "1.9.9", "1.0" to "0.99.9", "1.0.0.1" to "1.0.0")) assertEquals(offered, service(sign(text(offered)), current).newest()?.version)
    }

    @Test
    fun `nothing counts without the publisher's signature`() = runBlocking<Unit> {
        val good = sign(text())
        val changed = good.clone().also { it[it.size - 3] = 'x'.code.toByte() }
        val stranger = sign(text(), KeyPairGenerator.getInstance("Ed25519").generateKeyPair().private)
        for (notice in listOf(changed, stranger, text().toByteArray(), ByteArray(0), "\n".toByteArray(), "!!\n${text()}".toByteArray(), good.copyOf(good.size - 1)))
            assertTrue("signed" in assertFailsWith<UpdateException> { service(notice).newest() }.message)
    }

    @Test
    fun `a signed notice with something unknown in it is not guessed at`() = runBlocking<Unit> {
        val bad = listOf("../../etc/x", "a/b", "a\\b", ".hidden", "").map { text(file = "$hash 10 $it") } +
            listOf(text(file = "$hash 0 a.deb"), text(file = "$hash 999999999999 a.deb"), text(file = "abc 10 a.deb"), text("2.x"), "Other 2.0.0\n")
        for (notice in bad) assertTrue("can't read" in assertFailsWith<UpdateException>(notice) { service(sign(notice)).newest() }.message)
    }

    @Test
    fun `a file that isn't exactly the published one is deleted`() = runBlocking<Unit> {
        val service = service(sign(text()))
        val release = service.newest()!!
        val name = release.files.single().name
        for (wrong in listOf(content.clone().also { it[5]++ }, content.copyOf(content.size - 1), content + 1, ByteArray(0))) {
            files[name] = wrong
            assertTrue("isn't the one" in assertFailsWith<UpdateException> { service.download(release) {} }.message)
            assertFalse(Files.exists(folder))
        }
        files.clear()
        assertTrue("interrupted" in assertFailsWith<UpdateException> { service.download(release) {} }.message)
    }

    @Test
    fun `without a fitting file the user installs by hand`() = runBlocking<Unit> {
        for (ending in listOf(null, "-setup.exe")) service(sign(text()), ending = ending).let { assertNull(it.fileOf(it.newest()!!)) }
    }

    @Test
    fun `the built-in key is readable`() { assertEquals("EdDSA", Release.PUBLISHER.algorithm) }
}
