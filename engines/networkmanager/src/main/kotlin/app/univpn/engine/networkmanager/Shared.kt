package app.univpn.engine.networkmanager

import app.univpn.domain.CredentialPrompt
import app.univpn.domain.PromptField
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.engine.CredentialSource
import app.univpn.engine.EngineAvailability
import app.univpn.engine.EngineFeature
import app.univpn.platform.CheckStatus
import app.univpn.platform.PlatformProbe
import app.univpn.platform.linux.NetworkManagerMonitor.Companion.OWN_MARK
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.freedesktop.dbus.exceptions.DBusException
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.types.UInt32
import org.freedesktop.dbus.types.Variant
import org.slf4j.Logger
import java.nio.file.Path

internal suspend fun PlatformProbe.availability(check: String, title: String): EngineAvailability {
    val found = (checks() + vpnSupport()).associateBy { it.id }
    val blocking = listOf("network-manager", "permission").mapNotNull(found::get).firstOrNull { it.status == CheckStatus.MISSING }
    val support = found[check]
    return when {
        blocking != null -> EngineAvailability.Missing(blocking.detail, blocking.guidance.orEmpty())
        support?.status == CheckStatus.OK -> EngineAvailability.Available(null)
        else -> EngineAvailability.Missing("$title support is not installed", support?.guidance.orEmpty(), installable = support != null)
    }
}

/** Private to this user, and never started by NetworkManager itself. */
internal fun connectionSection(profile: VpnProfile, uuid: String, type: String): Map<String, Variant<*>> = mapOf(
    "id" to Variant("UniVPN: ${profile.name}"),
    "uuid" to Variant(uuid),
    "type" to Variant(type),
    "autoconnect" to Variant(false),
    "permissions" to Values.list(listOf("user:${System.getProperty("user.name")}:")),
)

internal fun vpnSettings(profile: VpnProfile, uuid: String, service: String, data: Map<String, String>, routing: Routing, suggested4: Suggested = Suggested(), suggested6: Suggested = Suggested()): NmSettings = mapOf(
    "connection" to connectionSection(profile, uuid, "vpn"),
    "vpn" to mapOf("service-type" to Variant("org.freedesktop.NetworkManager.$service"), "data" to Values.strings(data)),
    "ipv4" to routing.section(Family.V4, suggested4),
    "ipv6" to routing.section(Family.V6, suggested6),
    "user" to ownMark(profile),
)

/** Stored credentials where they exist and were not refused; the user is asked for the rest. Null when cancelled. */
internal suspend fun CredentialSource.collect(wanted: List<PromptField>, afterRefusal: String? = null): Map<SecretName, SecretValue>? {
    // After a refusal only the sign-in is asked again: a shared key is rarely the problem and never typed at sign-in.
    val refused = rejected
    val stored = wanted.filterNot { it.oneTime || (refused && it.name != SecretName.PRESHARED_KEY) }.mapNotNull { f -> stored(f.name)?.let { f.name to it } }.toMap()
    val missing = wanted.filter { it.name !in stored }
    if (missing.isEmpty()) return stored
    val typed = ask(CredentialPrompt(missing, afterRefusal.takeIf { refused }, rejected = refused))
    if (typed == null) stored.values.forEach(SecretValue::close)
    return typed?.let { stored + it }
}

/** What every engine offers that hands its routes to NetworkManager. */
internal val NETWORK_FEATURES = setOf(EngineFeature.SPLIT_TUNNEL, EngineFeature.CUSTOM_DNS, EngineFeature.IPV6)

internal const val NO_RUNTIME_FOLDER = "UniVPN couldn't prepare the connection. Your session's runtime folder isn't writable."

internal fun runtimeFolder(): Path? = System.getenv("XDG_RUNTIME_DIR")?.let(Path::of)

internal fun ownMark(profile: VpnProfile): Map<String, Variant<*>> = mapOf("data" to Values.strings(mapOf(OWN_MARK to profile.id.value)))

internal fun isOwn(settings: NmSettings) = (Values.plain(settings["user"]?.get("data")) as? Map<*, *>)?.containsKey(OWN_MARK) == true

internal suspend fun removeLeftoverConnections(session: NetworkManagerSession, log: Logger) = withContext(Dispatchers.IO) {
    try {
        val removed = session.removeLeftovers(::isOwn)
        if (removed > 0) log.warn("Removed {} connections of an earlier session", removed)
    } catch (e: DBusException) {
        log.info("Could not look for old connections: {}", e.message)
    } catch (e: DBusExecutionException) {
        log.info("Could not look for old connections: {}", e.message)
    }
}

internal fun PlannedRoute.toSetting(): Map<String, Variant<*>> = buildMap {
    put("dest", Variant(address))
    put("prefix", Variant(UInt32(prefix.toLong())))
    metric?.let { put("metric", Variant(UInt32(it))) }
}
