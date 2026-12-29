package app.univpn.engine.networkmanager

import app.univpn.domain.ServerAddress
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.HexFormat
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** Reads the certificate a server presents. It trusts nothing: it always breaks off the handshake, before anything is sent. */
internal object ServerCertificate {
    private const val TIMEOUT_MILLIS = 5_000

    /** [address] is where the server is, when its name must not be looked up. */
    fun read(server: ServerAddress, address: String = server.host): X509Certificate? {
        var seen: X509Certificate? = null
        val reader = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = throw CertificateException("Never trusted")
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {
                seen = chain.firstOrNull()
                throw CertificateException("Only read, never trusted")
            }
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }
        val port = server.port ?: 443
        try {
            Socket().use { plain ->
                plain.connect(InetSocketAddress(address, port), TIMEOUT_MILLIS)
                plain.soTimeout = TIMEOUT_MILLIS
                val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(reader), null) }
                (context.socketFactory.createSocket(plain, server.host, port, true) as SSLSocket).startHandshake()
            }
        } catch (_: IOException) {
            // Expected, because the reader refuses every certificate.
        } catch (_: GeneralSecurityException) {
            return null
        }
        return seen
    }

    /** As browsers show it, in two lines. */
    fun fingerprint(certificate: X509Certificate): String =
        HexFormat.ofDelimiter(":").withUpperCase().formatHex(sha256(certificate.encoded)).chunked(48).joinToString("\n") { it.trimEnd(':') }

    /** As openconnect wants it: of the public key. */
    fun pin(certificate: X509Certificate): String = "pin-sha256:" + Base64.getEncoder().encodeToString(sha256(certificate.publicKey.encoded))

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
}

/** Recognizes Fortinet's gateways, which people easily mistake for other kinds of VPN servers. */
internal object FortiGate {
    private val MAKER = Regex("(^|,)O=Fortinet(,|$)", RegexOption.IGNORE_CASE)

    fun answers(server: ServerAddress, tls: TlsCheck = TlsCheck()): Boolean {
        val certificate = ServerCertificate.read(server) ?: return false
        // The certificate it left the factory with, or a proper one and Fortinet's own sign-in page.
        return made(certificate) || tls.get(server, "/remote/info")?.contains("<api encmethod=") == true
    }

    private fun made(certificate: X509Certificate) =
        listOf(certificate.subjectX500Principal, certificate.issuerX500Principal).any { MAKER.containsMatchIn(it.name) }
}

/** The servers whose certificate the user has confirmed, as lines like `vpn.example.com:443 pin-sha256:...`. */
internal class TrustedServers(val file: Path) {
    fun find(server: ServerAddress): String? = lines().firstOrNull { it.substringBefore(' ') == "$server" }?.substringAfter(' ')?.trim()
    fun remember(server: ServerAddress, pin: String) = write(others(server) + "$server $pin")
    fun forget(server: ServerAddress) = write(others(server))

    private fun others(server: ServerAddress) = lines().filter { it.substringBefore(' ') != "$server" }
    private fun lines(): List<String> = if (Files.exists(file)) Files.readAllLines(file).filter { it.isNotBlank() } else emptyList()

    private fun write(lines: List<String>) {
        val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
        val fresh = Files.createTempFile(file.toAbsolutePath().parent, "trusted", null, mode)
        try {
            Files.write(fresh, lines)
            Files.move(fresh, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(fresh)
        }
    }
}
