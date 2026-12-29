package org.freedesktop.NetworkManager;

import org.freedesktop.dbus.exceptions.DBusExecutionException;

/** dbus-java derives the D-Bus error name from the class name, so these must match NetworkManager's names exactly. */
public final class SecretAgent {
    private SecretAgent() {}

    /** Stops NetworkManager from asking another program. */
    public static final class UserCanceled extends DBusExecutionException {
        public UserCanceled(String message) { super(message); }
    }

    public static final class NoSecrets extends DBusExecutionException {
        public NoSecrets(String message) { super(message); }
    }
}
