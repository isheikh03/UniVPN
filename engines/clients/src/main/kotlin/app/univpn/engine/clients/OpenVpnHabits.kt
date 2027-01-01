package app.univpn.engine.clients

import app.univpn.domain.ProfileId
import app.univpn.platform.PlatformProbe
import java.util.concurrent.ConcurrentHashMap

/** Remembers, until UniVPN ends, which servers want the internet to go through them, so that OpenVPN starts with the right settings. */
class OpenVpnHabits {
    private val known = ConcurrentHashMap<ProfileId, Boolean>()

    /** Runs [session] once, or a second time if the server wanted something else than expected. */
    suspend fun run(id: ProfileId, config: OpenVpnConfig, probe: PlatformProbe, session: suspend (Expected) -> OpenVpnSession) {
        for (final in listOf(false, true)) {
            // Without any knowledge, the careful guess is the one that blocks IPv6.
            val expected = Expected(probe.waysOut().ipv6 != null, config.carriesInternet ?: known[id] ?: true, final) { known[id] = it }
            if (!session(expected).startAgain) return
        }
    }
}
