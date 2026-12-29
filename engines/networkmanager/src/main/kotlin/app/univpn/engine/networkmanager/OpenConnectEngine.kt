package app.univpn.engine.networkmanager

import app.univpn.domain.ConnectionPhase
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
import app.univpn.engine.openconnect.FortiGate
import app.univpn.engine.openconnect.GatewaySignIn
import app.univpn.engine.openconnect.OpenConnectSignIn
import app.univpn.engine.openconnect.SignInResult
import app.univpn.engine.openconnect.TrustedServers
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
    private val signIn: GatewaySignIn,
) : VpnEngine {
    /** [trusted] is UniVPN's own list of servers whose certificate the user has confirmed. */
    constructor(probe: PlatformProbe, trusted: Path, through: String? = null) :
        this(probe, NetworkManagerSession(through = through), runtimeFolder(), GatewaySignIn(TrustedServers(trusted), OpenConnectSignIn()))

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
            val signedIn = when (val result = signIn.run(profile, authority, given.getValue(SecretName.PASSWORD), credentials) { guard?.resolve(it) }) {
                is SignInResult.Ok -> result.session
                is SignInResult.Stop -> {
                    emit(result.ended)
                    return@flow
                }
            }
            val secrets = listOfNotNull(
                "gateway" to signedIn.gateway, "cookie" to signedIn.cookie, "gwcert" to signedIn.fingerprint, signedIn.resolve?.let { "resolve" to it },
            ).toMap()
            val data = mapOf("gateway" to "${GatewaySignIn.server(profile)}", "protocol" to GatewaySignIn.protocol(profile)) + SESSION.associate { "$it-flags" to NOT_SAVED }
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

    override suspend fun cleanUp() {
        RuntimeFiles(runtimeFolder).removeLeftovers()
        removeLeftoverConnections(session, log)
    }

    private companion object {
        val SESSION = listOf("gateway", "cookie", "gwcert", "resolve")
        const val NOT_SAVED = "2"
        val LOGIN_FAILED = 9..10
        val TUNNEL_TIME = 45.seconds
        val NO_TUNNEL = EngineEvent.Ended(EndReason.UNREACHABLE, "The server accepted your sign-in, but the VPN tunnel wasn't ready in time. If this happens again, restart your computer.")
        val NO_SESSION = EngineEvent.Ended(EndReason.UNREACHABLE, "The server ended the session right after the sign-in.")
    }
}
