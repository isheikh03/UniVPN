package app.univpn.desktop

import app.univpn.application.importing.CompanionFiles
import app.univpn.application.importing.ConfigImportService
import app.univpn.application.importing.ImportResult
import app.univpn.domain.CredentialPrompt
import app.univpn.domain.FieldKeys
import app.univpn.domain.ProfileId
import app.univpn.domain.SecretName
import app.univpn.domain.SecretValue
import app.univpn.domain.VpnProfile
import app.univpn.domain.VpnProtocol
import app.univpn.engine.CredentialSource
import app.univpn.engine.EngineEvent
import app.univpn.engine.networkmanager.OpenVpnEngine
import app.univpn.engine.networkmanager.RouteGuard
import app.univpn.engine.networkmanager.WireGuardEngine
import app.univpn.platform.linux.LinuxPlatformProbe
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** Connects and then waits to be killed. Started as its own process by [LiveApp.crash]. */
fun main(arguments: Array<String>) = runBlocking {
    val file = Path.of(arguments[0])
    val guarded = arguments.getOrNull(1) == "kill-switch"
    val imported = (ConfigImportService().parse(file.fileName.toString(), Files.readAllBytes(file), CompanionFiles.NONE) as ImportResult.Success).imported
    val profile = VpnProfile(
        ProfileId.new(), "Crash", imported.protocol, null, null, null, false, false,
        imported.values + if (guarded) mapOf(FieldKeys.KILL_SWITCH to FieldKeys.KILL_ON) else mapOf(FieldKeys.ROUTING to FieldKeys.ROUTE_VPN_ONLY), imported.config, imported.secrets.keys, Instant.EPOCH, Instant.EPOCH, null,
    )
    val credentials = object : CredentialSource {
        override val rejected = false
        override suspend fun stored(name: SecretName) = imported.secrets[name]?.copy()
        override suspend fun ask(prompt: CredentialPrompt): Map<SecretName, SecretValue>? = null
    }
    val probe = LinuxPlatformProbe()
    val engine = if (imported.protocol == VpnProtocol.WIREGUARD) WireGuardEngine(probe) else OpenVpnEngine(probe, through = "docker0")
    val guard = if (guarded) RouteGuard().enable(engine.servers(profile), emptyList()) else null
    engine.connect(profile, credentials, guard).collect { if (it is EngineEvent.Connected) println("CONNECTED") }
}
