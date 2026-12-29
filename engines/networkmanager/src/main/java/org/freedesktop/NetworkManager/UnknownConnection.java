package org.freedesktop.NetworkManager;

import org.freedesktop.dbus.exceptions.DBusExecutionException;

/** dbus-java turns the D-Bus error of the same name into this class. */
public final class UnknownConnection extends DBusExecutionException {
    public UnknownConnection(String message) { super(message); }
}
