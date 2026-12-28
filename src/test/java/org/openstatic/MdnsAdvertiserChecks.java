package org.openstatic;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Run with: mvn -q test-compile && java -cp target/classes:target/test-classes org.openstatic.MdnsAdvertiserChecks */
public final class MdnsAdvertiserChecks {
    private static final InetSocketAddress LISTENER = new InetSocketAddress(9000);
    private static final long SETTLE_MILLIS = 200;
    private static final long RECHECK_MILLIS = 300;

    public static void main(String[] args) throws Exception {
        followsStreamName();
        fallsBackOnlyWhenAvahiIsUnavailable();
        recovers();
        fitsNames();
    }

    private static void followsStreamName() throws Exception {
        FakeBackend jmdns = new FakeBackend();
        MdnsAdvertiser advertiser = new MdnsAdvertiser(LISTENER, null, jmdns, SETTLE_MILLIS, RECHECK_MILLIS);
        advertiser.setName("placeholder");
        Thread.sleep(SETTLE_MILLIS * 2);
        jmdns.requireEvents();
        advertiser.start();
        advertiser.setName("KA1ABC 146.52");
        jmdns.awaitEvents("+KA1ABC 146.52");
        advertiser.setName("KA1ABC 146.52");
        Thread.sleep(SETTLE_MILLIS * 2 + RECHECK_MILLIS);
        jmdns.requireEvents("+KA1ABC 146.52");
        advertiser.setName("Repeater");
        jmdns.awaitEvents("+KA1ABC 146.52", "-KA1ABC 146.52", "+Repeater");
        advertiser.setName("too late");
        advertiser.close();
        advertiser.close();
        Thread.sleep(SETTLE_MILLIS * 2);
        jmdns.requireEvents("+KA1ABC 146.52", "-KA1ABC 146.52", "+Repeater", "-Repeater");
    }

    private static void fallsBackOnlyWhenAvahiIsUnavailable() throws Exception {
        FakeBackend avahi = new FakeBackend();
        FakeBackend jmdns = new FakeBackend();
        try (MdnsAdvertiser advertiser = started(avahi, jmdns)) {
            avahi.awaitEvents("+Radio");
        }
        avahi.failure = new IOException("rejected");
        try (MdnsAdvertiser advertiser = started(avahi, jmdns)) {
            Thread.sleep(SETTLE_MILLIS * 2);
        }
        jmdns.requireEvents();
        avahi.failure = new MdnsAdvertiser.UnavailableException("not running", null);
        try (MdnsAdvertiser advertiser = started(avahi, jmdns)) {
            jmdns.awaitEvents("+Radio");
        }
    }

    private static void recovers() throws Exception {
        FakeBackend jmdns = new FakeBackend();
        jmdns.failure = new IOException("no network");
        try (MdnsAdvertiser advertiser = started(null, jmdns)) {
            Thread.sleep(SETTLE_MILLIS * 2);
            jmdns.requireEvents();
            jmdns.failure = null;
            jmdns.awaitEvents("+Radio");
            jmdns.active = false;
            jmdns.awaitEvents("+Radio", "-Radio", "+Radio");
        }
    }

    private static void fitsNames() {
        requireName("Scanner feed", " Scanner\r\nfeed ");
        requireName("radio-pipe", "\n");
        requireName("x".repeat(63), "x".repeat(80));
        // Four bytes each: the last one must be dropped whole, not split.
        requireName("\uD83D\uDCFB".repeat(15), "\uD83D\uDCFB".repeat(16));
    }

    private static void requireName(String expected, String name) {
        String actual = MdnsAdvertiser.toInstanceName(name);
        require(expected.equals(actual), name + " became " + actual);
    }

    private static MdnsAdvertiser started(FakeBackend avahi, FakeBackend jmdns) {
        MdnsAdvertiser advertiser = new MdnsAdvertiser(LISTENER, avahi, jmdns, SETTLE_MILLIS, RECHECK_MILLIS);
        advertiser.setName("Radio");
        advertiser.start();
        return advertiser;
    }

    private static final class FakeBackend implements MdnsAdvertiser.Backend {
        private final List<String> events = new CopyOnWriteArrayList<>();
        private volatile IOException failure;
        private volatile boolean active = true;

        @Override
        public MdnsAdvertiser.Published publish(InetSocketAddress listener, String name) throws IOException {
            if (this.failure != null) {
                throw this.failure;
            }
            this.active = true;
            this.events.add("+" + name);
            return new MdnsAdvertiser.Published() {
                @Override
                public String name() {
                    return name;
                }

                @Override
                public boolean isActive() {
                    return active;
                }

                @Override
                public void unpublish() {
                    events.add("-" + name);
                }
            };
        }

        private void awaitEvents(String... expected) throws InterruptedException {
            for (int i = 0; i < 100 && !this.events.equals(List.of(expected)); i++) {
                Thread.sleep(50);
            }
            requireEvents(expected);
        }

        private void requireEvents(String... expected) {
            require(this.events.equals(List.of(expected)), "Events: " + this.events);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
