package org.openstatic;

import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.connections.impl.DBusConnection;
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder;
import org.freedesktop.dbus.exceptions.DBusException;
import org.freedesktop.dbus.exceptions.DBusExecutionException;
import org.freedesktop.dbus.interfaces.DBus;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.types.UInt16;
import org.freedesktop.dbus.types.UInt32;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Publishes the service through the system Avahi daemon over D-Bus. */
final class AvahiBackend implements MdnsAdvertiser.Backend {

    private static final String AVAHI = "org.freedesktop.Avahi";
    // Message of org.freedesktop.Avahi.CollisionError; dbus-java does not expose the error's name.
    private static final String COLLISION_MESSAGE = "Local name collision";
    private static final int GROUP_UNCOMMITTED = 0;
    private static final int GROUP_REGISTERING = 1;
    private static final int GROUP_ESTABLISHED = 2;
    private static final int GROUP_COLLISION = 3;
    private static final long PUBLISH_NO_REVERSE = 16;
    private static final int IF_UNSPEC = -1;
    private static final int PROTO_UNSPEC = -1;
    private static final int MAX_RENAMES = 10;
    private static final long REGISTER_TIMEOUT_MS = 10000;
    private static final int CONNECT_TIMEOUT_MS = 2000;

    @DBusInterfaceName("org.freedesktop.Avahi.Server")
    public interface Server extends DBusInterface {
        String GetHostName();

        String GetDomainName();

        String GetAlternativeServiceName(String name);

        String GetAlternativeHostName(String name);

        DBusPath EntryGroupNew();
    }

    @DBusInterfaceName("org.freedesktop.Avahi.EntryGroup")
    public interface EntryGroup extends DBusInterface {
        void Free();

        void Commit();

        void Reset();

        int GetState();

        void AddService(int iface, int protocol, UInt32 flags, String name, String type, String domain, String host,
                        UInt16 port, List<byte[]> txt);

        void AddAddress(int iface, int protocol, UInt32 flags, String name, String address);
    }

    @Override
    public MdnsAdvertiser.Published publish(InetSocketAddress listener, String name) throws IOException {
        DBusConnection connection = connect();
        boolean published = false;
        try {
            Publication publication = register(connection, listener, name);
            published = true;
            return publication;
        } catch (DBusException | DBusExecutionException e) {
            throw new IOException("Avahi registration failed: " + e.getMessage(), e);
        } finally {
            if (!published) {
                closeQuietly(connection);
            }
        }
    }

    private static DBusConnection connect() throws IOException {
        DBusConnection connection;
        try {
            // dbus-java retries a missing socket for 10 seconds by default; fail fast and fall back instead.
            connection = DBusConnectionBuilder.forSystemBus().withShared(false)
                    .transportConfig().withTimeout(CONNECT_TIMEOUT_MS).back().build();
        } catch (DBusException | RuntimeException e) {
            throw new MdnsAdvertiser.UnavailableException("The system D-Bus is unavailable", e);
        }
        boolean running;
        try {
            running = connection.getRemoteObject("org.freedesktop.DBus", "/org/freedesktop/DBus", DBus.class)
                    .NameHasOwner(AVAHI);
        } catch (DBusException | DBusExecutionException e) {
            closeQuietly(connection);
            throw new MdnsAdvertiser.UnavailableException("Unable to query D-Bus for Avahi", e);
        }
        if (!running) {
            closeQuietly(connection);
            throw new MdnsAdvertiser.UnavailableException("Avahi is not running", null);
        }
        return connection;
    }

    private static Publication register(DBusConnection connection, InetSocketAddress listener, String requestedName)
            throws DBusException, IOException {
        Server server = connection.getRemoteObject(AVAHI, "/", Server.class);
        EntryGroup group = connection.getRemoteObject(AVAHI, server.EntryGroupNew().getPath(), EntryGroup.class);
        InetAddress bound = listener.getAddress();
        String name = requestedName;
        // A specific bind address gets its own host name so clients don't resolve the host's other addresses.
        String hostLabel = bound.isAnyLocalAddress() ? null
                : server.GetHostName() + "-radio-pipe-" + listener.getPort();
        String domain = server.GetDomainName();
        List<byte[]> txt = new ArrayList<>();
        MdnsAdvertiser.TXT.forEach((key, value) -> txt.add((key + "=" + value).getBytes(StandardCharsets.UTF_8)));

        for (int attempt = 0; ; attempt++) {
            int state;
            try {
                String host = "";
                if (hostLabel != null) {
                    host = hostLabel + "." + domain;
                    group.AddAddress(IF_UNSPEC, PROTO_UNSPEC, new UInt32(PUBLISH_NO_REVERSE), host,
                            bound.getHostAddress());
                }
                group.AddService(IF_UNSPEC, PROTO_UNSPEC, new UInt32(0), name, MdnsAdvertiser.SERVICE_TYPE, "", host,
                        new UInt16(listener.getPort()), txt);
                group.Commit();
                state = awaitSettled(group);
            } catch (DBusExecutionException e) {
                // Names already registered on this machine are rejected at once instead of while probing.
                if (!COLLISION_MESSAGE.equals(e.getMessage())) {
                    throw e;
                }
                state = GROUP_COLLISION;
            }
            if (state == GROUP_ESTABLISHED) {
                return new Publication(connection, group, name);
            }
            if (state != GROUP_COLLISION || attempt >= MAX_RENAMES) {
                throw new IOException("Avahi could not register \"" + name + "\" (entry group state " + state + ")");
            }
            // Avahi suggests "name #2" and "host-2" style alternatives.
            name = server.GetAlternativeServiceName(name);
            if (hostLabel != null) {
                hostLabel = server.GetAlternativeHostName(hostLabel);
            }
            group.Reset();
        }
    }

    private static int awaitSettled(EntryGroup group) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REGISTER_TIMEOUT_MS);
        while (true) {
            int state = group.GetState();
            if (state != GROUP_UNCOMMITTED && state != GROUP_REGISTERING) {
                return state;
            }
            if (System.nanoTime() > deadline) {
                throw new IOException("Timed out waiting for Avahi to register the service");
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for Avahi", e);
            }
        }
    }

    private static void closeQuietly(DBusConnection connection) {
        try {
            connection.close();
        } catch (IOException e) {
            // Avahi frees this client's entry groups when the connection ends.
        }
    }

    private static final class Publication implements MdnsAdvertiser.Published {
        private final DBusConnection connection;
        private final EntryGroup group;
        private final String name;

        private Publication(DBusConnection connection, EntryGroup group, String name) {
            this.connection = connection;
            this.group = group;
            this.name = name;
        }

        @Override
        public String name() {
            return this.name;
        }

        @Override
        public boolean isActive() {
            try {
                return this.connection.isConnected() && this.group.GetState() == GROUP_ESTABLISHED;
            } catch (DBusExecutionException e) {
                // A restarted daemon no longer knows the group.
                return false;
            }
        }

        @Override
        public void unpublish() {
            try {
                this.group.Free();
            } catch (DBusExecutionException e) {
                // Already gone if Avahi restarted.
            } finally {
                closeQuietly(this.connection);
            }
        }
    }
}
