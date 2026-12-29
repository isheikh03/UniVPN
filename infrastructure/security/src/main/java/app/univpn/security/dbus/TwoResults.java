package app.univpn.security.dbus;

import org.freedesktop.dbus.Tuple;
import org.freedesktop.dbus.annotations.Position;

/** A D-Bus method that returns two values. */
public final class TwoResults<A, B> extends Tuple {
    @Position(0) public final A first;
    @Position(1) public final B second;

    public TwoResults(A first, B second) {
        this.first = first;
        this.second = second;
    }
}
