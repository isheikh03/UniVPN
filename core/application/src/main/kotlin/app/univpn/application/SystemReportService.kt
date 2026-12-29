package app.univpn.application

import app.univpn.application.ports.SecretVault
import app.univpn.application.ports.VaultStatus
import app.univpn.engine.EngineAvailability
import app.univpn.platform.CheckStatus
import app.univpn.platform.PlatformInfo
import app.univpn.platform.PlatformProbe
import app.univpn.platform.SystemCheck

data class SystemReport(val platform: PlatformInfo, val checks: List<SystemCheck>, val vpnSupport: List<SystemCheck>)

/** Collects what first-run setup and Diagnostics show. Reads only; changes nothing. */
class SystemReportService(
    private val probe: PlatformProbe,
    private val vault: SecretVault,
    private val registry: EngineRegistry,
) {
    suspend fun collect() = SystemReport(probe.platformInfo(), probe.checks() + keyring() + engines(), probe.vpnSupport())

    private suspend fun keyring(): SystemCheck {
        val title = "Credential storage"
        return when (val status = vault.status()) {
            is VaultStatus.Ready -> SystemCheck("keyring", title, CheckStatus.OK, "${status.provider} is ready.")
            is VaultStatus.Locked -> SystemCheck(
                "keyring", title, CheckStatus.ATTENTION, "${status.provider} is locked.",
                "Your system will ask you to unlock it the first time UniVPN saves a password.",
            )
            is VaultStatus.Unavailable -> SystemCheck("keyring", title, CheckStatus.MISSING, status.reason, status.guidance)
        }
    }

    private suspend fun engines(): List<SystemCheck> {
        if (registry.engines.isEmpty()) return listOf(
            SystemCheck(
                "engines", "VPN engines", CheckStatus.ATTENTION, "This version doesn't include any yet.",
                "You can add and organize profiles now. Connecting arrives in a later version.",
            ),
        )
        return registry.engines.map { engine ->
            when (val availability = engine.checkAvailability()) {
                is EngineAvailability.Available ->
                    SystemCheck("engine.${engine.id}", engine.displayName, CheckStatus.OK, availability.version?.let { "Version $it" } ?: "Ready.")
                is EngineAvailability.Missing ->
                    SystemCheck("engine.${engine.id}", engine.displayName, CheckStatus.MISSING, availability.reason, availability.guidance)
            }
        }
    }
}
