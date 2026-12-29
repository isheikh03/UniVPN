package app.univpn.engine.networkmanager

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Path
import java.util.Base64
import java.util.UUID

/** Connects OpenVPN profiles through NetworkManager's OpenVPN plugin. OpenVPN itself runs as a separate system program. */
class OpenVpnEngine internal constructor(
    private val probe: PlatformProbe,
    private val session: NetworkManagerSession,
    private val runtimeFolder: Path?,
) : VpnEngine {
    /** [through] names the interface that reaches the server, for servers that are not behind the main connection. */
    constructor(probe: PlatformProbe, through: String? = null) :
        this(probe, NetworkManagerSession(through = through), runtimeFolder())

    internal constructor(probe: PlatformProbe, connect: () -> DBusConnection, runtimeFolder: Path?) :
        this(probe, NetworkManagerSession(connect), runtimeFolder)

    private val log = LoggerFactory.getLogger(javaClass)
    override val id = "networkmanager-openvpn"
    override val displayName = "OpenVPN"
    override val protocols = setOf(VpnProtocol.OPENVPN)
    override val capabilities = EngineCapabilities(
        setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS, EngineFeature.MFA, EngineFeature.KILL_SWITCH) + NETWORK_FEATURES,
    )

    override suspend fun checkAvailability(): EngineAvailability = probe.availability("vpn.openvpn", "OpenVPN")

    private fun plan(profile: VpnProfile) =
        OpenVpnPlanner.plan(profile.config.orEmpty(), profile.username, profile.options, profile.secrets)

    override fun servers(profile: VpnProfile): List<String> = plan(profile).servers

    override fun validate(profile: VpnProfile): List<String> = buildList {
        addAll(plan(profile).problems)
        if (!RuntimeFiles(runtimeFolder).isAvailable) add("Your session has no private runtime folder (XDG_RUNTIME_DIR), which UniVPN needs to hand over keys safely.")
    }

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        val plan = plan(profile).let { if (guard == null) it else it.pinned(guard::resolve) }
        if (plan.ignored.isNotEmpty()) emit(EngineEvent.Note("Not applied, because NetworkManager has no equivalent: ${plan.ignored.joinToString()}."))
        emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Getting your sign-in details."))
        val given = credentials.collect(wanted(plan))
        if (given == null) {
            emit(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
            return@flow
        }
        val files = RuntimeFiles(runtimeFolder)
        try {
            val paths = write(plan, files, credentials)
            if (paths == null) {
                emit(EngineEvent.Ended(EndReason.CONFIGURATION, "The private key of this profile is missing from your keyring. Import the file again."))
                return@flow
            }
            val uuid = UUID.randomUUID().toString()
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Starting OpenVPN."))
            // OpenVPN reads the files before the tunnel is up and keeps them in memory while it runs.
            emitAll(
                session.run(
                    ActivationRequest(uuid, settings(profile, plan, uuid, paths, guard), "vpn", null, onConnected = files::close) { hints, again ->
                        answer(plan, given, credentials, hints, again)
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

    private fun wanted(plan: OpenVpnPlan) = buildList {
        if (plan.needsPassword) add(PromptField(SecretName.PASSWORD, "Password"))
        if (plan.needsPassphrase) add(PromptField(SecretName.KEY_PASSPHRASE, "Key passphrase"))
        plan.challenge?.let { add(PromptField(CHALLENGE, it.question, it.visible, oneTime = true)) }
    }

    private suspend fun write(plan: OpenVpnPlan, files: RuntimeFiles, credentials: CredentialSource): Map<String, Path>? = buildMap {
        plan.files.forEach { (key, text) -> put(key, files.write(key, (text.trimEnd() + "\n").toByteArray())) }
        // Several settings can point to one bundle, which is written once.
        plan.secretFiles.entries.groupBy({ it.value }, { it.key }).forEach { (name, keys) ->
            val bytes = credentials.stored(name)?.consume { bytesOf(it, name) } ?: return null
            val path = files.write(name.value, bytes)
            bytes.fill(0)
            keys.forEach { put(it, path) }
        }
    }

    private fun bytesOf(chars: CharArray, name: SecretName): ByteArray {
        val encoded = Charsets.UTF_8.encode(java.nio.CharBuffer.wrap(chars))
        val text = ByteArray(encoded.remaining()).also(encoded::get)
        encoded.array().fill(0)
        if (name != SecretName.openVpn("pkcs12")) return text + '\n'.code.toByte()
        return Base64.getMimeDecoder().decode(text).also { text.fill(0) }
    }

    private suspend fun answer(
        plan: OpenVpnPlan, given: Map<SecretName, SecretValue>, credentials: CredentialSource, hints: List<String>, again: Boolean,
    ): SecretAnswer {
        val message = hints.firstOrNull { it.startsWith(MESSAGE) }?.removePrefix(MESSAGE)
        val challenge = hints.firstOrNull { it.startsWith(DYNAMIC) || it.startsWith(DYNAMIC_ECHO) }
        if (challenge != null) {
            val field = PromptField(CHALLENGE, "Response", visible = challenge.startsWith(DYNAMIC_ECHO), oneTime = true)
            val reply = credentials.ask(CredentialPrompt(listOf(field), message))
                ?: return SecretAnswer.Stop(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
            val text = reply.getValue(CHALLENGE).consume { String(it) }
            return SecretAnswer.Values(mapOf("secrets" to Values.strings(mapOf(challenge.substringAfter(':') to text))))
        }
        if (again) return SecretAnswer.Stop(EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true))
        fun text(name: SecretName) = given[name]?.use { String(it) }
        val password = text(SecretName.PASSWORD)?.let { if (plan.challenge == null) it else staticResponse(it, text(CHALLENGE).orEmpty()) }
        val passphrase = text(SecretName.KEY_PASSPHRASE)
        return SecretAnswer.Values(
            mapOf("secrets" to Values.strings(listOfNotNull(password?.let { "password" to it }, passphrase?.let { "cert-pass" to it }).toMap())),
        )
    }

    private fun settings(profile: VpnProfile, plan: OpenVpnPlan, uuid: String, paths: Map<String, Path>, guard: Guard?): NmSettings {
        fun suggested(family: Family, routes: List<PlannedRoute>) =
            Suggested(routes, family.of(plan.dns), if (family == Family.V4) plan.searchDomains else emptyList(), plan.ignoreServerRoutes)
        return vpnSettings(
            profile, uuid, "openvpn", plan.data + paths.mapValues { it.value.toString() }, Routing(profile.network, guard),
            suggested(Family.V4, plan.routes4), suggested(Family.V6, plan.routes6),
        )
    }

    internal companion object {
        val CHALLENGE = SecretName("challenge-response")
        const val MESSAGE = "x-vpn-message:"
        const val DYNAMIC = "x-dynamic-challenge:"
        const val DYNAMIC_ECHO = "x-dynamic-challenge-echo:"

        /** OpenVPN's format for a password with a static challenge response. */
        fun staticResponse(password: String, response: String): String {
            fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
            return "SCRV1:${encode(password)}:${encode(response)}"
        }
    }
}
