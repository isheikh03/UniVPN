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
import app.univpn.engine.openconnect.TlsCheck
import app.univpn.platform.PlatformProbe
import app.univpn.platform.RuntimeFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Path
import java.util.UUID

/** What differs between the NetworkManager plugins that need only a server, a sign-in and perhaps a certificate. */
internal enum class Plugin(
    val protocol: VpnProtocol, val check: String, val service: String,
    /** Secrets by the plugin's own name for them. */
    val secrets: Map<SecretName, String>,
    /** The plugin's setting for a CA certificate file. */
    val certificate: String? = null,
    val ownRules: Boolean = false,
    val features: Set<EngineFeature> = setOf(EngineFeature.KILL_SWITCH),
    /** What else can be wrong when the server refuses the sign-in. */
    val hint: String? = null,
) {
    IKEV2(VpnProtocol.IKEV2, "vpn.strongswan", "strongswan", mapOf(SecretName.PASSWORD to "password"), "certificate", ownRules = true,
        hint = "If they are right, the server's certificate may not match the profile: check its server address, remote ID and CA certificate.",
    ),
    IPSEC(VpnProtocol.IPSEC, "vpn.vpnc", "vpnc", mapOf(SecretName.PASSWORD to "Xauth password", SecretName.PRESHARED_KEY to "IPSec secret"),
        hint = "If they are right, check the group name and the shared key in the profile.",
    ),
    L2TP(VpnProtocol.L2TP, "vpn.l2tp", "l2tp", mapOf(SecretName.PASSWORD to "password", SecretName.PRESHARED_KEY to "ipsec-psk")),

    // It wants the server's name, and the kill switch would block looking it up.
    SSTP(VpnProtocol.SSTP, "vpn.sstp", "sstp", mapOf(SecretName.PASSWORD to "password"), "ca-cert", features = emptySet());

    fun data(profile: VpnProfile, guard: Guard?): Map<String, String> {
        val name = checkNotNull(profile.server).host
        val host = guard?.resolve(name) ?: name
        val user = profile.username.orEmpty()
        val network = profile.network
        return when (this) {
            IKEV2 -> buildMap {
                put("address", host)
                put("method", "eap")
                put("user", user)
                put("virtual", "yes")
                // The server's certificate must have this name.
                put("remote-identity", profile.options[FieldKeys.REMOTE_ID]?.takeIf { it.isNotBlank() } ?: name)
                if (!network.allTraffic) put("remote-ts", network.include.joinToString(";"))
            }
            IPSEC -> mapOf("IPSec gateway" to host, "IPSec ID" to profile.options[FieldKeys.IPSEC_GROUP].orEmpty(), "Xauth username" to user)
            L2TP -> mapOf("gateway" to host, "user" to user, "ipsec-enabled" to "yes") + ONLY_MSCHAPV2
            SSTP -> mapOf("gateway" to ServerAddress(host, profile.server?.port).toString(), "user" to user) + ONLY_MSCHAPV2
        } + secrets.values.associate { "$it-flags" to AGENT_OWNED }
    }

    /** What the plugins report was recorded in the lab, see docs/VPN_ENGINE_INTEGRATION.md. */
    fun explain(profile: VpnProfile, reason: Int, signIn: Boolean, tls: TlsCheck): EngineEvent.Ended? = when {
        // An unreachable server ends in a timeout instead.
        this == IKEV2 && reason == UNKNOWN -> EngineEvent.Ended(EndReason.AUTHENTICATION, "The sign-in didn't work, or the server's certificate doesn't match this profile.", canAskAgain = true)
        this == IPSEC && reason == UNKNOWN && signIn -> EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details, group name or shared key.", canAskAgain = true)
        // IPsec comes first. If that worked, only the username and password are left.
        this == L2TP && reason == UNKNOWN -> EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true)
        this == L2TP && reason == SERVICE_FAILED -> EngineEvent.Ended(EndReason.UNREACHABLE, "The server can't be reached, or the shared key in this profile is wrong.")
        this == SSTP && reason == UNKNOWN -> checkServer(profile, tls) ?: EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true)
        reason == UNKNOWN -> UNREACHABLE
        else -> null
    }

    /** The sstpc program accepts a certificate that belongs to another name, so this must be found out before it starts. Null when all is well. */
    fun checkServer(profile: VpnProfile, tls: TlsCheck): EngineEvent.Ended? =
        if (this != SSTP) null else when (tls.run(checkNotNull(profile.server), profile.options[FieldKeys.CA_CERTIFICATE]?.takeIf { it.isNotBlank() })) {
            TlsCheck.Result.UNREACHABLE -> UNREACHABLE
            TlsCheck.Result.NOT_TRUSTED -> EngineEvent.Ended(
                EndReason.CONFIGURATION,
                if (FortiGate.answers(checkNotNull(profile.server), tls)) "This server is a FortiGate, not an SSTP server. Add it again with the type Fortinet SSL VPN." else
                "The server's certificate isn't trusted or belongs to another name, so UniVPN did not sign in. If your company uses its own CA, add its certificate to this profile.",
            )
            TlsCheck.Result.FINE -> null
        }

    fun problems(profile: VpnProfile): List<String> = buildList {
        if (profile.server == null) add("Enter the server address of this profile.")
        if (profile.username.isNullOrBlank()) add("Enter a username for this profile.")
        if (SecretName.PRESHARED_KEY in secrets && SecretName.PRESHARED_KEY !in profile.secrets) add("Enter the shared key of this profile.")
        if (this@Plugin == IPSEC && profile.options[FieldKeys.IPSEC_GROUP].isNullOrBlank()) add("Enter the group name of this profile.")
        if (this@Plugin == IKEV2 && !profile.network.allTraffic && profile.network.include.isEmpty()) {
            add("IKEv2 can't ask the server which networks it has. Enter them under \"Also send through the VPN\", or send all traffic.")
        }
    }

    private companion object {
        const val AGENT_OWNED = "1"

        /** The others send the password itself, or are weaker still. A false server must not get it. */
        val ONLY_MSCHAPV2 = listOf("eap", "pap", "chap", "mschap").associate { "refuse-$it" to "yes" }
        val UNREACHABLE = EngineEvent.Ended(EndReason.UNREACHABLE, "The server can't be reached. Check your internet connection and the server address.")
        const val UNKNOWN = 0
        const val SERVICE_FAILED = 8
    }
}

/** Connects IKEv2, IPsec, L2TP and SSTP profiles through their NetworkManager plugins, which run as separate system programs. */
class PluginEngine internal constructor(
    private val plugin: Plugin,
    private val probe: PlatformProbe,
    private val session: NetworkManagerSession,
    private val runtimeFolder: Path?,
) : VpnEngine {
    internal constructor(plugin: Plugin, probe: PlatformProbe, connect: () -> DBusConnection, runtimeFolder: Path?) :
        this(plugin, probe, NetworkManagerSession(connect), runtimeFolder)

    private val log = LoggerFactory.getLogger(javaClass)
    override val id = "networkmanager-${plugin.service}"
    override val displayName = plugin.protocol.displayName
    override val protocols = setOf(plugin.protocol)
    override val capabilities = EngineCapabilities(setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS) + NETWORK_FEATURES + plugin.features)

    override suspend fun checkAvailability(): EngineAvailability = probe.availability(plugin.check, plugin.protocol.displayName)
    override fun validate(profile: VpnProfile): List<String> = plugin.problems(profile)

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Getting your sign-in details."))
        val given = credentials.collect(plugin.secrets.keys.map { PromptField(it, if (it == SecretName.PASSWORD) "Password" else "Shared key") }, plugin.hint)
        if (given == null) {
            emit(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
            return@flow
        }
        val files = RuntimeFiles(runtimeFolder)
        try {
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Starting ${plugin.protocol.displayName}."))
            withContext(Dispatchers.IO) { plugin.checkServer(profile, TlsCheck()) }?.let {
                emit(it)
                return@flow
            }
            val authority = profile.options[FieldKeys.CA_CERTIFICATE]?.takeIf { plugin.certificate != null && it.isNotBlank() }
                ?.let { files.write("ca", (it.trim() + "\n").toByteArray()) }
            val data = plugin.data(profile, guard) + if (authority == null) emptyMap() else mapOf(checkNotNull(plugin.certificate) to "$authority")
            val uuid = UUID.randomUUID().toString()
            emitAll(
                session.run(
                    ActivationRequest(uuid, vpnSettings(profile, uuid, plugin.service, data, Routing(profile.network, guard, plugin.ownRules)), "vpn", null, onConnected = files::close, soleService = L2TP_SERVICE.takeIf { plugin == Plugin.L2TP }, explain = { reason, signIn -> plugin.explain(profile, reason, signIn, TlsCheck()) }) { _, again ->
                        if (again) SecretAnswer.Stop(EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true))
                        else SecretAnswer.Values(mapOf("secrets" to Values.strings(given.map { (name, value) -> plugin.secrets.getValue(name) to value.use { String(it) } }.toMap())))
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

    companion object {
        private const val L2TP_SERVICE = "org.freedesktop.NetworkManager.l2tp"

        /** [through] names the interface that reaches the server, for servers that are not behind the main connection. */
        fun all(probe: PlatformProbe, through: String? = null): List<VpnEngine> =
            Plugin.entries.map { PluginEngine(it, probe, NetworkManagerSession(through = through), runtimeFolder()) }
    }
}
