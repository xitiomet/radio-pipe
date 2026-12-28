package org.openstatic;

import javax.sound.sampled.AudioFormat;
import java.io.Closeable;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Advertises the web interface as an {@code _http._tcp} service over mDNS/DNS-SD, through the system Avahi daemon
 * when it is running and otherwise with JmDNS. The advertisement follows the stream's name and audio format
 * and is retried until it succeeds, so it recovers when the network or Avahi is not ready yet.
 */
final class MdnsAdvertiser implements Closeable {

    static final String SERVICE_TYPE = "_http._tcp";
    private static final int MAX_NAME_BYTES = 63;
    // The name and format settle shortly after connecting; waiting avoids advertising a placeholder first.
    private static final long SETTLE_MILLIS = 2000;
    private static final long RECHECK_MILLIS = 60000;
    private static final long CLOSE_TIMEOUT_MILLIS = 3000;

    /** An mDNS implementation; calls run on the advertiser's thread and may block. */
    interface Backend {
        /** Publishes the listener's port under name, with txt as its TXT record entries. */
        Published publish(InetSocketAddress listener, String name, Map<String, String> txt) throws IOException;
    }

    interface Published {
        /** Registered name, which differs from the requested one if another service already uses it. */
        String name();

        /** False when the service has to be published again, e.g. after Avahi or the network restarted. */
        boolean isActive();

        void unpublish() throws IOException;
    }

    /** Thrown when no Avahi daemon is reachable, so JmDNS is used instead. */
    static final class UnavailableException extends IOException {
        private static final long serialVersionUID = 1L;

        UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final InetSocketAddress listener;
    private final Backend avahi;
    private final Backend jmdns;
    private final long settleMillis;
    private final long recheckMillis;
    private final ScheduledThreadPoolExecutor executor;
    private volatile String requestedName;
    private volatile Map<String, String> requestedTxt = txtFor(null);
    private boolean started;
    private volatile boolean closed;
    // Only used on the executor's thread.
    private Published published;
    private String publishedName;
    private Map<String, String> publishedTxt;
    private String lastFailure;

    /** hostname is the mDNS host label to advertise the listener under; null uses this machine's name. */
    MdnsAdvertiser(InetSocketAddress listener, String hostname) {
        // Avahi owns UDP 5353 on most Linux systems and may refuse to share it with JmDNS.
        this(listener,
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux")
                        ? new AvahiBackend(hostname) : null,
                new JmdnsBackend(hostname), SETTLE_MILLIS, RECHECK_MILLIS);
    }

    MdnsAdvertiser(InetSocketAddress listener, Backend avahi, Backend jmdns, long settleMillis, long recheckMillis) {
        this.listener = listener;
        this.avahi = avahi;
        this.jmdns = jmdns;
        this.settleMillis = settleMillis;
        this.recheckMillis = recheckMillis;
        this.executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "mdns");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Sets the advertised name, replacing the current advertisement if it differs. */
    synchronized void setName(String name) {
        this.requestedName = toInstanceName(name);
        refreshSoon();
    }

    /** Sets the advertised audio format, replacing the current advertisement if it differs. */
    synchronized void setAudioFormat(AudioFormat format) {
        this.requestedTxt = txtFor(format);
        refreshSoon();
    }

    private void refreshSoon() {
        if (this.started && !this.closed) {
            this.executor.schedule(this::refresh, this.settleMillis, TimeUnit.MILLISECONDS);
        }
    }

    /** Starts advertising; call once the web server accepts connections. */
    synchronized void start() {
        if (this.started || this.closed) {
            return;
        }
        this.started = true;
        refreshSoon();
        this.executor.scheduleWithFixedDelay(this::refresh, this.recheckMillis, this.recheckMillis,
                TimeUnit.MILLISECONDS);
    }

    private void refresh() {
        String name = this.requestedName;
        Map<String, String> txt = this.requestedTxt;
        if (name == null || this.closed) {
            return;
        }
        try {
            if (this.published != null) {
                if (name.equals(this.publishedName) && txt.equals(this.publishedTxt) && this.published.isActive()) {
                    return;
                }
                withdraw();
            }
            this.published = publish(name, txt);
            this.publishedName = name;
            this.publishedTxt = txt;
            this.lastFailure = null;
            System.err.println("mdns: advertising \"" + this.published.name() + "\" as " + SERVICE_TYPE
                    + " on port " + this.listener.getPort() + " " + txt);
        } catch (IOException | RuntimeException e) {
            String failure = ErrorReporter.describe(e);
            if (!failure.equals(this.lastFailure)) {
                this.lastFailure = failure;
                System.err.println("mdns: unable to advertise, will keep retrying: " + failure);
                ErrorReporter.printStackTrace(e);
            }
        }
    }

    private Published publish(String name, Map<String, String> txt) throws IOException {
        if (this.avahi != null) {
            try {
                return this.avahi.publish(this.listener, name, txt);
            } catch (UnavailableException e) {
                // No Avahi daemon on the system bus; use JmDNS instead.
            }
        }
        return this.jmdns.publish(this.listener, name, txt);
    }

    private void withdraw() {
        Published previous = this.published;
        this.published = null;
        if (previous == null) {
            return;
        }
        try {
            previous.unpublish();
        } catch (IOException | RuntimeException e) {
            System.err.println("mdns: unable to withdraw the advertisement: " + ErrorReporter.describe(e));
        }
    }

    /** Withdraws the advertisement, waiting briefly so other hosts are told that it is gone. */
    @Override
    public synchronized void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        Future<?> withdrawal = this.executor.submit(this::withdraw);
        try {
            withdrawal.get(CLOSE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            // The goodbye goes out first; JmDNS can then spend several more seconds shutting down.
        }
        this.executor.shutdownNow();
    }

    /** The non-loopback addresses a listener bound to this address can be reached at. */
    static Set<InetAddress> addressesFor(InetAddress bound) throws IOException {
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

    /**
     * Returns the host label for a name such as {@code shack-radio} or {@code shack-radio.local}.
     *
     * @throws IllegalArgumentException if it is not a valid mDNS host name
     */
    static String toHostLabel(String hostname) {
        String label = hostname.trim().replaceFirst("(?i)(\\.local)?\\.?$", "");
        if (!label.matches("[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?")) {
            throw new IllegalArgumentException("\"" + hostname
                    + "\" is not a valid mDNS host name; use up to 63 letters, digits and hyphens, such as shack-radio");
        }
        return label;
    }

    /** TXT record entries describing this instance; format is null until the source has connected. */
    static Map<String, String> txtFor(AudioFormat format) {
        Map<String, String> txt = new LinkedHashMap<>();
        txt.put("radiopipe", BuildInfo.VERSION);
        if (format != null) {
            txt.put("srate", String.valueOf(Math.round(format.getSampleRate())));
            txt.put("channels", String.valueOf(format.getChannels()));
            txt.put("bitrate", String.valueOf(format.getSampleSizeInBits()));
        }
        txt.put("path", "/");
        return txt;
    }

    /** Fits a stream name into a DNS-SD instance name: one line of at most 63 UTF-8 bytes. */
    static String toInstanceName(String name) {
        String result = name.replaceAll("\\p{Cntrl}+", " ").trim();
        while (result.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) {
            result = result.substring(0, result.offsetByCodePoints(result.length(), -1));
        }
        result = result.trim();
        return result.isEmpty() ? "radio-pipe" : result;
    }
}
