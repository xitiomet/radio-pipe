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
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    private static final long PUBLISH_UNIQUE = 1;
    private static final long PUBLISH_ALLOW_MULTIPLE = 8;
    private static final int DNS_CLASS_IN = 1;
    private static final int DNS_TYPE_A = 1;
    private static final int DNS_TYPE_AAAA = 28;
    private static final long ADDRESS_TTL_SECONDS = 120;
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

        void AddRecord(int iface, int protocol, UInt32 flags, String name, UInt16 dnsClass, UInt16 dnsType, UInt32 ttl,
                       byte[] data);
    }

    private final String hostname;

    /** hostname is the mDNS host label to announce; null uses Avahi's own. */
    AvahiBackend(String hostname) {
        this.hostname = hostname;
    }

    @Override
    public MdnsAdvertiser.Published publish(InetSocketAddress listener, String name, Map<String, String> txt)
            throws IOException {
        DBusConnection connection = connect();
        boolean published = false;
        try {
            Publication publication = register(connection, listener, name, txt);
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

    private Publication register(DBusConnection connection, InetSocketAddress listener, String requestedName,
                                 Map<String, String> txt) throws DBusException, IOException {
        Server server = connection.getRemoteObject(AVAHI, "/", Server.class);
        EntryGroup group = connection.getRemoteObject(AVAHI, server.EntryGroupNew().getPath(), EntryGroup.class);
        InetAddress bound = listener.getAddress();
        String name = requestedName;
        String hostLabel = hostLabelFor(bound, listener.getPort(), server.GetHostName());
        // Avahi only publishes addresses for its own host name.
        Set<InetAddress> addresses = (hostLabel == null) ? null : MdnsAdvertiser.addressesFor(bound);
        String domain = server.GetDomainName();
        List<byte[]> txtEntries = new ArrayList<>();
        txt.forEach((key, value) -> txtEntries.add((key + "=" + value).getBytes(StandardCharsets.UTF_8)));

        for (int attempt = 0; ; attempt++) {
            int state;
            boolean nameCollided = true;
            boolean hostCollided = hostLabel != null;
            boolean hostAdded = false;
            try {
                String host = "";
                if (hostLabel != null) {
                    host = hostLabel + "." + domain;
                    addAddresses(group, host, bound, addresses);
                }
                hostAdded = true;
                group.AddService(IF_UNSPEC, PROTO_UNSPEC, new UInt32(0), name, MdnsAdvertiser.SERVICE_TYPE, "", host,
                        new UInt16(listener.getPort()), txtEntries);
                group.Commit();
                state = awaitSettled(group);
            } catch (DBusExecutionException e) {
                // Names already registered on this machine are rejected at once instead of while probing.
                if (!COLLISION_MESSAGE.equals(e.getMessage())) {
                    throw e;
                }
                state = GROUP_COLLISION;
                nameCollided = hostAdded;
                hostCollided = !hostAdded;
            }
            if (state == GROUP_ESTABLISHED) {
                return new Publication(connection, group, name, bound, addresses);
            }
            if (state != GROUP_COLLISION || attempt >= MAX_RENAMES) {
                throw new IOException("Avahi could not register \"" + name + "\" (entry group state " + state + ")");
            }
            // Avahi suggests "name #2" and "host-2" style alternatives.
            if (nameCollided) {
                name = server.GetAlternativeServiceName(name);
            }
            if (hostCollided) {
                hostLabel = server.GetAlternativeHostName(hostLabel);
            }
            group.Reset();
        }
    }

    /** The host label to register addresses under, or null to use the one Avahi already publishes. */
    private String hostLabelFor(InetAddress bound, int port, String avahiHostname) {
        if (bound.isAnyLocalAddress()) {
            return (this.hostname == null || this.hostname.equalsIgnoreCase(avahiHostname)) ? null : this.hostname;
        }
        // A specific bind address gets its own host name so clients don't resolve the host's other addresses.
        return (this.hostname != null) ? this.hostname : avahiHostname + "-radio-pipe-" + port;
    }

    private static void addAddresses(EntryGroup group, String host, InetAddress bound, Set<InetAddress> addresses)
            throws IOException {
        // AddAddress would reject a host name that another instance on this machine already uses.
        UInt32 flags = new UInt32(PUBLISH_UNIQUE | PUBLISH_ALLOW_MULTIPLE);
        for (InetAddress address : addresses) {
            // Each network is only told about the address that is reachable from it.
            NetworkInterface owner = bound.isAnyLocalAddress() ? NetworkInterface.getByInetAddress(address) : null;
            group.AddRecord(owner == null ? IF_UNSPEC : owner.getIndex(), PROTO_UNSPEC, flags, host,
                    new UInt16(DNS_CLASS_IN), new UInt16(address instanceof Inet4Address ? DNS_TYPE_A : DNS_TYPE_AAAA),
                    new UInt32(ADDRESS_TTL_SECONDS), address.getAddress());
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
        private final InetAddress bound;
        private final Set<InetAddress> addresses;

        /** addresses are the ones registered for the host name, or null when Avahi maintains them itself. */
        private Publication(DBusConnection connection, EntryGroup group, String name, InetAddress bound,
                            Set<InetAddress> addresses) {
            this.connection = connection;
            this.group = group;
            this.name = name;
            this.bound = bound;
            this.addresses = addresses;
        }

        @Override
        public String name() {
            return this.name;
        }

        @Override
        public boolean isActive() {
            try {
                return this.connection.isConnected() && this.group.GetState() == GROUP_ESTABLISHED
                        && (this.addresses == null || MdnsAdvertiser.addressesFor(this.bound).equals(this.addresses));
            } catch (DBusExecutionException | IOException e) {
                // A restarted daemon no longer knows the group, or the network is down.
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
