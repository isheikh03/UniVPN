package app.univpn.engine.networkmanager.dbus;

import org.freedesktop.dbus.Tuple;
import org.freedesktop.dbus.annotations.Position;

/** The three values AddAndActivateConnection2 returns. The type parameters are how dbus-java finds their types. */
public final class Activation<A, B, C> extends Tuple {
    @Position(0) public final A connection;
    @Position(1) public final B active;
    @Position(2) public final C result;

    public Activation(A connection, B active, C result) {
        this.connection = connection;
        this.active = active;
        this.result = result;
    }
}
