package app.univpn.platform.macos

import java.lang.foreign.MemorySegment

/**
 * Tells macOS which names to ask a VPN's name servers for. Needs administrator rights. The settings of the user's own networks
 * stay as they are: this is an entry next to them, which macOS removes by itself when this program ends, also in a crash.
 */
class TunnelDns : AutoCloseable {
    private var store: MemorySegment? = null

    /** [domains]: only for names in them. An empty one stands for all names. They also complete short names. */
    fun set(device: String, servers: List<String>, domains: List<String>) = AppleValues().use { apple ->
        close()
        val session = CREATE.pointer(MemorySegment.NULL, apple.of("UniVPN"), apple.of(mapOf(AppleLibrary.SYSTEM_CONFIGURATION.constant("kSCDynamicStoreUseSessionKeys") to true)), MemorySegment.NULL, MemorySegment.NULL)
        if (session.address() == 0L) throw MacException("Setting the VPN's name servers", ERROR.int())
        store = session
        val table = mapOf("ServerAddresses" to servers, "SupplementalMatchDomains" to domains, "InterfaceName" to device)
        if (!SET.yes(session, apple.of("State:/Network/Service/app.univpn.$device/DNS"), apple.of(table))) throw MacException("Setting the VPN's name servers", ERROR.int()).also { close() }
    }

    /** Ends the session, and with it the entry. */
    override fun close() {
        store?.let(AppleValues::release)
        store = null
    }

    private companion object {
        val CREATE = AppleFunction(AppleLibrary.SYSTEM_CONFIGURATION, "SCDynamicStoreCreateWithOptions", POINTER, POINTER, POINTER, POINTER, POINTER, POINTER)
        val SET = AppleFunction(AppleLibrary.SYSTEM_CONFIGURATION, "SCDynamicStoreSetValue", BYTE, POINTER, POINTER, POINTER)
        val ERROR = AppleFunction(AppleLibrary.SYSTEM_CONFIGURATION, "SCError", INT)
    }
}
