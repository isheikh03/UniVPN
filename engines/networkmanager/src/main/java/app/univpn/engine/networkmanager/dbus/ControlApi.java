package app.univpn.engine.networkmanager.dbus;

import java.util.List;
import java.util.Map;
import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.types.UInt32;
import org.freedesktop.dbus.types.Variant;

/** The NetworkManager methods that change something. They are only ever used on connections UniVPN created. */
public final class ControlApi {
    private ControlApi() {}

    /** The message bus itself. This only makes it read its installed settings again, and everyone may ask for it. */
    @DBusInterfaceName("org.freedesktop.DBus")
    public interface Bus extends DBusInterface {
        void ReloadConfig();
    }

    @DBusInterfaceName("org.freedesktop.NetworkManager")
    public interface Manager extends DBusInterface {
        Activation<DBusPath, DBusPath, Map<String, Variant<?>>> AddAndActivateConnection2(
            Map<String, Map<String, Variant<?>>> connection, DBusPath device, DBusPath specificObject, Map<String, Variant<?>> options);

        void DeactivateConnection(DBusPath active);
    }

    @DBusInterfaceName("org.freedesktop.NetworkManager.Settings")
    public interface Settings extends DBusInterface {
        List<DBusPath> ListConnections();
    }

    @DBusInterfaceName("org.freedesktop.NetworkManager.Settings.Connection")
    public interface Connection extends DBusInterface {
        Map<String, Map<String, Variant<?>>> GetSettings();
        void Delete();
    }

    @DBusInterfaceName("org.freedesktop.NetworkManager.AgentManager")
    public interface AgentManager extends DBusInterface {
        void RegisterWithCapabilities(String identifier, UInt32 capabilities);
        void Unregister();
    }

    /** Implemented by UniVPN: NetworkManager asks it for the secrets of UniVPN's own connections. */
    @DBusInterfaceName("org.freedesktop.NetworkManager.SecretAgent")
    public interface SecretAgent extends DBusInterface {
        Map<String, Map<String, Variant<?>>> GetSecrets(
            Map<String, Map<String, Variant<?>>> connection, DBusPath path, String setting, List<String> hints, UInt32 flags);
        void CancelGetSecrets(DBusPath path, String setting);
        void SaveSecrets(Map<String, Map<String, Variant<?>>> connection, DBusPath path);
        void DeleteSecrets(Map<String, Map<String, Variant<?>>> connection, DBusPath path);
    }
}
