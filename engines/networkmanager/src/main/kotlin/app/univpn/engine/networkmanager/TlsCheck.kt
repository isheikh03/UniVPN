package app.univpn.engine.networkmanager

import app.univpn.domain.ServerAddress
import app.univpn.platform.SystemCertificates
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

/** Finds out why a TLS server could not be used, for plugins that only say "failed". Sends no credentials. */
internal class TlsCheck(private val systemAuthorities: Path? = SystemCertificates.file(), private val timeoutMillis: Int = 5_000) {
    enum class Result { UNREACHABLE, NOT_TRUSTED, FINE }

    private companion object { const val LONGEST_ANSWER = 4_096 }

    /** [authority] is PEM text and replaces the system's certificate authorities. */
    fun run(server: ServerAddress, authority: String?): Result = try {
        open(server, authority) { Result.FINE }
    } catch (_: SSLHandshakeException) {
        Result.NOT_TRUSTED
    } catch (_: GeneralSecurityException) {
        Result.NOT_TRUSTED // The profile's certificate can't be read.
    } catch (_: IOException) {
        Result.UNREACHABLE
    }

    /** The start of what a trusted server says about [path]. Null when it can't be asked. */
    fun get(server: ServerAddress, path: String): String? = try {
        open(server, null) { secure ->
            secure.outputStream.write("GET $path HTTP/1.1\r\nHost: $server\r\nConnection: close\r\n\r\n".toByteArray())
            String(secure.inputStream.readNBytes(LONGEST_ANSWER))
        }
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IOException) {
        null
    }

    private fun <T> open(server: ServerAddress, authority: String?, use: (SSLSocket) -> T): T = Socket().use { plain ->
        val port = server.port ?: 443
        plain.connect(InetSocketAddress(server.host, port), timeoutMillis)
        plain.soTimeout = timeoutMillis
        val secure = context(authority).socketFactory.createSocket(plain, server.host, port, true) as SSLSocket
        secure.sslParameters = secure.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        secure.startHandshake()
        use(secure)
    }

    private fun context(authority: String?): SSLContext {
        val pem = authority?.byteInputStream() ?: systemAuthorities?.let(Files::newInputStream) ?: return SSLContext.getDefault()
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        pem.use { CertificateFactory.getInstance("X.509").generateCertificates(it) }.forEachIndexed { i, c -> store.setCertificateEntry("$i", c) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    }
}
