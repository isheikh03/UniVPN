package app.univpn.platform.linux

import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.AddressResolvingException
import org.freedesktop.dbus.exceptions.DBusException

/** Opens D-Bus connections. A bus that is missing is reported at once instead of after the library's 10 seconds. */
object Buses {
    private const val WAIT_MILLIS = 500

    fun system(): DBusConnection = open(DBusConnectionBuilder::forSystemBus)
    fun session(): DBusConnection = open(DBusConnectionBuilder::forSessionBus)

    private fun open(builder: () -> DBusConnectionBuilder): DBusConnection = try {
        builder().withShared(false).transportConfig().withTimeout(WAIT_MILLIS).back().build()
    } catch (e: AddressResolvingException) {
        // Without any desktop session the library fails in a way that callers don't expect.
        throw DBusException(e.message, e)
    }
}
