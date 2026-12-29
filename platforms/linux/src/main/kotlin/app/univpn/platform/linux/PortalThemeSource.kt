package app.univpn.platform.linux

import app.univpn.platform.SystemThemeSource
import app.univpn.platform.linux.dbus.PortalSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import org.freedesktop.dbus.interfaces.DBusSigHandler
import org.freedesktop.dbus.types.Variant
import org.slf4j.LoggerFactory

/** Follows the desktop's light/dark preference. Works on GNOME, KDE and other portal-enabled desktops. */
class PortalThemeSource : SystemThemeSource {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun prefersDark(): Flow<Boolean?> = callbackFlow {
        val bus = Buses.session()
        val handler = DBusSigHandler<PortalSettings.SettingChanged> {
            if (it.namespace == NAMESPACE && it.key == KEY) trySend(interpret(it.value))
        }
        bus.addSigHandler(PortalSettings.SettingChanged::class.java, handler)
        val settings = bus.getRemoteObject("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop", PortalSettings::class.java)
        trySend(interpret(settings.Read(NAMESPACE, KEY)))
        awaitClose { bus.close() }
    }.catch {
        log.info("The desktop does not publish a colour preference: {}", it.message)
        emit(null)
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    companion object {
        private const val NAMESPACE = "org.freedesktop.appearance"
        private const val KEY = "color-scheme"

        /** The portal defines 1 as "prefer dark" and 2 as "prefer light". Values may be nested variants. */
        fun interpret(value: Any?): Boolean? = when (value) {
            is Variant<*> -> interpret(value.value)
            is Number -> when (value.toInt()) { 1 -> true; 2 -> false; else -> null }
            else -> null
        }
    }
}
