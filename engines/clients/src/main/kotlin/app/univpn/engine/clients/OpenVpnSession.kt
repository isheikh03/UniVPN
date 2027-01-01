package app.univpn.engine.clients

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.TunnelInfo
import app.univpn.domain.VpnProfile
import app.univpn.domain.network
import app.univpn.engine.CredentialSource
import app.univpn.engine.EndReason
import app.univpn.engine.EngineEvent
import app.univpn.engine.Guard
import app.univpn.platform.PlatformProbe
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import org.slf4j.LoggerFactory
import java.util.Base64

/** A network adapter as this engine needs to know it. */
data class TunnelDevice(val name: String, val addresses: List<String>, val dns: List<String>)

/**
 * What OpenVPN was started with. [ipv6]: the computer has IPv6 outside the VPN. [internet]: the internet is expected to go through
 * the VPN, which is certain only after the server has answered. [final]: it was corrected before, and isn't a second time.
 * [learned] is told at once what the server really wants.
 */
class Expected(val ipv6: Boolean, val internet: Boolean, val final: Boolean, val learned: (Boolean) -> Unit)

/** Leads one running OpenVPN through signing in and connecting, until it ends. [system] is the name of the operating system, for messages. */
open class OpenVpnSession(
    private val profile: VpnProfile, private val config: OpenVpnConfig, private val given: Map<SecretName, SecretValue>, private val credentials: CredentialSource,
    private val guard: Guard?, private val probe: PlatformProbe, private val system: String, private val expected: Expected, private val devices: () -> List<TunnelDevice>,
) {
    /** Why it doesn't connect, as far as OpenVPN has said it. */
    private var trouble: EngineEvent.Ended? = null
    private var tunnel: TunnelInfo? = null
    private var challenge: String? = null
    private var tries = 0
    private var signedIn = false
    private val meter = SilenceMeter()
    private val log = LoggerFactory.getLogger(javaClass)
    private val words = ArrayDeque<String>()
    private val pushed = mutableListOf<List<String>>()

    /** The internet goes through this VPN, as the profile, the file or the server wants it. */
    var internet = expected.internet
        private set

    /** The server wanted something else than [expected], and OpenVPN has to start again with other settings. */
    var startAgain = false
        private set
    private var asked = false

    /** Sees everything that OpenVPN says, before this class does. */
    protected open fun heard(message: String) = Unit

    /** For what is left to do before the user learns that the VPN is connected. */
    protected open suspend fun finish(tunnel: TunnelInfo): TunnelInfo = tunnel

    /** Returns when OpenVPN has ended or should be ended. Null when it never said why. */
    suspend fun follow(line: Management, out: FlowCollector<EngineEvent>): EngineEvent.Ended? {
        try {
            for (message in line.lines) {
                heard(message)
                remember(message)
                handle(message, line, out)?.let { return it }
            }
            return if (tunnel != null) EngineEvent.Ended(EndReason.LOST, "The connection to the server was lost.") else trouble
        } finally {
            // Also when the time is up. Without this, nobody could find out why.
            if (tunnel == null && words.isNotEmpty()) log.info("OpenVPN did not connect. Its last words:\n{}", words.joinToString("\n"))
        }
    }

    /** OpenVPN's own log has no passwords or keys. Left out are UniVPN's orders, which name the user, and what belongs to one sign-in. */
    private fun remember(message: String) {
        val text = when {
            message.startsWith(">LOG:") -> message.substringAfter(':').split(',', limit = 3).getOrNull(2) ?: return
            message.startsWith(">STATE:") -> "State: " + message.split(',').getOrElse(1) { return }
            else -> return
        }
        val known = withoutSecrets(text) ?: return
        if (words.size == LAST_WORDS) words.removeFirst()
        words += known
    }

    /** Null as long as the session goes on. */
    private suspend fun handle(message: String, line: Management, out: FlowCollector<EngineEvent>): EngineEvent.Ended? {
        val kind = message.substringBefore(':')
        val text = message.substringAfter(':', "")
        when (kind) {
            ">HOLD" -> {
                pushed.clear()
                // It waits like this before the first try and before every other one.
                if (tries++ == 0) listOf("state on", "log on", "bytecount 1").forEach(line::send)
                if (tries > config.servers + if (signedIn) 1 else 0) return trouble ?: UNREACHABLE
                line.send("hold release")
            }
            ">PASSWORD" -> return password(text, line, out)
            ">STATE" -> return state(text.split(','), out)
            ">BYTECOUNT" -> if (tunnel != null) {
                val (received, sent) = text.split(',').map { it.toLongOrNull() ?: 0 }
                out.emit(EngineEvent.Traffic(received, sent, meter.responding(received, sent)))
                // Another network can bring IPv6 later.
                if (guard == null && internet && profile.network.blockIpv6 && ++rounds % IPV6_EVERY == 0 && bypassed()) return IPV6_LEAK
            }
            ">LOG" -> {
                OpenVpnConfig.pushed(message)?.let { pushed += it }
                explain(text)?.let { trouble = it }
            }
            ">FATAL" -> return trouble ?: EngineEvent.Ended(EndReason.SYSTEM, "OpenVPN stopped: ${text.take(200)}")
            ">INFOMSG" -> if ("WEB_AUTH" in text || "OPEN_URL" in text) return EngineEvent.Ended(EndReason.CONFIGURATION, "This server wants you to sign in with a web browser, which UniVPN doesn't support yet.")
        }
        return null
    }

    private var rounds = 0
    private suspend fun bypassed(): Boolean = probe.waysOut().ipv6.let { it != null && it != tunnel?.device }

    private suspend fun password(text: String, line: Management, out: FlowCollector<EngineEvent>): EngineEvent.Ended? {
        when {
            text.startsWith("Need 'Auth'") -> {
                out.emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "The server answered. Signing in."))
                signedIn = true
                line.answer("username", "Auth", profile.username.orEmpty().toCharArray())
                val reply = challenge?.also { challenge = null }?.toCharArray() ?: signIn(text)
                line.answer("password", "Auth", reply)
                reply.fill('\u0000')
            }
            text.startsWith("Need 'Private Key'") -> given[SecretName.KEY_PASSPHRASE]?.use { line.answer("password", "Private Key", it) }
                ?: return EngineEvent.Ended(EndReason.CONFIGURATION, "The private key of this profile has a passphrase. Import the file again and enter it.")
            text.startsWith("Need ") -> return EngineEvent.Ended(EndReason.CONFIGURATION, "This profile connects through a proxy that needs its own sign-in, which isn't supported.")
            text.startsWith("Verification Failed: 'Private Key'") -> return EngineEvent.Ended(EndReason.AUTHENTICATION, "The key passphrase isn't right.", canAskAgain = true)
            text.startsWith("Verification Failed: 'Auth'") -> {
                val next = DYNAMIC.find(text) ?: return REFUSED
                val (flags, state, question) = next.destructured
                val field = PromptField(CHALLENGE, "Response", visible = 'E' in flags, oneTime = true)
                asked = true
                val answer = credentials.ask(CredentialPrompt(listOf(field), question)) ?: return EngineEvent.Ended(EndReason.CANCELLED, "Cancelled.")
                challenge = "CRV1::$state::" + answer.getValue(CHALLENGE).consume { String(it) }
                tries = 1
            }
        }
        return null
    }

    /** With a static challenge the answer goes along with the password, in one of two formats. */
    private fun signIn(need: String): CharArray {
        val response = given[CHALLENGE]?.use { String(it) }
        return given.getValue(SecretName.PASSWORD).use { password ->
            if (response == null) password.copyOf()
            else if ((STATIC.find(need)?.groupValues?.get(1)?.toIntOrNull() ?: 0) and 2 != 0) (String(password) + response).toCharArray()
            else "SCRV1:${base64(String(password))}:${base64(response)}".toCharArray()
        }
    }

    private suspend fun state(fields: List<String>, out: FlowCollector<EngineEvent>): EngineEvent.Ended? {
        when (fields.getOrNull(1)) {
            "RECONNECTING", "EXITING" -> {
                if (tunnel != null) return EngineEvent.Ended(EndReason.LOST, "The connection to the server was lost.")
                if (trouble == null && fields.getOrNull(2).orEmpty().contains("tls-error")) trouble = UNREACHABLE
            }
            "CONNECTED" -> {
                internet = config.carriesInternet(pushed)
                expected.learned(internet)
                if (internet != expected.internet && config.dependsOnInternet(expected.ipv6)) {
                    if (config.signsInAlone && !asked && !expected.final) {
                        startAgain = true
                        return CHANGED
                    }
                    // With a code that works only once, blocking a little too much is better than asking for a second one.
                    if (internet) return CHANGED
                }
                // One strange route from the server is enough for "with errors", so what the system did is what counts.
                val complete = fields.getOrNull(2) == "SUCCESS"
                val found = tunnel(listOfNotNull(fields.getOrNull(3), fields.getOrNull(8)).filter(String::isNotEmpty))
                    ?: return EngineEvent.Ended(EndReason.SYSTEM, "OpenVPN reported a connection, but $system doesn't show it.")
                if (internet && profile.network.blockIpv6 && found.ipv6Bypasses) return IPV6_LEAK
                if (!complete && internet && !found.carriesInternet) return EngineEvent.Ended(EndReason.SYSTEM, "The server accepted you, but $system didn't take the VPN's routes. Restart the computer, or install OpenVPN again.")
                tunnel = finish(found)
                if (!complete) out.emit(EngineEvent.Note("$system didn't take every route of this VPN, so some of its networks may not be reachable."))
                if (internet && !found.carriesInternet) out.emit(EngineEvent.Note("The VPN is connected, but $system still sends internet traffic another way."))
                if (!internet && profile.network.allTraffic) out.emit(EngineEvent.Note(if (guard == null) OWN_NETWORKS else OWN_NETWORKS_ONLY))
                if (expected.ipv6 && expected.internet && profile.network.blockIpv6) out.emit(EngineEvent.Note("Your network has IPv6. UniVPN blocks it while this VPN is connected."))
                out.emit(EngineEvent.Connected(checkNotNull(tunnel)))
            }
        }
        return null
    }

    /** Reads back from the system what the connection really does. Routes can take a moment. */
    private suspend fun tunnel(addresses: List<String>): TunnelInfo? {
        var best: TunnelInfo? = null
        repeat(DEVICE_TRIES) {
            val adapter = devices().firstOrNull { d -> d.addresses.any { it.substringBefore('/') in addresses } }
            if (adapter != null) {
                val name = adapter.name
                val ways = probe.waysOut()
                val found = TunnelInfo(name, adapter.addresses, ways.ipv4 == name, guard == null && ways.ipv6 != null && ways.ipv6 != name, dns = adapter.dns)
                if (found.carriesInternet == internet && !(internet && found.ipv6Bypasses)) return found
                best = found
            }
            delay(DEVICE_PAUSE)
        }
        return best
    }

    companion object {
        val CHALLENGE = SecretName("challenge-response")
        const val OWN_NETWORKS = "This VPN carries only its own networks. Everything else uses your normal connection."
        const val OWN_NETWORKS_ONLY = "This VPN carries only its own networks, and the kill switch blocks everything else. To use the internet too, turn the kill switch off in the profile."
        private val CHANGED = EngineEvent.Ended(EndReason.CONFIGURATION, "This VPN now carries your internet traffic too, which needs other settings. Connect again to use them.")
        private const val LAST_WORDS = 60
        private val PRIVATE = listOf("MANAGEMENT:", "CRV1", "auth-token")
        private const val DEVICE_TRIES = 40
        private const val DEVICE_PAUSE = 200L
        private const val IPV6_EVERY = 10
        private val STATIC = Regex(" SC:(\\d+),")
        private val DYNAMIC = Regex("\\['CRV1:([^:]*):([^:]*):[^:]*:(.*)'")
        private val REFUSED = EngineEvent.Ended(EndReason.AUTHENTICATION, "The server didn't accept your sign-in details.", canAskAgain = true)
        private val UNREACHABLE = EngineEvent.Ended(EndReason.UNREACHABLE, "The server doesn't answer. It may be offline, or your network may block it.")
        private val IPV6_LEAK = EngineEvent.Ended(
            EndReason.CONFIGURATION,
            "Your network has IPv6 that this VPN doesn't carry, and it couldn't be blocked. To connect anyway, set \"IPv6 that the VPN doesn't carry\" in the profile to \"${FieldKeys.IPV6_ALLOW}\".",
        )

        private fun base64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

        /** A line of OpenVPN's log for UniVPN's own, or null if it doesn't belong there. */
        fun withoutSecrets(line: String): String? = line.take(300).takeIf { PRIVATE.none(line::contains) }

        /** What a line of OpenVPN's log means for the user, if it says why the connection fails. */
        fun explain(line: String): EngineEvent.Ended? = when {
            "VERIFY ERROR" in line || "certificate verify failed" in line || "VERIFY KU ERROR" in line || "VERIFY EKU ERROR" in line || "VERIFY X509NAME ERROR" in line ->
                EngineEvent.Ended(EndReason.CONFIGURATION, "The server's certificate doesn't match this profile, so UniVPN did not sign in.")
            "Cannot resolve host" in line -> EngineEvent.Ended(EndReason.UNREACHABLE, "The server's name can't be found. Check your internet connection and the server address.")
            "Options error:" in line -> EngineEvent.Ended(EndReason.CONFIGURATION, "OpenVPN doesn't accept this file: ${line.substringAfter("Options error:").trim().take(160)}")
            "adapters on this system are currently in use" in line || "There are no TAP-Windows" in line || "Failed to create" in line && "adapter" in line ->
                EngineEvent.Ended(EndReason.SYSTEM, "OpenVPN has no free network adapter. Close other OpenVPN programs, or install OpenVPN again.")
            "annot load inline certificate" in line || "Cannot load certificate" in line || "Cannot load private key" in line || "private key does not match" in line ->
                EngineEvent.Ended(EndReason.CONFIGURATION, "The certificate and the private key of this profile don't work together. Import the file again.")
            else -> null
        }
    }
}
