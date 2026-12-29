package app.univpn.platform.linux.dbus;

import org.freedesktop.dbus.Struct;
import org.freedesktop.dbus.Tuple;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.annotations.Position;
import org.freedesktop.dbus.exceptions.DBusException;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.messages.DBusSignal;
import org.freedesktop.dbus.types.UInt32;
import org.freedesktop.dbus.types.Variant;

import java.util.List;
import java.util.Map;

/** Desktop interfaces on the session bus: notifications, tray icon, its menu, and starting a running program again. */
public final class DesktopApi {
    private DesktopApi() {
    }

    @DBusInterfaceName("org.freedesktop.Notifications")
    public interface Notifications extends DBusInterface {
        UInt32 Notify(String app, UInt32 replaces, String icon, String summary, String body, List<String> actions, Map<String, Variant<?>> hints, int timeout);

        void CloseNotification(UInt32 id);

        class ActionInvoked extends DBusSignal {
            public final UInt32 id;
            public final String action;

            public ActionInvoked(String path, UInt32 id, String action) throws DBusException {
                super(path, id, action);
                this.id = id;
                this.action = action;
            }
        }
    }

    @DBusInterfaceName("org.freedesktop.Application")
    public interface Application extends DBusInterface {
        void Activate(Map<String, Variant<?>> platformData);
    }

    @DBusInterfaceName("org.kde.StatusNotifierWatcher")
    public interface Watcher extends DBusInterface {
        void RegisterStatusNotifierItem(String service);

        class StatusNotifierHostRegistered extends DBusSignal {
            public StatusNotifierHostRegistered(String path) throws DBusException {
                super(path);
            }
        }

        class StatusNotifierHostUnregistered extends DBusSignal {
            public StatusNotifierHostUnregistered(String path) throws DBusException {
                super(path);
            }
        }
    }

    @DBusInterfaceName("org.kde.StatusNotifierItem")
    public interface Item extends DBusInterface {
        void Activate(int x, int y);

        void SecondaryActivate(int x, int y);

        void ContextMenu(int x, int y);

        void Scroll(int delta, String orientation);

        class NewIcon extends DBusSignal {
            public NewIcon(String path) throws DBusException {
                super(path);
            }
        }

        class NewToolTip extends DBusSignal {
            public NewToolTip(String path) throws DBusException {
                super(path);
            }
        }
    }

    @DBusInterfaceName("com.canonical.dbusmenu")
    public interface Menu extends DBusInterface {
        Pair<UInt32, Node> GetLayout(int parent, int depth, List<String> names);

        List<NodeProperties> GetGroupProperties(List<Integer> ids, List<String> names);

        Variant<?> GetProperty(int id, String name);

        void Event(int id, String event, Variant<?> data, UInt32 time);

        List<Integer> EventGroup(List<NodeEvent> events);

        boolean AboutToShow(int id);

        Pair<List<Integer>, List<Integer>> AboutToShowGroup(List<Integer> ids);

        class LayoutUpdated extends DBusSignal {
            public LayoutUpdated(String path, UInt32 revision, int parent) throws DBusException {
                super(path, revision, parent);
            }
        }
    }

    /** Two return values. */
    public static final class Pair<A, B> extends Tuple {
        @Position(0) public final A first;
        @Position(1) public final B second;

        public Pair(A first, B second) {
            this.first = first;
            this.second = second;
        }
    }

    public static final class Node extends Struct {
        @Position(0) public final int id;
        @Position(1) public final Map<String, Variant<?>> properties;
        @Position(2) public final List<Variant<?>> children;

        public Node(int id, Map<String, Variant<?>> properties, List<Variant<?>> children) {
            this.id = id;
            this.properties = properties;
            this.children = children;
        }
    }

    public static final class NodeProperties extends Struct {
        @Position(0) public final int id;
        @Position(1) public final Map<String, Variant<?>> properties;

        public NodeProperties(int id, Map<String, Variant<?>> properties) {
            this.id = id;
            this.properties = properties;
        }
    }

    public static final class NodeEvent extends Struct {
        @Position(0) public final int id;
        @Position(1) public final String event;
        @Position(2) public final Variant<?> data;
        @Position(3) public final UInt32 time;

        public NodeEvent(int id, String event, Variant<?> data, UInt32 time) {
            this.id = id;
            this.event = event;
            this.data = data;
            this.time = time;
        }
    }

    /** A picture for the tray: width, height and ARGB bytes. */
    public static final class Pixmap extends Struct {
        @Position(0) public final int width;
        @Position(1) public final int height;
        @Position(2) public final byte[] argb;

        public Pixmap(int width, int height, byte[] argb) {
            this.width = width;
            this.height = height;
            this.argb = argb;
        }
    }

    public static final class ToolTip extends Struct {
        @Position(0) public final String icon;
        @Position(1) public final List<Pixmap> pixmaps;
        @Position(2) public final String title;
        @Position(3) public final String text;

        public ToolTip(String icon, List<Pixmap> pixmaps, String title, String text) {
            this.icon = icon;
            this.pixmaps = pixmaps;
            this.title = title;
            this.text = text;
        }
    }

    /** A picture for a notification, in RGBA. */
    public static final class NoticeImage extends Struct {
        @Position(0) public final int width;
        @Position(1) public final int height;
        @Position(2) public final int stride;
        @Position(3) public final boolean alpha;
        @Position(4) public final int bitsPerSample;
        @Position(5) public final int channels;
        @Position(6) public final byte[] rgba;

        public NoticeImage(int width, int height, int stride, boolean alpha, int bitsPerSample, int channels, byte[] rgba) {
            this.width = width;
            this.height = height;
            this.stride = stride;
            this.alpha = alpha;
            this.bitsPerSample = bitsPerSample;
            this.channels = channels;
            this.rgba = rgba;
        }
    }
}
