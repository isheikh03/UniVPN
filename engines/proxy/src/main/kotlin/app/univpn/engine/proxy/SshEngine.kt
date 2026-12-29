package app.univpn.engine.proxy

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineCapabilities
import app.univpn.engine.EngineFeature
import app.univpn.platform.SystemProxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.keepalive.KeepAliveRunner
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthMethod
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.AuthPublickey
import net.schmizz.sshj.userauth.method.ChallengeResponseProvider
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.Resource
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.Proxy
import java.net.Socket
import java.nio.file.Path
import java.security.PublicKey
import javax.net.SocketFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

/** Forwards connections through a server the user can log in to, like `ssh -D`. */
class SshEngine(
    systemProxy: SystemProxy,
    /** UniVPN's own list of trusted servers. */
    private val ownHosts: Path,
    /** Lists that are only read. */
    private val otherHosts: List<Path> = listOf(Path.of(System.getProperty("user.home"), ".ssh", "known_hosts")),
    tick: Duration = TICK,
) : TunnelEngine(systemProxy, tick) {
    override val id = "ssh"
    override val displayName = "SSH"
    override val protocols = setOf(VpnProtocol.SSH)
    override val capabilities = EngineCapabilities(setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS, EngineFeature.MFA))

    override fun validate(profile: VpnProfile): List<String> =
        super.validate(profile) + if (profile.username == null) listOf("Enter your username for this profile.") else emptyList()

    override suspend fun open(profile: VpnProfile, credentials: CredentialSource): Upstream {
        val server = checkNotNull(profile.server)
        val client = SSHClient(DefaultConfig().apply { keepAliveProvider = KeepAliveProvider.KEEP_ALIVE })
        client.socketFactory = Direct
        client.connectTimeout = Dial.TIMEOUT_MILLIS
        // The user may be answering a question. The coordinator limits the rest of the time.
        client.transport.timeoutMs = PROMPT_MILLIS
        (client.connection.keepAlive as KeepAliveRunner).apply { keepAliveInterval = KEEPALIVE_SECONDS; maxAliveCount = KEEPALIVE_MISSES }
        var ok = false
        try {
            // Scoped, so questions the library asks from its own threads end together with the session.
            coroutineScope {
                val identity = Identity(HostKeys(ownHosts, otherHosts), credentials, this)
                client.addHostKeyVerifier(identity)
                val signIn = SignIn(credentials, this, profile, client)
                explaining(server, { identity.ended ?: signIn.ended }, signIn::refused) {
                    runInterruptible { client.connect(server.host, checkNotNull(server.port)) }
                    val methods = signIn.methods()
                    runInterruptible { client.auth(profile.username, methods) }
                }
            }
            client.transport.timeoutMs = Dial.TIMEOUT_MILLIS
            return SshServer(client).also { ssh -> runInterruptible { ssh.probe(checkNotNull(server.port)) }; ok = true }
        } finally {
            if (!ok) quietlyClose(client)
        }
    }

    private suspend fun explaining(server: ServerAddress, known: () -> SessionEnded?, refused: () -> SessionEnded, action: suspend () -> Unit) = try {
        action()
    } catch (e: CancellationException) {
        throw known() ?: e
    } catch (e: UserAuthException) {
        throw known() ?: refused()
    } catch (e: IOException) {
        throw known() ?: reaching(server) { throw rootOf(e) }
    }

    /** The library wraps network errors. */
    private fun rootOf(error: IOException): IOException = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<IOException>().last()

    private object Direct : SocketFactory() {
        override fun createSocket() = Socket(Proxy.NO_PROXY).apply { tcpNoDelay = true }
        private fun unused(): Nothing = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int): Socket = unused()
        override fun createSocket(host: String?, port: Int, local: java.net.InetAddress?, localPort: Int): Socket = unused()
        override fun createSocket(host: java.net.InetAddress?, port: Int): Socket = unused()
        override fun createSocket(host: java.net.InetAddress?, port: Int, local: java.net.InetAddress?, localPort: Int): Socket = unused()
    }

    internal companion object {
        const val PROMPT_MILLIS = 6 * 60 * 1000
        const val KEEPALIVE_SECONDS = 10
        const val KEEPALIVE_MISSES = 3

        fun quietlyClose(client: SSHClient) = try { client.close() } catch (_: IOException) { }
    }
}

/** Asks from one of the library's threads and waits there. */
private fun <T> CoroutineScope.blocking(question: suspend () -> T): T = async { question() }.let { runBlocking { it.await() } }

/** Decides whether the server is the one the user means. */
private class Identity(private val keys: HostKeys, private val credentials: CredentialSource, private val scope: CoroutineScope) : HostKeyVerifier {
    @Volatile var ended: SessionEnded? = null
        private set

    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = keys.algorithms(hostname, port)

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        val problem = when (keys.judge(hostname, port, key)) {
            HostKeys.Verdict.KNOWN -> return true
            HostKeys.Verdict.REVOKED -> "This server uses a key that is marked as stolen or withdrawn, so UniVPN didn't connect."
            HostKeys.Verdict.CHANGED ->
                "The identity of this server has changed since you last connected. Someone may be intercepting the connection, so UniVPN didn't sign in. " +
                    "If the server was set up again, ask its owner for the new fingerprint and remove its old line from ${keys.sources(hostname, port).joinToString(" and ")}."
            HostKeys.Verdict.UNKNOWN -> {
                if (trusts(hostname, port, key)) {
                    keys.remember(hostname, port, key)
                    return true
                }
                ended = SessionEnded(TunnelEngine.CANCELLED)
                return false
            }
        }
        ended = SessionEnded(EndReason.CONFIGURATION, problem)
        return false
    }

    private fun trusts(host: String, port: Int, key: PublicKey): Boolean = scope.blocking {
        credentials.ask(
            CredentialPrompt(
                emptyList(), question = "Is this the right server?", accept = "Trust and connect",
                message = "This is the first connection to ${authority(host, port)}. Compare its fingerprint with the one from the server's owner:\n\n" +
                    "${HostKeys.fingerprint(key)}\n\nIf they differ, someone may be intercepting the connection.",
            ),
        ) != null
    }
}

/** Supplies keys, passwords and codes in the order the server asks for them. A password is sent only once. */
private class SignIn(
    private val credentials: CredentialSource, private val scope: CoroutineScope, private val profile: VpnProfile, private val client: SSHClient,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Why signing in stopped. The library may report it as a different error. */
    @Volatile var ended: SessionEnded? = null
        private set
    private var passwordSent = false
    private val hasKey = SecretName.PRIVATE_KEY in profile.secrets

    private fun stop(reason: SessionEnded): Nothing {
        ended = reason
        throw UserAuthException(reason.ended.message)
    }

    /** The server has turned down everything that could be offered. */
    fun refused() = when {
        passwordSent -> SessionEnded(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true)
        hasKey -> SessionEnded(EndReason.AUTHENTICATION, "The server didn't accept your key. Add its public part to your account on the server.")
        else -> SessionEnded(EndReason.CONFIGURATION, "This server doesn't accept passwords. Add your private key to the profile.")
    }

    suspend fun methods(): List<AuthMethod> = listOfNotNull(key()?.let(::AuthPublickey), AuthKeyboardInteractive(Questions()), AuthPassword(Password()))

    private fun password(): CharArray {
        if (passwordSent) stop(refused())
        passwordSent = true
        return try {
            scope.blocking { credentials.password(if (hasKey) "The server didn't accept your key alone. Enter your password as well." else null) }
        } catch (e: SessionEnded) {
            stop(e)
        }
    }

    private inner class Password : PasswordFinder {
        override fun reqPassword(resource: Resource<*>?): CharArray = password()
        override fun shouldRetry(resource: Resource<*>?) = false
    }

    private inner class Questions : ChallengeResponseProvider {
        private var instruction: String? = null
        override fun getSubmethods(): List<String> = emptyList()
        override fun shouldRetry() = false
        override fun init(resource: Resource<*>?, name: String?, instruction: String?) {
            this.instruction = listOfNotNull(name, instruction).filter { it.isNotBlank() }.joinToString("\n").ifEmpty { null }
        }

        override fun getResponse(prompt: String, echo: Boolean): CharArray {
            if (!echo && "password" in prompt.lowercase() && "one-time" !in prompt.lowercase()) return password()
            val field = PromptField(CHALLENGE, prompt.trim().trimEnd(':').ifEmpty { "Response" }, visible = echo, oneTime = true)
            val answer = scope.blocking { credentials.ask(CredentialPrompt(listOf(field), instruction)) } ?: stop(SessionEnded(TunnelEngine.CANCELLED))
            return answer.getValue(CHALLENGE).consume { it.copyOf() }
        }
    }

    /** Opens the profile's key. A wrong passphrase is noticed here, without contacting the server. */
    private suspend fun key(): KeyProvider? {
        if (!hasKey) return null
        val text = credentials.stored(SecretName.PRIVATE_KEY)?.consume { String(it) }
            ?: stop(SessionEnded(EndReason.CONFIGURATION, "The private key of this profile is missing from your saved credentials. Edit the profile and enter it again."))
        var passphrase = credentials.stored(SecretName.KEY_PASSPHRASE)
        try {
            repeat(PASSPHRASE_TRIES) { attempt ->
                var locked = false
                val finder = object : PasswordFinder {
                    override fun reqPassword(resource: Resource<*>?): CharArray { locked = true; return passphrase?.use { it.copyOf() } ?: CharArray(0) }
                    override fun shouldRetry(resource: Resource<*>?) = false
                }
                try {
                    return runInterruptible { client.loadKeys(text, null, finder).also { checkNotNull(it.private) } }
                } catch (e: IOException) {
                    log.info("The key could not be opened: {}", e.javaClass.simpleName)
                    if (!locked) stop(SessionEnded(EndReason.CONFIGURATION, "The private key of this profile can't be read. Use an OpenSSH, PEM or PuTTY key."))
                }
                val message = if (attempt == 0 && passphrase == null) "Your private key is protected." else "That passphrase doesn't open the key. Try again."
                passphrase?.close()
                passphrase = credentials.ask(CredentialPrompt(listOf(PromptField(SecretName.KEY_PASSPHRASE, "Key passphrase")), message))
                    ?.getValue(SecretName.KEY_PASSPHRASE) ?: stop(SessionEnded(TunnelEngine.CANCELLED))
            }
        } finally {
            passphrase?.close()
        }
        stop(SessionEnded(EndReason.CONFIGURATION, "The passphrase doesn't open this private key."))
    }

    private companion object {
        val CHALLENGE = SecretName("challenge")
        const val PASSPHRASE_TRIES = 4
    }
}

/** An established SSH session. */
private class SshServer(private val client: SSHClient) : Upstream {
    /** The library's own keepalive notices a lost connection. */
    override val checkEvery: Duration = 1.days
    override val isAlive: Boolean get() = client.isConnected
    override fun check() = Unit

    /** Signing in can work on servers that forbid tunnels, so one connection to the server itself is tried. */
    fun probe(port: Int) = try {
        client.newDirectConnection("localhost", port).close()
    } catch (e: OpenFailException) {
        if (e.reason == OpenFailException.Reason.ADMINISTRATIVELY_PROHIBITED) {
            throw SessionEnded(EndReason.CONFIGURATION, "You can sign in to this server, but it doesn't allow tunnels. Ask its administrator to allow TCP forwarding.")
        }
        Unit // The server tried, which is all that matters here.
    }

    override fun open(host: String, port: Int): Channel {
        val connection = client.newDirectConnection(host, port)
        return Channel(connection.inputStream, connection.outputStream, connection.outputStream::close, connection::close)
    }

    override fun close() = SshEngine.quietlyClose(client)
}
