package app.univpn.engine.proxy

import app.univpn.domain.ServerAddress
import app.univpn.engine.EndReason
import app.univpn.platform.SystemCertificates
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.CharBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.Security
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Kept only while connected: a proxy asks for it on every connection. */
internal class Login(val user: String, password: CharArray) : AutoCloseable {
    private val secret = password.copyOf()
    fun password(): ByteArray = Charsets.UTF_8.encode(CharBuffer.wrap(secret)).let { b -> ByteArray(b.remaining()).also(b::get) }
    override fun close() = secret.fill('\u0000')
}

/** Turns low-level errors into messages a person can act on. */
internal inline fun <T> reaching(server: ServerAddress, action: () -> T): T = try {
    action()
} catch (e: SessionEnded) {
    throw e
} catch (_: UnknownHostException) {
    throw SessionEnded(EndReason.UNREACHABLE, "The server name ${server.host} couldn't be found. Check the address and your network.")
} catch (_: SocketTimeoutException) {
    throw SessionEnded(EndReason.UNREACHABLE, "The server didn't answer. It may be offline or blocked.")
} catch (_: ConnectException) {
    throw SessionEnded(EndReason.UNREACHABLE, "The server refused the connection. Check the address and port.")
} catch (_: SSLHandshakeException) {
    throw SessionEnded(EndReason.CONFIGURATION, "The server's certificate isn't trusted or doesn't belong to ${server.host}, so UniVPN didn't connect.")
} catch (_: SSLException) {
    throw SessionEnded(EndReason.CONFIGURATION, "The server didn't offer a secure connection on this port.")
} catch (_: IOException) {
    throw SessionEnded(EndReason.UNREACHABLE, "The connection to the server was interrupted.")
}

private fun refused(login: Login?) =
    if (login == null) SessionEnded(EndReason.CONFIGURATION, "This proxy needs a username and password. Add them to the profile.")
    else SessionEnded(EndReason.AUTHENTICATION, "The proxy didn't accept your sign-in details.", canAskAgain = true)

internal class Socks5Server(private val server: ServerAddress, private val login: Login?) : Upstream {
    override val checkEvery: Duration = 30.seconds
    private val port = checkNotNull(server.port)

    override fun check() = reaching(server) { signedIn().close() }

    private fun signedIn(): Socket = Dial.prepared(Dial.socket(server.host, port)) { socket ->
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        output.write(if (login == null) byteArrayOf(5, 1, 0) else byteArrayOf(5, 2, 0, 2))
        if (input.byte() != 5) throw SessionEnded(EndReason.CONFIGURATION, "The server answered, but it isn't a SOCKS5 proxy.")
        when (input.byte()) {
            0 -> Unit
            2 -> {
                val used = login ?: throw refused(null)
                val user = used.user.toByteArray()
                val password = used.password()
                if (user.size > 255 || password.size > 255) throw SessionEnded(EndReason.CONFIGURATION, "The username or password is too long for SOCKS5.")
                output.write(byteArrayOf(1, user.size.toByte()) + user + password.size.toByte() + password)
                password.fill(0)
                input.byte()
                if (input.byte() != 0) throw refused(used)
            }
            else -> throw refused(login)
        }
    }

    override fun open(host: String, port: Int): Channel = Channel.of(
        Dial.prepared(signedIn()) { socket ->
            socket.soTimeout = Dial.TIMEOUT_MILLIS
            val name = host.toByteArray()
            val address = when {
                ':' in host -> byteArrayOf(4) + InetAddress.getByName(host).address
                name.size > 255 -> throw IOException("The name is too long")
                host.all { it.isDigit() || it == '.' } -> byteArrayOf(1) + InetAddress.getByName(host).address
                else -> byteArrayOf(3, name.size.toByte()) + name
            }
            socket.getOutputStream().write(byteArrayOf(5, 1, 0) + address + byteArrayOf((port shr 8).toByte(), port.toByte()))
            val input = socket.getInputStream()
            val (_, status, _, kind) = input.exactly(4).map { it.toInt() }
            if (status != 0) throw IOException("The proxy answered with code $status")
            input.skipNBytes(when (kind) { 1 -> 4L; 4 -> 16L; else -> input.byte().toLong() } + 2)
        },
    )

    override fun close() { login?.close() }
}

/** HTTP and HTTPS proxies. They differ only in how the proxy itself is reached. */
internal class HttpServer(private val server: ServerAddress, private val login: Login?, private val tls: SSLContext?) : Upstream {
    override val checkEvery: Duration = 30.seconds
    private val port = checkNotNull(server.port)

    private fun dial(): Socket {
        val plain = Dial.socket(server.host, port)
        if (tls == null) return plain
        val secure = tls.socketFactory.createSocket(plain, server.host, port, true) as SSLSocket
        return Dial.prepared(secure) {
            it.sslParameters = it.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            it.startHandshake()
        }.apply { soTimeout = Dial.TIMEOUT_MILLIS }
    }

    /** Sends CONNECT and returns the status with the socket, which the caller closes. */
    private fun request(host: String, port: Int): Pair<Socket, Int> {
        val socket = dial()
        try {
            val target = authority(host, port)
            val sign = login?.let {
                val password = it.password()
                "Proxy-Authorization: Basic ${Base64.getEncoder().encodeToString("${it.user}:".toByteArray() + password)}\r\n".also { password.fill(0) }
            }.orEmpty()
            socket.getOutputStream().write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n$sign\r\n".toByteArray())
            val status = STATUS.find(socket.getInputStream().httpHeader().first())?.groupValues?.get(1)?.toInt()
                ?: throw SessionEnded(EndReason.CONFIGURATION, NOT_A_PROXY)
            return socket to status
        } catch (e: IOException) {
            socket.close()
            throw e
        }
    }

    override fun open(host: String, port: Int): Channel {
        val (socket, status) = request(host, port)
        if (status !in 200..299) {
            socket.close()
            throw IOException("The proxy answered with status $status")
        }
        socket.soTimeout = 0
        return Channel.of(socket)
    }

    /**
     * Asks the proxy to connect to itself, so no other server is involved. Most refuse that, which is
     * fine: a proxy looks at the credentials first, and a normal web server answers differently.
     */
    override fun check() = reaching(server) {
        val (socket, status) = request(server.host, port)
        socket.close()
        when (status) {
            407 -> throw refused(login)
            in 200..299, 403, in 502..504 -> Unit
            else -> throw SessionEnded(EndReason.CONFIGURATION, NOT_A_PROXY)
        }
    }

    override fun close() { login?.close() }

    private companion object {
        val STATUS = Regex("^HTTP/1\\.[01] (\\d{3})")
        const val NOT_A_PROXY = "The server answered, but it doesn't work as a proxy."
    }
}

/** Checks servers against Java's list, the system's list and, if given, the company's own certificate. */
internal object Trust {
    fun context(extra: String?, system: Path? = SystemCertificates.file()): SSLContext {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        val builtIn = managers(null).flatMap { it.acceptedIssuers.toList() }
        val fromSystem = system?.takeIf(Files::isReadable)?.let { certificates(Files.readAllBytes(it)) } ?: (windows() + mac())
        (builtIn + fromSystem + extra?.let { certificates(it.toByteArray()) }.orEmpty())
            .forEachIndexed { i, certificate -> store.setCertificateEntry("ca$i", certificate) }
        return SSLContext.getInstance("TLS").apply { init(null, managers(store).toTypedArray(), null) }
    }

    /** The authorities that Windows trusts, among them those that a company adds to its computers. Empty on other systems. */
    private fun windows(): List<X509Certificate> = if (Security.getProvider("SunMSCAPI") == null) emptyList() else
        listOf("Windows-ROOT-CURRENTUSER", "Windows-ROOT-LOCALMACHINE").flatMap { name ->
            val store = KeyStore.getInstance(name).apply { load(null, null) }
            store.aliases().toList().mapNotNull { store.getCertificate(it) as? X509Certificate }
        }

    /** The authorities that macOS trusts for websites, among them those that a user or a company added to the Keychain. Empty on other systems. */
    private fun mac(): List<X509Certificate> = if (Security.getProvider("Apple") == null) emptyList() else
        listOf("KeychainStore-ROOT", "KeychainStore").flatMap { name ->
            val store = KeyStore.getInstance(name).apply { load(null, null) }
            store.aliases().toList().filter(store::isCertificateEntry).mapNotNull { store.getEntry(it, null) as? KeyStore.TrustedCertificateEntry }
                .filter { entry -> forWebsites(entry.attributes.firstOrNull { it.name == TRUSTED_FOR }?.value) }.mapNotNull { it.trustedCertificate as? X509Certificate }
        }

    /** An authority can also be trusted for other things only, such as signed mail. */
    internal fun forWebsites(purposes: String?): Boolean = purposes != null && (ANYTHING in purposes || APPLE_SSL in purposes)

    private const val TRUSTED_FOR = "2.16.840.1.113894.746875.1.1"
    private const val ANYTHING = "2.5.29.37.0"
    private const val APPLE_SSL = "1.2.840.113635.100.1.3"

    fun certificates(pem: ByteArray): List<X509Certificate> = try {
        CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem)).map { it as X509Certificate }
    } catch (_: CertificateException) {
        emptyList()
    }

    private fun managers(store: KeyStore?) = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(store) }.trustManagers.filterIsInstance<X509TrustManager>()
}
