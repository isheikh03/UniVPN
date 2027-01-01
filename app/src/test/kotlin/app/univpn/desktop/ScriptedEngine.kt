package app.univpn.desktop

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.ServerAddress
import app.univpn.domain.TunnelInfo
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import java.util.concurrent.atomic.AtomicInteger

/** Stands in for a VPN in UI tests. The only password it accepts is "right". */
class ScriptedEngine(private val ipv6Bypasses: Boolean = true, private val traffic: EngineEvent.Traffic = EngineEvent.Traffic(2_048, 1_024, true), private val ownNetworks: Boolean = false) : VpnEngine {
    val checks = AtomicInteger()
    val responding = MutableStateFlow(true)
    @Volatile var installed = true
    override val id = "scripted"
    override val displayName = "Fortinet"
    override val protocols = setOf(VpnProtocol.FORTINET)
    override val capabilities = EngineCapabilities(setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS))
    override suspend fun checkAvailability(): EngineAvailability { checks.incrementAndGet(); return if (installed) EngineAvailability.Available(null) else MISSING }
    /** Every server at this address is a FortiGate. */
    override suspend fun recognize(server: ServerAddress) = VpnProtocol.FORTINET.takeIf { server.host == FORTIGATE }
    override fun validate(profile: VpnProfile) = emptyList<String>()
    override suspend fun cleanUp() = Unit

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Checking credentials."))
        val password = credentials.stored(SecretName.PASSWORD).takeUnless { credentials.rejected } ?: credentials.ask(
            CredentialPrompt(listOf(PromptField(SecretName.PASSWORD, "Password")), rejected = credentials.rejected),
        )?.getValue(SecretName.PASSWORD)
        when (password?.consume { String(it) }) {
            null -> emit(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
            "right" -> {
                emit(EngineEvent.Connected(TunnelInfo("tun0", listOf("10.8.0.6"), carriesInternet = profile.network.allTraffic, ipv6Bypasses = ipv6Bypasses, ownNetworks = ownNetworks)))
                responding.collect { emit(traffic.copy(responding = it)) }
            }
            else -> emit(EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true))
        }
    }

    companion object {
        const val FORTIGATE = "192.0.2.50"
        val MISSING = EngineAvailability.Missing("Company VPN support is not installed", "To use it, install the package network-manager-openconnect.", installable = true)
    }
}
