package org.freedesktop.NetworkManager;

import org.freedesktop.dbus.exceptions.DBusExecutionException;

/** Errors of NetworkManager's settings service. dbus-java finds them by name. */
public final class Settings {
    private Settings() {}

    public static final class PermissionDenied extends DBusExecutionException {
        public PermissionDenied(String message) { super(message); }
    }
}
