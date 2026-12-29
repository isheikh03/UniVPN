package app.univpn.platform

import kotlinx.coroutines.flow.Flow

data class PlatformInfo(val osName: String, val osVersion: String?, val architecture: String, val desktop: String?)

enum class CheckStatus { OK, ATTENTION, MISSING }

data class SystemCheck(
    val id: String,
    val title: String,
    val status: CheckStatus,
    val detail: String,
    val guidance: String? = null,
)

/** Names of the network devices that internet traffic would use, or null where there is no way out. */
data class WaysOut(val ipv4: String?, val ipv6: String?)

/** Read-only view of the operating system. Implementations must not change any system state. */
interface PlatformProbe {
    fun platformInfo(): PlatformInfo
    suspend fun checks(): List<SystemCheck>

    /** Which kinds of VPN the operating system has the parts for. Says nothing about UniVPN's own engines. */
    suspend fun vpnSupport(): List<SystemCheck>

    /** Asks the operating system which way internet traffic would take now. Sends nothing. */
    suspend fun waysOut(): WaysOut
}

/** Emits `true` for dark, `false` for light, and `null` when the desktop expresses no preference. */
interface SystemThemeSource {
    fun prefersDark(): Flow<Boolean?>
}

interface AutostartManager {
    /** Null when supported; otherwise the reason it is not. */
    val unavailableReason: String?
    suspend fun isEnabled(): Boolean
    suspend fun setEnabled(enabled: Boolean)

    companion object {
        /** Start without a window if the user allows running in the background. */
        const val BACKGROUND = "--background"
    }
}
