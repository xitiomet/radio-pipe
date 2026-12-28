package org.openstatic;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;
import java.io.IOException;
import java.net.BindException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Publishes the service with JmDNS, using one responder per network address. */
final class JmdnsBackend implements MdnsAdvertiser.Backend {

    @Override
    public MdnsAdvertiser.Published publish(InetSocketAddress listener, String name) throws IOException {
        Set<InetAddress> addresses = addressesFor(listener.getAddress());
        Publication publication = new Publication(listener.getAddress(), addresses);
        try {
            String hostname = localHostname();
            for (InetAddress address : addresses) {
                JmDNS responder = JmDNS.create(address, hostname);
                publication.responders.add(responder);
                // JmDNS splits names at unescaped dots, turning "146.52 MHz" into two labels.
                publication.service = ServiceInfo.create(MdnsAdvertiser.SERVICE_TYPE + ".local.",
                        name.replace(".", "\\."), listener.getPort(), 0, 0, MdnsAdvertiser.TXT);
                responder.registerService(publication.service);
            }
            return publication;
        } catch (IOException | RuntimeException e) {
            try {
                publication.unpublish();
            } catch (IOException | RuntimeException closeError) {
                e.addSuppressed(closeError);
            }
            if (e instanceof BindException) {
                throw new IOException("UDP port 5353 is held by another mDNS responder that refuses to share it, "
                        + "such as Avahi with disallow-other-stacks=yes", e);
            }
            throw e;
        }
    }

    /** This machine's name without its domain, or null to let JmDNS derive one from each address. */
    private static String localHostname() {
        try {
            String label = InetAddress.getLocalHost().getHostName().split("\\.", 2)[0];
            return label.isEmpty() ? null : label;
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static Set<InetAddress> addressesFor(InetAddress bound) throws IOException {
        if (!bound.isAnyLocalAddress()) {
            return Set.of(bound);
        }
        boolean ipv4Only = bound instanceof Inet4Address;
        Set<InetAddress> addresses = new HashSet<>();
        for (NetworkInterface networkInterface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!networkInterface.isUp() || networkInterface.isLoopback() || !networkInterface.supportsMulticast()) {
                continue;
            }
            for (InetAddress address : Collections.list(networkInterface.getInetAddresses())) {
                if (!address.isLoopbackAddress() && !address.isLinkLocalAddress()
                        && (!ipv4Only || address instanceof Inet4Address)) {
                    addresses.add(address);
                }
            }
        }
        if (addresses.isEmpty()) {
            throw new IOException("No multicast-capable network interface is available for mDNS");
        }
        return addresses;
    }

    private static final class Publication implements MdnsAdvertiser.Published {
        private final InetAddress bound;
        private final Set<InetAddress> addresses;
        private final List<JmDNS> responders = new ArrayList<>();
        private ServiceInfo service;

        private Publication(InetAddress bound, Set<InetAddress> addresses) {
            this.bound = bound;
            this.addresses = addresses;
        }

        @Override
        public String name() {
            return this.service.getName().replace("\\.", ".");
        }

        @Override
        public boolean isActive() {
            // Each responder is tied to its address, so a new DHCP lease or interface needs new ones.
            try {
                return addressesFor(this.bound).equals(this.addresses);
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        public void unpublish() throws IOException {
            // Closing a responder sends its goodbyes and takes about two seconds, so close them together.
            List<Thread> closers = new ArrayList<>();
            List<IOException> failures = Collections.synchronizedList(new ArrayList<>());
            for (JmDNS responder : this.responders) {
                Thread closer = new Thread(() -> {
                    try {
                        responder.close();
                    } catch (IOException | RuntimeException e) {
                        failures.add(new IOException("Unable to close an mDNS responder", e));
                    }
                }, "mdns-close");
                closer.setDaemon(true);
                closer.start();
                closers.add(closer);
            }
            for (Thread closer : closers) {
                try {
                    closer.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while closing mDNS responders", e);
                }
            }
            if (!failures.isEmpty()) {
                throw failures.get(0);
            }
        }
    }
}
