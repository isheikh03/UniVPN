package org.freedesktop.NetworkManager;

import org.freedesktop.dbus.exceptions.DBusExecutionException;

/** dbus-java turns the D-Bus error of the same name into this class. */
public final class PermissionDenied extends DBusExecutionException {
    public PermissionDenied(String message) { super(message); }
}
