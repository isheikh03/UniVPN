package app.univpn.engine.openconnect

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.SecretValue
import app.univpn.domain.ServerAddress
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path

/** Signs in to the gateway of a Cisco AnyConnect or Fortinet profile. [trusted] is UniVPN's own list of servers whose certificate the user has confirmed. */
class GatewaySignIn(private val trusted: TrustedServers, private val client: OpenConnectSignIn) {
    /**
     * Many FortiGates only have the certificate they left the factory with, and nobody vouches for that. As with SSH, the user
     * then confirms its fingerprint once, and from then on the server must have that key. The password is only sent after that.
     */
    suspend fun run(profile: VpnProfile, authority: Path?, password: SecretValue, credentials: CredentialSource, resolve: (String) -> String? = { null }): SignInResult {
        val arguments = arguments(profile, authority, resolve)
        // A certificate authority in the profile is the stricter wish.
        if (profile.protocol != VpnProtocol.FORTINET || authority != null) return client.run(arguments, password, credentials)
        val server = server(profile)
        val known = trusted.find(server)
        if (known != null) {
            val pinned = client.run(arguments, password, credentials, known)
            if (!pinned.distrusted) return pinned
            // It may have a proper certificate by now. That needs no confirmation.
            val proper = client.run(arguments, password, credentials)
            if (proper.distrusted) return SignInResult.Stop(EngineEvent.Ended(EndReason.CONFIGURATION, OTHER_SERVER + trusted.file + "."), distrusted = true)
            trusted.forget(server)
            return proper
        }
        val first = client.run(arguments, password, credentials)
        if (!first.distrusted) return first
        val certificate = withContext(Dispatchers.IO) { ServerCertificate.read(server, resolve(server.host) ?: server.host) } ?: return first
        val question = CredentialPrompt(
            emptyList(), question = "Is this the right server?", accept = "Trust and connect",
            message = "Nobody vouches for the certificate of $server. That's common for a FortiGate, but an impostor would look the same. " +
                "Compare its SHA-256 fingerprint with the one from your administrator:\n\n${ServerCertificate.fingerprint(certificate)}\n\n" +
                "If they differ, someone may be intercepting the connection. Your password hasn't been sent.",
        )
        if (credentials.ask(question) == null) return SignInResult.Stop(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
        val pin = ServerCertificate.pin(certificate)
        trusted.remember(server, pin)
        return client.run(arguments, password, credentials, pin)
    }

    private val SignInResult.distrusted get() = this is SignInResult.Stop && distrusted

    private fun arguments(profile: VpnProfile, authority: Path?, resolve: (String) -> String?): List<String> = buildList {
        val server = server(profile)
        add("--protocol=${protocol(profile)}")
        add("--user=${profile.username}")
        authority?.let { add("--cafile=$it") }
        profile.options[FieldKeys.ANYCONNECT_GROUP]?.takeIf { it.isNotBlank() }?.let { add("--authgroup=$it") }
        resolve(server.host)?.takeIf { it != server.host }?.let { add("--resolve=${server.host}:$it") }
        val realm = profile.options[FieldKeys.FORTINET_REALM]?.trim('/', ' ')?.takeIf { it.isNotEmpty() }
        add("https://$server/${realm.orEmpty()}")
    }

    companion object {
        private const val OTHER_SERVER = "This server's certificate has changed since you trusted it. Someone may be intercepting the connection, so UniVPN didn't sign in. " +
            "If your administrator confirms the change, remove the server's line from "

        /** As openconnect calls it. */
        fun protocol(profile: VpnProfile) = if (profile.protocol == VpnProtocol.FORTINET) "fortinet" else "anyconnect"
        fun server(profile: VpnProfile) = checkNotNull(profile.server).let { ServerAddress(it.host, it.port ?: 443) }
    }
}
