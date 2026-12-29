package app.univpn.platform.linux.dbus;

import java.util.Map;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.types.Variant;

/**
 * The NetworkManager methods UniVPN calls. All of them only read.
 * GetSecrets is left out on purpose: UniVPN never asks for the secrets of other connections.
 */
public final class NetworkManagerApi {
    private NetworkManagerApi() {}

    @DBusInterfaceName("org.freedesktop.NetworkManager")
    public interface Manager extends DBusInterface {
        Map<String, String> GetPermissions();
    }

    @DBusInterfaceName("org.freedesktop.NetworkManager.Settings.Connection")
    public interface SavedConnection extends DBusInterface {
        Map<String, Map<String, Variant<?>>> GetSettings();
    }
}
