package app.univpn.engine.proxy

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.LocalProxyInfo
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.ServerAddress
import app.univpn.domain.TunnelInfo
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineCapabilities
import app.univpn.engine.EngineEvent
import app.univpn.engine.EngineFeature
import app.univpn.engine.Guard
import app.univpn.engine.VpnEngine
import app.univpn.platform.SystemProxy
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.BindException
import java.util.concurrent.Executors
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Common part of everything that is a server for single connections instead of a network interface:
 * the local port, the system's proxy setting, traffic counters and repeated checks.
 */
abstract class TunnelEngine internal constructor(private val systemProxy: SystemProxy, private val tick: Duration) : VpnEngine {
    private val log = LoggerFactory.getLogger(javaClass)
    override val capabilities = EngineCapabilities(setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS))
    override suspend fun checkAvailability(): EngineAvailability = EngineAvailability.Available(null)
    override fun validate(profile: VpnProfile): List<String> = if (profile.server?.port == null) listOf("Enter the server's address and port.") else emptyList()

    /** Contacts the server. The result has passed its first [Upstream.check]. */
    internal abstract suspend fun open(profile: VpnProfile, credentials: CredentialSource): Upstream

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = channelFlow {
        send(
            try {
                run(profile, credentials) { send(it) }
            } catch (e: SessionEnded) {
                e.ended
            },
        )
    }.flowOn(BLOCKING)

    private suspend fun run(profile: VpnProfile, credentials: CredentialSource, emit: suspend (EngineEvent) -> Unit): EngineEvent.Ended {
        listen(profile.options[FieldKeys.LOCAL_PORT]?.toIntOrNull() ?: DEFAULT_PORT).use { local ->
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Contacting the server."))
            open(profile, credentials).use { upstream ->
                val setting = if (profile.options[FieldKeys.PROXY_USE] == FieldKeys.PROXY_SYSTEM) takeOver(local, emit) else null
                try {
                    local.start(upstream)
                    val address = "${LocalProxy.LOOPBACK.hostAddress}:${local.port}"
                    emit(EngineEvent.Connected(TunnelInfo(null, emptyList(), false, false, LocalProxyInfo(address, setting != null))))
                    return watch(local, upstream, emit)
                } finally {
                    withContext(NonCancellable) { setting?.close() }
                }
            }
        }
    }

    private fun listen(port: Int) = try {
        LocalProxy(port)
    } catch (e: BindException) {
        log.info("Port {} is not available: {}", port, e.message)
        throw SessionEnded(EndReason.CONFIGURATION, "Another program already uses port $port on this computer. Choose a different local proxy port.")
    }

    private suspend fun takeOver(local: LocalProxy, emit: suspend (EngineEvent) -> Unit): AutoCloseable? {
        val problem = systemProxy.unavailableReason
        if (problem == null) try {
            return systemProxy.use(local.port)
        } catch (e: IOException) {
            log.warn("Could not change the system proxy", e)
        }
        emit(EngineEvent.Note(problem ?: "The system's proxy setting couldn't be changed. Set up your programs by hand."))
        return null
    }

    private suspend fun watch(local: LocalProxy, upstream: Upstream, emit: suspend (EngineEvent) -> Unit): EngineEvent.Ended {
        var failures = 0
        var checked = TimeSource.Monotonic.markNow()
        while (true) {
            delay(tick)
            if (!upstream.isAlive) return EngineEvent.Ended(EndReason.LOST, LOST)
            if (checked.elapsedNow() > if (failures == 0) upstream.checkEvery else upstream.checkEvery / 3) {
                try {
                    runInterruptible { upstream.check() }
                    failures = 0
                } catch (e: SessionEnded) {
                    if (e.ended.reason == EndReason.AUTHENTICATION) return e.ended
                    if (++failures == MAX_FAILURES) return EngineEvent.Ended(EndReason.LOST, LOST)
                }
                checked = TimeSource.Monotonic.markNow()
            }
            emit(EngineEvent.Traffic(local.received.get(), local.sent.get(), failures == 0))
        }
    }

    override suspend fun cleanUp() = systemProxy.recover()

    companion object {
        const val DEFAULT_PORT = 1080
        private const val MAX_FAILURES = 3
        private const val LOST = "The connection to the server was lost."

        /** Blocking calls on virtual threads end when the session is cancelled, because that closes their socket. */
        internal val BLOCKING = Executors.newVirtualThreadPerTaskExecutor().asCoroutineDispatcher()
        internal val CANCELLED = EngineEvent.Ended(EndReason.CANCELLED, "Cancelled.")
        internal val TICK = 1.seconds
    }
}

/** The saved password unless the server refused it; otherwise the user is asked. The caller wipes the result. */
internal suspend fun CredentialSource.password(message: String? = null): CharArray {
    val value = (if (rejected) null else stored(SecretName.PASSWORD))
        ?: ask(CredentialPrompt(listOf(PromptField(SecretName.PASSWORD, "Password")), message, rejected))?.getValue(SecretName.PASSWORD)
        ?: throw SessionEnded(TunnelEngine.CANCELLED)
    return value.consume { it.copyOf() }
}

/** SOCKS5, HTTP and HTTPS proxies. */
class ProxyEngine(systemProxy: SystemProxy, tick: Duration = TICK) : TunnelEngine(systemProxy, tick) {
    override val id = "proxy"
    override val displayName = "Proxy"
    override val protocols = setOf(VpnProtocol.SOCKS5, VpnProtocol.HTTP_PROXY, VpnProtocol.HTTPS_PROXY)

    override fun validate(profile: VpnProfile): List<String> {
        val certificate = profile.options[FieldKeys.CA_CERTIFICATE]
        return super.validate(profile) +
            if (certificate != null && Trust.certificates(certificate.toByteArray()).isEmpty()) listOf("The CA certificate of this profile can't be read.") else emptyList()
    }

    override suspend fun open(profile: VpnProfile, credentials: CredentialSource): Upstream {
        val server = checkNotNull(profile.server)
        val login = profile.username?.let { user ->
            val password = credentials.password()
            Login(user, password).also { password.fill('\u0000') }
        }
        val upstream = when (profile.protocol) {
            VpnProtocol.SOCKS5 -> Socks5Server(server, login)
            VpnProtocol.HTTPS_PROXY -> HttpServer(server, login, Trust.context(profile.options[FieldKeys.CA_CERTIFICATE]))
            else -> HttpServer(server, login, tls = null)
        }
        return upstream.checked()
    }
}

/** Runs the first check and closes the upstream if it fails. */
internal suspend fun Upstream.checked(): Upstream {
    var ok = false
    try {
        runInterruptible { check() }
        ok = true
        return this
    } finally {
        if (!ok) close()
    }
}

internal fun endpoint(text: String?): ServerAddress? = text?.let(NetworkSyntax::parseEndpoint)
