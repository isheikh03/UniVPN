package app.univpn.engine.networkmanager;

import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.exceptions.DBusException;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.messages.DBusSignal;
import org.freedesktop.dbus.types.UInt32;

/** Signals a real NetworkManager sends. This one is about VPN plugins. */
@DBusInterfaceName("org.freedesktop.NetworkManager.VPN.Connection")
public interface TestSignals extends DBusInterface {
    class VpnStateChanged extends DBusSignal {
        public VpnStateChanged(String path, UInt32 state, UInt32 reason) throws DBusException {
            super(path, state, reason);
        }
    }

    /** What it sends about every other connection. */
    @DBusInterfaceName("org.freedesktop.NetworkManager.Connection.Active")
    interface Active extends DBusInterface {
        class StateChanged extends DBusSignal {
            public StateChanged(String path, UInt32 state, UInt32 reason) throws DBusException {
                super(path, state, reason);
            }
        }
    }
}
