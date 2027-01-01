package app.univpn.engine.macclients

import app.univpn.domain.ConnectionPhase
import app.univpn.domain.NetworkSyntax
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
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
import app.univpn.engine.clients.Expected
import app.univpn.engine.clients.OpenVpnConfig
import app.univpn.engine.clients.OpenVpnHabits
import app.univpn.engine.clients.OpenVpnSession
import app.univpn.engine.clients.TunnelDevice
import app.univpn.engine.collect
import app.univpn.platform.PlatformProbe
import app.univpn.platform.macos.Link
import app.univpn.platform.macos.MacNetwork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Path

/** Connects OpenVPN profiles with the official OpenVPN, which the user installs with Homebrew. [places] is where it can be. */
class OpenVpnForMac(
    private val helper: MacHelper, private val probe: PlatformProbe,
    private val links: () -> List<Link> = MacNetwork::links, private val places: List<Path> = MacTunnels.OPENVPN,
) : VpnEngine {
    private val log = LoggerFactory.getLogger(javaClass)
    private val habits = OpenVpnHabits()
    override val id = "mac-openvpn"
    override val displayName = "OpenVPN"
    override val protocols = setOf(VpnProtocol.OPENVPN)
    override val capabilities = EngineCapabilities(
        setOf(EngineFeature.RECONNECT, EngineFeature.TRAFFIC_STATS, EngineFeature.MFA, EngineFeature.SPLIT_TUNNEL, EngineFeature.CUSTOM_DNS, EngineFeature.IPV6),
    )

    override suspend fun checkAvailability(): EngineAvailability = withContext(Dispatchers.IO) {
        helper.missing ?: if (MacHelper.find(places) != null) EngineAvailability.Available(null)
        else EngineAvailability.Missing("OpenVPN isn't installed", "Install Homebrew from brew.sh, if you don't have it. Then open the app Terminal and enter: brew install openvpn. Then come back here.")
    }

    private fun config(profile: VpnProfile, guard: Guard? = null) = OpenVpnConfig(profile, guard, windows = false)
    override fun validate(profile: VpnProfile): List<String> = config(profile).problems
    override fun servers(profile: VpnProfile): List<String> = config(profile).serverNames

    override fun connect(profile: VpnProfile, credentials: CredentialSource, guard: Guard?): Flow<EngineEvent> = flow {
        val config = config(profile, guard)
        emit(EngineEvent.Progress(ConnectionPhase.AUTHENTICATING, "Getting your sign-in details."))
        val given = credentials.collect(config.questions)
        if (given == null) {
            emit(EngineEvent.Ended(EndReason.CANCELLED, "Cancelled."))
            return@flow
        }
        try {
            val keys = config.keys.mapValues { (_, name) -> credentials.stored(name)?.consume { String(it) } }
            if (keys.values.any { it == null }) {
                emit(EngineEvent.Ended(EndReason.CONFIGURATION, "A key of this profile is missing from the macOS Keychain. Import the file again."))
                return@flow
            }
            helper.prepare(this)?.let { emit(it); return@flow }
            emit(EngineEvent.Progress(ConnectionPhase.CONNECTING, "Starting OpenVPN."))
            habits.run(profile.id, config, probe) { expected ->
                try {
                    val line = helper.openVpn(config.text(expected.ipv6, expected.internet) + config.secretText(keys.mapValues { it.value.orEmpty() }))
                    Session(profile, config, given, credentials, guard, expected).also { session ->
                        val end = session.follow(line, this) ?: NOT_STARTED
                        if (!session.startAgain) {
                            log.atInfo().addKeyValue("reason", end.reason).log("OpenVPN session ended")
                            emit(end)
                        }
                    }
                } finally {
                    withContext(NonCancellable) { helper.stop() }
                }
            }
        } catch (e: IOException) {
            log.error("Could not run OpenVPN: {}", e.message)
            emit(EngineEvent.Ended(EndReason.SYSTEM, "macOS couldn't set up OpenVPN. The logs have the details."))
        } finally {
            given.values.forEach(SecretValue::close)
        }
    }.flowOn(Dispatchers.IO)

    private inner class Session(
        private val profile: VpnProfile, config: OpenVpnConfig, given: Map<SecretName, SecretValue>, credentials: CredentialSource, guard: Guard?, expected: Expected,
    ) : OpenVpnSession(profile, config, given, credentials, guard, probe, "macOS", expected, { links().map { TunnelDevice(it.name, it.addresses, emptyList()) } }) {
        private val offered = OfferedDns()

        override fun heard(message: String) = offered.heard(message)

        /** OpenVPN sets up its interface and routes itself, but leaves the name servers to others. */
        override suspend fun finish(tunnel: TunnelInfo): TunnelInfo {
            val device = checkNotNull(tunnel.device)
            helper.device = device
            val servers = profile.network.dns.ifEmpty { offered.servers }
            if (servers.isEmpty()) return tunnel
            // A VPN for some networks only needs to answer for the names in them, if the server says which.
            val all = internet || profile.network.dns.isNotEmpty() || offered.domains.isEmpty()
            helper.ask("dns $device ${servers.joinToString(",")} ${((if (all) listOf(VpnHelper.EVERY_NAME) else emptyList()) + offered.domains).joinToString(",")}")
            return tunnel.copy(dns = servers)
        }
    }

    /** The helper ends its VPN together with UniVPN, and looks for leftovers itself when it starts. */
    override suspend fun cleanUp() = Unit

    private companion object {
        val NOT_STARTED = EngineEvent.Ended(EndReason.SYSTEM, "OpenVPN stopped right after its start. Open the app Terminal, enter: brew upgrade openvpn, and try again.")
    }
}

/** The name servers and domains that come with a connection, picked out of what OpenVPN says about it. */
internal class OfferedDns {
    private val old = mutableListOf<Pair<String, String>>()
    private val new = mutableListOf<List<String>>()

    fun heard(message: String) {
        if (message.startsWith(">LOG:") && REPLY in message) {
            // The newer way: "dns server 0 address 10.8.0.1", "dns search-domains corp.example". OpenVPN only logs these.
            new.clear()
            new += message.substringAfter(REPLY).trimEnd('\'').split(',').map { it.trim().split(' ') }.filter { it.size > 2 && it[0] == "dns" }
        } else if (message == ">UPDOWN:UP") old.clear()
        else if (message.startsWith(OPTION)) {
            val words = message.substringAfter('=').split(' ').filter(String::isNotEmpty)
            if (words.size > 2 && words[0] == "dhcp-option") old += words[1].uppercase() to words[2]
        }
    }

    val servers: List<String>
        get() {
            // Of several, the one with the lowest number comes first, and OpenVPN itself uses only that one.
            val first = new.filter { it[1] == "server" && it.getOrNull(3) == "address" }.minByOrNull { it[2].toIntOrNull() ?: Int.MAX_VALUE }?.drop(4)?.map(::withoutPort)
            return (first?.takeIf { it.isNotEmpty() } ?: old.filter { it.first == "DNS" || it.first == "DNS6" }.map { it.second }).filter(NetworkSyntax::isIp).distinct()
        }

    val domains: List<String>
        get() = (new.filter { it[1] == "search-domains" }.flatMap { it.drop(2) } + old.filter { it.first in DOMAINS }.map { it.second }).map { it.trim('.') }.filter(NAME::matches).distinct()

    private fun withoutPort(text: String) = if (text.startsWith("[")) text.substringAfter('[').substringBefore(']') else if (text.count { it == ':' } == 1) text.substringBefore(':') else text

    private companion object {
        const val REPLY = "'PUSH_REPLY,"
        const val OPTION = ">UPDOWN:ENV,foreign_option_"
        val DOMAINS = setOf("DOMAIN", "DOMAIN-SEARCH", "ADAPTER_DOMAIN_SUFFIX")
        val NAME = Regex("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*")
    }
}
