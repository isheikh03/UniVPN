package app.univpn.engine.networkmanager

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.domain.network
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineCapabilities
import app.univpn.engine.EngineEvent
import app.univpn.engine.EngineFeature
import app.univpn.engine.Guard
import app.univpn.engine.VpnEngine
import app.univpn.engine.collect
import app.univpn.platform.PlatformProbe
import app.univpn.platform.RuntimeFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Path
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/** Connects Cisco AnyConnect and Fortinet SSL VPN gateways with OpenConnect, an independent client that runs as a separate program. */
class OpenConnectEngine internal constructor(
    private val probe: PlatformProbe,
    private val session: NetworkManagerSession,
    private val runtimeFolder: Path?,
    private val trusted: TrustedServers,
    private val signIn: OpenConnectSignIn = OpenConnectSignIn(),
) : VpnEngine {
    /** [trusted] is UniVPN's own list of servers whose certificate the user has confirmed. */
    constructor(probe: PlatformProbe, trusted: Path, through: String? = null) :
        this(probe, NetworkManagerSession(through = through), runtimeFolder(), TrustedServers(trusted))

    private val log = LoggerFactory.getLogger(javaClass)
    override val id = "networkmanager-openconnect"
    override val displayName = "OpenConnect"
    override val protocols = setOf(VpnProtocol.ANYCONNECT, VpnProtocol.FORTINET)
    override val capabilities = EngineCapabilities(
        setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS, EngineFeature.MFA, EngineFeature.KILL_SWITCH) + NETWORK_FEATURES,
    )

    override suspend fun checkAvailability(): EngineAvailability = probe.availability("vpn.openconnect", "Company VPN")

    override suspend fun recognize(server: ServerAddress): VpnProtocol? =
        withContext(Dispatchers.IO) { VpnProtocol.FORTINET.takeIf { FortiGate.answers(server) } }

    override fun validate(profile: VpnProfile): List<String> = buildList {
        if (profile.server == null) add("Enter the server address of this profile.")
        if (profile.username.isNullOrBlank()) add("Enter a username for this profile.")
    }

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Getting your sign-in details."))
        val given = credentials.collect(listOf(PromptField(SecretName.PASSWORD, "Password")))
        if (given == null) {
            emit(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
            return@flow
        }
        val files = RuntimeFiles(runtimeFolder)
        try {
            emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Signing in to the server."))
            val authority = profile.options[FieldKeys.CA_CERTIFICATE]?.takeIf { it.isNotBlank() }?.let { files.write("ca", (it.trim() + "\n").toByteArray()) }
            val signedIn = when (val result = signIn(profile, guard, authority, given.getValue(SecretName.PASSWORD), credentials)) {
                is SignInResult.Ok -> result.session
                is SignInResult.Stop -> {
                    emit(result.ended)
                    return@flow
                }
            }
            val secrets = listOfNotNull(
                "gateway" to signedIn.gateway, "cookie" to signedIn.cookie, "gwcert" to signedIn.fingerprint, signedIn.resolve?.let { "resolve" to it },
            ).toMap()
            val data = mapOf("gateway" to address(profile), "protocol" to protocol(profile)) + SESSION.associate { "$it-flags" to NOT_SAVED }
            val uuid = UUID.randomUUID().toString()
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Starting the connection."))
            emitAll(
                session.run(
                    ActivationRequest(
                        uuid, vpnSettings(profile, uuid, "openconnect", data, Routing(profile.network, guard)), "vpn", null, ownAccount = true, limit = Limit(TUNNEL_TIME, NO_TUNNEL),
                        // The sign-in is over by now, so what the plugin calls a failed login is about the session.
                        explain = { reason, signIn -> NO_SESSION.takeIf { signIn || reason in LOGIN_FAILED } },
                    ) { _, again ->
                        if (again) SecretAnswer.Stop(NO_SESSION)
                        else SecretAnswer.Values(mapOf("secrets" to Values.strings(secrets)))
                    },
                ),
            )
        } catch (e: IOException) {
            log.error("Could not prepare the runtime files", e)
            emit(EngineEvent.Ended(EndReason.SYSTEM, NO_RUNTIME_FOLDER))
        } finally {
            files.close()
            given.values.forEach(SecretValue::close)
        }
    }

    /**
     * Many FortiGates only have the certificate they left the factory with, and nobody vouches for that. As with SSH, the user
     * then confirms its fingerprint once, and from then on the server must have that key. The password is only sent after that.
     */
    private suspend fun signIn(profile: VpnProfile, guard: Guard?, authority: Path?, password: SecretValue, credentials: CredentialSource): SignInResult {
        val arguments = arguments(profile, guard, authority)
        // A certificate authority in the profile is the stricter wish.
        if (profile.protocol != VpnProtocol.FORTINET || authority != null) return signIn.run(arguments, password, credentials)
        val server = checkNotNull(profile.server).let { ServerAddress(it.host, it.port ?: 443) }
        val known = trusted.find(server)
        if (known != null) {
            val pinned = signIn.run(arguments, password, credentials, known)
            if (!pinned.distrusted) return pinned
            // It may have a proper certificate by now. That needs no confirmation.
            val proper = signIn.run(arguments, password, credentials)
            if (proper.distrusted) return SignInResult.Stop(EngineEvent.Ended(EndReason.CONFIGURATION, OTHER_SERVER + trusted.file + "."), distrusted = true)
            trusted.forget(server)
            return proper
        }
        val first = signIn.run(arguments, password, credentials)
        if (!first.distrusted) return first
        val certificate = withContext(Dispatchers.IO) { ServerCertificate.read(server, guard?.resolve(server.host) ?: server.host) } ?: return first
        val question = CredentialPrompt(
            emptyList(), question = "Is this the right server?", accept = "Trust and connect",
            message = "Nobody vouches for the certificate of $server. That's common for a FortiGate, but an impostor would look the same. " +
                "Compare its SHA-256 fingerprint with the one from your administrator:\n\n${ServerCertificate.fingerprint(certificate)}\n\n" +
                "If they differ, someone may be intercepting the connection. Your password hasn't been sent.",
        )
        if (credentials.ask(question) == null) return SignInResult.Stop(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
        val pin = ServerCertificate.pin(certificate)
        trusted.remember(server, pin)
        return signIn.run(arguments, password, credentials, pin)
    }

    private val SignInResult.distrusted get() = this is SignInResult.Stop && distrusted

    override suspend fun cleanUp() {
        RuntimeFiles(runtimeFolder).removeLeftovers()
        removeLeftoverConnections(session, log)
    }

    private fun protocol(profile: VpnProfile) = if (profile.protocol == VpnProtocol.FORTINET) "fortinet" else "anyconnect"
    private fun address(profile: VpnProfile) = checkNotNull(profile.server).let { ServerAddress(it.host, it.port ?: 443).toString() }

    private fun arguments(profile: VpnProfile, guard: Guard?, authority: Path?): List<String> = buildList {
        val host = checkNotNull(profile.server).host
        add("--protocol=${protocol(profile)}")
        add("--user=${profile.username}")
        authority?.let { add("--cafile=$it") }
        profile.options[FieldKeys.ANYCONNECT_GROUP]?.takeIf { it.isNotBlank() }?.let { add("--authgroup=$it") }
        guard?.resolve(host)?.takeIf { it != host }?.let { add("--resolve=$host:$it") }
        val realm = profile.options[FieldKeys.FORTINET_REALM]?.trim('/', ' ')?.takeIf { it.isNotEmpty() }
        add("https://${address(profile)}/${realm.orEmpty()}")
    }

    private companion object {
        val SESSION = listOf("gateway", "cookie", "gwcert", "resolve")
        const val NOT_SAVED = "2"
        const val OTHER_SERVER = "This server's certificate has changed since you trusted it. Someone may be intercepting the connection, so UniVPN didn't sign in. " +
            "If your administrator confirms the change, remove the server's line from "
        val LOGIN_FAILED = 9..10
        val TUNNEL_TIME = 45.seconds
        val NO_TUNNEL = EngineEvent.Ended(EndReason.UNREACHABLE, "The server accepted your sign-in, but the VPN tunnel wasn't ready in time. If this happens again, restart your computer.")
        val NO_SESSION = EngineEvent.Ended(EndReason.UNREACHABLE, "The server ended the session right after the sign-in.")
    }
}
