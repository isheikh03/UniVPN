package app.univpn.security.dbus;

import java.util.List;
import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.Struct;
import org.freedesktop.dbus.annotations.Position;

/** The (oayays) structure of the Secret Service API: session, IV, encrypted value and content type.
 * The value is always ciphertext, because UniVPN only opens encrypted sessions. */
public final class SecretStruct extends Struct {
    @Position(0) public final DBusPath session;
    @Position(1) public final List<Byte> parameters;
    @Position(2) public final List<Byte> value;
    @Position(3) public final String contentType;

    public SecretStruct(DBusPath session, List<Byte> parameters, List<Byte> value, String contentType) {
        this.session = session;
        this.parameters = parameters;
        this.value = value;
        this.contentType = contentType;
    }
}
